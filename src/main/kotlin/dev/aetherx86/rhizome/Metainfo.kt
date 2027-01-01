package dev.omakasekim.rhizome

import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest

class InvalidTorrent(message: String) : Exception(message)

fun sha1(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ByteArray {
    val digest = MessageDigest.getInstance("SHA-1")
    digest.update(data, offset, length)
    return digest.digest()
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

fun hexToBytes(text: String): ByteArray? {
    if (text.length % 2 != 0) return null
    // Character.digit also accepts digits from other scripts, such as fullwidth forms. Only ASCII
    // spells a hash, so anything else is refused rather than read as some other hash.
    fun digit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
    return ByteArray(text.length / 2) { i ->
        val high = digit(text[i * 2])
        val low = digit(text[i * 2 + 1])
        if (high < 0 || low < 0) return null
        ((high shl 4) or low).toByte()
    }
}

/**
 * A file in a torrent, with its position in the torrent's single continuous byte stream.
 *
 * [path] is the name the torrent gives. [diskPath] is where it is stored, which differs only when
 * the name cannot be written as is on every platform, or would land on the same file as an
 * earlier entry on a case-insensitive or normalization-insensitive filesystem. See [DiskNames].
 *
 * A file with [isPadding] set only fills up a piece, so that the next file starts at a new one (BEP 47). It is all
 * zeros, and is never read from or written to disk.
 */
class TorrentFile(
    val path: List<String>,
    val length: Long,
    val offset: Long,
    val diskPath: List<String> = path,
    val isPadding: Boolean = false,
) {
    val isRenamed: Boolean get() = diskPath != path
}

/**
 * A parsed `.torrent` file.
 *
 * Everything here comes from an untrusted file. The dangerous part is file names: a torrent
 * naming `../../.ssh/authorized_keys` must never be able to write outside the download folder.
 */
class Metainfo private constructor(
    val infoHash: ByteArray,
    val name: String,
    val pieceLength: Int,
    private val pieceHashes: ByteArray,
    val files: List<TorrentFile>,
    val totalLength: Long,
    val trackers: List<String>,
    val isPrivate: Boolean,
    /** The exact bytes of the `info` dictionary, which is also what peers exchange for magnets. */
    val rawInfo: ByteArray,
) {
    val pieceCount: Int get() = pieceHashes.size / 20

    /** Files stored under a different name than the torrent gives, in torrent order. */
    val renamedFiles: List<TorrentFile> get() = files.filter { it.isRenamed }

    /** One human-readable line per renamed file, for warning the user. */
    fun renameWarnings(): List<String> = renamedFiles.map {
        "\"${it.path.joinToString("/")}\" is stored as \"${it.diskPath.joinToString("/")}\"" +
            " (it would clash with another file or is not a valid name on every platform)"
    }

    fun pieceHash(index: Int): ByteArray = pieceHashes.copyOfRange(index * 20, index * 20 + 20)

    fun pieceSize(index: Int): Int {
        require(index in 0 until pieceCount) { "piece $index does not exist" }
        return if (index == pieceCount - 1) (totalLength - pieceLength.toLong() * index).toInt() else pieceLength
    }

    fun withTrackers(extra: List<String>): Metainfo = Metainfo(
        infoHash, name, pieceLength, pieceHashes, files, totalLength,
        (trackers + extra).distinct(), isPrivate, rawInfo,
    )

    /** Builds a canonical magnet URI for this torrent (BEP 9). */
    fun toMagnet(includeTrackers: Boolean = true): String = Magnet(
        infoHash = infoHash,
        name = name,
        trackers = if (includeTrackers) trackers else emptyList(),
        peers = emptyList(),
    ).toUri()

    companion object {
        /** Refuses absurd piece sizes, which would otherwise mean huge in-memory buffers. */
        const val MAX_PIECE_LENGTH = 64 shl 20

        private val WINDOWS_RESERVED = Regex(
            "^(CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9])(\\..*)?$",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Accepts only a plain file or folder name. Rules apply on every platform, so that a
         * torrent that is safe on Linux is also safe on Windows, whichever one reads it.
         */
        fun isSafeName(name: String): Boolean {
            if (name.isEmpty() || name == "." || name == "..") return false
            if (name.any { it == '/' || it == '\\' || it == ':' || it.code < 0x20 || it == '\u007F' }) return false
            if (name.endsWith('.') || name.endsWith(' ')) return false
            return !WINDOWS_RESERVED.matches(name)
        }

        fun parse(source: ByteArray): Metainfo {
            val root = try {
                Bencode.decode(source)
            } catch (e: BencodeError) {
                throw InvalidTorrent("not a valid torrent file: ${e.message}")
            }
            if (root !is BDict) throw InvalidTorrent("a torrent file must be a dictionary")
            val info = root.dict("info") ?: throw InvalidTorrent("missing the info dictionary")

            val trackers = ArrayList<String>()
            root.text("announce")?.let { trackers.add(it) }
            root.list("announce-list")?.items?.forEach { tier ->
                (tier as? BList)?.items?.forEach { url -> (url as? BBytes)?.let { trackers.add(it.text()) } }
            }

            // The hash covers the raw bytes of the info dictionary, never a re-encoding.
            val raw = source.copyOfRange(info.start, info.end)
            return fromInfo(raw, trackers.distinct())
        }

        /** Builds metadata from a raw info dictionary, as received from peers for a magnet link. */
        fun fromInfo(rawInfo: ByteArray, trackers: List<String> = emptyList()): Metainfo {
            val info = try {
                Bencode.decode(rawInfo)
            } catch (e: BencodeError) {
                throw InvalidTorrent("invalid info dictionary: ${e.message}")
            }
            if (info !is BDict) throw InvalidTorrent("info must be a dictionary")

            val name = info.text("name") ?: throw InvalidTorrent("missing a name")
            if (!DiskNames.isWritable(name)) throw InvalidTorrent("unsafe name: $name")

            val pieceLength = info.int("piece length") ?: throw InvalidTorrent("missing the piece length")
            if (pieceLength !in 1..MAX_PIECE_LENGTH.toLong()) {
                throw InvalidTorrent("piece length $pieceLength is out of range")
            }
            val hashes = info.bytes("pieces") ?: throw InvalidTorrent(
                if (info["meta version"] != null) {
                    "this is a v2-only torrent, which is not supported"
                } else {
                    "missing the piece hashes"
                },
            )
            if (hashes.isEmpty() || hashes.size % 20 != 0) {
                throw InvalidTorrent("piece hashes must be a non-empty multiple of 20 bytes")
            }

            val files = ArrayList<TorrentFile>()
            var total = 0L
            val single = info.int("length")
            val multiple = info.list("files")
            if ((single == null) == (multiple == null)) {
                throw InvalidTorrent("a torrent needs exactly one of length and files")
            }
            if (single != null) {
                if (single <= 0) throw InvalidTorrent("file length $single is invalid")
                files.add(TorrentFile(listOf(name), single, 0))
                total = single
            } else {
                // Compared as bytes. A name that is not UTF-8 loses what made it different once it is read as text.
                val seen = HashSet<List<String>>()
                val folders = HashMap<List<String>, String>()
                for (item in requireNotNull(multiple).items) {
                    val entry = item as? BDict ?: throw InvalidTorrent("a file entry must be a dictionary")
                    val length = entry.int("length") ?: throw InvalidTorrent("a file entry has no length")
                    if (length < 0) throw InvalidTorrent("file length $length is invalid")
                    val parts = entry.list("path")?.items?.map {
                        (it as? BBytes)?.text() ?: throw InvalidTorrent("a path element must be a string")
                    } ?: throw InvalidTorrent("a file entry has no path")
                    if (parts.isEmpty()) throw InvalidTorrent("a file entry has an empty path")
                    for (part in parts) {
                        if (!DiskNames.isWritable(part)) throw InvalidTorrent("unsafe file path: ${parts.joinToString("/")}")
                    }
                    val isPadding = entry.text("attr").orEmpty().contains('p')
                    // Padding files are never stored, and usually all have the same few names.
                    if (!isPadding) {
                        val rawParts = entry.list("path")!!.items.map { String((it as BBytes).bytes, Charsets.ISO_8859_1) }
                        if (!seen.add(rawParts)) throw InvalidTorrent("duplicate file: ${parts.joinToString("/")}")
                        for (depth in 1 until rawParts.size) folders.putIfAbsent(rawParts.subList(0, depth), parts.joinToString("/"))
                    }
                    files.add(TorrentFile(listOf(name) + parts, length, total, isPadding = isPadding))
                    total = try {
                        Math.addExact(total, length)
                    } catch (_: ArithmeticException) {
                        throw InvalidTorrent("the file lengths add up to more than 2^63 bytes")
                    }
                }
                if (files.isEmpty()) throw InvalidTorrent("the torrent lists no files")
                // A file and a folder cannot share one name, and on disk one would clobber the other.
                for ((folder, file) in folders) {
                    if (folder in seen) throw InvalidTorrent("a file is also used as a folder: $name/$file")
                }
                if (files.all { it.isPadding }) throw InvalidTorrent("the torrent holds nothing but padding")
            }
            if (total <= 0) throw InvalidTorrent("the torrent holds no data")
            val stored = files.indices.filter { !files[it].isPadding }
            val placed = DiskNames.assign(name, if (single != null) null else stored.map { files[it].path.drop(1) })
            for ((i, diskPath) in stored.zip(placed)) {
                val file = files[i]
                files[i] = TorrentFile(file.path, file.length, file.offset, diskPath)
            }

            val pieces = hashes.size / 20
            val expected = (total + pieceLength - 1) / pieceLength
            if (expected != pieces.toLong()) {
                throw InvalidTorrent("$pieces piece hashes do not match $total bytes at $pieceLength per piece")
            }
            return Metainfo(
                sha1(rawInfo), name, pieceLength.toInt(), hashes, files, total, trackers,
                info.int("private") == 1L, rawInfo,
            )
        }

        /** Creates a torrent from in-memory files, given as path to contents. */
        fun create(
            name: String,
            files: List<Pair<List<String>, ByteArray>>,
            pieceLength: Int,
            trackers: List<String> = emptyList(),
            singleFile: Boolean = files.size == 1 && files[0].first.size == 1 && files[0].first[0] == name,
            isPrivate: Boolean = false,
        ): ByteArray {
            val all = java.io.ByteArrayOutputStream()
            for ((_, data) in files) all.writeBytes(data)
            val joined = all.toByteArray()
            val hashes = java.io.ByteArrayOutputStream()
            var position = 0
            while (position < joined.size) {
                val length = minOf(pieceLength, joined.size - position)
                hashes.writeBytes(sha1(joined, position, length))
                position += length
            }
            val info = HashMap<String, Any>()
            info["name"] = name
            info["piece length"] = pieceLength
            info["pieces"] = hashes.toByteArray()
            if (singleFile) {
                info["length"] = joined.size
            } else {
                info["files"] = files.map { (path, data) -> mapOf("length" to data.size, "path" to path) }
            }
            if (isPrivate) info["private"] = 1
            val root = HashMap<String, Any>()
            root["info"] = info
            if (trackers.isNotEmpty()) {
                root["announce"] = trackers[0]
                root["announce-list"] = trackers.map { listOf(it) }
            }
            return Bencode.encode(root)
        }
    }
}

/** A parsed magnet link. */
class Magnet(val infoHash: ByteArray, val name: String?, val trackers: List<String>, val peers: List<String>) {
    /** Encodes this magnet link back into a canonical RFC-compliant URI string. */
    fun toUri(): String = buildString {
        append("magnet:?xt=urn:btih:").append(infoHash.toHex())
        if (!name.isNullOrEmpty()) {
            append("&dn=").append(encodeParam(name))
        }
        for (tracker in trackers.distinct()) {
            append("&tr=").append(encodeParam(tracker))
        }
        for (peer in peers.distinct()) {
            append("&x.pe=").append(encodeParam(peer))
        }
    }

    companion object {
        private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

        private fun encodeParam(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")

        private fun decodeBase32(text: String): ByteArray? {
            if (text.length != 32) return null
            val out = ByteArray(20)
            var buffer = 0
            var bits = 0
            var index = 0
            // One character at a time: String.uppercase() can lengthen text, turning 'ﬃ' into "FFI".
            for (c in text) {
                val value = BASE32.indexOf(c.uppercaseChar())
                if (value < 0) return null
                buffer = (buffer shl 5) or value
                bits += 5
                if (bits >= 8) {
                    bits -= 8
                    out[index++] = ((buffer ushr bits) and 0xFF).toByte()
                }
            }
            return out
        }

        fun parse(link: String): Magnet {
            if (!link.startsWith("magnet:?")) throw InvalidTorrent("not a magnet link")
            var hash: ByteArray? = null
            var name: String? = null
            val trackers = ArrayList<String>()
            val peers = ArrayList<String>()
            for (part in link.removePrefix("magnet:?").split('&')) {
                val key = part.substringBefore('=')
                val value = try {
                    URLDecoder.decode(part.substringAfter('=', ""), Charsets.UTF_8)
                } catch (_: IllegalArgumentException) {
                    throw InvalidTorrent("a magnet link has bad percent-encoding")
                }
                when (key) {
                    "xt" -> if (value.startsWith("urn:btih:")) {
                        val text = value.removePrefix("urn:btih:")
                        hash = if (text.length == 40) hexToBytes(text) else decodeBase32(text)
                        if (hash == null) throw InvalidTorrent("a magnet link has a bad info hash")
                    }
                    "dn" -> name = value
                    "tr" -> trackers.add(value)
                    "x.pe" -> peers.add(value)
                }
            }
            return Magnet(
                hash ?: throw InvalidTorrent("a magnet link has no BitTorrent info hash"),
                name,
                trackers,
                peers,
            )
        }
    }
}
