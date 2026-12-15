package org.pixelstream

import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket

class FrameHttpServerTest {
    private fun request(port: Int, path: String): String {
        Socket("127.0.0.1", port).use { socket ->
            socket.getOutputStream().write("GET $path HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
            socket.getOutputStream().flush()
            return socket.getInputStream().bufferedReader().readText()
        }
    }

    @Test fun authenticatedFrameHasRequiredHeadersAndAcceptsSequenceParameters() {
        val slot = LatestFrame().also { it.publish(byteArrayOf(1, 2, 3)) }
        val listener = ServerSocket(0, 10, java.net.InetAddress.getLoopbackAddress())
        val server = FrameHttpServer(slot, "secret", {}, {})
        server.start(listener)
        try {
            val response = request(listener.localPort, "/frame.jpg?token=secret&seq=9&sequence=11")
            assertTrue(response.startsWith("HTTP/1.1 200 OK"))
            assertTrue(response.contains("Content-Type: image/jpeg"))
            assertTrue(response.contains("Content-Length: 3"))
            assertTrue(response.contains("Cache-Control: no-store"))
            assertTrue(response.contains("X-Frame-Sequence: 1"))
        } finally { server.close() }
    }

    @Test fun rejectsMissingOrIncorrectSessionToken() {
        val listener = ServerSocket(0, 10, java.net.InetAddress.getLoopbackAddress())
        val server = FrameHttpServer(LatestFrame(), "secret", {}, {})
        server.start(listener)
        try {
            assertTrue(request(listener.localPort, "/frame.jpg").startsWith("HTTP/1.1 403"))
            assertTrue(request(listener.localPort, "/frame.jpg?token=wrong").startsWith("HTTP/1.1 403"))
        } finally { server.close() }
    }

    @Test fun reportsMissingFrameAndUnknownPath() {
        val listener = ServerSocket(0, 10, java.net.InetAddress.getLoopbackAddress())
        val server = FrameHttpServer(LatestFrame(), "secret", {}, {})
        server.start(listener)
        try {
            assertTrue(request(listener.localPort, "/frame.jpg?token=secret").startsWith("HTTP/1.1 503"))
            assertTrue(request(listener.localPort, "/other?token=secret").startsWith("HTTP/1.1 404"))
        } finally { server.close() }
    }
}
