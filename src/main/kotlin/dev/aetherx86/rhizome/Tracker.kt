package dev.omakasekim.rhizome

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.time.Duration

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
            // Unique local IPv6 addresses (fc00::/7), and IPv4 mapped into IPv6 is checked above.
            if ((bytes[0].toInt() and 0xFE) == 0xFC) return false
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

    // Redirects stay off, since one could point a checked public URL at a private address.
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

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
    ): TrackerResponse = dialable(announceUnfiltered(url, request, allowPrivateTracker), allowPrivatePeers)

    /** Drops peers on private, loopback, link-local and reserved addresses unless [allowPrivate]. */
    internal fun dialable(response: TrackerResponse, allowPrivate: Boolean): TrackerResponse =
        if (allowPrivate) {
            response
        } else {
            TrackerResponse(response.intervalSeconds, response.peers.filter { AddressPolicy.isPublic(it.address) })
        }

    private suspend fun announceUnfiltered(url: String, request: TrackerRequest, allowPrivate: Boolean): TrackerResponse =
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
            val addresses = try {
                InetAddress.getAllByName(host)
            } catch (e: java.net.UnknownHostException) {
                throw TrackerError("cannot resolve tracker host $host")
            }
            if (!allowPrivate && addresses.any { !AddressPolicy.isPublic(it) }) {
                throw TrackerError("refusing to contact a tracker on a private address: $host")
            }
            if (scheme == "udp") {
                val port = uri.port.takeIf { it in 1..65535 } ?: throw TrackerError("a UDP tracker needs a port")
                announceUdp(InetSocketAddress(addresses[0], port), request)
            } else {
                announceHttp(uri, request)
            }
        }

    /** Percent-encodes raw bytes, because hashes and peer ids are not text. */
    private fun encodeBytes(bytes: ByteArray): String = bytes.joinToString("") { "%%%02X".format(it) }

    private fun announceHttp(uri: URI, request: TrackerRequest): TrackerResponse {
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
        val target = URI.create(uri.toString() + separator + query)
        val response = try {
            http.send(
                HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(15)).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream(),
            )
        } catch (e: IOException) {
            throw TrackerError("the tracker request failed: ${e.message}")
        }
        if (response.statusCode() != 200) {
            response.body().close()
            throw TrackerError("the tracker answered with status ${response.statusCode()}")
        }
        val body = response.body().use { it.readNBytes(MAX_RESPONSE_BYTES + 1) }
        if (body.size > MAX_RESPONSE_BYTES) throw TrackerError("the tracker response is too large")
        return parseHttpResponse(body)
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
        return TrackerResponse(interval, peers)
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

    /** Each peer is four bytes of IPv4 address and two of port. */
    fun parseCompactPeers(bytes: ByteArray): List<InetSocketAddress> {
        if (bytes.size % 6 != 0) throw TrackerError("a compact peer list has an invalid length")
        val out = ArrayList<InetSocketAddress>(bytes.size / 6)
        for (at in bytes.indices step 6) {
            val port = ((bytes[at + 4].toInt() and 0xFF) shl 8) or (bytes[at + 5].toInt() and 0xFF)
            if (port == 0) continue
            out.add(InetSocketAddress(Inet4Address.getByAddress(bytes.copyOfRange(at, at + 4)), port))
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
            return TrackerResponse(interval, parseCompactPeers(compact))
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
        return URI(uri.scheme, uri.rawAuthority, replacedPath, uri.rawQuery, uri.rawFragment)
    }

    /**
     * Queries a tracker for swarm statistics (seeders, completed downloads, leechers) via BEP 48
     * (HTTP/HTTPS) or BEP 15 (UDP). Keys in the returned map are lowercase 40-char hex info hashes.
     */
    suspend fun scrape(
        url: String,
        infoHashes: List<ByteArray>,
        allowPrivate: Boolean,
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
        val addresses = try {
            InetAddress.getAllByName(host)
        } catch (_: java.net.UnknownHostException) {
            throw TrackerError("cannot resolve tracker host $host")
        }
        if (!allowPrivate && addresses.any { !AddressPolicy.isPublic(it) }) {
            throw TrackerError("refusing to contact a tracker on a private address: $host")
        }
        if (scheme == "udp") {
            val port = uri.port.takeIf { it in 1..65535 } ?: throw TrackerError("a UDP tracker needs a port")
            scrapeUdp(InetSocketAddress(addresses[0], port), infoHashes)
        } else {
            val scrapeUri = scrapeUrl(url)
                ?: throw TrackerError("tracker does not support BEP 48 scrape: $url")
            scrapeHttp(scrapeUri, infoHashes)
        }
    }

    private fun scrapeHttp(scrapeUri: URI, infoHashes: List<ByteArray>): Map<String, TrackerScrape> {
        val query = infoHashes.joinToString("&") { "info_hash=${encodeBytes(it)}" }
        val separator = if (scrapeUri.rawQuery == null) "?" else "&"
        val target = URI.create(scrapeUri.toString() + separator + query)
        val response = try {
            http.send(
                HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(15)).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream(),
            )
        } catch (e: IOException) {
            throw TrackerError("the scrape request failed: ${e.message}")
        }
        if (response.statusCode() != 200) {
            response.body().close()
            throw TrackerError("the tracker answered scrape with status ${response.statusCode()}")
        }
        val body = response.body().use { it.readNBytes(MAX_RESPONSE_BYTES + 1) }
        if (body.size > MAX_RESPONSE_BYTES) throw TrackerError("the scrape response is too large")
        return parseHttpScrapeResponse(body)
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
