package org.pixelstream

import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * PixelStream v1, newline-delimited JSON over TCP. A single connection is
 * retained for the session. Session URLs only travel after the Roku approves.
 */
class ReceiverControl private constructor() {
    interface Listener {
        fun onStatus(status: String)
        fun onApproved()
        fun onReceiverStopped()
        fun onFailure(reason: String)
    }

    private val io = Executors.newCachedThreadPool()
    private val lock = Any()
    private var socket: Socket? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private var sessionId: String? = null
    private val generation = AtomicInteger()

    fun connect(receiver: Receiver, callback: Listener) {
        cancel()
        val attempt = generation.get()
        if (isCurrent(attempt)) callback.onStatus("Connecting")
        var connected: Socket? = null
        io.execute {
            try {
                logInfo("control connect begin host=${receiver.host} port=${receiver.controlPort}")
                connected = Socket()
                if (!isCurrent(attempt)) return@execute
                connected!!.connect(InetSocketAddress(receiver.host, receiver.controlPort), CONNECT_TIMEOUT_MS)
                if (!isCurrent(attempt)) {
                    connected!!.close()
                    return@execute
                }
                connected!!.soTimeout = HANDSHAKE_TIMEOUT_MS
                val input = BufferedReader(InputStreamReader(connected!!.getInputStream(), Charsets.UTF_8))
                val output = BufferedWriter(OutputStreamWriter(connected!!.getOutputStream(), Charsets.UTF_8))
                output.write(JSONObject().put("v", PROTOCOL_VERSION).put("type", "HELLO")
                    .put("service", "pixelstream").put("probe", false).toString())
                output.write("\n")
                output.flush()
                val readyLine = input.readLine()?.take(MAX_LINE) ?: error("Receiver closed before readiness")
                val ready = JSONObject(readyLine)
                require(ready.optInt("v") == PROTOCOL_VERSION &&
                    ready.optString("type") == "READY" && ready.optString("service") == "pixelstream") {
                    "The selected Roku is not running a compatible PixelStream receiver"
                }
                logInfo("control readiness verified")
                connected!!.soTimeout = APPROVAL_TIMEOUT_MS
                synchronized(lock) {
                    if (!isCurrent(attempt)) error("Connection cancelled")
                    socket = connected
                    reader = input
                    writer = output
                    sessionId = UUID.randomUUID().toString()
                }
                callback.onStatus("Awaiting TV Approval")
                send(JSONObject().put("v", PROTOCOL_VERSION).put("type", "CONNECT")
                    .put("session", sessionId).put("client", "Android"))
                logInfo("control CONNECT sent; waiting for Roku approval")
                val responseLine = input.readLine()?.take(MAX_LINE)
                    ?: error("Receiver closed while awaiting approval")
                logInfo("control approval response received")
                val response = JSONObject(responseLine)
                val responseType = response.optString("type")
                val responseSessionMatches = response.optString("session") == sessionId
                logInfo("control approval response type=$responseType sessionMatch=$responseSessionMatches")
                require(response.optInt("v") == PROTOCOL_VERSION && responseSessionMatches) {
                    "Invalid control response"
                }
                logInfo("control approval response validation=accepted")
                when (responseType) {
                    "APPROVED" -> {
                        logInfo("control APPROVED validated; starting MediaProjection handoff")
                        connected!!.soTimeout = 0
                        if (isCurrent(attempt)) callback.onApproved()
                        listenForReceiver(connected!!, input, callback, attempt)
                    }
                    "DECLINED" -> error("Connection declined on the Roku")
                    "BUSY" -> error("Roku already has an active session")
                    else -> error("Unexpected response while awaiting Roku approval")
                }
            } catch (e: Exception) {
                logWarning("stage=connection_failed detail=${e.message?.take(120) ?: e.javaClass.simpleName}")
                closeConnection(connected)
                if (isCurrent(attempt)) callback.onFailure(e.message?.take(160) ?: "Connection failed")
            }
        }
    }

    fun sendStream(url: String) {
        require(url.length in 1..2048 && url.startsWith("http://") && url.contains("/frame.jpg?token="))
        send(JSONObject().put("v", PROTOCOL_VERSION).put("type", "STREAM")
            .put("session", sessionId).put("url", url))
        logInfo("control STREAM sent (URL redacted)")
    }

    val activeSessionId: String?
        get() = synchronized(lock) { sessionId }

    fun stop(reason: String = "Android stopped streaming", expectedSession: String? = null) {
        synchronized(lock) {
            if (expectedSession != null && sessionId != expectedSession) return
            stopLocked(reason)
        }
    }

    fun stopForSession(reason: String, expectedSession: String?) {
        synchronized(lock) {
            if (sessionId != expectedSession) return
            stopLocked(reason)
        }
    }

    private fun stopLocked(reason: String) {
        if (socket?.isConnected == true) {
            runCatching { send(JSONObject().put("v", PROTOCOL_VERSION).put("type", "STOP").put("session", sessionId)) }
            logInfo("control STOP sent reason=$reason")
        }
        generation.incrementAndGet()
        closeConnection()
    }

    fun cancel() {
        generation.incrementAndGet()
        closeConnection()
    }

    private fun listenForReceiver(socket: Socket, reader: BufferedReader, callback: Listener, attempt: Int) {
        var receiverStopped = false
        var failed = false
        try {
            while (true) {
                if (!isCurrent(attempt)) break
                val line = reader.readLine()?.take(MAX_LINE) ?: break
                val message = JSONObject(line)
                if (message.optInt("v") != PROTOCOL_VERSION || message.optString("session") != sessionId) continue
                when (message.optString("type")) {
                    "STARTED" -> if (isCurrent(attempt)) {
                        logInfo("stage=receiver_streaming")
                        callback.onStatus("Streaming")
                    }
                    "STOP" -> {
                        logInfo("receiver requested session stop")
                        logInfo("stage=receiver_stopped")
                        receiverStopped = true
                        if (isCurrent(attempt)) callback.onReceiverStopped()
                        break
                    }
                    "DECLINED", "ERROR" -> {
                        failed = true
                        if (isCurrent(attempt)) callback.onFailure(message.optString("reason", "Receiver rejected the stream"))
                        break
                    }
                }
            }
        } catch (e: Exception) {
            logInfo("control connection ended: ${e.javaClass.simpleName}")
        } finally {
            closeConnection(socket)
            if (isCurrent(attempt) && !receiverStopped && !failed) callback.onFailure("Receiver control connection lost")
        }
    }

    private fun send(message: JSONObject) {
        synchronized(lock) {
            val out = writer ?: error("Control connection is not active")
            val encoded = message.toString()
            require(encoded.length <= MAX_LINE)
            out.write(encoded)
            out.write("\n")
            out.flush()
        }
    }

    private fun closeConnection() {
        synchronized(lock) {
            runCatching { socket?.close() }
            socket = null
            reader = null
            writer = null
            sessionId = null
        }
    }

    private fun closeConnection(expected: Socket?) {
        synchronized(lock) {
            if (expected != null && socket !== expected) {
                runCatching { expected.close() }
                return
            }
            runCatching { socket?.close() }
            socket = null
            reader = null
            writer = null
            sessionId = null
        }
    }

    private fun isCurrent(attempt: Int) = generation.get() == attempt

    private fun logInfo(message: String) {
        try { android.util.Log.i(TAG, message) } catch (_: RuntimeException) {}
    }

    private fun logWarning(message: String) {
        try { android.util.Log.w(TAG, message) } catch (_: RuntimeException) {}
    }

    companion object {
        private const val TAG = "PixelStreamControl"
        private const val PROTOCOL_VERSION = 1
        private const val MAX_LINE = 4096
        private const val CONNECT_TIMEOUT_MS = 3000
        private const val HANDSHAKE_TIMEOUT_MS = 2500
        private const val APPROVAL_TIMEOUT_MS = 120_000
        val instance = ReceiverControl()

        fun probe(receiver: Receiver): Boolean = try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(receiver.host, receiver.controlPort), 700)
                socket.soTimeout = 700
                val output = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
                output.write(JSONObject().put("v", PROTOCOL_VERSION).put("type", "HELLO")
                    .put("service", "pixelstream").put("probe", true).toString())
                output.write("\n")
                output.flush()
                val line = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                    .readLine()?.take(MAX_LINE) ?: return false
                val response = JSONObject(line)
                response.optInt("v") == PROTOCOL_VERSION &&
                    response.optString("type") == "READY" &&
                    response.optString("service") == "pixelstream"
            }
        } catch (_: Exception) { false }
    }
}
