package org.pixelstream

import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * PixelStream v1, newline-delimited JSON over TCP. Reads and writes use
 * independent executors; all writes for all sessions are serialized.
 */
internal class ReceiverControl(
    private val writerExecutor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "pixelstream-control-writer")
    },
    private val startedTimeoutMs: Long = STARTED_TIMEOUT_MS,
) {
    interface Listener {
        fun onStatus(status: String)
        fun onApproved()
        fun onReceiverStopped()
        fun onFailure(reason: String)
    }

    private val readerExecutor = Executors.newCachedThreadPool()
    private val timeoutExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "pixelstream-control-timeouts")
    }
    private val lock = Any()
    private var socket: Socket? = null
    private var writer: BufferedWriter? = null
    private var sessionId: String? = null
    private var sessionListener: Listener? = null
    private var streamInFlight = false
    private var streamSent = false
    private var streamCompletion: ((Result<Unit>) -> Unit)? = null
    private var startedTimeout: ScheduledFuture<*>? = null
    private val generation = AtomicInteger()

    fun connect(receiver: Receiver, callback: Listener) {
        val begin = synchronized(lock) {
            val invalidated = invalidateLocked()
            generation.get() to invalidated
        }
        finishCancellation(begin.second)
        val attempt = begin.first
        callback.onStatus("Connecting")
        readerExecutor.execute {
            var connected: Socket? = null
            try {
                logInfo("control connect begin host=${receiver.host} port=${receiver.controlPort}")
                connected = Socket()
                connected.connect(InetSocketAddress(receiver.host, receiver.controlPort), CONNECT_TIMEOUT_MS)
                if (!isCurrent(attempt)) {
                    connected.close()
                    return@execute
                }
                connected.soTimeout = HANDSHAKE_TIMEOUT_MS
                val input = BufferedReader(InputStreamReader(connected.getInputStream(), Charsets.UTF_8))
                val output = BufferedWriter(OutputStreamWriter(connected.getOutputStream(), Charsets.UTF_8))
                writeAwait(output, helloMessage())
                val readyLine = input.readLine()?.take(MAX_LINE) ?: error("Receiver closed before readiness")
                val ready = JSONObject(readyLine)
                require(ready.optInt("v") == PROTOCOL_VERSION &&
                    ready.optString("type") == "READY" && ready.optString("service") == "pixelstream") {
                    "The selected Roku is not running a compatible PixelStream receiver"
                }
                logInfo("control readiness verified")
                connected.soTimeout = APPROVAL_TIMEOUT_MS
                val session = UUID.randomUUID().toString()
                synchronized(lock) {
                    if (!isCurrent(attempt)) error("Connection cancelled")
                    socket = connected
                    writer = output
                    sessionId = session
                    sessionListener = callback
                    streamInFlight = false
                    streamSent = false
                }
                callback.onStatus("Awaiting TV Approval")
                writeAwait(output, connectMessage(session))
                logInfo("control CONNECT sent; waiting for Roku approval")
                val responseLine = input.readLine()?.take(MAX_LINE)
                    ?: error("Receiver closed while awaiting approval")
                logInfo("control approval response received")
                val response = JSONObject(responseLine)
                val responseType = response.optString("type")
                val responseSessionMatches = response.optString("session") == session
                logInfo("control approval response type=$responseType sessionMatch=$responseSessionMatches")
                require(response.optInt("v") == PROTOCOL_VERSION && responseSessionMatches) {
                    "Invalid control response"
                }
                logInfo("control approval response validation=accepted")
                when (responseType) {
                    "APPROVED" -> {
                        logInfo("control APPROVED validated; starting MediaProjection handoff")
                        connected.soTimeout = 0
                        if (isCurrent(attempt)) callback.onApproved()
                        listenForReceiver(connected, input, callback, attempt)
                    }
                    "DECLINED" -> error("Connection declined on the Roku")
                    "BUSY" -> error("Roku already has an active session")
                    else -> error("Unexpected response while awaiting Roku approval")
                }
            } catch (error: Exception) {
                if (isCurrent(attempt)) {
                    logWarning("stage=connection_failed exception=${error.javaClass.name}", error)
                    closeConnection(connected)
                    callback.onFailure(error.message?.take(160) ?: "Connection failed")
                } else {
                    connected?.let { runCatching { it.close() } }
                }
            }
        }
    }

    /**
     * Schedules one STREAM per active session. The callback completes only
     * after the Roku acknowledges the handoff with STARTED or it fails/times out.
     */
    fun sendStream(url: String, completion: (Result<Unit>) -> Unit): Boolean {
        require(url.length in 1..2048 && url.startsWith("http://") && url.contains("/frame.jpg?token="))
        val target = synchronized(lock) {
            val currentSocket = socket ?: return false
            val currentWriter = writer ?: return false
            val currentSession = sessionId ?: return false
            if (streamInFlight || streamSent) return false
            streamInFlight = true
            streamCompletion = completion
            StreamWrite(generation.get(), currentSocket, currentWriter, currentSession)
        }
        writerExecutor.execute {
            val stale = synchronized(lock) {
                !isCurrent(target.generation) || socket !== target.socket ||
                    writer !== target.writer || sessionId != target.session
            }
            if (stale) {
                completeStream(target, Result.failure(IllegalStateException("Session cancelled before STREAM handoff")))
                return@execute
            }
            try {
                writeLine(target.writer, streamMessage(target.session, url))
                val stillCurrent = synchronized(lock) {
                    if (!isCurrent(target.generation) || socket !== target.socket || sessionId != target.session) {
                        false
                    } else {
                        if (streamInFlight) {
                            streamSent = true
                            startedTimeout = timeoutExecutor.schedule(
                                { failSession(target, "Roku did not acknowledge STREAM with STARTED") },
                                startedTimeoutMs,
                                TimeUnit.MILLISECONDS,
                            )
                        }
                        true
                    }
                }
                if (stillCurrent) {
                    logInfo("control STREAM sent (URL redacted); waiting for STARTED")
                } else {
                    completeStream(target, Result.failure(IllegalStateException("Session cancelled during STREAM handoff")))
                }
            } catch (error: Exception) {
                logWarning("control STREAM write failed exception=${error.javaClass.name}", error)
                failSession(target, "STREAM handoff failed (${error.javaClass.simpleName})")
            }
        }
        return true
    }

    val activeSessionId: String?
        get() = synchronized(lock) { sessionId }

    fun stop(reason: String = "Android stopped streaming", expectedSession: String? = null) {
        val stopping = synchronized(lock) {
            if (expectedSession != null && sessionId != expectedSession) return
            invalidateLocked()
        }
        stopping.completion?.invoke(Result.failure(IllegalStateException("Session stopped")))
        if (stopping.stopping != null) {
            writerExecutor.execute {
                try {
                    if (!stopping.stopping.socket.isClosed) {
                        writeLine(stopping.stopping.writer, stopMessage(stopping.stopping.session))
                        logInfo("control STOP sent reason=$reason")
                    }
                } catch (error: Exception) {
                    logWarning("control STOP write failed exception=${error.javaClass.name}", error)
                } finally {
                    runCatching { stopping.stopping.socket.close() }
                }
            }
        }
    }

    fun stopForSession(reason: String, expectedSession: String?) {
        synchronized(lock) {
            if (sessionId != expectedSession) return
        }
        stop(reason, expectedSession)
    }

    /** Cancels pending writes and closes the socket to unblock the reader. */
    fun cancel() {
        val invalidated = synchronized(lock) { invalidateLocked() }
        finishCancellation(invalidated)
    }

    private fun finishCancellation(invalidated: InvalidatedSession) {
        invalidated.completion?.invoke(Result.failure(IllegalStateException("Session cancelled")))
        invalidated.stopping?.let { runCatching { it.socket.close() } }
    }

    private fun listenForReceiver(
        sessionSocket: Socket,
        input: BufferedReader,
        callback: Listener,
        attempt: Int,
    ) {
        var receiverStopped = false
        try {
            while (isCurrent(attempt)) {
                val line = input.readLine()?.take(MAX_LINE)
                if (line == null) {
                    failSession(attempt, sessionSocket, "Receiver control connection lost")
                    break
                }
                val message = JSONObject(line)
                val activeSession = synchronized(lock) { sessionId }
                if (message.optInt("v") != PROTOCOL_VERSION || message.optString("session") != activeSession) {
                    logWarning("control response rejected: version/session mismatch")
                    continue
                }
                when (message.optString("type")) {
                    "STARTED" -> {
                        val completion = synchronized(lock) {
                            if (!isCurrent(attempt) || socket !== sessionSocket) null
                            else {
                                startedTimeout?.cancel(false)
                                startedTimeout = null
                                streamSent = true
                                streamInFlight = false
                                streamCompletion.also { streamCompletion = null }
                            }
                        }
                        logInfo("stage=receiver_streaming")
                        completion?.invoke(Result.success(Unit))
                        if (isCurrent(attempt)) callback.onStatus("Streaming")
                    }
                    "STOP" -> {
                        logInfo("receiver requested session stop")
                        receiverStopped = true
                        if (isCurrent(attempt)) callback.onReceiverStopped()
                        break
                    }
                    "DECLINED", "ERROR" -> {
                        failSession(
                            attempt, sessionSocket,
                            message.optString("reason", "Receiver rejected the stream"),
                        )
                        break
                    }
                    else -> logWarning("unsupported receiver control response type=${message.optString("type")}")
                }
            }
        } catch (error: Exception) {
            if (isCurrent(attempt)) {
                failSession(attempt, sessionSocket, "Control connection failed (${error.javaClass.simpleName})", error)
            }
        } finally {
            closeConnection(sessionSocket)
            if (isCurrent(attempt) && !receiverStopped) callback.onFailure("Receiver control connection lost")
        }
    }

    private fun failSession(target: StreamWrite, reason: String, error: Exception? = null) {
        failSession(target.generation, target.socket, reason, error)
    }

    private fun failSession(attempt: Int, failedSocket: Socket, reason: String, error: Exception? = null) {
        val invalidated = synchronized(lock) {
            if (!isCurrent(attempt) || socket !== failedSocket) return
            invalidateLocked()
        }
        if (error != null) logWarning("stage=control_session_failed exception=${error.javaClass.name}", error)
        invalidated.completion?.invoke(Result.failure(IllegalStateException(reason, error)))
        invalidated.listener?.onFailure(reason)
        failedSocket.let { runCatching { it.close() } }
    }

    private fun completeStream(target: StreamWrite, result: Result<Unit>) {
        val callback = synchronized(lock) {
            if (!isCurrent(target.generation) || socket !== target.socket) return
            streamInFlight = false
            streamCompletion.also { streamCompletion = null }
        }
        callback?.invoke(result)
    }

    private fun writeAwait(output: BufferedWriter, message: JSONObject) {
        val future = writerExecutor.submit<Unit> { writeLine(output, message) }
        future.get(WRITER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun writeLine(output: BufferedWriter, message: JSONObject) {
        val encoded = message.toString()
        require(encoded.length <= MAX_LINE)
        output.write(encoded)
        output.write("\n")
        output.flush()
    }

    private fun invalidateLocked(): InvalidatedSession {
        generation.incrementAndGet()
        startedTimeout?.cancel(false)
        startedTimeout = null
        val previous = if (socket != null && writer != null && sessionId != null) {
            StoppingSession(socket!!, writer!!, sessionId!!)
        } else null
        val completion = streamCompletion
        val listener = sessionListener
        socket = null
        writer = null
        sessionId = null
        sessionListener = null
        streamInFlight = false
        streamSent = false
        streamCompletion = null
        return InvalidatedSession(previous, completion, listener)
    }

    private fun closeConnection(expected: Socket?) {
        synchronized(lock) {
            if (expected != null && socket !== expected) {
                runCatching { expected.close() }
                return
            }
            invalidateLocked()
        }
        expected?.let { runCatching { it.close() } }
    }

    private fun isCurrent(attempt: Int) = generation.get() == attempt

    private fun helloMessage() = JSONObject().put("v", PROTOCOL_VERSION).put("type", "HELLO")
        .put("service", "pixelstream").put("probe", false)

    private fun connectMessage(session: String) = JSONObject().put("v", PROTOCOL_VERSION)
        .put("type", "CONNECT").put("session", session).put("client", "Android")

    private fun streamMessage(session: String, url: String) = JSONObject().put("v", PROTOCOL_VERSION)
        .put("type", "STREAM").put("session", session).put("url", url)

    private fun stopMessage(session: String) = JSONObject().put("v", PROTOCOL_VERSION)
        .put("type", "STOP").put("session", session)

    private fun logInfo(message: String) {
        try { android.util.Log.i(TAG, message) } catch (_: RuntimeException) {}
    }

    private fun logWarning(message: String, error: Exception? = null) {
        try {
            if (error == null) android.util.Log.w(TAG, message)
            else android.util.Log.w(TAG, message, error)
        } catch (_: RuntimeException) {}
    }

    private data class StreamWrite(
        val generation: Int,
        val socket: Socket,
        val writer: BufferedWriter,
        val session: String,
    )

    private data class StoppingSession(val socket: Socket, val writer: BufferedWriter, val session: String)
    private data class InvalidatedSession(
        val stopping: StoppingSession?,
        val completion: ((Result<Unit>) -> Unit)?,
        val listener: Listener?,
    )

    companion object {
        private const val TAG = "PixelStreamControl"
        private const val PROTOCOL_VERSION = 1
        private const val MAX_LINE = 4096
        private const val CONNECT_TIMEOUT_MS = 3000
        private const val HANDSHAKE_TIMEOUT_MS = 2500
        private const val APPROVAL_TIMEOUT_MS = 120_000
        private const val WRITER_TIMEOUT_MS = 5000L
        private const val STARTED_TIMEOUT_MS = 20_000L
        val instance = ReceiverControl()

        fun probe(receiver: Receiver): Boolean = try {
            Socket().use { probeSocket ->
                probeSocket.connect(InetSocketAddress(receiver.host, receiver.controlPort), 700)
                probeSocket.soTimeout = 700
                val output = BufferedWriter(OutputStreamWriter(probeSocket.getOutputStream(), Charsets.UTF_8))
                val future = instance.writerExecutor.submit<Unit> {
                    instance.writeLine(output, JSONObject().put("v", PROTOCOL_VERSION).put("type", "HELLO")
                        .put("service", "pixelstream").put("probe", true))
                }
                future.get(1500, TimeUnit.MILLISECONDS)
                val line = BufferedReader(InputStreamReader(probeSocket.getInputStream(), Charsets.UTF_8))
                    .readLine()?.take(MAX_LINE) ?: return false
                val response = JSONObject(line)
                response.optInt("v") == PROTOCOL_VERSION &&
                    response.optString("type") == "READY" &&
                    response.optString("service") == "pixelstream"
            }
        } catch (_: Exception) { false }
    }
}
