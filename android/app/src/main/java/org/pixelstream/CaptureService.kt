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
    private var token = ""
    private var boundAddress: Inet4Address? = null
    private var encodeMillis = 0L
    private var jpegQuality = 80
    private var targetFps = 15
    private var reusableBitmap: Bitmap? = null
    private val jpegOutput = ByteArrayOutputStream()
    private var servedFrames = 0L
    private var servedBytes = 0L
    private var statsAt = 0L
    private var captureGeneration = 0L
    @Volatile private var sessionActive = false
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
            capturedCount.set(0); encodedCount.set(0); droppedCount.set(0); servedCount.set(0)
            targetFps = getSharedPreferences("session", MODE_PRIVATE).getInt("targetFps", 15).let {
                if (it in listOf(10, 15, 20, 30)) it else 15
            }
            jpegQuality = getSharedPreferences("session", MODE_PRIVATE).getInt("jpegQuality", 80).coerceIn(40, 95)
            lastDiagnosticsAt.set(0); lastStatsWriteAt.set(0)
            captureThread = HandlerThread("pixelstream-capture").also { it.start() }
            captureHandler = Handler(captureThread!!.looper)
            sessionActive = true
            token = ByteArray(24).also(random::nextBytes).joinToString("") { "%02x".format(it) }
            startedAt = SystemClock.elapsedRealtime()
            lastRequest = startedAt
            statsAt = startedAt
            val manager = getSystemService(MediaProjectionManager::class.java)
            projection = manager.getMediaProjection(resultCode, data).also {
                it.registerCallback(projectionCallback, handler)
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
        val rawW = metrics.widthPixels.coerceAtLeast(1)
        val rawH = metrics.heightPixels.coerceAtLeast(1)
        val scale = min(1.0, min(1920.0 / rawW, 1080.0 / rawH))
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
                if (SystemClock.elapsedRealtime() - lastQueuedAt.get() < 1000L / targetFps) {
                    image.close()
                    droppedCount.incrementAndGet()
                    reportFrameDiagnostics()
                    return@setOnImageAvailableListener
                }
                val pixels = try {
                    synchronized(readerLock) {
                        if (!sessionActive || source !== reader) null else copyPixels(image, captureGeneration)
                    }
                } catch (e: Exception) {
                    logWarning("ImageReader pixel copy failed", e)
                    null
                } finally { image.close() }
                if (pixels == null) {
                    droppedCount.incrementAndGet()
                    reportFrameDiagnostics()
                    return@setOnImageAvailableListener
                }
                capturedCount.incrementAndGet()
                lastQueuedAt.set(SystemClock.elapsedRealtime())
                synchronized(frameLock) {
                    if (pendingFrame != null) droppedCount.incrementAndGet()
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
        val (w, h) = displaySize()
        if (w != width || h != height) configureDisplay()
    }

    private fun copyPixels(image: Image, generation: Long): CapturedPixels {
        val plane = image.planes[0]
        val source = plane.buffer.duplicate()
        val bytes = ByteArray(source.remaining())
        source.get(bytes)
        val crop = image.cropRect
        return CapturedPixels(bytes, image.width, image.height, crop.left, crop.top,
            crop.width(), crop.height(), plane.pixelStride, plane.rowStride, generation)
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
            cropped = Bitmap.createBitmap(padded, frame.cropLeft, frame.cropTop, frame.cropWidth, frame.cropHeight)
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
            val isCurrent = synchronized(readerLock) { sessionActive && frame.generation == captureGeneration }
            if (isCurrent) {
                latest.publish(bytes)
                lastCapture.set(SystemClock.elapsedRealtime())
                encodedCount.incrementAndGet()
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
            getSharedPreferences("session", MODE_PRIVATE).edit().putString("url", streamUrl()).putBoolean("active", true).apply()
            refreshNotification()
        } catch (e: Exception) { logError("HTTP server startup failed", e); stopSession("HTTP server startup failed") }
    }

    @Synchronized private fun onServed(bytes: Int) {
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
        getSharedPreferences("session", MODE_PRIVATE).edit()
            .putString("stats", "Encode ${encodeMillis} ms • served %.1f FPS • %.0f KB/s".format(
                servedFrames * 1000.0 / elapsed, servedBytes * 1000.0 / elapsed / 1024.0
            )).apply()
        // Keep the rate interval bounded and make these session-level approximate rates.
        if (elapsed >= 5000) { servedFrames = 0; servedBytes = 0; statsAt = now }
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

    private fun logWarning(message: String, error: Exception) {
        try { Log.w(TAG, message, error) } catch (_: RuntimeException) {}
    }
    private fun logError(message: String, error: Exception) {
        try { Log.e(TAG, message, error) } catch (_: RuntimeException) {}
    }

    @Synchronized private fun stopSession(reason: String) {
        if (!terminationLogged) {
            try { Log.i(TAG, "Session termination: $reason") } catch (_: RuntimeException) {}
            terminationLogged = true
        }
        if (!sessionActive && projection == null && http == null) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return }
        sessionActive = false
        handler.removeCallbacks(inactivityCheck)
        orientation?.disable(); orientation = null
        try { networkCallback?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } } catch (_: Exception) {}
        networkCallback = null
        http?.close(); http = null
        boundAddress = null
        synchronized(readerLock) {
            captureGeneration++
            display?.release(); display = null
            reader?.setOnImageAvailableListener(null, null); reader?.close(); reader = null
        }
        projection?.unregisterCallback(projectionCallback); projection?.stop(); projection = null
        latest.clear()
        getSharedPreferences("session", MODE_PRIVATE).edit().remove("url").putBoolean("active", false).apply()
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
        const val PORT = 8766
        private const val NOTIFICATION_ID = 8766
        private const val CHANNEL = "pixelstream_capture"
        private const val GRACE_MS = 120_000L
        private const val IDLE_MS = 15_000L
        private const val DIAGNOSTICS_INTERVAL_MS = 5000L
        private const val STATS_WRITE_INTERVAL_MS = 5000L
    }
}
