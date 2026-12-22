package dev.omakasekim.rhizome

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Turns a host name into addresses. Tests swap it for one that rebinds. */
fun interface HostResolver {
    fun resolve(host: String): List<InetAddress>

    companion object {
        val SYSTEM = HostResolver { InetAddress.getAllByName(it).toList() }
    }
}

/**
 * How trackers are reached: one lookup, then connections to exactly the addresses it returned.
 *
 * Checking a host name and then handing the name to a library that looks it up again is a
 * time-of-check to time-of-use gap: a hostile DNS server can answer with a public address for the
 * check and with 127.0.0.1 for the connection (DNS rebinding). So the name is resolved here once,
 * every address is checked, and the connection goes to the checked address.
 */
class TrackerNet(val resolver: HostResolver = HostResolver.SYSTEM, val dialer: Dialer = Dialer.SYSTEM) {
    fun interface Dialer {
        fun dial(address: InetSocketAddress, timeoutMillis: Int): Socket

        companion object {
            val SYSTEM = Dialer { address, timeout ->
                val socket = Socket()
                try {
                    socket.connect(address, timeout)
                } catch (e: IOException) {
                    socket.close()
                    throw e
                }
                socket
            }
        }
    }

    /** Resolves [host] once and returns the first address, after checking all of them. */
    fun resolveChecked(host: String, allowPrivate: Boolean): InetAddress {
        val addresses = try {
            resolver.resolve(host)
        } catch (_: java.net.UnknownHostException) {
            throw TrackerError("cannot resolve tracker host $host")
        }
        if (addresses.isEmpty()) throw TrackerError("cannot resolve tracker host $host")
        if (!allowPrivate && addresses.any { !AddressPolicy.isPublic(it) }) {
            throw TrackerError("refusing to contact a tracker on a private address: $host")
        }
        return addresses[0]
    }

    companion object {
        val SYSTEM = TrackerNet()
    }
}

/**
 * A minimal HTTP/1.1 GET for tracker requests, over a socket to an address resolved in advance.
 *
 * `java.net.http.HttpClient` cannot be given an address, only a name it looks up itself, which is
 * what made rebinding possible. The Host header, TLS server name and certificate check all still
 * use the name from the URL. Redirects are never followed, and the body is capped.
 */
internal object TrackerHttp {
    const val CONNECT_TIMEOUT_MILLIS = 10_000
    const val READ_TIMEOUT_MILLIS = 15_000

    /** The whole exchange, so that a tracker dripping one byte at a time cannot hold a request. */
    const val TOTAL_TIMEOUT_MILLIS = 30_000L
    private const val MAX_LINE = 8 * 1024
    private const val MAX_HEADERS = 100

    class Response(val status: Int, val body: ByteArray, val tooLarge: Boolean)

    fun wrapTls(socket: Socket, host: String, port: Int): SSLSocket {
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val tls = factory.createSocket(socket, host, port, true) as SSLSocket
        val params = tls.sslParameters
        // Checks the certificate against the name in the URL, not against the address dialed.
        params.endpointIdentificationAlgorithm = "HTTPS"
        runCatching { SNIHostName(host) }.getOrNull()?.let { params.serverNames = listOf(it) }
        tls.sslParameters = params
        return tls
    }

    fun get(uri: URI, address: InetAddress, net: TrackerNet, maxBytes: Int): Response {
        val https = uri.scheme.equals("https", ignoreCase = true)
        val host = uri.host ?: throw IOException("no host")
        val port = if (uri.port == -1) (if (https) 443 else 80) else uri.port
        val deadline = System.nanoTime() + TOTAL_TIMEOUT_MILLIS * 1_000_000
        var socket = net.dialer.dial(InetSocketAddress(address, port), CONNECT_TIMEOUT_MILLIS)
        try {
            socket.soTimeout = READ_TIMEOUT_MILLIS
            if (https) {
                val tls = wrapTls(socket, host.removeSurrounding("[", "]"), port)
                socket = tls
                tls.startHandshake()
            }
            val path = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
            val hostHeader = if (uri.port == -1) host else "$host:${uri.port}"
            val head = "GET $path HTTP/1.1\r\n" +
                "Host: $hostHeader\r\n" +
                "User-Agent: Rhizome/$RHIZOME_VERSION\r\n" +
                "Accept: */*\r\n" +
                "Accept-Encoding: identity\r\n" +
                "Connection: close\r\n\r\n"
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.ISO_8859_1))
                flush()
            }
            val input = DeadlineInput(BufferedInputStream(socket.getInputStream()), deadline)
            var status: Int
            var headers: Map<String, String>
            do {
                val statusLine = readLine(input) ?: throw IOException("the connection closed before a response")
                val parts = statusLine.split(' ', limit = 3)
                if (parts.size < 2 || !parts[0].startsWith("HTTP/1.")) throw IOException("not an HTTP response")
                status = parts[1].toIntOrNull()?.takeIf { it in 100..999 } ?: throw IOException("invalid status")
                headers = readHeaders(input)
            } while (status in 100..199)
            if (status != 200) return Response(status, ByteArray(0), false)

            val out = ByteArrayOutputStream()
            val chunked = headers["transfer-encoding"]?.lowercase()?.contains("chunked") == true
            val length = headers["content-length"]?.trim()?.toLongOrNull()
            when {
                chunked -> {
                    while (true) {
                        val sizeLine = readLine(input) ?: throw IOException("a chunked body ended early")
                        val size = sizeLine.substringBefore(';').trim().toLongOrNull(16)
                            ?: throw IOException("invalid chunk size")
                        if (size < 0) throw IOException("invalid chunk size")
                        if (size == 0L) {
                            readHeaders(input)
                            break
                        }
                        if (out.size() + size > maxBytes) return Response(status, ByteArray(0), true)
                        copy(input, out, size)
                        readLine(input)
                    }
                }
                length != null -> {
                    if (length < 0) throw IOException("invalid content length")
                    if (length > maxBytes) return Response(status, ByteArray(0), true)
                    copy(input, out, length)
                }
                else -> {
                    val body = input.readNBytes(maxBytes + 1)
                    if (body.size > maxBytes) return Response(status, ByteArray(0), true)
                    out.write(body)
                }
            }
            return Response(status, out.toByteArray(), false)
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun copy(input: InputStream, out: ByteArrayOutputStream, count: Long) {
        val bytes = input.readNBytes(count.toInt())
        if (bytes.size.toLong() != count) throw IOException("the response body ended early")
        out.write(bytes)
    }

    private fun readHeaders(input: InputStream): Map<String, String> {
        val headers = HashMap<String, String>()
        repeat(MAX_HEADERS + 1) {
            val line = readLine(input) ?: throw IOException("the headers ended early")
            if (line.isEmpty()) return headers
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        throw IOException("too many response headers")
    }

    /** Reads a CRLF or LF terminated line, or null at a clean end of stream. */
    private fun readLine(input: InputStream): String? {
        val line = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (line.size() == 0) null else line.toString(Charsets.ISO_8859_1)
            if (b == '\n'.code) break
            if (line.size() >= MAX_LINE) throw IOException("a response line is too long")
            line.write(b)
        }
        return line.toString(Charsets.ISO_8859_1).removeSuffix("\r")
    }

    /** Fails a read once the overall deadline has passed. */
    private class DeadlineInput(private val inner: InputStream, private val deadline: Long) : InputStream() {
        private fun check() {
            if (System.nanoTime() > deadline) throw IOException("the tracker took too long to answer")
        }

        override fun read(): Int {
            check()
            return inner.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            check()
            return inner.read(b, off, len)
        }

        override fun close() = inner.close()
    }
}
