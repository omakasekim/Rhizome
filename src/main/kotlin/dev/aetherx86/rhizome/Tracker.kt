package dev.omakasekim.rhizome

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.SecureRandom

class TrackerError(message: String) : IOException(message)

class TrackerRequest(
    val infoHash: ByteArray,
    val peerId: ByteArray,
    val port: Int,
    val uploaded: Long,
    val downloaded: Long,
    val left: Long,
    val event: String?,
)

class TrackerResponse(val intervalSeconds: Int, val peers: List<InetSocketAddress>)

/** Swarm counts reported by a tracker scrape (BEP 48 / BEP 15). */
data class TrackerScrape(val complete: Int, val downloaded: Int, val incomplete: Int)

/**
 * Decides whether an address taken from an untrusted file is safe to contact.
 *
 * A torrent chooses its own tracker URLs. Without this check, opening a malicious torrent would
 * make this machine send requests to services only it can reach, such as a router's admin page or
 * a cloud metadata endpoint. Peers and DHT nodes get the same treatment, because a malicious
 * tracker or node chooses those.
 */
object AddressPolicy {
    fun isPublic(address: InetAddress?): Boolean {
        if (address == null) return false
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) {
            return false
        }
        val bytes = address.address
        if (bytes.size == 4) {
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            // Carrier-grade NAT, benchmarking and reserved ranges, which Java does not classify.
            if (a == 0 || a >= 240 || (a == 100 && b in 64..127) || (a == 198 && b in 18..19)) return false
        } else {
            // Unique local IPv6 addresses (fc00::/7). Java turns IPv4 mapped into IPv6 into IPv4.
            if ((bytes[0].toInt() and 0xFE) == 0xFC) return false
            // Addresses that a NAT64 or 6to4 gateway forwards to the IPv4 address inside them.
            val head = java.nio.ByteBuffer.wrap(bytes)
            val embedded = when {
                head.getInt(0) == 0x0064FF9B && head.getInt(4) == 0 && head.getInt(8) == 0 -> 12
                head.getShort(0) == 0x2002.toShort() -> 2
                // NAT64 for local use (64:ff9b:1::/48), and the obsolete ::a.b.c.d.
                head.getInt(0) == 0x0064FF9B || (head.getLong(0) == 0L && head.getInt(8) == 0) -> return false
                else -> -1
            }
            if (embedded >= 0) return isPublic(InetAddress.getByAddress(bytes.copyOfRange(embedded, embedded + 4)))
        }
        return true
    }
}

object TrackerClient {
    private const val MAX_RESPONSE_BYTES = 1 shl 20
    private const val UDP_PROTOCOL_ID = 0x41727101980L
    private const val UDP_CONNECT = 0
    private const val UDP_ANNOUNCE = 1
    private const val UDP_SCRAPE = 2
    private const val UDP_ERROR = 3
    private const val MAX_SCRAPE_HASHES = 64
    private val random = SecureRandom()

    /**
     * Announces to [url]. Unless [allowPrivate] is set, the tracker must be on a public address,
     * and the peers it returns are filtered the same way, because a hostile tracker chooses them
     * and would otherwise aim this client's connections at loopback or LAN services.
     */
    suspend fun announce(url: String, request: TrackerRequest, allowPrivate: Boolean): TrackerResponse =
        announce(url, request, allowPrivateTracker = allowPrivate, allowPrivatePeers = allowPrivate)

    /** Tests reach a tracker on loopback while still checking the peer filter. */
    internal suspend fun announce(
        url: String,
        request: TrackerRequest,
        allowPrivateTracker: Boolean,
        allowPrivatePeers: Boolean,
        net: TrackerNet = TrackerNet.SYSTEM,
    ): TrackerResponse = dialable(announceUnfiltered(url, request, allowPrivateTracker, net), allowPrivatePeers)

    /** Drops peers on private, loopback, link-local and reserved addresses unless [allowPrivate]. */
    internal fun dialable(response: TrackerResponse, allowPrivate: Boolean): TrackerResponse =
        if (allowPrivate) {
            response
        } else {
            TrackerResponse(response.intervalSeconds, response.peers.filter { AddressPolicy.isPublic(it.address) })
        }

    private suspend fun announceUnfiltered(
        url: String,
        request: TrackerRequest,
        allowPrivate: Boolean,
        net: TrackerNet,
    ): TrackerResponse =
        withContext(Dispatchers.IO) {
            val uri = try {
                URI(url)
            } catch (e: java.net.URISyntaxException) {
                throw TrackerError("invalid tracker URL: $url")
            }
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https" && scheme != "udp") {
                throw TrackerError("unsupported tracker scheme: $scheme")
            }
            val host = uri.host ?: throw TrackerError("a tracker URL has no host: $url")
            val address = net.resolveChecked(host, allowPrivate)
            if (scheme == "udp") {
                val port = uri.port.takeIf { it in 1..65535 } ?: throw TrackerError("a UDP tracker needs a port")
                announceUdp(InetSocketAddress(address, port), request)
            } else {
                announceHttp(uri, address, net, request)
            }
        }

    /** Percent-encodes raw bytes, because hashes and peer ids are not text. */
    private fun encodeBytes(bytes: ByteArray): String = bytes.joinToString("") { "%%%02X".format(it) }

    private fun announceHttp(uri: URI, address: InetAddress, net: TrackerNet, request: TrackerRequest): TrackerResponse {
        val query = buildString {
            append("info_hash=").append(encodeBytes(request.infoHash))
            append("&peer_id=").append(encodeBytes(request.peerId))
            append("&port=").append(request.port)
            append("&uploaded=").append(request.uploaded)
            append("&downloaded=").append(request.downloaded)
            append("&left=").append(request.left)
            append("&compact=1")
            request.event?.let { append("&event=").append(URLEncoder.encode(it, Charsets.UTF_8)) }
        }
        val separator = if (uri.rawQuery == null) "?" else "&"
        val target = URI.create(uri.toASCIIString().substringBefore('#') + separator + query)
        val response = try {
            TrackerHttp.get(target, address, net, MAX_RESPONSE_BYTES)
        } catch (e: IOException) {
            throw TrackerError("the tracker request failed: ${e.message}")
        }
        if (response.status != 200) throw TrackerError("the tracker answered with status ${response.status}")
        if (response.tooLarge) throw TrackerError("the tracker response is too large")
        return parseHttpResponse(response.body)
    }

    internal fun parseHttpResponse(body: ByteArray): TrackerResponse {
        val dict = try {
            Bencode.decode(body) as? BDict
        } catch (e: BencodeError) {
            throw TrackerError("the tracker sent a malformed response: ${e.message}")
        } ?: throw TrackerError("the tracker response is not a dictionary")
        dict.text("failure reason")?.let { throw TrackerError("the tracker refused: $it") }
        val interval = dict.int("interval")?.coerceIn(1, 86_400)?.toInt() ?: 1800
        val peers = when (val value = dict["peers"]) {
            is BBytes -> parseCompactPeers(value.bytes)
            is BList -> value.items.mapNotNull { item ->
                val peer = item as? BDict ?: return@mapNotNull null
                val ip = peer.text("ip") ?: return@mapNotNull null
                val port = peer.int("port")?.takeIf { it in 1..65535 } ?: return@mapNotNull null
                // Only literal addresses. A hostname here would trigger a lookup chosen by the tracker.
                val address = parseIpLiteral(ip) ?: return@mapNotNull null
                InetSocketAddress(address, port.toInt())
            }
            else -> emptyList()
        }
        val ipv6 = dict.bytes("peers6")?.let { parseCompactPeers(it, 16) }.orEmpty()
        return TrackerResponse(interval, peers + ipv6)
    }

    private fun parseIpLiteral(text: String): InetAddress? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for ((i, part) in parts.withIndex()) {
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            bytes[i] = value.toByte()
        }
        return InetAddress.getByAddress(bytes)
    }

    /** Each peer is its address, 4 bytes for IPv4 (BEP 23) or 16 for IPv6 (BEP 7), and two of port. */
    fun parseCompactPeers(bytes: ByteArray, addressSize: Int = 4): List<InetSocketAddress> {
        require(addressSize == 4 || addressSize == 16) { "an address has 4 or 16 bytes, not $addressSize" }
        val entry = addressSize + 2
        if (bytes.size % entry != 0) throw TrackerError("a compact peer list has an invalid length")
        val out = ArrayList<InetSocketAddress>(bytes.size / entry)
        for (at in bytes.indices step entry) {
            val end = at + addressSize
            val port = ((bytes[end].toInt() and 0xFF) shl 8) or (bytes[end + 1].toInt() and 0xFF)
            if (port == 0) continue
            out.add(InetSocketAddress(InetAddress.getByAddress(bytes.copyOfRange(at, end)), port))
        }
        return out
    }

    private fun exchange(
        socket: DatagramSocket,
        target: InetSocketAddress,
        payload: ByteArray,
        transaction: Int,
    ): ByteBuffer {
        val buffer = ByteArray(65536)
        // Retries with a growing timeout, which BEP 15 calls for, kept short for interactive use.
        for (attempt in 0..2) {
            socket.soTimeout = 2_000 shl attempt
            socket.send(DatagramPacket(payload, payload.size, target))
            val deadline = System.nanoTime() + (2_000L shl attempt) * 1_000_000
            while (System.nanoTime() < deadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    break
                }
                // A reply must come from the tracker and carry our transaction id, which makes
                // spoofing one much harder.
                if (packet.socketAddress != target || packet.length < 8) continue
                val reply = ByteBuffer.wrap(buffer, 0, packet.length)
                val action = reply.getInt()
                if (reply.getInt() != transaction) continue
                if (action == UDP_ERROR) {
                    val message = String(buffer, 8, packet.length - 8, Charsets.UTF_8)
                    throw TrackerError("the tracker refused: $message")
                }
                reply.position(0)
                return reply
            }
        }
        throw TrackerError("the UDP tracker did not answer")
    }

    private fun announceUdp(target: InetSocketAddress, request: TrackerRequest): TrackerResponse {
        DatagramSocket().use { socket ->
            val connectTransaction = random.nextInt()
            val connect = ByteBuffer.allocate(16)
                .putLong(UDP_PROTOCOL_ID)
                .putInt(UDP_CONNECT)
                .putInt(connectTransaction)
                .array()
            val connected = exchange(socket, target, connect, connectTransaction)
            if (connected.remaining() < 16 || connected.getInt() != UDP_CONNECT) {
                throw TrackerError("the UDP tracker sent a malformed connect reply")
            }
            connected.getInt()
            val connectionId = connected.getLong()

            val transaction = random.nextInt()
            val event = when (request.event) {
                "completed" -> 1
                "started" -> 2
                "stopped" -> 3
                else -> 0
            }
            val announce = ByteBuffer.allocate(98)
                .putLong(connectionId)
                .putInt(UDP_ANNOUNCE)
                .putInt(transaction)
                .put(request.infoHash)
                .put(request.peerId)
                .putLong(request.downloaded)
                .putLong(request.left)
                .putLong(request.uploaded)
                .putInt(event)
                .putInt(0)
                .putInt(random.nextInt())
                .putInt(-1)
                .putShort(request.port.toShort())
                .array()
            val reply = exchange(socket, target, announce, transaction)
            if (reply.remaining() < 20 || reply.getInt() != UDP_ANNOUNCE) {
                throw TrackerError("the UDP tracker sent a malformed announce reply")
            }
            reply.getInt()
            val interval = reply.getInt().coerceIn(1, 86_400)
            reply.getInt()
            reply.getInt()
            val compact = ByteArray(reply.remaining())
            reply.get(compact)
            // A tracker reached over IPv6 lists IPv6 peers (BEP 15).
            val addressSize = if (target.address is Inet6Address) 16 else 4
            return TrackerResponse(interval, parseCompactPeers(compact, addressSize))
        }
    }

    /**
     * Derives the BEP 48 HTTP scrape URL from an announce URL by replacing a trailing `/announce`
     * path segment prefix with `/scrape`. Returns `null` when the tracker URL does not follow the
     * BEP 48 announce convention.
     */
    fun scrapeUrl(announceUrl: String): URI? {
        val uri = try {
            URI(announceUrl)
        } catch (_: java.net.URISyntaxException) {
            return null
        }
        val path = uri.rawPath ?: return null
        val slash = path.lastIndexOf('/')
        if (slash < 0) return null
        val tail = path.substring(slash + 1)
        if (!tail.startsWith("announce")) return null
        val replacedPath = path.substring(0, slash + 1) + "scrape" + tail.removePrefix("announce")
        // Put together as text, because the URI constructor would encode every '%' a second time.
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        val authority = uri.rawAuthority ?: return null
        return try {
            URI("${uri.scheme}://$authority$replacedPath$query")
        } catch (_: java.net.URISyntaxException) {
            null
        }
    }

    /**
     * Queries a tracker for swarm statistics (seeders, completed downloads, leechers) via BEP 48
     * (HTTP/HTTPS) or BEP 15 (UDP). Keys in the returned map are lowercase 40-char hex info hashes.
     */
    suspend fun scrape(
        url: String,
        infoHashes: List<ByteArray>,
        allowPrivate: Boolean,
    ): Map<String, TrackerScrape> = scrape(url, infoHashes, allowPrivate, TrackerNet.SYSTEM)

    internal suspend fun scrape(
        url: String,
        infoHashes: List<ByteArray>,
        allowPrivate: Boolean,
        net: TrackerNet,
    ): Map<String, TrackerScrape> = withContext(Dispatchers.IO) {
        if (infoHashes.isEmpty() || infoHashes.size > MAX_SCRAPE_HASHES) {
            throw TrackerError("scrape expects between 1 and $MAX_SCRAPE_HASHES info hashes")
        }
        for (hash in infoHashes) {
            if (hash.size != 20) throw TrackerError("scrape info hash must be 20 bytes")
        }
        val uri = try {
            URI(url)
        } catch (_: java.net.URISyntaxException) {
            throw TrackerError("invalid tracker URL: $url")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https" && scheme != "udp") {
            throw TrackerError("unsupported tracker scheme: $scheme")
        }
        val host = uri.host ?: throw TrackerError("a tracker URL has no host: $url")
        val address = net.resolveChecked(host, allowPrivate)
        if (scheme == "udp") {
            val port = uri.port.takeIf { it in 1..65535 } ?: throw TrackerError("a UDP tracker needs a port")
            scrapeUdp(InetSocketAddress(address, port), infoHashes)
        } else {
            val scrapeUri = scrapeUrl(url)
                ?: throw TrackerError("tracker does not support BEP 48 scrape: $url")
            scrapeHttp(scrapeUri, address, net, infoHashes)
        }
    }

    private fun scrapeHttp(scrapeUri: URI, address: InetAddress, net: TrackerNet, infoHashes: List<ByteArray>): Map<String, TrackerScrape> {
        val query = infoHashes.joinToString("&") { "info_hash=${encodeBytes(it)}" }
        val separator = if (scrapeUri.rawQuery == null) "?" else "&"
        val target = URI.create(scrapeUri.toASCIIString().substringBefore('#') + separator + query)
        val response = try {
            TrackerHttp.get(target, address, net, MAX_RESPONSE_BYTES)
        } catch (e: IOException) {
            throw TrackerError("the scrape request failed: ${e.message}")
        }
        if (response.status != 200) throw TrackerError("the tracker answered scrape with status ${response.status}")
        if (response.tooLarge) throw TrackerError("the scrape response is too large")
        return parseHttpScrapeResponse(response.body)
    }

    internal fun parseHttpScrapeResponse(body: ByteArray): Map<String, TrackerScrape> {
        val dict = try {
            Bencode.decode(body) as? BDict
        } catch (e: BencodeError) {
            throw TrackerError("the tracker sent a malformed scrape response: ${e.message}")
        } ?: throw TrackerError("the scrape response is not a dictionary")
        dict.text("failure reason")?.let { throw TrackerError("the tracker refused scrape: $it") }
        val files = dict.dict("files") ?: throw TrackerError("the scrape response has no files dictionary")
        val out = LinkedHashMap<String, TrackerScrape>()
        for ((key, value) in files.entries) {
            val rawHash = key.toByteArray(Charsets.ISO_8859_1)
            if (rawHash.size != 20) continue
            val stats = value as? BDict ?: continue
            val complete = stats.int("complete")?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt() ?: 0
            val downloaded = stats.int("downloaded")?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt() ?: 0
            val incomplete = stats.int("incomplete")?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt() ?: 0
            out[rawHash.toHex()] = TrackerScrape(complete, downloaded, incomplete)
        }
        return out
    }

    private fun scrapeUdp(target: InetSocketAddress, infoHashes: List<ByteArray>): Map<String, TrackerScrape> {
        DatagramSocket().use { socket ->
            val connectTransaction = random.nextInt()
            val connect = ByteBuffer.allocate(16)
                .putLong(UDP_PROTOCOL_ID)
                .putInt(UDP_CONNECT)
                .putInt(connectTransaction)
                .array()
            val connected = exchange(socket, target, connect, connectTransaction)
            if (connected.remaining() < 16 || connected.getInt() != UDP_CONNECT) {
                throw TrackerError("the UDP tracker sent a malformed connect reply")
            }
            connected.getInt()
            val connectionId = connected.getLong()

            val transaction = random.nextInt()
            val request = ByteBuffer.allocate(16 + infoHashes.size * 20)
                .putLong(connectionId)
                .putInt(UDP_SCRAPE)
                .putInt(transaction)
            for (hash in infoHashes) request.put(hash)

            val reply = exchange(socket, target, request.array(), transaction)
            if (reply.remaining() < 8 + infoHashes.size * 12 || reply.getInt() != UDP_SCRAPE) {
                throw TrackerError("the UDP tracker sent a malformed scrape reply")
            }
            reply.getInt()
            val out = LinkedHashMap<String, TrackerScrape>(infoHashes.size)
            for (hash in infoHashes) {
                val seeders = reply.getInt().coerceAtLeast(0)
                val completed = reply.getInt().coerceAtLeast(0)
                val leechers = reply.getInt().coerceAtLeast(0)
                out[hash.toHex()] = TrackerScrape(seeders, completed, leechers)
            }
            return out
        }
    }
}
