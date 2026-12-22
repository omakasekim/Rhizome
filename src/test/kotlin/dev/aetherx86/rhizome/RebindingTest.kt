package dev.omakasekim.rhizome

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SNIHostName
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * DNS rebinding: a tracker host that answers with a public address when it is checked and with a
 * private one when it is used. The client must resolve once and connect to exactly what it checked.
 */
class RebindingTest {
    private val loopback: InetAddress = InetAddress.getLoopbackAddress()
    private val public: InetAddress = InetAddress.getByName("8.8.8.8")
    private val closers = ArrayList<AutoCloseable>()
    private val request = TrackerRequest(ByteArray(20), ByteArray(20), 1, 0, 0, 0, null)

    @AfterTest
    fun cleanup() {
        for (c in closers.reversed()) runCatching { c.close() }
    }

    /** Answers [first] for the first lookup of [name] and [later] for every lookup after it. */
    private class RebindingResolver(
        val name: String,
        val first: List<InetAddress>,
        val later: List<InetAddress>,
    ) : HostResolver {
        val lookups = AtomicInteger()
        override fun resolve(host: String): List<InetAddress> {
            if (host != name) return InetAddress.getAllByName(host).toList()
            return if (lookups.getAndIncrement() == 0) first else later
        }
    }

    /** Records every TCP dial and refuses it, so that nothing leaves the machine. */
    private class RecordingDialer : TrackerNet.Dialer {
        val dialed = ArrayList<InetSocketAddress>()
        override fun dial(address: InetSocketAddress, timeoutMillis: Int): java.net.Socket {
            synchronized(dialed) { dialed.add(address) }
            throw IOException("test: no network")
        }
    }

    @Test
    fun aRebindingHttpTrackerIsDialedAtTheCheckedAddress() = runBlocking {
        val resolver = RebindingResolver("rebind.test", listOf(public), listOf(loopback))
        val dialer = RecordingDialer()
        val net = TrackerNet(resolver, dialer)
        assertFailsWith<TrackerError> {
            TrackerClient.announce("http://rebind.test:6969/announce", request, false, false, net)
        }
        assertEquals(1, resolver.lookups.get(), "the host must be resolved exactly once")
        assertEquals(listOf(InetSocketAddress(public, 6969)), dialer.dialed)

        val scrapeResolver = RebindingResolver("rebind.test", listOf(public), listOf(loopback))
        val scrapeDialer = RecordingDialer()
        assertFailsWith<TrackerError> {
            TrackerClient.scrape(
                "https://rebind.test/announce", listOf(ByteArray(20)), false, TrackerNet(scrapeResolver, scrapeDialer),
            )
        }
        assertEquals(1, scrapeResolver.lookups.get())
        assertEquals(listOf(InetSocketAddress(public, 443)), scrapeDialer.dialed)
    }

    @Test
    fun everyResolvedAddressIsChecked() = runBlocking {
        val resolver = RebindingResolver("mixed.test", listOf(public, loopback), listOf(public))
        val dialer = RecordingDialer()
        val error = assertFailsWith<TrackerError> {
            TrackerClient.announce("http://mixed.test/announce", request, false, false, TrackerNet(resolver, dialer))
        }
        assertTrue("private" in error.message!!, error.message)
        assertTrue(dialer.dialed.isEmpty(), "nothing may be dialed after a refusal")
        val udpError = assertFailsWith<TrackerError> {
            val fresh = RebindingResolver("mixed.test", listOf(public, loopback), listOf(public))
            TrackerClient.announce("udp://mixed.test:6969", request, false, false, TrackerNet(fresh, dialer))
        }
        assertTrue("private" in udpError.message!!, udpError.message)
    }

    @Test
    fun theHttpRequestKeepsTheHostNameWhileUsingTheResolvedAddress() = runBlocking {
        var host: String? = null
        val server = HttpServer.create(InetSocketAddress(loopback, 0), 0)
        server.createContext("/announce") { exchange ->
            host = exchange.requestHeaders.getFirst("Host")
            val body = Bencode.encode(mapOf("interval" to 77, "peers" to ByteArray(0)))
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        closers.add(AutoCloseable { server.stop(0) })
        val port = server.address.port
        // A second lookup would point at TEST-NET-3, where nothing answers.
        val resolver = RebindingResolver("tracker.rebind.test", listOf(loopback), listOf(InetAddress.getByName("203.0.113.9")))
        val net = TrackerNet(resolver, TrackerNet.Dialer.SYSTEM)
        val response = TrackerClient.announce("http://tracker.rebind.test:$port/announce", request, true, true, net)
        assertEquals(77, response.intervalSeconds)
        assertEquals("tracker.rebind.test:$port", host)
        assertEquals(1, resolver.lookups.get())
    }

    @Test
    fun chunkedTrackerResponsesAreRead() = runBlocking {
        val server = HttpServer.create(InetSocketAddress(loopback, 0), 0)
        server.createContext("/announce") { exchange ->
            val body = Bencode.encode(mapOf("interval" to 91, "peers" to ByteArray(6) { if (it == 0) 1 else 2 }))
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { out -> body.forEach { out.write(it.toInt()); out.flush() } }
        }
        server.start()
        closers.add(AutoCloseable { server.stop(0) })
        val url = "http://${loopback.hostAddress}:${server.address.port}/announce"
        val response = TrackerClient.announce(url, request, true, true)
        assertEquals(91, response.intervalSeconds)
        assertEquals("1.2.2.2", response.peers.single().address.hostAddress)
    }

    @Test
    fun aRebindingUdpTrackerIsContactedAtTheCheckedAddress() = runBlocking {
        val socket = DatagramSocket(0, loopback)
        closers.add(socket)
        val worker = thread(isDaemon = true) {
            val buffer = ByteArray(2048)
            runCatching {
                repeat(2) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val input = ByteBuffer.wrap(buffer, 0, packet.length)
                    val reply = if (packet.length == 16) {
                        input.getLong()
                        input.getInt()
                        ByteBuffer.allocate(16).putInt(0).putInt(input.getInt()).putLong(42).array()
                    } else {
                        input.getLong()
                        input.getInt()
                        ByteBuffer.allocate(20).putInt(1).putInt(input.getInt()).putInt(55).putInt(0).putInt(0).array()
                    }
                    socket.send(DatagramPacket(reply, reply.size, packet.socketAddress))
                }
            }
        }
        val resolver = RebindingResolver("udp.rebind.test", listOf(loopback), listOf(InetAddress.getByName("203.0.113.9")))
        val net = TrackerNet(resolver, RecordingDialer())
        val response = TrackerClient.announce("udp://udp.rebind.test:${socket.localPort}", request, true, true, net)
        assertEquals(55, response.intervalSeconds)
        assertEquals(1, resolver.lookups.get())
        worker.join(5_000)
    }

    @Test
    fun tlsUsesTheHostNameForSniAndCertificateChecks() {
        ServerSocket(0, 1, loopback).use { server ->
            val plain = java.net.Socket(loopback, server.localPort)
            server.accept().use {
                val tls = TrackerHttp.wrapTls(plain, "tracker.example", server.localPort)
                tls.use {
                    val params = it.sslParameters
                    assertEquals("HTTPS", params.endpointIdentificationAlgorithm)
                    assertEquals(listOf(SNIHostName("tracker.example")), params.serverNames)
                }
            }
        }
    }
}
