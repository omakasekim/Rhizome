package dev.omakasekim.rhizome

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.PrintStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.Random
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Failures that used to be swallowed or to leave a download waiting forever. */
class RobustnessTest {
    private val temp = ArrayList<Path>()
    private val closers = ArrayList<AutoCloseable>()
    private val loopback: InetAddress = InetAddress.getLoopbackAddress()

    private fun dir(): Path = Files.createTempDirectory("rhizome-robust").also { temp.add(it) }

    private fun client(config: ClientConfig = ClientConfig(allowPrivateAddresses = true), dht: DhtNode? = null) =
        RhizomeClient(config, dht).also { closers.add(it) }

    @AfterTest
    fun cleanup() {
        for (c in closers.reversed()) runCatching { c.close() }
        for (t in temp) t.toFile().deleteRecursively()
    }

    private fun randomBytes(size: Int, seed: Long = 1): ByteArray = ByteArray(size).also { Random(seed).nextBytes(it) }

    private fun single(name: String, data: ByteArray, trackers: List<String> = emptyList(), pieceLength: Int = 32 * 1024) =
        Metainfo.parse(Metainfo.create(name, listOf(listOf(name) to data), pieceLength, trackers))

    private fun seeder(meta: Metainfo, data: ByteArray): RhizomeClient {
        val root = dir()
        Files.write(root.resolve(meta.name), data)
        val seeder = client()
        val session = seeder.add(meta, root)
        runBlocking { withTimeout(10_000) { session.awaitComplete() } }
        return seeder
    }

    private fun address(c: RhizomeClient) = InetSocketAddress(loopback, c.port)

    private fun runCli(vararg args: String): Triple<Int, String, String> {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = Cli(PrintStream(out, true, Charsets.UTF_8), PrintStream(err, true, Charsets.UTF_8)).run(arrayOf(*args))
        return Triple(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    /** Waits for the download to fail, and returns why. */
    private suspend fun failureOf(session: TorrentSession): Throwable =
        assertNotNull(
            withTimeoutOrNull(10_000) { runCatching { session.awaitComplete() } },
            "the download neither finished nor failed",
        ).exceptionOrNull() ?: throw AssertionError("the download claims to be complete")

    // Disk errors

    @Test
    fun aFolderThatCannotBeCreatedFailsTheDownload() = runBlocking {
        val blocker = dir().resolve("file")
        Files.write(blocker, byteArrayOf(1))
        val session = client().add(single("a.bin", randomBytes(1000)), blocker.resolve("sub"))
        assertTrue(failureOf(session) is IOException)
        assertFalse(session.isComplete)
        assertEquals("failed", session.status().state)
    }

    @Test
    fun theCommandLineReportsADiskErrorInsteadOfWaitingForever() {
        val root = dir()
        val blocker = root.resolve("file")
        Files.write(blocker, byteArrayOf(1))
        val torrent = root.resolve("a.torrent")
        Files.write(torrent, Metainfo.create("a.bin", listOf(listOf("a.bin") to randomBytes(1000)), 32 * 1024))
        var result: Triple<Int, String, String>? = null
        val worker = thread(isDaemon = true) {
            result = runCli("download", torrent.toString(), "--out", blocker.resolve("sub").toString(), "--no-dht")
        }
        worker.join(10_000)
        assertEquals(1, assertNotNull(result, "download is still running").first)
        val message = assertNotNull(result).third
        assertTrue(message.startsWith("error: ") && "$blocker" in message, message)
        // More than the bare path, which is all that most java.nio exceptions say.
        assertTrue(message.trim().length > "error: $blocker/sub".length, message)
    }

    @Test
    fun aPieceThatCannotBeWrittenNeverCountsAsDownloaded() = runBlocking {
        val first = randomBytes(32 * 1024, 1)
        val second = randomBytes(32 * 1024, 2)
        val files = listOf(listOf("one") to first, listOf("two") to second)
        val meta = Metainfo.parse(Metainfo.create("pair", files, 32 * 1024))
        val root = dir()
        Files.createDirectories(root.resolve("pair"))
        Files.write(root.resolve("pair/one"), first)
        Files.write(root.resolve("pair/two"), second)
        val seeder = client()
        seeder.add(meta, root)

        val target = dir()
        val leech = client().add(meta, target)
        while (leech.status().state != "downloading" || !Files.exists(target)) delay(10)
        delay(300)
        // A folder where the second file belongs makes that write fail.
        Files.createDirectories(target.resolve("pair/two"))
        leech.connect(address(seeder))
        assertTrue(failureOf(leech) is IOException)
        assertFalse(leech.isComplete)
    }

    @Test
    fun aReadOnlyFileCanBeSeeded() = runBlocking {
        val data = randomBytes(50_000)
        val root = dir()
        val file = root.resolve("ro.bin")
        Files.write(file, data)
        assertTrue(file.toFile().setWritable(false))
        val session = client().add(single("ro.bin", data), root)
        withTimeout(10_000) { session.awaitComplete() }
    }

    @Test
    fun aLongerFileOfTheSameNameIsNotReportedAsComplete() = runBlocking {
        val data = randomBytes(50_000)
        val meta = single("long.bin", data)
        val root = dir()
        Files.write(root.resolve("t.torrent"), Metainfo.create("long.bin", listOf(listOf("long.bin") to data), 32 * 1024))
        Files.write(root.resolve("long.bin"), data + byteArrayOf(1, 2, 3))
        val (code, out, _) = runCli("verify", root.resolve("t.torrent").toString(), "--dir", root.toString())
        assertEquals(1, code, out)
        assertTrue("incomplete    long.bin" in out, out)

        // Downloading over a longer file leaves exactly the torrent's bytes.
        val target = dir()
        Files.write(target.resolve("long.bin"), ByteArray(60_000))
        val leech = client().add(meta, target)
        leech.connect(address(seeder(meta, data)))
        withTimeout(10_000) { leech.awaitComplete() }
        assertContentEquals(data, Files.readAllBytes(target.resolve("long.bin")))
    }

    @Test
    fun aTorrentOfManyFilesDoesNotKeepThemAllOpen() {
        val files = (0 until 300).map { listOf("f$it") to byteArrayOf(it.toByte()) }
        val meta = Metainfo.parse(Metainfo.create("many", files, 16 * 1024))
        val data = ByteArray(300) { it.toByte() }
        val root = dir()
        PieceStore(meta, root).use { store ->
            store.write(0, data)
            assertContentEquals(data, store.read(0, 0, 300))
            assertTrue(store.openFiles <= 64, "open: ${store.openFiles}")
        }
        for (i in 0 until 300) assertContentEquals(byteArrayOf(i.toByte()), Files.readAllBytes(root.resolve("many/f$i")))
    }

    // Sessions

    @Test
    fun aClosedSessionEndsItsWaitersAndCanBeAddedAgain() = runBlocking {
        val data = randomBytes(1000)
        val meta = single("again.bin", data)
        val client = client()
        val session = client.add(meta, dir())
        session.close()
        assertFailsWith<CancellationException> { withTimeout(5_000) { session.awaitComplete() } }.let {
            assertFalse(it is kotlinx.coroutines.TimeoutCancellationException, "awaitComplete never returned")
        }
        val second = client.add(meta, dir())
        second.connect(address(seeder(meta, data)))
        withTimeout(10_000) { second.awaitComplete() }
    }

    @Test
    fun silentConnectionsDoNotStarveTheClient() = runBlocking {
        val data = randomBytes(200_000)
        val meta = single("busy.bin", data)
        val leecher = client(ClientConfig(allowPrivateAddresses = true, connectTimeoutMillis = 20_000))
        val leech = leecher.add(meta, dir())
        val idle = (0 until 100).map { Socket(loopback, leecher.port) }
        try {
            delay(500)
            leech.connect(address(seeder(meta, data)))
            withTimeout(10_000) { leech.awaitComplete() }
        } finally {
            idle.forEach { it.close() }
        }
    }

    // Magnet links

    private fun tracker(onQuery: (String) -> Unit = {}, peers: () -> List<InetSocketAddress>): String {
        val server = HttpServer.create(InetSocketAddress(loopback, 0), 0)
        server.createContext("/announce") { exchange ->
            onQuery(exchange.requestURI.rawQuery)
            val compact = ByteArrayOutputStream()
            for (peer in peers()) {
                compact.writeBytes(peer.address.address)
                compact.write(peer.port ushr 8)
                compact.write(peer.port and 0xFF)
            }
            val body = Bencode.encode(mapOf("interval" to 1800, "peers" to compact.toByteArray()))
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        closers.add(AutoCloseable { server.stop(0) })
        return "http://127.0.0.1:${server.address.port}/announce"
    }

    @Test
    fun aMagnetLinkFindsItsFirstPeersThroughItsTrackers() = runBlocking {
        val data = randomBytes(100_000)
        val meta = single("m.bin", data)
        val seeder = seeder(meta, data)
        val queries = Collections.synchronizedList(ArrayList<String>())
        val url = tracker(queries::add) { listOf(address(seeder)) }
        val target = dir()
        val session = client().addMagnet(Magnet(meta.infoHash, null, listOf(url), emptyList()), target)
        session.startDiscovery()
        withTimeout(15_000) { session.awaitComplete() }
        assertContentEquals(data, Files.readAllBytes(target.resolve("m.bin")))
        // left=0 would announce this client as a seeder, and a tracker sends seeders no seeders.
        assertFalse("left=0&" in queries[0], queries[0])
    }

    @Test
    fun aMagnetLinkUsesThePeersItNames() = runBlocking {
        val data = randomBytes(100_000)
        val meta = single("pe.bin", data)
        val link = Magnet(meta.infoHash, null, emptyList(), listOf("127.0.0.1:${seeder(meta, data).port}", "nonsense")).toUri()
        val session = client().addMagnet(Magnet.parse(link), dir())
        withTimeout(15_000) { session.awaitComplete() }
        // The link comes from a stranger, so by default it cannot aim the client at this machine.
        val careful = client(ClientConfig()).addMagnet(Magnet.parse(link), dir())
        delay(500)
        assertEquals("metadata", careful.status().state)
    }

    @Test
    fun trackersHearWhenADownloadCompletes() = runBlocking {
        val data = randomBytes(100_000)
        val queries = Collections.synchronizedList(ArrayList<String>())
        var seeder: RhizomeClient? = null
        val url = tracker(queries::add) { listOfNotNull(seeder?.let(::address)) }
        val meta = single("done.bin", data, listOf(url))
        seeder = seeder(meta, data)
        val session = client().add(meta, dir())
        session.startDiscovery()
        withTimeout(15_000) { session.awaitComplete() }
        withTimeout(5_000) { while (queries.none { "event=completed" in it }) delay(20) }
        assertTrue("event=started" in queries[0])
        assertTrue("left=0&" in queries.first { "event=completed" in it })
    }

    @Test
    fun theDhtIsAskedAgainSoonWhenItWasNotReadyYet() = runBlocking {
        val data = randomBytes(100_000)
        val meta = single("dht.bin", data)
        val nodes = (0 until 4).map { DhtNode(allowPrivateAddresses = true).also { n -> closers.add(n) } }
        for (node in nodes.drop(1)) node.bootstrap(listOf(InetSocketAddress(loopback, nodes[0].port)))
        val seeder = seeder(meta, data)
        assertTrue(nodes[1].announce(meta.infoHash, seeder.port) > 0)

        val own = DhtNode(allowPrivateAddresses = true).also { closers.add(it) }
        val session = client(dht = own).add(meta, dir())
        session.startDiscovery()
        delay(500)
        own.bootstrap(listOf(InetSocketAddress(loopback, nodes[0].port)))
        withTimeout(20_000) { session.awaitComplete() }
    }

    /** Metadata of several 16 KiB pieces, which is where one bad peer could stop everybody. */
    private fun bigMetadata(data: ByteArray) = single("big.bin", data, pieceLength = 16)

    private class MetadataPeer(infoHash: ByteArray, size: Int, answer: (Long) -> ByteArray?) : AutoCloseable {
        private val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        val address = InetSocketAddress(server.inetAddress, server.localPort)
        @Volatile var asked = 0

        init {
            thread(isDaemon = true) {
                runCatching {
                    val socket = server.accept()
                    val input = DataInputStream(socket.getInputStream())
                    Handshake.read(input)
                    val out = socket.getOutputStream()
                    out.write(Handshake(infoHash, ByteArray(20).also { Random().nextBytes(it) }, true, false).encode())
                    val hello = mapOf("m" to mapOf("ut_metadata" to 3), "metadata_size" to size)
                    out.write(PeerMessage.encode(PeerMessage.Extended(0, Bencode.encode(hello))))
                    while (true) {
                        val message = PeerMessage.read(input) as? PeerMessage.Extended ?: continue
                        if (message.id != 3) continue
                        val piece = (Bencode.decode(message.payload) as BDict).int("piece")!!
                        asked++
                        val data = answer(piece) ?: continue
                        val header = Bencode.encode(mapOf("msg_type" to 1, "piece" to piece, "total_size" to size))
                        out.write(PeerMessage.encode(PeerMessage.Extended(1, header + data)))
                    }
                }
            }
        }

        override fun close() = server.close()
    }

    @Test
    fun aPeerLyingAboutTheMetadataSizeCannotBlockTheOthers() = runBlocking {
        val data = randomBytes(40_000)
        val meta = bigMetadata(data)
        assertTrue(meta.rawInfo.size > 2 * 16 * 1024)
        val liar = MetadataPeer(meta.infoHash, 5) { null }.also { closers.add(it) }
        val session = client().addMagnet(Magnet(meta.infoHash, null, emptyList(), emptyList()), dir())
        session.connect(liar.address)
        withTimeout(5_000) { while (liar.asked == 0) delay(10) }
        session.connect(address(seeder(meta, data)))
        withTimeout(15_000) { session.awaitComplete() }
    }

    @Test
    fun aPeerThatStopsHalfwayThroughTheMetadataCannotBlockTheOthers() = runBlocking {
        val data = randomBytes(40_000)
        val meta = bigMetadata(data)
        val raw = meta.rawInfo
        // Answers piece 0 and then goes quiet, while an honest peer was asked for piece 0 as well.
        val quitter = MetadataPeer(meta.infoHash, raw.size) { if (it == 0L) raw.copyOf(16 * 1024) else null }
        closers.add(quitter)
        val session = client().addMagnet(Magnet(meta.infoHash, null, emptyList(), emptyList()), dir())
        val honest = MetadataPeer(meta.infoHash, raw.size) { piece ->
            if (piece == 0L) Thread.sleep(1_000)
            val from = piece.toInt() * 16 * 1024
            raw.copyOfRange(from, minOf(raw.size, from + 16 * 1024))
        }.also { closers.add(it) }
        session.connect(honest.address)
        session.connect(quitter.address)
        assertContentEquals(meta.infoHash, withTimeout(10_000) { session.awaitMetadata() }.infoHash)
    }

    @Test
    fun anEnormousPieceIndexBeforeTheMetadataIsRefused() {
        val hash = ByteArray(20) { 7 }
        val client = client()
        client.addMagnet(Magnet(hash, null, emptyList(), emptyList()), dir())
        Socket(loopback, client.port).use { socket ->
            socket.soTimeout = 5_000
            val out = socket.getOutputStream()
            out.write(Handshake(hash, ByteArray(20) { 9 }, false, false).encode())
            out.write(PeerMessage.encode(PeerMessage.Have(Int.MAX_VALUE)))
            out.flush()
            val input = DataInputStream(socket.getInputStream())
            // The connection has to be closed, rather than 256 MiB set aside for one bit.
            val end = runCatching {
                Handshake.read(input)
                while (true) PeerMessage.read(input)
            }.exceptionOrNull()
            assertFalse(end is java.net.SocketTimeoutException, "the peer was kept")
        }
    }

    @Test
    fun metadataThatMatchesButCannotBeUsedFailsTheMagnet() = runBlocking {
        val info = Bencode.encode(mapOf("name" to "..", "piece length" to 16384, "length" to 1, "pieces" to ByteArray(20)))
        val peer = MetadataPeer(sha1(info), info.size) { info }.also { closers.add(it) }
        val session = client().addMagnet(Magnet(sha1(info), null, emptyList(), emptyList()), dir())
        session.connect(peer.address)
        assertTrue(failureOf(session) is InvalidTorrent)
        assertFailsWith<InvalidTorrent> { withTimeout(5_000) { session.awaitMetadata() } }
        Unit
    }

    // Trackers

    @Test
    fun aPercentEncodedAnnounceUrlKeepsItsEncodingInTheScrapeUrl() {
        assertEquals(
            "https://t.example/a%20b/scrape?passkey=x%2Fy",
            TrackerClient.scrapeUrl("https://t.example/a%20b/announce?passkey=x%2Fy").toString(),
        )
    }

    @Test
    fun anAbsurdChunkSizeIsATrackerError() = runBlocking {
        ServerSocket(0, 5, loopback).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use {
                        val input = it.getInputStream().bufferedReader()
                        while (input.readLine().isNotEmpty()) Unit
                        it.getOutputStream().write(
                            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n1\r\nd\r\n7fffffffffffffff\r\n".toByteArray(),
                        )
                    }
                }
            }
            assertFailsWith<TrackerError> {
                TrackerClient.announce(
                    "http://127.0.0.1:${server.localPort}/announce",
                    TrackerRequest(ByteArray(20), ByteArray(20), 1, 0, 0, 0, null),
                    true,
                )
            }
        }
        Unit
    }

    @Test
    fun aUdpTrackerOverIpv6SendsIpv6Peers() = runBlocking {
        val v6 = InetAddress.getByName("::1")
        val peer = InetSocketAddress(InetAddress.getByName("2001:db8::7"), 6881)
        DatagramSocket(0, v6).use { socket ->
            thread(isDaemon = true) {
                runCatching {
                    repeat(2) { round ->
                        val packet = DatagramPacket(ByteArray(2048), 2048)
                        socket.receive(packet)
                        val transaction = ByteBuffer.wrap(packet.data).getInt(12)
                        val reply = ByteBuffer.allocate(if (round == 0) 16 else 38)
                        reply.putInt(round).putInt(transaction)
                        if (round == 0) {
                            reply.putLong(99)
                        } else {
                            reply.putInt(1800).putInt(0).putInt(1).put(peer.address.address).putShort(6881)
                        }
                        socket.send(DatagramPacket(reply.array(), reply.capacity(), packet.socketAddress))
                    }
                }
            }
            val response = TrackerClient.announce(
                "udp://[::1]:${socket.localPort}",
                TrackerRequest(ByteArray(20), ByteArray(20), 1, 0, 0, 0, null),
                true,
            )
            assertEquals(listOf(peer), response.peers)
        }
    }

    @Test
    fun httpTrackersCanListIpv6Peers() {
        val v6 = InetAddress.getByName("2001:db8::9")
        val body = Bencode.encode(mapOf("peers" to ByteArray(0), "peers6" to v6.address + byteArrayOf(0x1A, 0xE1.toByte())))
        assertEquals(listOf(InetSocketAddress(v6, 6881)), TrackerClient.parseHttpResponse(body).peers)
    }

    @Test
    fun privateIpv4AddressesHiddenInIpv6OnesAreNotPublic() {
        // NAT64 and 6to4 carry an IPv4 address, and a gateway forwards to it.
        for (text in listOf("64:ff9b::7f00:1", "64:ff9b::a9fe:a9fe", "2002:c0a8:101::1", "::7f00:1")) {
            assertFalse(AddressPolicy.isPublic(InetAddress.getByName(text)), text)
        }
        for (text in listOf("64:ff9b::808:808", "2002:808:808::1", "2606:4700::1111")) {
            assertTrue(AddressPolicy.isPublic(InetAddress.getByName(text)), text)
        }
    }

    // DHT

    @Test
    fun ipv6ContactsAreNotSentAsBrokenIpv4Ones() = runBlocking {
        val a = DhtNode(allowPrivateAddresses = true).also { closers.add(it) }
        val b = DhtNode(allowPrivateAddresses = true).also { closers.add(it) }
        a.table.insert(ByteArray(20) { 1 }, InetSocketAddress(InetAddress.getByName("2001:db8::1"), 6881), replaceStale = false)
        a.table.insert(ByteArray(20) { 2 }, InetSocketAddress(InetAddress.getByName("8.8.8.8"), 6881), replaceStale = false)
        val reply = b.query(InetSocketAddress(loopback, a.port), "find_node", mapOf("target" to ByteArray(20)))
        val nodes = assertNotNull(reply?.bytes("nodes"))
        assertEquals(26, nodes.size)
        assertContentEquals(byteArrayOf(8, 8, 8, 8), nodes.copyOfRange(20, 24))
    }

    @Test
    fun anotherAddressClaimingAKnownIdDoesNotKeepTheOldContactAlive() {
        val table = RoutingTable(ByteArray(20), staleAfterNanos = 100)
        val id = ByteArray(20) { 5 }
        val old = InetSocketAddress(InetAddress.getByName("8.8.8.8"), 1)
        table.insert(id, old, now = 0, replaceStale = false)
        table.insert(id, InetSocketAddress(InetAddress.getByName("8.8.4.4"), 2), now = 200, replaceStale = false)
        assertEquals(listOf(old), table.questionable(now = 200).map { it.address })
    }

    // Command line

    @Test
    fun createDoesNotOverwriteItsOwnInput() {
        val root = dir()
        val file = root.resolve("movie.bin")
        val data = randomBytes(5000)
        Files.write(file, data)
        val (code, _, err) = runCli("create", file.toString(), "--out", root.resolve(".").resolve("movie.bin").toString())
        assertEquals(2, code, err)
        assertContentEquals(data, Files.readAllBytes(file))
        Files.createDirectories(root.resolve("folder"))
        Files.write(root.resolve("folder/a"), data)
        assertEquals(2, runCli("create", root.resolve("folder").toString(), "--out", root.resolve("folder/a").toString()).first)
        assertContentEquals(data, Files.readAllBytes(root.resolve("folder/a")))
    }

    @Test
    fun namesInATorrentCannotSendTerminalEscapes() {
        val root = dir()
        val torrent = root.resolve("t.torrent")
        val evil = "a\u001B]0;owned\u0007\u202Egpj.exe"
        Files.write(torrent, Metainfo.create(evil, listOf(listOf("x\nfile:  fake") to byteArrayOf(1)), 16384, listOf("http://t/\u001B[2J")))
        for (command in listOf("info", "magnet", "verify")) {
            val args = if (command == "verify") arrayOf(command, "$torrent", "--dir", "$root") else arrayOf(command, "$torrent")
            val (_, out, err) = runCli(*args)
            for (line in (out + err).lines()) {
                assertTrue(line.none { it.isISOControl() || it == '\u202E' }, "$command printed: $line")
            }
            assertTrue((out + err).lines().none { it.startsWith("file:  fake") })
        }
    }

    @Test
    fun aSizeThatOverflowsIsRefused() {
        assertFailsWith<IllegalArgumentException> { parseSize("17592186044417M") }
        assertEquals(4 shl 20, parseSize("4M"))
    }

    @Test
    fun badAddressesOnTheCommandLineAreReported() {
        assertEquals(2, runCli("lookup", "00".repeat(20), "--bootstrap", "nonsense").first)
        val root = dir()
        Files.write(root.resolve("t"), Metainfo.create("a", listOf(listOf("a") to byteArrayOf(1)), 16384))
        var code: Int? = null
        val worker = thread(isDaemon = true) {
            code = runCli("download", "${root.resolve("t")}", "--out", "$root", "--no-dht", "--peer", "no.such.host.invalid:1").first
        }
        worker.join(15_000)
        assertEquals(1, code)
    }
}
