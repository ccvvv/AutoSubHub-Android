package com.ccvvv.autosubhubclient.runtime

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocketFactory
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualityDnsPreflightSocksSocketTest {
    private fun deadline(ms: Long) =
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)

    private fun readFully(socket: Socket, size: Int): ByteArray {
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val count = socket.getInputStream().read(bytes, offset, size - offset)
            if (count < 0) throw IOException("EOF waiting for $size bytes")
            offset += count
        }
        return bytes
    }

    private fun withSocksServer(
        server: (Socket) -> Unit,
        client: (Socket) -> Unit
    ) {
        ServerSocket(0).use { listener ->
            val serverThread = Thread {
                listener.accept().use(server)
            }.apply { isDaemon = true; start() }
            Socket("127.0.0.1", listener.localPort).use(client)
            serverThread.join(2200)
            assertTrue("SOCKS test server did not exit", !serverThread.isAlive)
        }
    }

    private fun acceptGreetingAndRequest(socket: Socket) {
        assertTrue(readFully(socket, 3).contentEquals(byteArrayOf(5, 1, 0)))
        socket.getOutputStream().write(byteArrayOf(5, 0))
        socket.getOutputStream().flush()
        assertEquals(10, readFully(socket, 10).size)
    }

    @Test fun greetingTimeoutHasNegotiationStage() {
        withSocksServer(
            server = { Thread.sleep(950) },
            client = { socket ->
                try {
                    NetworkQualityDnsPreflight.establishSocks5Tunnel(socket, deadline(2500))
                    throw AssertionError("greeting timeout unexpectedly succeeded")
                } catch (expected: NetworkQualityDnsPreflight.Socks5ConnectFailure) {
                    assertEquals(NetworkQualityDnsFailureStage.SOCKS_NEGOTIATION, expected.failureStage)
                    assertTrue(expected.cause is SocketTimeoutException)
                }
            }
        )
    }

    @Test fun connectRequestWriteFailureHasDedicatedStage() {
        withSocksServer(
            server = { socket ->
                assertTrue(readFully(socket, 3).contentEquals(byteArrayOf(5, 1, 0)))
                socket.getOutputStream().write(byteArrayOf(5, 0))
                socket.getOutputStream().flush()
                socket.getInputStream().read() // The injected client write failure closes the stream.
            },
            client = { connected ->
                val faulting = FailSecondWriteSocket(connected)
                try {
                    NetworkQualityDnsPreflight.establishSocks5Tunnel(faulting, deadline(2000))
                    throw AssertionError("injected CONNECT write failure unexpectedly succeeded")
                } catch (expected: NetworkQualityDnsPreflight.Socks5ConnectFailure) {
                    assertEquals(NetworkQualityDnsFailureStage.SOCKS_CONNECT_REQUEST_WRITE, expected.failureStage)
                    assertTrue(expected.message.orEmpty().contains("injected CONNECT write failure"))
                } finally {
                    faulting.close()
                }
            }
        )
    }

    @Test fun connectResponseHeaderTimeoutHasDedicatedStage() {
        withSocksServer(
            server = { socket ->
                assertTrue(readFully(socket, 3).contentEquals(byteArrayOf(5, 1, 0)))
                socket.getOutputStream().write(byteArrayOf(5, 0))
                socket.getOutputStream().flush()
                readFully(socket, 10)
                Thread.sleep(1100)
            },
            client = { socket ->
                try {
                    NetworkQualityDnsPreflight.establishSocks5Tunnel(socket, deadline(2500))
                    throw AssertionError("CONNECT header timeout unexpectedly succeeded")
                } catch (expected: NetworkQualityDnsPreflight.Socks5ConnectFailure) {
                    assertEquals(NetworkQualityDnsFailureStage.SOCKS_CONNECT_RESPONSE_HEADER, expected.failureStage)
                    assertTrue(expected.cause is SocketTimeoutException)
                }
            }
        )
    }

    @Test fun incompleteConnectResponseAddressHasDedicatedStage() {
        withSocksServer(
            server = { socket ->
                acceptGreetingAndRequest(socket)
                socket.getOutputStream().write(byteArrayOf(5, 0, 0, 1, 10, 20))
                socket.getOutputStream().flush()
            },
            client = { socket ->
                try {
                    NetworkQualityDnsPreflight.establishSocks5Tunnel(socket, deadline(2000))
                    throw AssertionError("truncated CONNECT address unexpectedly succeeded")
                } catch (expected: NetworkQualityDnsPreflight.Socks5ConnectFailure) {
                    assertEquals(NetworkQualityDnsFailureStage.SOCKS_CONNECT_RESPONSE_ADDRESS, expected.failureStage)
                    assertEquals(0, expected.responseStatus)
                }
            }
        )
    }

    @Test fun explicitSocksRefusalPreservesRawReplyCode() {
        withSocksServer(
            server = { socket ->
                acceptGreetingAndRequest(socket)
                socket.getOutputStream().write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0))
                socket.getOutputStream().flush()
            },
            client = { socket ->
                try {
                    NetworkQualityDnsPreflight.establishSocks5Tunnel(socket, deadline(2000))
                    throw AssertionError("SOCKS refusal unexpectedly succeeded")
                } catch (expected: NetworkQualityDnsPreflight.Socks5ConnectFailure) {
                    assertEquals(NetworkQualityDnsFailureStage.SOCKS_CONNECT_RESPONSE_HEADER, expected.failureStage)
                    assertEquals(5, expected.responseStatus)
                    assertTrue(expected.message.orEmpty().contains("reply=5"))
                }
            }
        )
    }

    @Test fun totalDeadlineIsNotMisreportedAsRemoteTcpConnectTimeout() {
        withSocksServer(
            server = { Thread.sleep(350) },
            client = { socket ->
                try {
                    NetworkQualityDnsPreflight.establishSocks5Tunnel(socket, deadline(100))
                    throw AssertionError("total deadline unexpectedly succeeded")
                } catch (expected: NetworkQualityDnsPreflight.Socks5ConnectFailure) {
                    assertEquals(NetworkQualityDnsFailureStage.PREFLIGHT_DEADLINE, expected.failureStage)
                }
            }
        )
    }

    @Test fun tlsHandshakeTimeoutClosesSocketAndWorkerWithinBound() {
        val releaseServer = java.util.concurrent.CountDownLatch(1)
        ServerSocket(0).use { listener ->
            val serverThread = Thread {
                listener.accept().use { releaseServer.await(10, TimeUnit.SECONDS) }
            }.apply { isDaemon = true; start() }
            try {
                Socket("127.0.0.1", listener.localPort).use { raw ->
                    val tls = ((SSLSocketFactory.getDefault() as SSLSocketFactory)
                        .createSocket(raw, "localhost", listener.localPort, true) as javax.net.ssl.SSLSocket)
                    tls.soTimeout = 300
                    try {
                        NetworkQualityDnsPreflight.runSocketOperationWithDeadline(
                            tls, deadline(2000), deadline(2000), "test TLS handshake"
                        ) { tls.startHandshake() }
                        throw AssertionError("TLS handshake unexpectedly succeeded")
                    } catch (expected: Exception) {
                        val causes = generateSequence<Throwable>(expected) { it.cause }.take(10).toList()
                        assertTrue("Expected timeout, got: $expected; causes=$causes",
                            causes.any { it is SocketTimeoutException })
                        assertTrue("TLS socket must be closed after timeout", tls.isClosed)
                    } finally {
                        tls.close()
                    }
                }
            } finally {
                releaseServer.countDown()
                serverThread.join(1200)
                assertTrue("TLS test server did not exit", !serverThread.isAlive)
            }
        }
    }

    @Test fun expiredTotalDeadlineDoesNotStartHelperWorker() {
        val started = AtomicInteger(0)
        val expired = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(1)
        try {
            NetworkQualityDnsPreflight.runSocketOperationWithDeadline(
                Socket(), expired, expired, "already expired"
            ) { started.incrementAndGet() }
            throw AssertionError("expired deadline unexpectedly started")
        } catch (expected: SocketTimeoutException) {
            assertTrue(expected.message.orEmpty().contains("total preflight deadline"))
        }
        assertEquals(0, started.get())
    }

    @Test fun futureTaskCancellationClosesSocketAndConfirmsWorkerExit() {
        ServerSocket(0).use { listener ->
            val serverThread = Thread {
                listener.accept().use { Thread.sleep(550) }
            }.apply { isDaemon = true; start() }
            Socket("127.0.0.1", listener.localPort).use { socket ->
                val totalDeadline = deadline(120)
                val started = System.nanoTime()
                try {
                    NetworkQualityDnsPreflight.runSocketOperationWithDeadline(
                        socket, totalDeadline, totalDeadline, "blocked socket read"
                    ) { socket.getInputStream().read() }
                    throw AssertionError("blocked socket read unexpectedly succeeded")
                } catch (expected: SocketTimeoutException) {
                    assertTrue(expected.message.orEmpty().contains("helper thread exited"))
                    val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                    assertTrue("helper cleanup exceeded the total deadline: ${elapsed}ms", elapsed < 260L)
                }
            }
            serverThread.join(1200)
            assertTrue("cancellation test server did not exit", !serverThread.isAlive)
        }
    }

    private fun httpDnsJson(json: String): JSONObject {
        val body = json.toByteArray(Charsets.UTF_8)
        val response = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray() + body
        ServerSocket(0).use { listener ->
            val serverThread = Thread {
                listener.accept().use { socket ->
                    socket.getOutputStream().write(response)
                    socket.getOutputStream().flush()
                }
            }.apply { isDaemon = true; start() }
            Socket("127.0.0.1", listener.localPort).use { socket ->
                val bytes = NetworkQualityDnsPreflight.readHttpResponseBody(socket, deadline(1200))
                serverThread.join(1200)
                assertTrue(!serverThread.isAlive)
                return JSONObject(bytes.toString(Charsets.UTF_8))
            }
        }
    }

    @Test fun dnsNxdomainIsNotAcceptedAsAnAddress() {
        try {
            NetworkQualityDnsPreflight.parseDnsAnswer(httpDnsJson("{\"Status\":3,\"Answer\":[]}"))
            throw AssertionError("NXDOMAIN unexpectedly parsed as success")
        } catch (expected: NetworkQualityDnsPreflight.DnsAnswerException) {
            assertEquals(3, expected.dnsStatus)
        }
    }

    @Test fun validDnsARecordIsReturned() {
        val answer = NetworkQualityDnsPreflight.parseDnsAnswer(
            httpDnsJson("{\"Status\":0,\"Answer\":[{\"name\":\"example.test\",\"type\":1,\"data\":\"203.0.113.7\"}]}")
        )
        assertEquals(listOf("203.0.113.7"), answer.addresses)
    }

    @Test fun cnameFollowUpQueryResolvesToARecordAcrossSocketResponses() {
        val answers = mapOf(
            "alias.example.test" to "{\"Status\":0,\"Answer\":[{\"name\":\"alias.example.test\",\"type\":5,\"data\":\"edge.example.test.\"}]}",
            "edge.example.test" to "{\"Status\":0,\"Answer\":[{\"name\":\"edge.example.test\",\"type\":1,\"data\":\"198.51.100.9\"}]}"
        )
        val resolved = NetworkQualityDnsPreflight.resolveDnsChain("alias.example.test") { name ->
            httpDnsJson(answers.getValue(name))
        }
        assertEquals(listOf("198.51.100.9"), resolved)
    }

    private class FailSecondWriteSocket(private val delegate: Socket) : Socket() {
        private val writes = AtomicInteger(0)
        override fun getInputStream(): InputStream = delegate.getInputStream()
        override fun getOutputStream(): OutputStream {
            val output = delegate.getOutputStream()
            return object : OutputStream() {
                override fun write(value: Int) {
                    if (writes.incrementAndGet() == 2) throw IOException("injected CONNECT write failure")
                    output.write(value)
                }
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    if (writes.incrementAndGet() == 2) throw IOException("injected CONNECT write failure")
                    output.write(bytes, offset, length)
                }
                override fun flush() = output.flush()
            }
        }
        override fun setSoTimeout(timeout: Int) = delegate.setSoTimeout(timeout)
        override fun close() = delegate.close()
        override fun isClosed(): Boolean = delegate.isClosed
    }
}
