package dev.omakasekim.rhizome

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class ClientConfig(
    val port: Int = 0,
    val maxPeersPerTorrent: Int = 50,
    val maxUnchoked: Int = 8,
    val connectTimeoutMillis: Int = 5_000,
    val idleTimeoutMillis: Int = 120_000,
    /** Permits trackers, peers and DHT nodes on private addresses. See [AddressPolicy]. */
    val allowPrivateAddresses: Boolean = false,
    val chokeRotationMillis: Long = 10_000,
    /** How often peers are told about other peers (BEP 11). The extension asks for at most once a minute. */
    val pexIntervalMillis: Long = 60_000,
    /** Optional aggregate download rate limit in bytes per second (`0` = unlimited). */
    val maxDownloadBytesPerSec: Long = 0,
    /** Optional aggregate upload rate limit in bytes per second (`0` = unlimited). */
    val maxUploadBytesPerSec: Long = 0,
) {
    init {
        require(maxDownloadBytesPerSec >= 0) { "maxDownloadBytesPerSec must be non-negative" }
        require(maxUploadBytesPerSec >= 0) { "maxUploadBytesPerSec must be non-negative" }
    }

    /** How long a peer may leave every block it was asked for undelivered before others are asked for them too. */
    internal var requestTimeoutMillis: Long = 60_000
}

/** Sliding window of outstanding requests per peer. One at a time would cap speed by latency. */
private const val MAX_IN_FLIGHT = 16

/** Requests one peer may have waiting to be served. More are dropped. */
private const val MAX_PENDING_UPLOADS = 512

/** Blocks read from disk for one peer and not yet written to its socket, which bounds the memory it can take up. */
private const val MAX_QUEUED_BLOCKS = 16

/** The same for pieces of the metadata, which are smaller. */
private const val MAX_QUEUED_METADATA = 64
private const val MAX_STRIKES = 3
private const val METADATA_PIECE_SIZE = 16 * 1024
private const val MAX_METADATA_SIZE = 32 shl 20

/** The most pieces a torrent can have, given that its metadata holds a 20-byte hash for each. */
private const val MAX_PIECES = MAX_METADATA_SIZE / 20

/** How many peers are asked for a magnet link's metadata at once, and when others get a turn as well. */
private const val METADATA_PEERS = 3
private const val METADATA_TURN_NANOS = 10_000_000_000L

/** All unfinished metadata downloads together. Beyond it, the peer holding the most is dropped. */
private const val MAX_METADATA_BUFFERED = 2L * MAX_METADATA_SIZE

/** Connections that have not sent a handshake yet. More are refused, so that they cannot pile up. */
private const val MAX_PENDING_INBOUND = 256

/** Peer addresses waiting to be tried. */
private const val MAX_CONNECT_QUEUE = 2_000

/**
 * Blocking socket calls that may wait at the same time. `Dispatchers.IO` alone stops at 64, which
 * one busy torrent, or 64 strangers who connect and say nothing, would use up.
 */
private const val MAX_BLOCKED_CALLS = 4_096
private const val DHT_INTERVAL_MILLIS = 5 * 60_000L
private const val DHT_FIRST_RETRY_MILLIS = 2_000L
private const val TRACKER_RETRY_SECONDS = 120
private const val OUR_UT_METADATA_ID = 1
private const val OUR_UT_PEX_ID = 2

/** The most peers taken from, or put in, either list of one peer exchange message (BEP 11). */
private const val MAX_PEX_PEERS = 50
private const val PEX_FLAG_SEED = 0x02
private const val PEX_FLAG_REACHABLE = 0x10

/** A snapshot of a torrent's progress, for display and for `--json` output. */
class SessionStatus(
    val infoHash: String,
    /** Null until the metadata of a magnet link has arrived. */
    val name: String?,
    /** One of `metadata`, `downloading`, `seeding` or `failed`. */
    val state: String,
    val piecesVerified: Int,
    val pieceCount: Int,
    val progress: Double,
    val peers: Int,
    val downloaded: Long,
    val uploaded: Long,
    val hashFailures: Int,
    val pexPeersLearned: Int,
    /** Why the torrent stopped, if its state is `failed`. */
    val error: String? = null,
) {
    fun toMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "info_hash" to infoHash,
        "name" to name,
        "state" to state,
        "pieces_verified" to piecesVerified,
        "piece_count" to pieceCount,
        "progress" to progress,
        "peers" to peers,
        "downloaded" to downloaded,
        "uploaded" to uploaded,
        "hash_failures" to hashFailures,
        "pex_peers_learned" to pexPeersLearned,
    ).also { if (error != null) it["error"] = error }
}

/** What trackers and peers see as the client and its version, such as `-RZ0420-` for 0.4.2. */
private val CLIENT_ID = "-RZ" + RHIZOME_VERSION.filter { it.isDigit() }.padEnd(4, '0').take(4) + "-"

/** A running BitTorrent client, listening for peers on one port. */
class RhizomeClient(val config: ClientConfig = ClientConfig(), val dht: DhtNode? = null) : AutoCloseable {
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(MAX_BLOCKED_CALLS))
    private val server = ServerSocket(config.port)
    private val sessions = ConcurrentHashMap<String, TorrentSession>()
    private val pendingInbound = AtomicInteger()
    val peerId: ByteArray = CLIENT_ID.toByteArray() + ByteArray(12).also { SecureRandom().nextBytes(it) }
    val port: Int get() = server.localPort
    internal val downloadLimiter: RateLimiter? =
        config.maxDownloadBytesPerSec.takeIf { it > 0L }?.let { RateLimiter(it) }
    internal val uploadLimiter: RateLimiter? =
        config.maxUploadBytesPerSec.takeIf { it > 0L }?.let { RateLimiter(it) }

    init {
        scope.launch { acceptLoop() }
        scope.launch {
            while (isActive) {
                delay(60_000)
                for (session in sessions.values) session.sendKeepAlives()
            }
        }
    }

    private suspend fun acceptLoop() {
        while (scope.isActive && !server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: java.io.IOException) {
                // Closed, or out of file descriptors for the moment, which must not end listening.
                if (!server.isClosed) delay(200)
                continue
            }
            if (pendingInbound.incrementAndGet() > MAX_PENDING_INBOUND) {
                pendingInbound.decrementAndGet()
                runCatching { socket.close() }
                continue
            }
            scope.launch { serveInbound(socket) }
        }
    }

    private suspend fun serveInbound(socket: Socket) {
        try {
            // An unauthenticated stranger has a short time to prove it is a real peer. The timer
            // covers the whole handshake, so sending it one byte at a time does not help.
            val input: DataInputStream
            val handshake: Handshake
            val timer = scope.launch {
                delay(config.connectTimeoutMillis.toLong())
                runCatching { socket.close() }
            }
            try {
                input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                handshake = Handshake.read(input)
            } finally {
                timer.cancel()
                pendingInbound.decrementAndGet()
            }
            val session = sessions[handshake.infoHash.toHex()]
            if (session == null) {
                socket.close()
                return
            }
            session.runPeer(socket, input, handshake, weInitiated = false)
        } catch (_: java.io.IOException) {
            runCatching { socket.close() }
        }
    }

    /** Starts a torrent from its metadata. Existing files are verified and resumed. */
    fun add(meta: Metainfo, directory: Path): TorrentSession {
        val session = TorrentSession(this, meta.infoHash, directory, meta)
        check(sessions.putIfAbsent(meta.infoHash.toHex(), session) == null) { "this torrent is already added" }
        session.start()
        return session
    }

    internal fun remove(session: TorrentSession) {
        sessions.remove(session.infoHash.toHex(), session)
    }

    /**
     * Starts a torrent from a magnet link. Metadata is fetched from peers and then verified.
     *
     * The peers the link names (`x.pe`) are tried at once, if [ClientConfig.allowPrivateAddresses]
     * permits their address. Its trackers are used once [TorrentSession.startDiscovery] is called.
     */
    fun addMagnet(magnet: Magnet, directory: Path): TorrentSession {
        val session = TorrentSession(this, magnet.infoHash, directory, null, magnet.trackers, magnet.peers)
        check(sessions.putIfAbsent(magnet.infoHash.toHex(), session) == null) { "this torrent is already added" }
        session.start()
        return session
    }

    override fun close() {
        runCatching { server.close() }
        for (session in sessions.values) session.close()
        scope.cancel()
    }
}

internal class PeerConnection(
    val socket: Socket,
    val remoteId: ByteArray,
    val supportsExtensions: Boolean,
    val weInitiated: Boolean,
) {
    /**
     * Where this peer accepts connections: the address we dialed, or for a peer that dialed us,
     * its address with the port from its extension handshake. Only these are shared through PEX.
     */
    var listenAddress: InetSocketAddress? =
        if (weInitiated) socket.remoteSocketAddress as? InetSocketAddress else null
    var peerUtPexId = 0
    val pexAdvertised = HashSet<InetSocketAddress>()
    var lastPexReceived = 0L

    val outgoing = Channel<Outgoing>(1024)
    var amChoking = true
    var amInterested = false
    var peerChoking = true
    var peerInterested = false
    val has = BitSet()
    var receivedBitfield = false
    var pendingBitfield: ByteArray? = null
    val inFlight = HashSet<PiecePicker.Block>()

    /** When the peer last delivered a block, or was first asked for one after having none to deliver. */
    @Volatile
    var lastProgress = 0L

    /** Our own speed limit is holding up this peer's blocks, so their absence says nothing about the peer. */
    @Volatile
    var throttled = false

    /**
     * The peer left its requests unanswered for too long at [snubbedAt]. What is in [inFlight] has been given back
     * to the picker then, and is only kept to recognize a block that arrives after all.
     */
    var snubbed = false
    var snubbedAt = 0L

    /** The peer was snubbed and has not delivered since, so it is asked for one block at a time. */
    var onProbation = false

    val uploads = UploadQueue()

    /** One entry for each block that waits in [outgoing] or is being written. */
    private val queuedBlocks = Channel<Unit>(MAX_QUEUED_BLOCKS)

    /** Pieces of the metadata that wait in [outgoing] or are being written. */
    private val queuedMetadata = AtomicInteger()

    /** When the write that is under way began, or 0. */
    @Volatile
    var writingSince = 0L
    var strikes = 0
    var peerUtMetadataId = 0

    /** How much metadata the peer says the torrent has, or 0. */
    var metadataSize = 0

    /** The metadata this peer has sent so far, while a magnet link is still without it. */
    var metadata: MetadataDownload? = null
    var unchokedAt = 0L

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun Channel<Outgoing>.tryPeek(): Boolean = !isEmpty

    fun send(message: PeerMessage) {
        // Control traffic never waits. A peer too slow to drain this much is dropped.
        if (outgoing.trySend(Outgoing(PeerMessage.encode(message))).isFailure) close()
    }

    /** Waits until fewer than [MAX_QUEUED_BLOCKS] blocks are on their way out, then adds one. */
    suspend fun sendBlock(message: PeerMessage.Piece) {
        queuedBlocks.send(Unit)
        outgoing.send(Outgoing(PeerMessage.encode(message), Outgoing.Kind.BLOCK))
    }

    /** Sends a piece of the metadata. Returns false, and sends nothing, if the peer has enough of them to take. */
    fun sendMetadata(message: PeerMessage.Extended): Boolean {
        if (queuedMetadata.get() >= MAX_QUEUED_METADATA) return false
        queuedMetadata.incrementAndGet()
        if (outgoing.trySend(Outgoing(PeerMessage.encode(message), Outgoing.Kind.METADATA)).isFailure) close()
        return true
    }

    /** Called by the writer for each message it is done with. */
    fun written(message: Outgoing) {
        when (message.kind) {
            Outgoing.Kind.CONTROL -> {}
            Outgoing.Kind.BLOCK -> queuedBlocks.tryReceive()
            Outgoing.Kind.METADATA -> queuedMetadata.decrementAndGet()
        }
    }

    fun close() {
        outgoing.close()
        queuedBlocks.close()
        uploads.close()
        runCatching { socket.close() }
    }
}

/** An encoded message for a peer. What it holds is counted, since only the small ones may pile up. */
internal class Outgoing(val bytes: ByteArray, val kind: Kind = Kind.CONTROL) {
    enum class Kind { CONTROL, BLOCK, METADATA }
}

/**
 * The blocks a peer has asked for and not yet been sent, oldest first. Serving them is not the reading side's job:
 * two peers that each wait for the other to read before they read themselves would wait forever.
 */
internal class UploadQueue {
    private val waiting = LinkedHashSet<PeerMessage.Request>()
    private val changed = Channel<Unit>(Channel.CONFLATED)

    /** Returns false, and drops the request, if too many are waiting already. */
    fun add(request: PeerMessage.Request): Boolean {
        synchronized(waiting) {
            if (waiting.size >= MAX_PENDING_UPLOADS) return false
            waiting.add(request)
        }
        changed.trySend(Unit)
        return true
    }

    fun remove(request: PeerMessage.Request) {
        synchronized(waiting) { waiting.remove(request) }
    }

    fun clear() {
        synchronized(waiting) { waiting.clear() }
    }

    /** The next request, or null once the queue is closed. */
    suspend fun next(): PeerMessage.Request? {
        while (true) {
            synchronized(waiting) {
                val first = waiting.firstOrNull()
                if (first != null) {
                    waiting.remove(first)
                    return first
                }
            }
            if (changed.receiveCatching().isClosed) return null
        }
    }

    fun close() {
        clear()
        changed.close()
    }
}

/**
 * Metadata arriving from one peer, in order.
 *
 * Every peer fills its own copy. In a shared one, a single peer could stop everybody by lying about
 * the size, sending one bad piece, or falling silent halfway.
 */
internal class MetadataDownload(val size: Int) {
    val startedAt: Long = System.nanoTime()
    private val received = java.io.ByteArrayOutputStream()
    val nextPiece: Int get() = received.size() / METADATA_PIECE_SIZE
    val buffered: Int get() = received.size()
    val isComplete: Boolean get() = received.size() == size

    fun add(data: ByteArray) = received.writeBytes(data)

    fun toByteArray(): ByteArray = received.toByteArray()
}

/**
 * One torrent, and all the peers exchanging it. Shared state is guarded by [lock].
 *
 * A session ends when it is closed, when its client is, or when it cannot go on, for example because
 * the disk is full. [awaitComplete] and [awaitMetadata] then throw instead of waiting forever.
 */
class TorrentSession internal constructor(
    private val client: RhizomeClient,
    val infoHash: ByteArray,
    private val directory: Path,
    initialMeta: Metainfo?,
    private val extraTrackers: List<String> = emptyList(),
    private val extraPeers: List<String> = emptyList(),
) : AutoCloseable {
    private val scope = CoroutineScope(
        client.scope.coroutineContext + SupervisorJob(client.scope.coroutineContext.job),
    )
    private val lock = Mutex()

    /** Changed only with the lock held, and safe to read without it. */
    private val peers = CopyOnWriteArraySet<PeerConnection>()
    private val dialing = Semaphore(client.config.maxPeersPerTorrent.coerceAtLeast(1))
    private val connecting = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    var meta: Metainfo? = initialMeta
        private set
    private var store: PieceStore? = null
    private var picker: PiecePicker? = null

    /** Pieces safely on disk. Only these are ever served, so peers cannot read a half-written piece. */
    private val servable = BitSet()

    @Volatile
    private var closed = false

    @Volatile
    private var finished = false

    /** Why the torrent stopped, such as a disk error, or null if nothing went wrong. */
    @Volatile
    var failure: Exception? = null
        private set

    private val completed = CompletableDeferred<Unit>()
    private val metadataReady = CompletableDeferred<Metainfo>()

    private val downloadedBytes = AtomicLong()
    private val uploadedBytes = AtomicLong()
    private val rejectedPieces = AtomicInteger()
    private val pexLearned = AtomicInteger()

    val downloaded: Long get() = downloadedBytes.get()
    val uploaded: Long get() = uploadedBytes.get()

    /** How many pieces failed their hash check. */
    val hashFailures: Int get() = rejectedPieces.get()

    val isComplete: Boolean get() = finished

    val peerCount: Int get() = peers.size

    /** Peers this torrent was told about through peer exchange and then tried to connect to. */
    val pexPeersLearned: Int get() = pexLearned.get()

    /** A snapshot of where the torrent stands. */
    fun status(): SessionStatus {
        val current = meta
        val verified = servable.cardinality()
        val state = when {
            failure != null -> "failed"
            current == null -> "metadata"
            isComplete -> "seeding"
            else -> "downloading"
        }
        return SessionStatus(
            infoHash.toHex(), current?.name, state, verified, current?.pieceCount ?: 0, progress(),
            peerCount, downloaded, uploaded, hashFailures, pexPeersLearned,
            failure?.let { it.message ?: it.toString() },
        )
    }

    /** Waits for a magnet link's metadata. Throws [failure] if the torrent fails first. */
    suspend fun awaitMetadata(): Metainfo = metadataReady.await()

    /** Waits until every piece is verified and on disk. Throws [failure] if the torrent fails first. */
    suspend fun awaitComplete() = completed.await()

    /** Fraction of pieces verified and on disk, from 0 to 1. */
    fun progress(): Double {
        val current = meta ?: return 0.0
        return servable.cardinality().toDouble() / current.pieceCount
    }

    internal fun start() {
        scope.launch {
            meta?.let { current -> lock.withLock { tryInit(current) } }
            rotateChokes()
        }
        scope.launch { pexLoop() }
        scope.launch { watchPeers() }
        if (meta == null) {
            for (peer in extraPeers.distinct().take(MAX_PEX_PEERS)) scope.launch { connectNamed(peer) }
            scope.launch {
                while (meta == null) {
                    delay(1_000)
                    lock.withLock { requestMetadata() }
                }
            }
        }
    }

    /** Connects to a `host:port` from a magnet link, whose author must not choose a private address. */
    private fun connectNamed(text: String) {
        val port = text.substringAfterLast(':').toIntOrNull()?.takeIf { it in 1..65535 } ?: return
        val host = text.substringBeforeLast(':', "").removeSurrounding("[", "]").ifEmpty { return }
        val address = try {
            java.net.InetAddress.getByName(host)
        } catch (_: java.net.UnknownHostException) {
            return
        }
        if (client.config.allowPrivateAddresses || AddressPolicy.isPublic(address)) connect(InetSocketAddress(address, port))
    }

    /** Must be called with the lock held. Without a usable folder the torrent cannot go on. */
    private fun tryInit(current: Metainfo) {
        try {
            initFromMetadata(current)
        } catch (e: java.io.IOException) {
            fail(e)
        } catch (e: java.nio.file.InvalidPathException) {
            fail(java.io.IOException("this system cannot store a file of that name: ${e.message}", e))
        }
    }

    private fun fail(cause: Exception) {
        if (closed) return
        failure = cause
        completed.completeExceptionally(cause)
        metadataReady.completeExceptionally(cause)
        shutDown()
    }

    private fun finish() {
        finished = true
        completed.complete(Unit)
    }

    /** Must be called with the lock held. */
    private fun initFromMetadata(current: Metainfo) {
        val newStore = PieceStore(current, directory)
        newStore.createEmptyFiles()
        val verified = newStore.verifyExisting()
        store = newStore
        servable.or(verified)
        val newPicker = PiecePicker(current, verified)
        picker = newPicker
        meta = current
        metadataReady.complete(current)
        if (newPicker.isComplete) finish()

        // Peers connected before the metadata arrived can now be understood.
        for (peer in peers.toList()) {
            try {
                peer.pendingBitfield?.let { bits ->
                    peer.has.or(parseWireBitfield(bits, current.pieceCount))
                    peer.pendingBitfield = null
                }
                if (peer.has.length() > current.pieceCount) throw ProtocolError("a peer has a piece that does not exist")
                newPicker.addAvailability(peer.has)
                peer.send(PeerMessage.Bitfield(servable.toWireBitfield(current.pieceCount)))
                updateInterest(peer)
                fill(peer)
            } catch (_: ProtocolError) {
                peer.close()
            }
        }
    }

    /** Connects to a peer. Duplicate addresses and connections over the limit are ignored. */
    fun connect(address: InetSocketAddress) {
        val key = address.toString()
        if (closed || peers.size >= client.config.maxPeersPerTorrent || connecting.size >= MAX_CONNECT_QUEUE) return
        if (!connecting.add(key)) return
        scope.launch {
            val socket = Socket()
            try {
                val input: DataInputStream
                val theirs: Handshake
                dialing.acquire()
                try {
                    if (peers.size >= client.config.maxPeersPerTorrent) return@launch
                    if (peers.any { it.listenAddress == address }) return@launch
                    socket.connect(address, client.config.connectTimeoutMillis)
                    socket.soTimeout = client.config.connectTimeoutMillis
                    socket.getOutputStream().write(ownHandshake().encode())
                    socket.getOutputStream().flush()
                    input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                    theirs = Handshake.read(input)
                } finally {
                    dialing.release()
                }
                if (!MessageDigest.isEqual(theirs.infoHash, infoHash)) {
                    throw ProtocolError("the peer answered for a different torrent")
                }
                runPeer(socket, input, theirs, weInitiated = true)
            } catch (_: java.io.IOException) {
                runCatching { socket.close() }
            } finally {
                runCatching { socket.close() }
                connecting.remove(key)
            }
        }
    }

    private fun ownHandshake() = Handshake(infoHash, client.peerId, true, client.dht != null)

    internal suspend fun runPeer(
        socket: Socket,
        input: DataInputStream,
        theirs: Handshake,
        weInitiated: Boolean,
    ) {
        if (theirs.peerId.contentEquals(client.peerId)) {
            socket.close()
            return
        }
        socket.tcpNoDelay = true
        socket.soTimeout = client.config.idleTimeoutMillis
        val peer = PeerConnection(socket, theirs.peerId, theirs.supportsExtensions, weInitiated)
        val writer = scope.launch {
            val output = BufferedOutputStream(socket.getOutputStream())
            try {
                if (!weInitiated) output.write(ownHandshake().encode())
                while (true) {
                    val message = peer.outgoing.receiveCatching().getOrNull() ?: break
                    peer.writingSince = System.nanoTime()
                    output.write(message.bytes)
                    // Coalesces writes, flushing only once nothing else is waiting to go out.
                    if (!peer.run { outgoing.tryPeek() }) output.flush()
                    peer.writingSince = 0L
                    peer.written(message)
                }
            } catch (_: java.io.IOException) {
                // The read side notices the broken socket and cleans up.
            } finally {
                peer.close()
            }
        }

        val accepted = lock.withLock {
            val duplicate = peers.firstOrNull { it.remoteId.contentEquals(peer.remoteId) }
            if (duplicate != null && !replaces(peer, duplicate)) {
                false
            } else {
                duplicate?.let {
                    disconnect(it)
                    it.close()
                }
                if (closed || peers.size >= client.config.maxPeersPerTorrent) {
                    false
                } else {
                    peers.add(peer)
                    true
                }
            }
        }
        if (!accepted) {
            peer.close()
            writer.cancel()
            return
        }

        val uploader = scope.launch { serveUploads(peer) }
        try {
            lock.withLock {
                if (peer.supportsExtensions) sendExtensionHandshake(peer)
                val current = meta
                if (current != null && !servable.isEmpty) {
                    peer.send(PeerMessage.Bitfield(servable.toWireBitfield(current.pieceCount)))
                }
            }
            while (true) {
                val message = PeerMessage.read(input)
                handle(peer, message)
            }
        } catch (_: java.io.IOException) {
            // Normal end of a connection, or a peer that broke the protocol.
        } catch (_: java.io.EOFException) {
            // The peer closed the connection.
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            // Peers are untrusted, so a bug reached through their input costs one connection.
        } finally {
            // Closed first, because waiting for the lock throws once the session is cancelled.
            peer.close()
            uploader.cancel()
            lock.withLock {
                disconnect(peer)
                if (meta == null) requestMetadata()
            }
        }
    }

    /**
     * Two peers that dial each other at the same moment, which peer exchange makes likely, end up
     * with two connections. Both sides keep the one opened by the peer with the higher id, so they
     * agree on which one to drop without having to talk about it.
     */
    private fun replaces(newer: PeerConnection, existing: PeerConnection): Boolean {
        if (newer.weInitiated == existing.weInitiated) return false
        val weAreHigher = java.util.Arrays.compareUnsigned(client.peerId, newer.remoteId) > 0
        return newer.weInitiated == weAreHigher
    }

    private fun disconnect(peer: PeerConnection) {
        if (!peers.remove(peer)) return
        picker?.removeAvailability(peer.has)
        takeBackRequests(peer)
        peer.metadata = null
    }

    /**
     * Forgets what [peer] was asked for, and asks the others for it. They may have nothing else to do and so never
     * send anything that would have them asked. Must be called with the lock held.
     */
    private fun takeBackRequests(peer: PeerConnection) {
        val currentPicker = picker
        if (currentPicker != null && !peer.snubbed) for (block in peer.inFlight) currentPicker.release(block)
        peer.inFlight.clear()
        if (!closed) fillAll()
    }

    /** Peers that deliver choose first, so that one that does not cannot get hold of the same blocks again. */
    private fun fillAll() {
        for (other in peers) if (!other.onProbation) fill(other)
        for (other in peers) if (other.onProbation) fill(other)
    }

    /**
     * Looks after peers that stay connected without doing their part. One that leaves its requests unanswered no
     * longer keeps the others from being asked, and one that takes nothing it is sent is disconnected.
     */
    private suspend fun watchPeers() {
        val timeout = client.config.requestTimeoutMillis
        val limit = timeout * 1_000_000
        while (true) {
            delay((timeout / 4).coerceIn(50, 5_000))
            lock.withLock {
                val now = System.nanoTime()
                var changed = false
                for (peer in peers) {
                    val writing = peer.writingSince
                    if (writing != 0L && now - writing > client.config.idleTimeoutMillis * 1_000_000L) peer.close()
                    if (peer.snubbed) {
                        if (now - peer.snubbedAt <= limit) continue
                        // Another chance. It may have lost the old requests, so they no longer count.
                        peer.inFlight.clear()
                        peer.snubbed = false
                        peer.onProbation = true
                        changed = true
                    } else if (peer.inFlight.isNotEmpty() && !peer.throttled && now - peer.lastProgress > limit) {
                        picker?.let { current -> for (block in peer.inFlight) current.release(block) }
                        peer.snubbed = true
                        peer.snubbedAt = now
                        changed = true
                    }
                }
                if (changed) fillAll()
            }
        }
    }

    private fun sendExtensionHandshake(peer: PeerConnection) {
        val body = HashMap<String, Any>()
        val extensions = HashMap<String, Any>()
        extensions["ut_metadata"] = OUR_UT_METADATA_ID
        if (pexAllowed()) extensions["ut_pex"] = OUR_UT_PEX_ID
        body["m"] = extensions
        body["p"] = client.port
        body["v"] = "Rhizome $RHIZOME_VERSION"
        body["reqq"] = MAX_PENDING_UPLOADS
        meta?.let { body["metadata_size"] = it.rawInfo.size }
        peer.send(PeerMessage.Extended(0, Bencode.encode(body)))
    }

    private fun checkPiece(piece: Int) {
        // A magnet link does not know the count yet, but an index past any possible torrent would
        // still make the set of the peer's pieces enormous.
        val count = meta?.pieceCount ?: MAX_PIECES
        if (piece !in 0 until count) throw ProtocolError("piece $piece does not exist")
    }

    private suspend fun handle(peer: PeerConnection, message: PeerMessage) {
        when (message) {
            PeerMessage.KeepAlive -> {}
            is PeerMessage.Unknown -> {}
            is PeerMessage.Port -> if (message.port != 0) {
                val host = (peer.socket.remoteSocketAddress as? InetSocketAddress)?.address
                if (host != null) client.dht?.addCandidate(InetSocketAddress(host, message.port))
            }
            PeerMessage.Choke -> lock.withLock {
                peer.peerChoking = true
                // A choke discards what was outstanding, so another peer can take those blocks.
                takeBackRequests(peer)
            }
            PeerMessage.Unchoke -> lock.withLock {
                peer.peerChoking = false
                fill(peer)
            }
            PeerMessage.Interested -> lock.withLock {
                peer.peerInterested = true
                tryUnchoke(peer)
            }
            PeerMessage.NotInterested -> lock.withLock {
                peer.peerInterested = false
                if (!peer.amChoking) {
                    choke(peer)
                    unchokeWaiters()
                }
            }
            is PeerMessage.Have -> lock.withLock {
                checkPiece(message.piece)
                if (!peer.has[message.piece]) {
                    peer.has.set(message.piece)
                    picker?.addAvailability(message.piece)
                    updateInterest(peer)
                    fill(peer)
                }
            }
            is PeerMessage.Bitfield -> lock.withLock {
                if (peer.receivedBitfield) throw ProtocolError("a peer sent a second bitfield")
                peer.receivedBitfield = true
                val current = meta
                if (current == null) {
                    if (message.bits.size > (MAX_PIECES + 7) / 8) throw ProtocolError("a bitfield is too large")
                    peer.pendingBitfield = message.bits
                } else {
                    val parsed = parseWireBitfield(message.bits, current.pieceCount)
                    peer.has.or(parsed)
                    picker?.addAvailability(parsed)
                    updateInterest(peer)
                    fill(peer)
                }
            }
            is PeerMessage.Request -> acceptRequest(peer, message)
            is PeerMessage.Cancel -> peer.uploads.remove(PeerMessage.Request(message.piece, message.begin, message.length))
            is PeerMessage.Piece -> receiveBlock(peer, message)
            is PeerMessage.Extended -> handleExtended(peer, message)
        }
    }

    /** Puts a request in line, if it is one this client would serve. */
    private suspend fun acceptRequest(peer: PeerConnection, request: PeerMessage.Request) {
        val current = meta ?: return
        lock.withLock {
            if (peer.amChoking || request.piece !in 0 until current.pieceCount || !servable[request.piece]) return
            val size = current.pieceSize(request.piece)
            if (request.begin < 0 || request.length !in 1..MAX_BLOCK_SIZE || request.begin.toLong() + request.length > size) {
                throw ProtocolError("a peer requested a block outside the piece")
            }
            peer.uploads.add(request)
        }
    }

    /** Sends a peer what it asked for, one block after the other, for as long as it is connected. */
    private suspend fun serveUploads(peer: PeerConnection) {
        try {
            while (true) {
                val request = peer.uploads.next() ?: return
                val block = store?.read(request.piece, request.begin, request.length) ?: continue
                client.uploadLimiter?.acquire(block.size)
                // Suspends while the peer reads slowly, so that only a few blocks are ever held for it.
                peer.sendBlock(PeerMessage.Piece(request.piece, request.begin, block))
                uploadedBytes.addAndGet(block.size.toLong())
            }
        } catch (_: java.io.IOException) {
            peer.close()
        } catch (_: ClosedSendChannelException) {
            // The peer has gone.
        }
    }

    private suspend fun receiveBlock(peer: PeerConnection, message: PeerMessage.Piece) {
        var accepted = false
        lock.withLock {
            val currentPicker = picker ?: return
            val block = PiecePicker.Block(message.piece, message.begin, message.block.size)
            // Only what was actually asked for is accepted. This also drops late arrivals after
            // a cancel, and blocks of the wrong size or position.
            if (!peer.inFlight.remove(block)) return
            accepted = true
            peer.throttled = client.downloadLimiter != null
            peer.lastProgress = System.nanoTime()
            if (peer.snubbed) {
                // It was only slow. What it still owes counts as asked for again.
                for (owed in peer.inFlight) currentPicker.claim(owed)
                peer.snubbed = false
            }
            peer.onProbation = false
            downloadedBytes.addAndGet(message.block.size.toLong())

            // Once a block has arrived, any peer racing for it in endgame can stop.
            for (other in peers) {
                if (other !== peer && other.inFlight.remove(block)) {
                    other.send(PeerMessage.Cancel(block.piece, block.begin, block.length))
                }
            }

            when (val result = currentPicker.receive(message.piece, message.begin, message.block, peer)) {
                PiecePicker.Result.Ignored -> {}
                PiecePicker.Result.Progress -> {}
                is PiecePicker.Result.PieceBad -> {
                    rejectedPieces.incrementAndGet()
                    for (contributor in result.contributors) {
                        val suspect = contributor as PeerConnection
                        if (++suspect.strikes >= MAX_STRIKES) suspect.close()
                    }
                }
                is PiecePicker.Result.PieceDone -> {
                    val currentStore = requireNotNull(store)
                    try {
                        currentStore.write(result.piece, result.data)
                    } catch (e: java.io.IOException) {
                        // A full disk will not get better by asking other peers for the piece.
                        fail(e)
                        return
                    }
                    servable.set(result.piece)
                    for (other in peers) {
                        other.send(PeerMessage.Have(result.piece))
                        updateInterest(other)
                    }
                    if (currentPicker.isComplete) finish()
                }
            }
            fillAll()
        }
        if (accepted) {
            client.downloadLimiter?.acquire(message.block.size)
            peer.lastProgress = System.nanoTime()
            peer.throttled = false
        }
    }

    /** Must be called with the lock held. */
    private fun updateInterest(peer: PeerConnection) {
        val currentPicker = picker ?: return
        val wanted = currentPicker.wantsAnything(peer.has)
        if (wanted != peer.amInterested) {
            peer.amInterested = wanted
            peer.send(if (wanted) PeerMessage.Interested else PeerMessage.NotInterested)
        }
    }

    /** Tops up the request window for a peer. Must be called with the lock held. */
    private fun fill(peer: PeerConnection) {
        val currentPicker = picker ?: return
        if (peer.peerChoking || !peer.amInterested || peer.snubbed) return
        if (peer.inFlight.isEmpty()) peer.lastProgress = System.nanoTime()
        val window = if (peer.onProbation) 1 else MAX_IN_FLIGHT
        while (peer.inFlight.size < window) {
            val block = currentPicker.next(peer.has, peer.inFlight) ?: return
            peer.inFlight.add(block)
            peer.send(PeerMessage.Request(block.piece, block.begin, block.length))
        }
    }

    /** Tells a peer it gets no more, which also drops what it has asked for. Must be called with the lock held. */
    private fun choke(peer: PeerConnection) {
        peer.amChoking = true
        peer.uploads.clear()
        peer.send(PeerMessage.Choke)
    }

    private fun unchokedCount(): Int = peers.count { !it.amChoking }

    /** Must be called with the lock held. */
    private fun tryUnchoke(peer: PeerConnection) {
        if (peer.amChoking && peer.peerInterested && unchokedCount() < client.config.maxUnchoked) {
            peer.amChoking = false
            peer.unchokedAt = System.nanoTime()
            peer.send(PeerMessage.Unchoke)
        }
    }

    /** Must be called with the lock held. */
    private fun unchokeWaiters() {
        for (peer in peers) tryUnchoke(peer)
    }

    /** Takes turns, so that waiting peers eventually get served and find out what they can give. */
    private suspend fun rotateChokes() {
        while (true) {
            delay(client.config.chokeRotationMillis)
            lock.withLock {
                val waiting = peers.any { it.amChoking && it.peerInterested }
                if (waiting && unchokedCount() >= client.config.maxUnchoked) {
                    peers.filter { !it.amChoking }.minByOrNull { it.unchokedAt }?.let { oldest ->
                        choke(oldest)
                    }
                    val next = peers.filter { it.amChoking && it.peerInterested }.randomOrNull()
                    next?.let { tryUnchoke(it) }
                } else {
                    unchokeWaiters()
                }
            }
        }
    }

    internal suspend fun sendKeepAlives() {
        lock.withLock { for (peer in peers) peer.send(PeerMessage.KeepAlive) }
    }

    private suspend fun handleExtended(peer: PeerConnection, message: PeerMessage.Extended) {
        when (message.id) {
            0 -> lock.withLock { receiveExtensionHandshake(peer, message.payload) }
            OUR_UT_METADATA_ID -> lock.withLock { receiveMetadataMessage(peer, message.payload) }
            OUR_UT_PEX_ID -> lock.withLock { receivePex(peer, message.payload) }
        }
    }

    /** Must be called with the lock held. */
    private fun receiveExtensionHandshake(peer: PeerConnection, payload: ByteArray) {
        val dict = try {
            Bencode.decode(payload) as? BDict
        } catch (_: BencodeError) {
            null
        } ?: throw ProtocolError("a malformed extension handshake")
        val id = dict.dict("m")?.int("ut_metadata") ?: 0
        val pexId = dict.dict("m")?.int("ut_pex") ?: 0
        if (id !in 0..255 || pexId !in 0..255) throw ProtocolError("an extension id out of range")
        peer.peerUtMetadataId = id.toInt()
        peer.peerUtPexId = pexId.toInt()
        val listenPort = dict.int("p")
        if (!peer.weInitiated && listenPort != null && listenPort in 1..65535) {
            val host = (peer.socket.remoteSocketAddress as? InetSocketAddress)?.address
            if (host != null) peer.listenAddress = InetSocketAddress(host, listenPort.toInt())
        }

        val advertised = dict.int("metadata_size") ?: 0
        if (meta == null && peer.peerUtMetadataId != 0 && advertised > 0) {
            if (advertised > MAX_METADATA_SIZE) throw ProtocolError("metadata of $advertised bytes is too large")
            peer.metadataSize = advertised.toInt()
            requestMetadata()
        }
    }

    /**
     * Starts fetching metadata from another peer, unless enough were started a moment ago. So a few
     * peers are normally enough, and slow or silent ones never keep the rest from being asked.
     * Must be called with the lock held.
     */
    private fun requestMetadata() {
        if (meta != null || closed) return
        val now = System.nanoTime()
        var recent = peers.count { peer -> peer.metadata?.let { now - it.startedAt < METADATA_TURN_NANOS } == true }
        for (peer in peers) {
            if (recent >= METADATA_PEERS) return
            if (peer.metadata != null || peer.metadataSize == 0 || peer.peerUtMetadataId == 0) continue
            peer.metadata = MetadataDownload(peer.metadataSize)
            requestMetadataPiece(peer, 0)
            recent++
        }
    }

    private fun requestMetadataPiece(peer: PeerConnection, piece: Int) {
        val request = Bencode.encode(mapOf("msg_type" to 0, "piece" to piece))
        peer.send(PeerMessage.Extended(peer.peerUtMetadataId, request))
    }

    /** Must be called with the lock held. */
    private fun receiveMetadataMessage(peer: PeerConnection, payload: ByteArray) {
        val (value, end) = try {
            Bencode.decodePrefix(payload)
        } catch (_: BencodeError) {
            throw ProtocolError("a malformed metadata message")
        }
        val dict = value as? BDict ?: throw ProtocolError("a malformed metadata message")
        val piece = dict.int("piece") ?: throw ProtocolError("a metadata message has no piece")
        when (dict.int("msg_type")) {
            0L -> serveMetadata(peer, piece)
            1L -> {
                val download = peer.metadata ?: return
                if (piece != download.nextPiece.toLong()) throw ProtocolError("metadata piece $piece was not asked for")
                val expected = minOf(METADATA_PIECE_SIZE, download.size - download.buffered)
                if (payload.size - end != expected) throw ProtocolError("metadata piece $piece has the wrong size")
                download.add(payload.copyOfRange(end, payload.size))
                if (download.isComplete) {
                    finishMetadata(peer, download.toByteArray())
                    return
                }
                requestMetadataPiece(peer, download.nextPiece)
                if (peers.sumOf { it.metadata?.buffered?.toLong() ?: 0L } > MAX_METADATA_BUFFERED) {
                    peers.maxByOrNull { it.metadata?.buffered ?: 0 }?.let {
                        it.metadata = null
                        it.close()
                    }
                }
            }
            2L -> {}
        }
    }

    /** Must be called with the lock held. */
    private fun finishMetadata(peer: PeerConnection, buffer: ByteArray) {
        // The hash is the only thing that makes this data trustworthy, so it is checked first.
        if (!MessageDigest.isEqual(sha1(buffer), infoHash)) {
            peer.metadata = null
            if (++peer.strikes >= MAX_STRIKES) {
                peer.metadataSize = 0
                peer.close()
            }
            rejectedPieces.incrementAndGet()
            requestMetadata()
            return
        }
        for (other in peers) other.metadata = null
        val parsed = try {
            Metainfo.fromInfo(buffer, extraTrackers)
        } catch (e: InvalidTorrent) {
            // The hash matched, so this is the real metadata and no other peer has a better one.
            fail(e)
            return
        }
        tryInit(parsed)
    }

    /** Must be called with the lock held. */
    private fun serveMetadata(peer: PeerConnection, piece: Long) {
        if (peer.peerUtMetadataId == 0) return
        val raw = meta?.rawInfo
        val offset = piece * METADATA_PIECE_SIZE
        if (raw == null || piece < 0 || offset >= raw.size) {
            refuseMetadata(peer, piece)
            return
        }
        val from = offset.toInt()
        val data = raw.copyOfRange(from, minOf(from + METADATA_PIECE_SIZE, raw.size))
        val header = Bencode.encode(mapOf("msg_type" to 1, "piece" to piece, "total_size" to raw.size))
        if (!peer.sendMetadata(PeerMessage.Extended(peer.peerUtMetadataId, header + data))) refuseMetadata(peer, piece)
    }

    private fun refuseMetadata(peer: PeerConnection, piece: Long) {
        val reject = Bencode.encode(mapOf("msg_type" to 2, "piece" to piece))
        peer.send(PeerMessage.Extended(peer.peerUtMetadataId, reject))
    }

    /** Private torrents (BEP 27) only get peers from their trackers, so they never use PEX. */
    private fun pexAllowed(): Boolean = meta?.isPrivate != true

    private suspend fun pexLoop() {
        while (true) {
            delay(client.config.pexIntervalMillis)
            lock.withLock { sendPex() }
        }
    }

    /** Tells each peer which peers joined and left since the last message. Must be called with the lock held. */
    private fun sendPex() {
        if (!pexAllowed()) return
        val pieceCount = meta?.pieceCount ?: 0
        val known = LinkedHashMap<InetSocketAddress, PeerConnection>()
        for (peer in peers) peer.listenAddress?.let { known[it] = peer }
        for (peer in peers) {
            if (peer.peerUtPexId == 0) continue
            val current = known.filterValues { it !== peer }
            val added = current.keys.filter { it !in peer.pexAdvertised }.take(MAX_PEX_PEERS)
            val dropped = peer.pexAdvertised.filter { it !in current }.take(MAX_PEX_PEERS)
            if (added.isEmpty() && dropped.isEmpty()) continue
            val flags = added.map { address ->
                val other = current.getValue(address)
                var flag = 0
                if (other.weInitiated) flag = flag or PEX_FLAG_REACHABLE
                if (pieceCount > 0 && other.has.cardinality() == pieceCount) flag = flag or PEX_FLAG_SEED
                address to flag
            }
            val body = HashMap<String, Any>()
            for ((suffix, size) in listOf("" to 4, "6" to 16)) {
                val ours = flags.filter { it.first.address.address.size == size }
                val gone = dropped.filter { it.address.address.size == size }
                body["added$suffix"] = encodeCompact(ours.map { it.first })
                body["added$suffix.f"] = ByteArray(ours.size) { ours[it].second.toByte() }
                body["dropped$suffix"] = encodeCompact(gone)
            }
            peer.send(PeerMessage.Extended(peer.peerUtPexId, Bencode.encode(body)))
            peer.pexAdvertised.addAll(added)
            peer.pexAdvertised.removeAll(dropped.toSet())
        }
    }

    private fun encodeCompact(addresses: List<InetSocketAddress>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (address in addresses) {
            out.writeBytes(address.address.address)
            out.write(address.port ushr 8)
            out.write(address.port and 0xFF)
        }
        return out.toByteArray()
    }

    private fun decodeCompact(bytes: ByteArray?, addressSize: Int): List<InetSocketAddress> {
        if (bytes == null) return emptyList()
        val entry = addressSize + 2
        if (bytes.size % entry != 0) throw ProtocolError("a peer exchange list has an invalid length")
        return (bytes.indices step entry).mapNotNull { at ->
            val port = ((bytes[at + addressSize].toInt() and 0xFF) shl 8) or (bytes[at + addressSize + 1].toInt() and 0xFF)
            if (port == 0) null else InetSocketAddress(java.net.InetAddress.getByAddress(bytes.copyOfRange(at, at + addressSize)), port)
        }
    }

    /**
     * Connects to peers another peer told us about. Must be called with the lock held.
     *
     * The list comes from a stranger, so it gets the same treatment as a tracker's: private
     * addresses are refused, and only so many entries are taken from one message, so that a peer
     * cannot use this client to flood a victim with connections.
     */
    private fun receivePex(peer: PeerConnection, payload: ByteArray) {
        if (!pexAllowed()) return
        val now = System.nanoTime()
        // The extension allows one message a minute. Anything much faster is ignored.
        val minimumGap = client.config.pexIntervalMillis * 1_000_000 / 2
        if (peer.lastPexReceived != 0L && now - peer.lastPexReceived < minimumGap) return
        peer.lastPexReceived = now
        val dict = try {
            Bencode.decode(payload) as? BDict
        } catch (_: BencodeError) {
            null
        } ?: throw ProtocolError("a malformed peer exchange message")
        val added = decodeCompact(dict.bytes("added"), 4) + decodeCompact(dict.bytes("added6"), 16)
        for (address in added.take(MAX_PEX_PEERS)) {
            if (!client.config.allowPrivateAddresses && !AddressPolicy.isPublic(address.address)) continue
            if (peers.any { it.listenAddress == address }) continue
            pexLearned.incrementAndGet()
            connect(address)
        }
    }

    /** Announces to a tracker now, and connects to the peers it returns. */
    suspend fun announce(url: String, left: Long, event: String? = null): TrackerResponse {
        val response = TrackerClient.announce(
            url,
            TrackerRequest(infoHash, client.peerId, client.port, uploaded, downloaded, left, event),
            client.config.allowPrivateAddresses,
        )
        for (address in response.peers) connect(address)
        return response
    }

    /** Runs periodic announces to every tracker and to the DHT, until the client closes. */
    fun startDiscovery() {
        // A magnet link's own trackers are where its first peers come from, so they cannot wait for
        // the metadata. The metadata itself never names trackers.
        for (url in (meta?.trackers.orEmpty() + extraTrackers).distinct()) scope.launch { trackerLoop(url) }
        val node = client.dht ?: return
        scope.launch {
            var retry = DHT_FIRST_RETRY_MILLIS
            while (isActive) {
                // A private torrent (BEP 27) gets peers from its trackers only. A magnet link
                // cannot know whether it is private until the metadata arrives.
                if (meta?.isPrivate == true) break
                val found = node.getPeers(infoHash)
                for (peer in found.peers) {
                    if (client.config.allowPrivateAddresses || AddressPolicy.isPublic(peer.address)) connect(peer)
                }
                node.announce(infoHash, client.port, found)
                if (found.closest.isEmpty()) {
                    // The node has not joined the network yet.
                    delay(retry)
                    retry = minOf(retry * 2, DHT_INTERVAL_MILLIS)
                } else {
                    retry = DHT_FIRST_RETRY_MILLIS
                    delay(DHT_INTERVAL_MILLIS)
                }
            }
        }
    }

    /** Bytes still missing. Before a magnet link's metadata arrives, any amount but none will do. */
    private fun bytesLeft(): Long {
        val current = meta ?: return METADATA_PIECE_SIZE.toLong()
        var remaining = current.totalLength
        for (piece in 0 until current.pieceCount) {
            if (servable[piece]) remaining -= current.pieceSize(piece)
        }
        return remaining
    }

    private suspend fun trackerLoop(url: String) {
        // What is already on disk has to be known first, or a seeder would announce as a leecher.
        if (meta != null) metadataReady.await()
        var event: String? = "started"
        var completionSeen = isComplete
        while (true) {
            val wait = try {
                val interval = announce(url, bytesLeft(), event).intervalSeconds
                event = null
                interval
            } catch (_: java.io.IOException) {
                TRACKER_RETRY_SECONDS
            }
            val pause = wait.coerceIn(30, 3600) * 1000L
            if (completionSeen) {
                delay(pause)
            } else if (withTimeoutOrNull(pause) { completed.await() } != null) {
                // Told at once, so that the tracker counts a new seeder and leechers can find it.
                completionSeen = true
                if (event == null && downloaded > 0) event = "completed"
            }
        }
    }

    private fun shutDown() {
        closed = true
        client.remove(this)
        for (peer in peers) peer.close()
        store?.close()
        scope.cancel()
    }

    /**
     * Stops the torrent, and lets it be added again. Waiting calls end with a `CancellationException`
     * unless what they wait for has already happened.
     */
    override fun close() {
        completed.cancel()
        metadataReady.cancel()
        shutDown()
    }
}
