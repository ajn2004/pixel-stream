package org.pixelstream

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Small token-gated HTTP/1.0 server; each connection serves at most one request. */
class FrameHttpServer(
    private val latest: LatestFrame,
    private val token: String,
    private val onRequest: () -> Unit,
    private val onServed: (Int) -> Unit
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val workers = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null

    fun start(socket: ServerSocket) {
        check(running.compareAndSet(false, true))
        server = socket
        Thread({
            while (running.get()) try {
                val client = socket.accept()
                workers.execute { handle(client) }
            } catch (_: Exception) { if (running.get()) close() }
        }, "pixelstream-http").apply { isDaemon = true; start() }
    }

    private fun handle(socket: Socket) {
        socket.use { client ->
            try {
                client.soTimeout = 3000
                val input = BufferedInputStream(client.getInputStream())
                val line = input.readLineAscii() ?: return
                while (input.readLineAscii()?.isNotEmpty() == true) Unit
                val parts = line.split(' ')
                val target = parts.getOrNull(1) ?: ""
                val path = target.substringBefore('?')
                val params = target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
                    .associate { item ->
                        val pair = item.split('=', limit = 2)
                        URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair.getOrElse(1) { "" }, "UTF-8")
                    }
                if (parts.firstOrNull() != "GET" || path != "/frame.jpg") {
                    respond(client, 404, "text/plain", "Not found\n".toByteArray()); return
                }
                if (params["token"] != token) {
                    respond(client, 403, "text/plain", "Forbidden\n".toByteArray()); return
                }
                onRequest()
                val frame = latest.snapshot()
                val bytes = frame.jpeg
                if (bytes == null) {
                    respond(client, 503, "text/plain", "Frame not ready\n".toByteArray()); return
                }
                val out = BufferedOutputStream(client.getOutputStream())
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: ${bytes.size}\r\n" +
                    "Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\nPragma: no-cache\r\n" +
                    "X-Frame-Sequence: ${frame.sequence}\r\nConnection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII))
                out.write(bytes); out.flush()
                servedBytes.addAndGet(bytes.size.toLong())
                servedFrames.incrementAndGet()
                onServed(bytes.size)
            } catch (_: Exception) { /* peer disconnect */ }
        }
    }

    private fun respond(socket: Socket, status: Int, type: String, body: ByteArray) {
        val reason = when (status) { 403 -> "Forbidden"; 404 -> "Not Found"; else -> "Service Unavailable" }
        val out = BufferedOutputStream(socket.getOutputStream())
        out.write("HTTP/1.1 $status $reason\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(body); out.flush()
    }

    override fun close() {
        if (!running.getAndSet(false)) return
        try { server?.close() } catch (_: Exception) {}
        workers.shutdownNow()
    }

    private fun BufferedInputStream.readLineAscii(): String? {
        val line = ArrayList<Byte>()
        while (line.size < 8192) {
            val b = read()
            if (b < 0) return if (line.isEmpty()) null else String(line.toByteArray(), StandardCharsets.US_ASCII)
            if (b == 10) break
            if (b != 13) line.add(b.toByte())
        }
        return String(line.toByteArray(), StandardCharsets.US_ASCII)
    }

    companion object {
        /** Counters used in manual performance validation. */
        val servedBytes = AtomicLong()
        val servedFrames = AtomicLong()
    }
}
