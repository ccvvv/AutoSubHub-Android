package com.ccvvv.autosubhubclient.runtime

import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkQualityDnsPreflightHttpSocketTest {
    private fun withServer(response: (Socket) -> Unit, client: (Socket) -> Unit) {
        ServerSocket(0).use { server ->
            val worker = Thread {
                server.accept().use { socket -> response(socket) }
            }.apply { isDaemon = true; start() }
            Socket("127.0.0.1", server.localPort).use(client)
            worker.join(2500)
            assertTrue("local HTTP test server did not exit", !worker.isAlive)
        }
    }

    private fun deadline(ms: Long = 1200) =
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)

    @Test fun contentLengthCompletesWithoutWaitingForEof() {
        val body = "{\"Status\":0,\"Answer\":[]}"
        val response = "HTTP/1.1 200 OK\r\nContent-Length: ${body.toByteArray().size}\r\n\r\n$body"
        withServer(
            response = { socket ->
                socket.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                socket.getOutputStream().flush()
                Thread.sleep(700) // Keep connection open after the complete body.
            },
            client = { socket ->
                val started = System.nanoTime()
                val bytes = NetworkQualityDnsPreflight.readHttpResponseBody(socket, deadline())
                assertEquals(body, bytes.toString(Charsets.UTF_8))
                assertTrue("reader waited for EOF", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 500)
            }
        )
    }

    @Test fun chunkedResponseConsumesTerminalChunkAndTrailers() {
        val body = "{\"Status\":0,\"Answer\":[]}"
        val response = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" +
            body.toByteArray(Charsets.UTF_8).size.toString(16) + "\r\n$body\r\n0\r\nX-Test: done\r\n\r\n"
        withServer(
            response = { it.getOutputStream().apply { write(response.toByteArray()); flush() } },
            client = { socket ->
                val bytes = NetworkQualityDnsPreflight.readHttpResponseBody(socket, deadline())
                assertEquals("{\"Status\":0,\"Answer\":[]}", bytes.toString(Charsets.UTF_8))
            }
        )
    }

    @Test fun incompleteChunkedBodyFails() {
        val response = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nab"
        withServer(
            response = { it.getOutputStream().apply { write(response.toByteArray()); flush() } },
            client = { socket ->
                try {
                    NetworkQualityDnsPreflight.readHttpResponseBody(socket, deadline())
                    throw AssertionError("truncated chunk unexpectedly succeeded")
                } catch (expected: IOException) {
                    assertTrue(expected.message.orEmpty().contains("Incomplete HTTP body"))
                }
            }
        )
    }

    @Test fun expectedDnsMessageContentTypeIsEnforced() {
        val body = byteArrayOf(0, 1, 2, 3)
        val response = "HTTP/1.1 200 OK\\r\\nContent-Type: application/dns-message; charset=binary\\r\\nContent-Length: 4\\r\\n\\r\\n".toByteArray() + body
        withServer(
            response = { it.getOutputStream().apply { write(response); flush() } },
            client = { socket ->
                val bytes = NetworkQualityDnsPreflight.readHttpResponseBody(
                    socket, deadline(), expectedContentType = "application/dns-message"
                )
                assertTrue(bytes.contentEquals(body))
            }
        )
    }

    @Test fun unexpectedDnsMessageContentTypeIsRejected() {
        val body = "{}".toByteArray()
        val response = "HTTP/1.1 200 OK\\r\\nContent-Type: application/json\\r\\nContent-Length: 2\\r\\n\\r\\n".toByteArray() + body
        withServer(
            response = { it.getOutputStream().apply { write(response); flush() } },
            client = { socket ->
                try {
                    NetworkQualityDnsPreflight.readHttpResponseBody(
                        socket, deadline(), expectedContentType = "application/dns-message"
                    )
                    throw AssertionError("unexpected content type accepted")
                } catch (expected: IOException) {
                    assertTrue(expected.message.orEmpty().contains("Unexpected DoH Content-Type"))
                }
            }
        )
    }

    @Test fun non200StatusPreservesStatusCode() {
        val response = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\n\r\n"
        withServer(
            response = { it.getOutputStream().apply { write(response.toByteArray()); flush() } },
            client = { socket ->
                try {
                    NetworkQualityDnsPreflight.readHttpResponseBody(socket, deadline())
                    throw AssertionError("HTTP 503 unexpectedly succeeded")
                } catch (expected: NetworkQualityDnsPreflight.HttpStatusException) {
                    assertEquals(503, expected.statusCode)
                }
            }
        )
    }

    @Test fun responseHeaderReadHonorsAbsoluteDeadline() {
        withServer(
            response = { Thread.sleep(400) },
            client = { socket ->
                try {
                    NetworkQualityDnsPreflight.readHttpResponseBody(socket, deadline(100))
                    throw AssertionError("header timeout unexpectedly succeeded")
                } catch (expected: SocketTimeoutException) {
                    assertTrue(expected.message.orEmpty().contains("timed out"))
                }
            }
        )
    }

    @Test fun contentLengthBodyReadHonorsAbsoluteDeadline() {
        val response = "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nabc"
        withServer(
            response = { socket ->
                socket.getOutputStream().apply { write(response.toByteArray()); flush() }
                Thread.sleep(400)
            },
            client = { socket ->
                try {
                    NetworkQualityDnsPreflight.readHttpResponseBody(socket, deadline(100))
                    throw AssertionError("body timeout unexpectedly succeeded")
                } catch (expected: SocketTimeoutException) {
                    assertTrue(expected.message.orEmpty().contains("timed out"))
                }
            }
        )
    }

    @Test fun eofDelimitedBodyIsUsedOnlyWithoutFramingHeaders() {
        val body = "{\\\"Status\\\":0,\\\"Answer\\\":[]}"
        val response = "HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n$body"
        withServer(
            response = { it.getOutputStream().apply { write(response.toByteArray()); flush() } },
            client = { socket ->
                val bytes = NetworkQualityDnsPreflight.readHttpResponseBody(socket, deadline())
                assertEquals(body, bytes.toString(Charsets.UTF_8))
            }
        )
    }

    @Test fun malformedChunkTerminatorFails() {
        val body = "{\\\"Status\\\":0}"
        val response = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" +
            body.toByteArray().size.toString(16) + "\r\n${body}XX0\r\n\r\n"
        withServer(
            response = { it.getOutputStream().apply { write(response.toByteArray()); flush() } },
            client = { socket ->
                try {
                    NetworkQualityDnsPreflight.readHttpResponseBody(socket, deadline())
                    throw AssertionError("malformed chunk terminator unexpectedly succeeded")
                } catch (expected: IOException) {
                    assertTrue(expected.message.orEmpty().contains("Invalid HTTP chunk terminator"))
                }
            }
        )
    }

    @Test fun contentLengthBodyTruncationFailsInsteadOfReturningPartialData() {
        val response = "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nabc"
        withServer(
            response = { it.getOutputStream().apply { write(response.toByteArray()); flush() } },
            client = { socket ->
                try {
                    NetworkQualityDnsPreflight.readHttpResponseBody(socket, deadline())
                    throw AssertionError("truncated Content-Length body unexpectedly succeeded")
                } catch (expected: IOException) {
                    assertTrue(expected.message.orEmpty().contains("Incomplete HTTP body"))
                }
            }
        )
    }
}
