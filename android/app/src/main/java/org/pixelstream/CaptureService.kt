package org.pixelstream

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.*
import android.view.OrientationEventListener
import android.view.WindowManager
import android.util.Log
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.nio.ByteBuffer
import java.util.ArrayDeque
import kotlin.math.min

class CaptureService : Service() {
    private val latest = LatestFrame()
    private var executor = Executors.newSingleThreadExecutor()
    private val frameLock = Any()
    private val readerLock = Any()
    private var pendingFrame: CapturedPixels? = null
    private var processingImage = false
    private val handler = Handler(Looper.getMainLooper())
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private val random = SecureRandom()
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var http: FrameHttpServer? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var orientation: OrientationEventListener? = null
    private var startedAt = 0L
    private var lastRequest = 0L
    private val lastCapture = AtomicLong(0)
    private val lastQueuedAt = AtomicLong(0)
    private var width = 0
    private var height = 0
    private var capturedWidth = 0
    private var capturedHeight = 0
    private var token = ""
    @Volatile private var controlSession: String? = null
    private var boundAddress: Inet4Address? = null
    private var encodeMillis = 0L
    private var jpegQuality = 80
    private var targetFps = 15
    private var reusableBitmap: Bitmap? = null
    private val jpegOutput = ByteArrayOutputStream()
    private val pixelBufferPool = ArrayDeque<ByteArray>()
    private val processingTimes = ArrayDeque<Long>()
    private val copyTimes = ArrayDeque<Long>()
    private var nextCaptureDeadlineNs = 0L
    private var copyTimeMs = 0L
    private var lastServedSequence = -1L
    private var duplicateServes = 0L
    private var previousCaptured = 0L
    private var previousEncoded = 0L
    private var previousDuplicates = 0L
    private var profile = "720p"
    private var servedFrames = 0L
    private var servedBytes = 0L
    private var statsAt = 0L
    private var captureGeneration = 0L
    @Volatile private var sessionActive = false
    @Volatile private var endpointServerReady = false
    private var terminationLogged = false
    private val capturedCount = AtomicLong()
    private val encodedCount = AtomicLong()
    private val droppedCount = AtomicLong()
    private val servedCount = AtomicLong()
    private val lastDiagnosticsAt = AtomicLong()
    private val lastStatsWriteAt = AtomicLong()

    private data class CapturedPixels(
        val bytes: ByteArray, val width: Int, val height: Int,
        val cropLeft: Int, val cropTop: Int, val cropWidth: Int, val cropHeight: Int,
        val pixelStride: Int, val rowStride: Int, val generation: Long
    )

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSession("user requested stop"); return START_NOT_STICKY }
        if (projection != null) return START_STICKY
        controlSession = intent?.getStringExtra(EXTRA_CONTROL_SESSION)
        terminationLogged = false
        if (executor.isShutdown) executor = Executors.newSingleThreadExecutor()
        val startingNotification = notification("Starting screen stream")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, startingNotification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else startForeground(NOTIFICATION_ID, startingNotification)
        val resultCode = intent?.getIntExtra(EXTRA_RESULT, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data = projectionData(intent)
        if (resultCode != Activity.RESULT_OK || data == null) { stopSession("screen capture permission was not granted"); return START_NOT_STICKY }
        try {
            getSharedPreferences("session", MODE_PRIVATE).edit().putBoolean("capturing", true).apply()
            capturedCount.set(0); encodedCount.set(0); droppedCount.set(0); servedCount.set(0)
            targetFps = getSharedPreferences("session", MODE_PRIVATE).getInt("targetFps", 15).let {
                if (it in listOf(10, 15, 20, 30)) it else 15
            }
            jpegQuality = getSharedPreferences("session", MODE_PRIVATE).getInt("jpegQuality", 80).coerceIn(40, 95)
            profile = getSharedPreferences("session", MODE_PRIVATE).getString("profile", "720p")
                ?.takeIf { it == "1080p" } ?: "720p"
            nextCaptureDeadlineNs = 0L
            previousCaptured = 0L
            previousEncoded = 0L
            lastDiagnosticsAt.set(0); lastStatsWriteAt.set(0)
            captureThread = HandlerThread("pixelstream-capture").also { it.start() }
            captureHandler = Handler(captureThread!!.looper)
            sessionActive = true
            endpointServerReady = false
            getSharedPreferences("session", MODE_PRIVATE).edit()
                .putBoolean("active", false).putBoolean("ready", false).remove("url").apply()
            token = ByteArray(24).also(random::nextBytes).joinToString("") { "%02x".format(it) }
            startedAt = SystemClock.elapsedRealtime()
            lastRequest = startedAt
            statsAt = startedAt
            val manager = getSystemService(MediaProjectionManager::class.java)
            projection = manager.getMediaProjection(resultCode, data).also {
                it.registerCallback(projectionCallback, handler)
            }
            if (Build.VERSION.SDK_INT >= 34) {
                projection?.registerCallback(object : MediaProjection.Callback() {
                    override fun onCapturedContentResize(width: Int, height: Int) {
                        if (width > 0 && height > 0) {
                            capturedWidth = width
                            capturedHeight = height
                            configureDisplay()
                        }
                    }
                }, handler)
            }
            registerNetwork()
            configureDisplay()
            orientation = object : OrientationEventListener(this) {
                override fun onOrientationChanged(value: Int) {
                    if (value != ORIENTATION_UNKNOWN) resizeExistingDisplay()
                }
            }.also { it.enable() }
            handler.post(inactivityCheck)
            refreshNotification()
        } catch (e: Exception) { logError("Capture session startup failed", e); stopSession("capture session startup failed") }
        return START_NOT_STICKY
    }

    private fun displaySize(): Pair<Int, Int> {
        val metrics = resources.displayMetrics
        val rawW = (capturedWidth.takeIf { it > 0 } ?: metrics.widthPixels).coerceAtLeast(1)
        val rawH = (capturedHeight.takeIf { it > 0 } ?: metrics.heightPixels).coerceAtLeast(1)
        val maxW = if (profile == "1080p") 1920.0 else 1280.0
        val maxH = if (profile == "1080p") 1080.0 else 720.0
        val scale = min(1.0, min(maxW / rawW, maxH / rawH))
        return (rawW * scale).toInt().coerceAtLeast(1) to (rawH * scale).toInt().coerceAtLeast(1)
    }

    @Suppress("DEPRECATION")
    private fun projectionData(intent: Intent?): Intent? =
        if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else intent?.getParcelableExtra(EXTRA_DATA)

    private fun configureDisplay() {
        val (w, h) = displaySize()
        val density = resources.displayMetrics.densityDpi
        synchronized(readerLock) {
        if (!sessionActive) return
        width = w; height = h
        captureGeneration++
        reader?.close()
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4).also { r ->
            r.setOnImageAvailableListener({ source ->
                if (!sessionActive) return@setOnImageAvailableListener
                val image = try { source.acquireLatestImage() } catch (e: Exception) {
                    logWarning("ImageReader acquisition failed", e)
                    droppedCount.incrementAndGet()
                    reportFrameDiagnostics()
                    return@setOnImageAvailableListener
                } ?: return@setOnImageAvailableListener
                val nowNs = SystemClock.elapsedRealtimeNanos()
                val intervalNs = 1_000_000_000L / targetFps
                if (nowNs < nextCaptureDeadlineNs) {
                    image.close()
                    droppedCount.incrementAndGet()
                    reportFrameDiagnostics()
                    return@setOnImageAvailableListener
                }
                nextCaptureDeadlineNs = maxOf(nextCaptureDeadlineNs + intervalNs, nowNs + intervalNs)
                val copyStartNs = SystemClock.elapsedRealtimeNanos()
                val pixels = try {
                    synchronized(readerLock) {
                        if (!sessionActive || source !== reader) null else copyPixels(image, captureGeneration)
                    }
                } catch (e: Exception) {
                    logWarning("ImageReader pixel copy failed", e)
                    null
                } finally { image.close() }
                copyTimeMs = (SystemClock.elapsedRealtimeNanos() - copyStartNs) / 1_000_000
                synchronized(copyTimes) {
                    copyTimes.addLast(copyTimeMs)
                    while (copyTimes.size > 120) copyTimes.removeFirst()
                }
                if (pixels == null) {
                    droppedCount.incrementAndGet()
                    reportFrameDiagnostics()
                    return@setOnImageAvailableListener
                }
                capturedCount.incrementAndGet()
                lastQueuedAt.set(SystemClock.elapsedRealtime())
                synchronized(frameLock) {
                    if (pendingFrame != null) {
                        droppedCount.incrementAndGet()
                        releasePixelBuffer(pendingFrame!!.bytes)
                    }
                    pendingFrame = pixels
                    if (!processingImage) {
                        processingImage = true
                        executor.execute {
                            while (true) {
                                val next = synchronized(frameLock) {
                                    val value = pendingFrame
                                    pendingFrame = null
                                    if (value == null) processingImage = false
                                    value
                                } ?: break
                                encode(next)
                            }
                        }
                    }
                }
                reportFrameDiagnostics()
            }, captureHandler)
        }
        if (display == null) display = projection?.createVirtualDisplay(
            "PixelStream", w, h, density, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader!!.surface, null, handler
        ) else {
            display!!.resize(w, h, density)
            display!!.setSurface(reader!!.surface)
        }
        }
    }

    private fun resizeExistingDisplay() {
        if (projection == null) return
        if (Build.VERSION.SDK_INT >= 34 && capturedWidth > 0 && capturedHeight > 0) return
        val (w, h) = displaySize()
        if (w != width || h != height) configureDisplay()
    }

    private fun copyPixels(image: Image, generation: Long): CapturedPixels {
        val plane = image.planes[0]
        val source = plane.buffer.duplicate()
        val bytes = synchronized(pixelBufferPool) {
            val reusable = pixelBufferPool.firstOrNull { it.size == source.remaining() }
            if (reusable != null) pixelBufferPool.remove(reusable)
            reusable ?: ByteArray(source.remaining())
        }
        source.get(bytes)
        val crop = image.cropRect
        return CapturedPixels(bytes, image.width, image.height, crop.left, crop.top,
            crop.width(), crop.height(), plane.pixelStride, plane.rowStride, generation)
    }

    private fun releasePixelBuffer(bytes: ByteArray) {
        synchronized(pixelBufferPool) {
            if (pixelBufferPool.size < 3 && pixelBufferPool.none { it === bytes }) pixelBufferPool.addLast(bytes)
        }
    }

    private fun encode(frame: CapturedPixels) {
        var padded: Bitmap? = null
        var cropped: Bitmap? = null
        var output: Bitmap? = null
        try {
            val paddedWidth = (frame.rowStride + frame.pixelStride - 1) / frame.pixelStride
            padded = reusableBitmap?.takeIf { it.width == paddedWidth && it.height == frame.height && !it.isRecycled }
                ?: Bitmap.createBitmap(paddedWidth, frame.height, Bitmap.Config.ARGB_8888).also { reusableBitmap = it }
            padded.copyPixelsFromBuffer(ByteBuffer.wrap(frame.bytes))
            cropped = if (frame.cropLeft == 0 && frame.cropTop == 0 &&
                frame.cropWidth == padded.width && frame.cropHeight == padded.height) padded
                else Bitmap.createBitmap(padded, frame.cropLeft, frame.cropTop, frame.cropWidth, frame.cropHeight)
            val targetW: Int
            val targetH: Int
            synchronized(readerLock) { targetW = width; targetH = height }
            output = if (cropped.width != targetW || cropped.height != targetH)
                Bitmap.createScaledBitmap(cropped, targetW, targetH, true) else cropped
            val started = SystemClock.elapsedRealtimeNanos()
            jpegOutput.reset()
            output!!.compress(Bitmap.CompressFormat.JPEG, jpegQuality, jpegOutput)
            val bytes = jpegOutput.toByteArray()
            encodeMillis = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000
            synchronized(processingTimes) {
                processingTimes.addLast(encodeMillis)
                while (processingTimes.size > 120) processingTimes.removeFirst()
            }
            val isCurrent = synchronized(readerLock) { sessionActive && frame.generation == captureGeneration }
            if (isCurrent) {
                latest.publish(bytes)
                lastCapture.set(SystemClock.elapsedRealtime())
                encodedCount.incrementAndGet()
                val endpoint = streamUrl()
                if (endpointServerReady && endpoint.isNotBlank() &&
                    !getSharedPreferences("session", MODE_PRIVATE).getBoolean("ready", false)) {
                    getSharedPreferences("session", MODE_PRIVATE).edit()
                        .putString("url", endpoint).putBoolean("active", true).putBoolean("ready", true).apply()
                    Log.i(TAG, "Authenticated framebuffer endpoint is ready")
                    handoffStreamWhenReady(endpoint)
                }
                publishStats()
            } else droppedCount.incrementAndGet()
        } catch (e: Exception) {
            // A transient invalid frame after rotation is discarded; next latest image wins.
            logWarning("Frame capture or JPEG encoding failed", e)
            droppedCount.incrementAndGet()
        } finally {
            if (output != null && output !== cropped) output?.recycle()
            if (cropped != null && cropped !== padded) cropped?.recycle()
            if (padded !== reusableBitmap) padded?.recycle()
            releasePixelBuffer(frame.bytes)
            reportFrameDiagnostics()
        }
    }

    private fun registerNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { bindServer(cm, network) }
            override fun onLost(network: Network) { stopSession("Wi-Fi network lost") }
        }
        networkCallback = callback
        cm.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), callback)
        cm.activeNetwork?.let { network ->
            if (cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) bindServer(cm, network)
        }
    }

    @Synchronized private fun bindServer(cm: ConnectivityManager, network: Network) {
        if (http != null || projection == null) return
        try {
            val ip = cm.getLinkProperties(network)?.linkAddresses?.map { it.address }
                ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress } ?: return
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(java.net.InetSocketAddress(ip, PORT))
            boundAddress = ip as Inet4Address
            http = FrameHttpServer(latest, token, { lastRequest = SystemClock.elapsedRealtime() }, ::onServed)
                .also { it.start(socket) }
            endpointServerReady = true
            getSharedPreferences("session", MODE_PRIVATE).edit().putBoolean("active", false).putBoolean("ready", false).apply()
            refreshNotification()
        } catch (e: Exception) { logError("HTTP server startup failed", e); stopSession("HTTP server startup failed") }
    }

    @Synchronized private fun onServed(bytes: Int) {
        val sequence = latest.snapshot().sequence
        if (sequence == lastServedSequence) duplicateServes++ else lastServedSequence = sequence
        servedFrames++
        servedBytes += bytes
        servedCount.incrementAndGet()
        publishStats()
        reportFrameDiagnostics()
    }

    @Synchronized private fun publishStats() {
        val now = SystemClock.elapsedRealtime()
        val elapsed = (now - statsAt).coerceAtLeast(1)
        if (now - lastStatsWriteAt.get() < STATS_WRITE_INTERVAL_MS && elapsed < 5000) return
        lastStatsWriteAt.set(now)
        val captures = capturedCount.get()
        val encoded = encodedCount.get()
        val served = servedFrames
        val duplicateWindow = duplicateServes - previousDuplicates
        val p50 = percentile(processingTimes, .50)
        val p95 = percentile(processingTimes, .95)
        val copyP50 = percentile(copyTimes, .50)
        val copyP95 = percentile(copyTimes, .95)
        getSharedPreferences("session", MODE_PRIVATE).edit()
            .putString("stats", "Capture %.1f • unique %.1f • served %.1f FPS • copy p50/p95 ${copyP50}/${copyP95} ms • JPEG p50/p95 ${p50}/${p95} ms • duplicate %.0f%% • %.0f KB/s".format(
                (captures - previousCaptured) * 1000.0 / elapsed,
                (encoded - previousEncoded) * 1000.0 / elapsed,
                served * 1000.0 / elapsed,
                if (served == 0L) 0.0 else duplicateWindow * 100.0 / served,
                (servedBytes * 1000.0 / elapsed / 1024.0)
            )).apply()
        // Keep the rate interval bounded and make these session-level approximate rates.
        if (elapsed >= 5000) {
            previousCaptured = captures
            previousEncoded = encoded
            previousDuplicates = duplicateServes
            servedFrames = 0; servedBytes = 0; statsAt = now
        }
    }

    private fun percentile(values: ArrayDeque<Long>, fraction: Double): Long {
        val sorted = synchronized(values) { values.toList().sorted() }
        return if (sorted.isEmpty()) 0 else sorted[((sorted.size - 1) * fraction).toInt()]
    }

    private val inactivityCheck = object : Runnable {
        override fun run() {
            if (projection == null) return
            val now = SystemClock.elapsedRealtime()
            if (SessionLifecycle.shouldStop(now - startedAt, now - lastRequest, GRACE_MS, IDLE_MS)) stopSession("no authenticated frame requests before grace/idle timeout")
            else handler.postDelayed(this, 2000)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() { stopSession("MediaProjection stopped") }
    }

    private fun notification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "PixelStream", NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(this, 1, Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setContentTitle("PixelStream")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true).build()
    }
    private fun refreshNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, notification(if (http == null) "Waiting for Wi-Fi" else "Streaming"))
    }

    private fun streamUrl(): String {
        val ip = boundAddress?.hostAddress ?: return ""
        return "http://$ip:$PORT/frame.jpg?token=$token"
    }

    /**
     * The foreground service owns the endpoint-ready transition, so STREAM
     * delivery continues even if the Activity is paused or destroyed.
     */
    private fun handoffStreamWhenReady(endpoint: String) {
        val expectedSession = controlSession ?: return // Developer-only capture remains independent.
        Log.i(TAG, "Framebuffer endpoint ready; scheduling STREAM handoff")
        val scheduled = ReceiverControl.instance.sendStream(endpoint) { result ->
            handler.post {
                if (!sessionActive || controlSession != expectedSession) return@post
                result.fold(
                    onSuccess = {
                        Log.i(TAG, "Roku acknowledged STREAM handoff with STARTED")
                    },
                    onFailure = { error ->
                        logCredentialSafeException("STREAM handoff failed", error)
                        stopSession("STREAM handoff failed")
                    },
                )
            }
        }
        if (!scheduled) {
            handler.post {
                if (sessionActive && controlSession == expectedSession) {
                    val error = IllegalStateException("STREAM handoff was already in flight or the control session was unavailable")
                    logCredentialSafeException("STREAM handoff could not be scheduled", error)
                    stopSession("STREAM handoff could not be scheduled")
                }
            }
        }
    }

    private fun logCredentialSafeException(message: String, error: Throwable) {
        // Throwable messages can contain URLs/tokens, so emit class and frames only.
        val cause = error.cause ?: error
        val trace = cause.stackTrace.joinToString("\n") { "\tat $it" }
        try { Log.e(TAG, "$message exceptionClass=${cause.javaClass.name}\n$trace") }
        catch (_: RuntimeException) {}
    }

    private fun logWarning(message: String, error: Exception) {
        try { Log.w(TAG, message, error) } catch (_: RuntimeException) {}
    }
    private fun logError(message: String, error: Exception) {
        try { Log.e(TAG, message, error) } catch (_: RuntimeException) {}
    }

    @Synchronized private fun stopSession(reason: String) {
        ReceiverControl.instance.stopForSession(reason, controlSession)
        if (!terminationLogged) {
            try { Log.i(TAG, "Session termination: $reason") } catch (_: RuntimeException) {}
            terminationLogged = true
        }
        if (!sessionActive && projection == null && http == null) {
            getSharedPreferences("session", MODE_PRIVATE).edit().putBoolean("capturing", false).apply()
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return
        }
        sessionActive = false
        handler.removeCallbacks(inactivityCheck)
        orientation?.disable(); orientation = null
        try { networkCallback?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } } catch (_: Exception) {}
        networkCallback = null
        http?.close(); http = null
        endpointServerReady = false
        boundAddress = null
        synchronized(readerLock) {
            captureGeneration++
            display?.release(); display = null
            reader?.setOnImageAvailableListener(null, null); reader?.close(); reader = null
        }
        projection?.unregisterCallback(projectionCallback); projection?.stop(); projection = null
        latest.clear()
        getSharedPreferences("session", MODE_PRIVATE).edit().remove("url")
            .putBoolean("active", false).putBoolean("ready", false).putBoolean("capturing", false).apply()
        synchronized(frameLock) { pendingFrame = null }
        executor.shutdownNow()
        captureThread?.quitSafely(); captureThread = null; captureHandler = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() { stopSession("Android service destroyed"); super.onDestroy() }

    private fun reportFrameDiagnostics() {
        val now = SystemClock.elapsedRealtime()
        val previous = lastDiagnosticsAt.get()
        if (now - previous < DIAGNOSTICS_INTERVAL_MS || !lastDiagnosticsAt.compareAndSet(previous, now)) return
        try { Log.i(TAG, "Frames captured=${capturedCount.get()} encoded=${encodedCount.get()} dropped=${droppedCount.get()} served=${servedCount.get()}") }
        catch (_: RuntimeException) {}
    }

    companion object {
        private const val TAG = "PixelStreamCapture"
        const val ACTION_STOP = "org.pixelstream.STOP"
        const val EXTRA_RESULT = "resultCode"
        const val EXTRA_DATA = "projectionData"
        const val EXTRA_CONTROL_SESSION = "controlSession"
        const val PORT = 8766
        private const val NOTIFICATION_ID = 8766
        private const val CHANNEL = "pixelstream_capture"
        private const val GRACE_MS = 120_000L
        private const val IDLE_MS = 15_000L
        private const val DIAGNOSTICS_INTERVAL_MS = 5000L
        private const val STATS_WRITE_INTERVAL_MS = 5000L
    }
}
