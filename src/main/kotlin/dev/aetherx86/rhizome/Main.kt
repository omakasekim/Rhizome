package dev.omakasekim.rhizome

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.PrintStream
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.util.BitSet
import kotlin.system.exitProcess

const val RHIZOME_VERSION = "0.4.1"

private val USAGE = """
    usage: rhizome <command> [options]

      info <file.torrent>             show what a torrent contains
      magnet <file.torrent>           print the canonical magnet URI for a torrent
          --no-trackers               omit tracker URLs from the magnet URI
      create <file or folder>         make a torrent from data on disk
          --out FILE                  where to write the torrent (required)
          --piece-length N            piece size in bytes, or with a K or M suffix (default: automatic)
          --tracker URL               tracker to list in the torrent (repeatable)
          --private                   mark the torrent private (BEP 27): no DHT and no peer exchange
      verify <file.torrent>           check the data on disk against the torrent's piece hashes
          --dir DIR                   folder holding the data (default: current folder)
      scrape <torrent|magnet|hash>    query trackers for seeders, downloads and leechers (BEP 48 / 15)
          --tracker URL               extra tracker URL to scrape (repeatable)
          --allow-private             allow trackers on private addresses
      download <file.torrent|magnet>  download, and keep seeding until stopped
          --out DIR                   where to put the files (default: current folder)
          --port N                    port to listen on (default: any free port)
          --peer HOST:PORT            connect to this peer (repeatable)
          --exit-when-done            stop as soon as the download completes
          --no-dht                    do not use the DHT
          --bootstrap HOST:PORT       DHT node to join through (repeatable)
          --allow-private             allow trackers and peers on private addresses
          --max-down N                download bandwidth cap in bytes/s (supports K or M suffix)
          --max-up N                  upload bandwidth cap in bytes/s (supports K or M suffix)
      lookup <hex info hash>          find peers for a torrent on the DHT
          --bootstrap HOST:PORT       DHT node to join through (repeatable)
          --allow-private             allow DHT nodes on private addresses
      version                         print the version

    Every command accepts --json, which prints machine-readable JSON instead of text.
    download prints one JSON object per line as it goes.
""".trimIndent()

private const val MAX_TORRENT_FILE = 256L shl 20

private val DEFAULT_BOOTSTRAP = listOf(
    "router.bittorrent.com:6881",
    "dht.transmissionbt.com:6881",
    "router.utorrent.com:6881",
)

private val VALUE_OPTIONS = mapOf(
    "info" to emptySet(),
    "magnet" to emptySet(),
    "create" to setOf("--out", "--piece-length", "--tracker"),
    "verify" to setOf("--dir"),
    "scrape" to setOf("--tracker"),
    "download" to setOf("--out", "--port", "--peer", "--bootstrap", "--max-down", "--max-up"),
    "lookup" to setOf("--bootstrap"),
    "version" to emptySet<String>(),
)

private val FLAG_OPTIONS = mapOf(
    "info" to setOf("--json"),
    "magnet" to setOf("--json", "--no-trackers"),
    "create" to setOf("--json", "--private"),
    "verify" to setOf("--json"),
    "scrape" to setOf("--json", "--allow-private"),
    "download" to setOf("--json", "--exit-when-done", "--no-dht", "--allow-private"),
    "lookup" to setOf("--json", "--allow-private"),
    "version" to setOf("--json"),
)

private class Options(command: String, args: List<String>) {
    val positional = ArrayList<String>()
    val values = HashMap<String, MutableList<String>>()
    val flags = HashSet<String>()

    init {
        val takesValue = VALUE_OPTIONS.getValue(command)
        val knownFlags = FLAG_OPTIONS.getValue(command)
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            when {
                arg in takesValue -> {
                    require(i + 1 < args.size) { "$arg needs a value" }
                    values.getOrPut(arg) { ArrayList() }.add(args[i + 1])
                    i++
                }
                arg in knownFlags -> flags.add(arg)
                arg.startsWith("--") -> throw IllegalArgumentException("unknown option for $command: $arg")
                else -> positional.add(arg)
            }
            i++
        }
    }

    val json: Boolean get() = "--json" in flags

    fun single(name: String): String? {
        val all = values[name] ?: return null
        require(all.size == 1) { "$name can only be given once" }
        return all[0]
    }
}

private fun hostPort(text: String): InetSocketAddress {
    val host = text.substringBeforeLast(':', "").removeSurrounding("[", "]")
    val port = text.substringAfterLast(':').toIntOrNull()
    require(host.isNotEmpty() && port != null && port in 1..65535) { "expected HOST:PORT, got $text" }
    return InetSocketAddress(host, port)
}

/** The addresses given with `--bootstrap`, or the well-known ones. Unknown hosts are left out. */
private fun bootstrapNodes(options: Options): List<InetSocketAddress> =
    (options.values["--bootstrap"] ?: DEFAULT_BOOTSTRAP).map(::hostPort).filter { !it.isUnresolved }

/** What went wrong with a file. The exceptions of `java.nio.file` have only the path as their message. */
private fun describe(e: java.io.IOException): String = when (e) {
    is java.nio.file.NoSuchFileException -> "no such file or folder: ${e.file}"
    is java.nio.file.AccessDeniedException -> "permission denied: ${e.file}"
    is java.nio.file.FileAlreadyExistsException -> "a file is in the way: ${e.file}"
    else -> e.message ?: e.toString()
}

/** Reads a torrent file, refusing one too large to be a torrent before loading it. */
private fun readTorrent(path: String): Metainfo {
    val file = File(path)
    if (file.length() > MAX_TORRENT_FILE) throw java.io.IOException("$path is too large to be a torrent file")
    return Metainfo.parse(file.readBytes())
}

/**
 * Makes text from a torrent or tracker safe to print on one line of a terminal. Control characters
 * could move the cursor or run escape sequences, and bidirectional overrides make a name read as
 * another one.
 */
internal fun printable(text: String): String = buildString(text.length) {
    for (c in text) {
        val hidden = c.isISOControl() || c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069' || c == '\u2028' || c == '\u2029'
        append(if (hidden) '\uFFFD' else c)
    }
}

private fun formatAddress(address: InetSocketAddress): String {
    val host = address.address?.hostAddress ?: address.hostString
    return if (address.address is Inet6Address) "[$host]:${address.port}" else "$host:${address.port}"
}

/** Reads a size such as `262144`, `256K` or `4M`. */
internal fun parseSize(text: String): Int {
    val multiplier = when (text.lastOrNull()?.uppercaseChar()) {
        'K' -> 1024L
        'M' -> 1024L * 1024
        else -> 1L
    }
    val digits = if (multiplier == 1L) text else text.dropLast(1)
    val value = digits.toLongOrNull()?.takeIf { it <= Int.MAX_VALUE }?.times(multiplier)
    require(value != null && value in 1..Int.MAX_VALUE) { "not a valid size: $text" }
    return value.toInt()
}

/** Whether each file has the right length and every piece holding part of it is verified. */
private fun fileCompletion(meta: Metainfo, verified: BitSet, root: Path): List<Boolean> = meta.files.map { file ->
    // Padding is never stored, so there is nothing that could be missing.
    if (file.isPadding) return@map true
    var path = root
    for (part in file.diskPath) path = path.resolve(part)
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) != file.length) return@map false
    if (file.length == 0L) return@map true
    val first = (file.offset / meta.pieceLength).toInt()
    val last = ((file.offset + file.length - 1) / meta.pieceLength).toInt()
    verified.nextClearBit(first) > last
}

/** The command line. Output goes to [out] and errors to [err], so that it can run in-process. */
class Cli(private val out: PrintStream = System.out, private val err: PrintStream = System.err) {
    private fun emit(value: Map<String, Any?>) {
        out.println(Json.encode(value))
        out.flush()
    }

    private fun say(line: String) = out.println(printable(line))

    /** Warns about files stored under another name. In JSON mode the warning goes to stderr too. */
    private fun warnRenamed(meta: Metainfo, json: Boolean) {
        for (line in meta.renameWarnings()) {
            if (json) err.println(Json.encode(linkedMapOf("warning" to line))) else err.println(printable("warning: $line"))
        }
        err.flush()
    }

    private fun showInfo(options: Options) {
        val path = options.positional.singleOrNull() ?: throw IllegalArgumentException("which torrent file?")
        val meta = readTorrent(path)
        if (options.json) {
            emit(
                linkedMapOf(
                    "name" to meta.name,
                    "info_hash" to meta.infoHash.toHex(),
                    "total_length" to meta.totalLength,
                    "piece_length" to meta.pieceLength,
                    "piece_count" to meta.pieceCount,
                    "private" to meta.isPrivate,
                    "magnet" to meta.toMagnet(),
                    "trackers" to meta.trackers,
                    "files" to meta.files.map {
                        linkedMapOf<String, Any?>("path" to it.path, "disk_path" to it.diskPath, "length" to it.length, "offset" to it.offset)
                            .also { entry -> if (it.isPadding) entry["padding"] = true }
                    },
                ),
            )
            return
        }
        say("name:         ${meta.name}")
        say("info hash:    ${meta.infoHash.toHex()}")
        say("size:         ${meta.totalLength} bytes in ${meta.pieceCount} pieces of ${meta.pieceLength}")
        say("private:      ${meta.isPrivate}")
        say("magnet:       ${meta.toMagnet()}")
        for (url in meta.trackers) say("tracker:      $url")
        for (file in meta.files) {
            if (file.isPadding) continue
            val stored = if (file.isRenamed) ", stored as ${file.diskPath.joinToString("/")}" else ""
            say("file:         ${file.path.joinToString("/")} (${file.length} bytes$stored)")
        }
    }

    private fun showMagnet(options: Options) {
        val path = options.positional.singleOrNull() ?: throw IllegalArgumentException("which torrent file?")
        val meta = readTorrent(path)
        val includeTrackers = "--no-trackers" !in options.flags
        val uri = meta.toMagnet(includeTrackers = includeTrackers)
        if (options.json) {
            emit(
                linkedMapOf(
                    "name" to meta.name,
                    "info_hash" to meta.infoHash.toHex(),
                    "magnet" to uri,
                ),
            )
        } else {
            say(uri)
        }
    }

    /** Scrapes trackers for swarm counts. Returns 0 if at least one tracker succeeded, 1 otherwise. */
    private suspend fun scrape(options: Options): Int {
        val target = options.positional.singleOrNull() ?: throw IllegalArgumentException("what should be scraped?")
        val allowPrivate = "--allow-private" in options.flags
        val extraTrackers = options.values["--tracker"].orEmpty()
        val hash: ByteArray
        val trackers: List<String>
        when {
            target.startsWith("magnet:") -> {
                val magnet = Magnet.parse(target)
                hash = magnet.infoHash
                trackers = (magnet.trackers + extraTrackers).distinct()
            }
            target.length == 40 && hexToBytes(target) != null -> {
                hash = requireNotNull(hexToBytes(target))
                trackers = extraTrackers.distinct()
            }
            else -> {
                val meta = readTorrent(target)
                hash = meta.infoHash
                trackers = (meta.trackers + extraTrackers).distinct()
            }
        }
        require(trackers.isNotEmpty()) { "no trackers to scrape (pass --tracker URL)" }
        val hex = hash.toHex()
        var succeeded = 0
        val results = ArrayList<Map<String, Any?>>(trackers.size)
        for (url in trackers) {
            try {
                val stats = TrackerClient.scrape(url, listOf(hash), allowPrivate)[hex]
                if (stats != null) {
                    succeeded++
                    results.add(
                        linkedMapOf(
                            "tracker" to url,
                            "ok" to true,
                            "complete" to stats.complete,
                            "downloaded" to stats.downloaded,
                            "incomplete" to stats.incomplete,
                        ),
                    )
                } else {
                    results.add(
                        linkedMapOf(
                            "tracker" to url,
                            "ok" to false,
                            "error" to "info hash not present in tracker response",
                        ),
                    )
                }
            } catch (e: TrackerError) {
                results.add(
                    linkedMapOf(
                        "tracker" to url,
                        "ok" to false,
                        "error" to (e.message ?: "scrape failed"),
                    ),
                )
            }
        }
        if (options.json) {
            emit(
                linkedMapOf(
                    "info_hash" to hex,
                    "trackers" to results,
                ),
            )
        } else {
            say("info hash:    $hex")
            for (row in results) {
                val tracker = row["tracker"]
                if (row["ok"] == true) {
                    say("tracker:      $tracker  seeders=${row["complete"]} leechers=${row["incomplete"]} completed=${row["downloaded"]}")
                } else {
                    say("tracker:      $tracker  error: ${row["error"]}")
                }
            }
        }
        return if (succeeded > 0) 0 else 1
    }

    private fun create(options: Options) {
        val source = options.positional.singleOrNull() ?: throw IllegalArgumentException("which file or folder?")
        val target = options.single("--out") ?: throw IllegalArgumentException("create needs --out FILE")
        val pieceLength = options.single("--piece-length")?.let(::parseSize)
        val existing = Paths.get(target)
        if (Files.exists(existing) && Files.exists(Paths.get(source))) {
            val real = existing.toRealPath()
            require(Files.isDirectory(real) || !real.startsWith(Paths.get(source).toRealPath())) {
                "--out $target would overwrite the data the torrent is made from"
            }
        }
        val bytes = TorrentCreator.create(
            Paths.get(source),
            pieceLength,
            options.values["--tracker"].orEmpty(),
            "--private" in options.flags,
        )
        Files.write(Paths.get(target), bytes)
        val meta = Metainfo.parse(bytes)
        if (options.json) {
            emit(
                linkedMapOf(
                    "torrent" to target,
                    "name" to meta.name,
                    "info_hash" to meta.infoHash.toHex(),
                    "total_length" to meta.totalLength,
                    "piece_length" to meta.pieceLength,
                    "piece_count" to meta.pieceCount,
                    "files" to meta.files.size,
                    "private" to meta.isPrivate,
                ),
            )
        } else {
            say("wrote $target")
            say("info hash:    ${meta.infoHash.toHex()}")
            say("size:         ${meta.totalLength} bytes in ${meta.pieceCount} pieces of ${meta.pieceLength}")
            say("magnet:       magnet:?xt=urn:btih:${meta.infoHash.toHex()}")
        }
    }

    /** Returns 0 if every piece checks out, and 1 otherwise. */
    private fun verify(options: Options): Int {
        val path = options.positional.singleOrNull() ?: throw IllegalArgumentException("which torrent file?")
        val meta = readTorrent(path)
        val root = Paths.get(options.single("--dir") ?: ".")
        if (!Files.isDirectory(root)) throw java.io.IOException("no such folder: $root")
        warnRenamed(meta, options.json)
        val verified = PieceStore(meta, root, readOnly = true).use { it.verifyExisting() }
        val files = fileCompletion(meta, verified, root.toRealPath())
        val complete = verified.cardinality() == meta.pieceCount && files.all { it }
        if (options.json) {
            emit(
                linkedMapOf(
                    "name" to meta.name,
                    "info_hash" to meta.infoHash.toHex(),
                    "complete" to complete,
                    "pieces_verified" to verified.cardinality(),
                    "piece_count" to meta.pieceCount,
                    "missing_pieces" to (0 until meta.pieceCount).filter { !verified[it] },
                    "files" to meta.files.zip(files).map { (file, done) ->
                        linkedMapOf<String, Any?>("path" to file.path, "disk_path" to file.diskPath, "length" to file.length, "complete" to done)
                            .also { entry -> if (file.isPadding) entry["padding"] = true }
                    },
                ),
            )
        } else {
            say("pieces:       ${verified.cardinality()} of ${meta.pieceCount} verified")
            for ((file, done) in meta.files.zip(files)) {
                if (file.isPadding) continue
                say("${if (done) "ok        " else "incomplete"}    ${file.path.joinToString("/")}")
            }
            out.println(if (complete) "complete" else "incomplete")
        }
        return if (complete) 0 else 1
    }

    private suspend fun download(options: Options) {
        val target = options.positional.singleOrNull() ?: throw IllegalArgumentException("what should be downloaded?")
        val directory = Paths.get(options.single("--out") ?: ".")
        val allowPrivate = "--allow-private" in options.flags
        val peers = options.values["--peer"].orEmpty().map(::hostPort)
        peers.firstOrNull { it.isUnresolved }?.let { throw java.io.IOException("cannot resolve peer ${it.hostString}") }
        // Checked here, since a typo would otherwise only show as a download that never starts.
        options.values["--bootstrap"].orEmpty().forEach { hostPort(it) }
        val port = options.single("--port")?.let { text ->
            text.toIntOrNull()?.takeIf { it in 0..65535 } ?: throw IllegalArgumentException("not a valid port: $text")
        } ?: 0
        val maxDown = options.single("--max-down")?.let(::parseSize)?.toLong() ?: 0L
        val maxUp = options.single("--max-up")?.let(::parseSize)?.toLong() ?: 0L
        val dht = if ("--no-dht" in options.flags) null else DhtNode(allowPrivateAddresses = allowPrivate)
        val config = ClientConfig(
            port = port,
            allowPrivateAddresses = allowPrivate,
            maxDownloadBytesPerSec = maxDown,
            maxUploadBytesPerSec = maxUp,
        )
        try {
            RhizomeClient(config, dht).use { client ->
                if (options.json) emit(linkedMapOf("event" to "listening", "port" to client.port))
                else say("listening on port ${client.port}")
                val session = if (target.startsWith("magnet:")) {
                    client.addMagnet(Magnet.parse(target), directory)
                } else {
                    client.add(readTorrent(target), directory)
                }
                if (dht != null) {
                    client.scope.launch {
                        // Tried again until it works, for a machine that is not online yet.
                        while (true) {
                            dht.bootstrap(bootstrapNodes(options))
                            if (dht.table.size > 0) break
                            delay(10_000)
                        }
                    }
                    dht.startMaintenance()
                }
                client.scope.launch {
                    // A torrent that fails before its metadata arrives is reported below.
                    runCatching { session.awaitMetadata() }.getOrNull()?.let { warnRenamed(it, options.json) }
                }
                session.startDiscovery()
                peers.forEach { session.connect(it) }

                while (!session.isComplete) {
                    // Throws if the torrent cannot go on, for example because the disk is full.
                    withTimeoutOrNull(1000) { session.awaitComplete() }
                    val status = session.status()
                    if (options.json) {
                        emit(linkedMapOf<String, Any?>("event" to "progress") + status.toMap())
                    } else {
                        out.println(
                            "%5.1f%%  %d peers  down %d  up %d  rejected %d".format(
                                status.progress * 100,
                                status.peers,
                                status.downloaded,
                                status.uploaded,
                                status.hashFailures,
                            ),
                        )
                    }
                }
                if (options.json) emit(linkedMapOf<String, Any?>("event" to "complete") + session.status().toMap())
                else say("complete: every piece is verified and on disk")
                if ("--exit-when-done" !in options.flags) {
                    if (options.json) emit(linkedMapOf("event" to "seeding"))
                    else say("seeding, press Ctrl-C to stop")
                    while (true) {
                        delay(60_000)
                        if (options.json) emit(linkedMapOf<String, Any?>("event" to "progress") + session.status().toMap())
                    }
                }
            }
        } finally {
            dht?.close()
        }
    }

    private suspend fun lookup(options: Options) {
        val hash = options.positional.singleOrNull()?.let(::hexToBytes)
        require(hash != null && hash.size == 20) { "expected a 40 character hex info hash" }
        val allowPrivate = "--allow-private" in options.flags
        DhtNode(allowPrivateAddresses = allowPrivate).use { node ->
            val bootstrap = bootstrapNodes(options)
            val joined = withTimeoutOrNull(15_000) {
                node.bootstrap(bootstrap)
            }
            val tableSize = node.table.size
            val result = node.getPeers(hash)
            if (options.json) {
                emit(
                    linkedMapOf(
                        "info_hash" to hash.toHex(),
                        "bootstrap_timed_out" to (joined == null),
                        "routing_table" to tableSize,
                        "closest_nodes" to result.closest.size,
                        "queries_sent" to node.queriesSent,
                        "peers" to result.peers.map(::formatAddress),
                    ),
                )
                return
            }
            if (joined == null) say("warning: bootstrap timed out")
            say("routing table: $tableSize nodes")
            say("closest answering nodes: ${result.closest.size}")
            say("peers found: ${result.peers.size}")
            for (peer in result.peers) say("  ${formatAddress(peer)}")
        }
    }

    private fun fail(json: Boolean, message: String?) {
        if (json) emit(linkedMapOf("error" to message)) else err.println(printable("error: $message"))
    }

    /** Runs one command and returns the exit code: 0 for success, 1 for failure, 2 for bad usage. */
    fun run(args: Array<String>): Int {
        if (args.isEmpty() || args[0] in setOf("help", "--help", "-h")) {
            out.println(USAGE)
            return 0
        }
        val command = if (args[0] == "--version") "version" else args[0]
        if (command !in VALUE_OPTIONS) {
            err.println(USAGE)
            return 2
        }
        val json = "--json" in args
        return try {
            val options = Options(command, args.drop(1))
            runBlocking {
                when (command) {
                    "info" -> showInfo(options).let { 0 }
                    "magnet" -> showMagnet(options).let { 0 }
                    "create" -> create(options).let { 0 }
                    "verify" -> verify(options)
                    "scrape" -> scrape(options)
                    "download" -> download(options).let { 0 }
                    "lookup" -> lookup(options).let { 0 }
                    else -> {
                        if (options.json) emit(linkedMapOf("version" to RHIZOME_VERSION)) else say("rhizome $RHIZOME_VERSION")
                        0
                    }
                }
            }
        } catch (e: InvalidTorrent) {
            fail(json, e.message)
            1
        } catch (e: IllegalArgumentException) {
            fail(json, e.message)
            2
        } catch (e: java.io.IOException) {
            fail(json, describe(e))
            1
        }
    }
}

fun main(args: Array<String>) {
    exitProcess(Cli().run(args))
}
