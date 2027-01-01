package dev.omakasekim.rhizome

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.BitSet
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Peers that stay connected without doing their part, which must cost neither the download nor the memory. */
class StallTest {
    private val temp = ArrayList<Path>()
    private val closers = ArrayList<AutoCloseable>()
    private val loopback: InetAddress = InetAddress.getLoopbackAddress()

    private fun dir(): Path = Files.createTempDirectory("rhizome-stall").also { temp.add(it) }

    private fun client(requestTimeout: Long = 60_000, idleTimeout: Int = 120_000): RhizomeClient {
        val config = ClientConfig(allowPrivateAddresses = true, idleTimeoutMillis = idleTimeout)
        config.requestTimeoutMillis = requestTimeout
        return RhizomeClient(config).also { closers.add(it) }
    }

    @AfterTest
    fun cleanup() {
        for (c in closers.reversed()) runCatching { c.close() }
        for (t in temp) t.toFile().deleteRecursively()
    }

    private val data = ByteArray(64 * 1024).also { Random(21).nextBytes(it) }
    private val blocks = data.size / BLOCK_SIZE
    private val meta = Metainfo.parse(Metainfo.create("d.bin", listOf(listOf("d.bin") to data), 32 * 1024))

    private fun seed(meta: Metainfo, data: ByteArray, client: RhizomeClient = client()): Pair<RhizomeClient, TorrentSession> {
        val root = dir()
        Files.write(root.resolve(meta.name), data)
        val session = client.add(meta, root)
        runBlocking { withTimeout(20_000) { session.awaitComplete() } }
        return client to session
    }

    private fun address(c: RhizomeClient) = InetSocketAddress(loopback, c.port)

    /** A peer that takes requests and answers none of them. */
    private inner class SilentPeer(id: Int) : AutoCloseable {
        val asked: MutableSet<PeerMessage.Request> = ConcurrentHashMap.newKeySet()

        @Volatile
        private var send: ((PeerMessage) -> Unit)? = null
        private val peer = EvilPeer(meta.infoHash, meta.pieceCount, peerId = ByteArray(20) { id.toByte() }) { message, out ->
            send = out
            if (message is PeerMessage.Request) asked.add(message)
        }
        val address get() = peer.address

        fun say(message: PeerMessage) = assertNotNull(send).invoke(message)
        fun hangUp() = peer.hangUp()
        override fun close() = peer.close()
    }

    /** Starts a download from peers that among them hold every request the download may make for each block. */
    private suspend fun downloadFromSilentPeers(leecher: RhizomeClient, target: Path): Pair<TorrentSession, List<SilentPeer>> {
        val silent = (1..3).map { id -> SilentPeer(id).also { closers.add(it) } }
        val session = leecher.add(meta, target)
        for (peer in silent) session.connect(peer.address)
        withTimeout(20_000) { while (silent.any { it.asked.size < blocks }) delay(10) }
        return session to silent
    }

    private fun assertDownloaded(target: Path) = assertContentEquals(data, Files.readAllBytes(target.resolve("d.bin")))

    @Test
    fun peersThatNeverAnswerDoNotHoldUpTheDownload() = runBlocking {
        val target = dir()
        val (session, silent) = downloadFromSilentPeers(client(requestTimeout = 400), target)
        session.connect(address(seed(meta, data).first))
        withTimeout(20_000) {
            while (!session.isComplete) {
                // They look alive, so the connection itself never times out.
                for (peer in silent) peer.say(PeerMessage.KeepAlive)
                delay(50)
            }
            session.awaitComplete()
        }
        assertDownloaded(target)
    }

    /** The seeder has been told nothing it could be asked for, and sends nothing that would have it asked again. */
    private suspend fun whileASeederIsIdle(then: (SilentPeer) -> Unit) {
        val target = dir()
        val (session, silent) = downloadFromSilentPeers(client(), target)
        val (seeder, seeding) = seed(meta, data)
        session.connect(address(seeder))
        withTimeout(20_000) { while (seeding.peerCount == 0) delay(10) }
        delay(500)
        assertEquals(0, session.downloaded, "the seeder should have nothing to do yet")
        for (peer in silent) then(peer)
        withTimeout(20_000) { session.awaitComplete() }
        assertDownloaded(target)
    }

    @Test
    fun whatADepartedPeerWasAskedForIsAskedFromAnIdleOne() = runBlocking { whileASeederIsIdle { it.hangUp() } }

    @Test
    fun whatAChokingPeerWasAskedForIsAskedFromAnIdleOne() = runBlocking {
        whileASeederIsIdle { it.say(PeerMessage.Choke) }
    }

    /** Giving up on a peer too soon must not throw away what it does send. */
    @Test
    fun aPeerSlowerThanTheTimeoutIsStillUsed() = runBlocking {
        val timeout = 300L
        val slow = EvilPeer(meta.infoHash, meta.pieceCount) { message, out ->
            if (message is PeerMessage.Request) {
                Thread.sleep(timeout * 3 / 2)
                val from = message.piece * meta.pieceLength + message.begin
                out(PeerMessage.Piece(message.piece, message.begin, data.copyOfRange(from, from + message.length)))
            }
        }
        closers.add(slow)
        val target = dir()
        val session = client(requestTimeout = timeout).add(meta, target)
        session.connect(slow.address)
        withTimeout(30_000) { session.awaitComplete() }
        assertDownloaded(target)
        assertEquals(data.size.toLong(), session.downloaded, "every block should be used once")
    }

    private fun joinedSocket(client: RhizomeClient, meta: Metainfo): Pair<Socket, DataInputStream> {
        val socket = Socket(loopback, client.port)
        closers.add(socket)
        socket.soTimeout = 10_000
        socket.getOutputStream().write(Handshake(meta.infoHash, ByteArray(20) { 9 }, true, false).encode())
        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        Handshake.read(input)
        return socket to input
    }

    /** Each request costs 17 bytes to send and would hold up to 128 KiB for as long as the peer does not read. */
    @Test
    fun aPeerThatAsksAndNeverReadsHoldsLittleMemoryAndIsDropped() = runBlocking {
        val large = ByteArray(80 shl 20).also { Random(22).nextBytes(it) }
        val meta = Metainfo.parse(Metainfo.create("l.bin", listOf(listOf("l.bin") to large), 4 shl 20))
        val (seeder, seeding) = seed(meta, large, client(idleTimeout = 2_000))
        val (socket, input) = joinedSocket(seeder, meta)
        val output = socket.getOutputStream()
        output.write(PeerMessage.encode(PeerMessage.Interested))
        while (PeerMessage.read(input) != PeerMessage.Unchoke) Unit
        for (i in 0 until 500) {
            val at = i * MAX_BLOCK_SIZE
            val request = PeerMessage.Request(at / meta.pieceLength, at % meta.pieceLength, MAX_BLOCK_SIZE)
            output.write(PeerMessage.encode(request))
        }
        withTimeout(20_000) {
            while (seeding.peerCount > 0) {
                // It looks alive, and only never takes what it asked for.
                runCatching { output.write(PeerMessage.encode(PeerMessage.KeepAlive)) }
                delay(100)
            }
        }
        // What fits in the socket buffers comes on top of the blocks that wait in line.
        assertTrue(seeding.uploaded < 24 shl 20, "${seeding.uploaded} bytes were read for a peer that took none of them")
    }

    @Test
    fun blocksAskedForOneAfterTheOtherAllArriveInOrder() = runBlocking {
        val (seeder, _) = seed(meta, data)
        val (socket, input) = joinedSocket(seeder, meta)
        val output = socket.getOutputStream()
        output.write(PeerMessage.encode(PeerMessage.Interested))
        while (PeerMessage.read(input) != PeerMessage.Unchoke) Unit
        val size = 512
        for (at in data.indices step size) {
            output.write(PeerMessage.encode(PeerMessage.Request(at / meta.pieceLength, at % meta.pieceLength, size)))
        }
        for (at in data.indices step size) {
            var message = PeerMessage.read(input)
            while (message !is PeerMessage.Piece) message = PeerMessage.read(input)
            assertEquals(at, message.piece * meta.pieceLength + message.begin)
            assertContentEquals(data.copyOfRange(at, at + size), message.block)
        }
    }

    @Test
    fun metadataThatIsAskedForAndNeverReadDoesNotPileUp() = runBlocking {
        // One hash for each byte makes for 320 KB of metadata.
        val meta = Metainfo.parse(Metainfo.create("m.bin", listOf(listOf("m.bin") to data.copyOf(16_000)), 1))
        val (seeder, _) = seed(meta, data.copyOf(16_000))
        val (socket, input) = joinedSocket(seeder, meta)
        val output = socket.getOutputStream()
        output.write(PeerMessage.encode(PeerMessage.Extended(0, Bencode.encode(mapOf("m" to mapOf("ut_metadata" to 3))))))
        val asked = 1_000
        val request = PeerMessage.encode(PeerMessage.Extended(1, Bencode.encode(mapOf("msg_type" to 0, "piece" to 0))))
        for (i in 0 until asked) output.write(request)
        delay(1_000)
        var sent = 0
        var refused = 0
        while (sent + refused < asked) {
            val message = PeerMessage.read(input) as? PeerMessage.Extended ?: continue
            if (message.id != 3) continue
            val header = Bencode.decodePrefix(message.payload).first as BDict
            if (header.int("msg_type") == 1L) sent++ else refused++
        }
        assertTrue(sent > 0 && refused > 0, "sent $sent and refused $refused")
    }

    private fun pieces(vararg index: Int) = BitSet().apply { for (i in index) set(i) }

    /** Four pieces of two blocks each. */
    private fun picker(maxPartial: Int): PiecePicker {
        val meta = Metainfo.parse(Metainfo.create("p", listOf(listOf("p") to ByteArray(4 * 32 * 1024)), 32 * 1024))
        return PiecePicker(meta, BitSet(), maxPartial).also { it.addAvailability(pieces(0, 1, 2, 3)) }
    }

    @Test
    fun piecesLeftBehindDoNotKeepNewOnesFromStarting() {
        val picker = picker(maxPartial = 2)
        val first = assertNotNull(picker.next(pieces(0), emptySet()))
        val second = assertNotNull(picker.next(pieces(1), emptySet()))
        assertNull(picker.next(pieces(2, 3), emptySet()), "both are still under way")
        // The one peer that had these pieces delivers a block of one, and then leaves.
        picker.receive(first.piece, first.begin, ByteArray(first.length), "peer")
        picker.release(second)
        assertEquals(2, assertNotNull(picker.next(pieces(2), emptySet())).piece)
        assertEquals(3, assertNotNull(picker.next(pieces(3), emptySet())).piece)
        // What was given up starts over once there is room and somebody has it.
        picker.release(PiecePicker.Block(3, 0, BLOCK_SIZE))
        assertEquals(PiecePicker.Block(0, 0, BLOCK_SIZE), picker.next(pieces(0), emptySet()))
    }

    @Test
    fun aPieceWithBlocksInItIsKeptWhileThereIsRoom() {
        val picker = picker(maxPartial = 2)
        val first = assertNotNull(picker.next(pieces(0), emptySet()))
        picker.receive(first.piece, first.begin, ByteArray(first.length), "peer")
        val other = assertNotNull(picker.next(pieces(1), emptySet()))
        picker.release(other)
        assertEquals(2, assertNotNull(picker.next(pieces(2), emptySet())).piece)
        assertEquals(PiecePicker.Block(0, BLOCK_SIZE, BLOCK_SIZE), picker.next(pieces(0), emptySet()))
    }
}
