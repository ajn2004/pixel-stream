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
import kotlin.math.min

class CaptureService : Service() {
    private val latest = LatestFrame()
    private var executor = Executors.newSingleThreadExecutor()
    private val frameLock = Any()
    private var pendingImage: Image? = null
    private var processingImage = false
    private val handler = Handler(Looper.getMainLooper())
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
    private var servedFrames = 0L
    private var servedBytes = 0L
    private var statsAt = 0L

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSession(); return START_NOT_STICKY }
        if (projection != null) return START_STICKY
        if (executor.isShutdown) executor = Executors.newSingleThreadExecutor()
        val startingNotification = notification("Starting screen stream")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, startingNotification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else startForeground(NOTIFICATION_ID, startingNotification)
        val resultCode = intent?.getIntExtra(EXTRA_RESULT, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data = projectionData(intent)
        if (resultCode != Activity.RESULT_OK || data == null) { stopSession(); return START_NOT_STICKY }
        try {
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
        } catch (e: Exception) { logError("Capture session startup failed", e); stopSession() }
        return START_NOT_STICKY
    }

    private fun displaySize(): Pair<Int, Int> {
        val metrics = resources.displayMetrics
        val rawW = metrics.widthPixels.coerceAtLeast(1)
        val rawH = metrics.heightPixels.coerceAtLeast(1)
        val scale = min(1.0, min(1280.0 / maxOf(rawW, rawH), 720.0 / minOf(rawW, rawH)))
        return (rawW * scale).toInt().coerceAtLeast(1) to (rawH * scale).toInt().coerceAtLeast(1)
    }

    @Suppress("DEPRECATION")
    private fun projectionData(intent: Intent?): Intent? =
        if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else intent?.getParcelableExtra(EXTRA_DATA)

    private fun configureDisplay() {
        val (w, h) = displaySize()
        width = w; height = h
        val density = resources.displayMetrics.densityDpi
        reader?.close()
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).also { r ->
            r.setOnImageAvailableListener({ source ->
                val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
                val now = SystemClock.elapsedRealtime()
                if (now - lastQueuedAt.get() < FRAME_INTERVAL_MS) {
                    image.close()
                    return@setOnImageAvailableListener
                }
                lastQueuedAt.set(now)
                synchronized(frameLock) {
                    pendingImage?.close()
                    pendingImage = image
                    if (!processingImage) {
                        processingImage = true
                        executor.execute {
                            while (true) {
                                val next = synchronized(frameLock) {
                                    val value = pendingImage
                                    pendingImage = null
                                    if (value == null) processingImage = false
                                    value
                                } ?: break
                                encode(next)
                            }
                        }
                    }
                }
            }, handler)
        }
        if (display == null) display = projection?.createVirtualDisplay(
            "PixelStream", w, h, density, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader!!.surface, null, handler
        ) else {
            display!!.resize(w, h, density)
            display!!.setSurface(reader!!.surface)
        }
    }

    private fun resizeExistingDisplay() {
        if (projection == null) return
        val (w, h) = displaySize()
        if (w != width || h != height) configureDisplay()
    }

    private fun encode(image: Image) {
        try {
            val plane = image.planes[0]
            val crop = image.cropRect
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val paddedWidth = (rowStride + pixelStride - 1) / pixelStride
            val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            val buffer = plane.buffer
            buffer.rewind()
            padded.copyPixelsFromBuffer(buffer)
            val cropped = Bitmap.createBitmap(padded, crop.left, crop.top, crop.width(), crop.height())
            val output = if (cropped.width != width || cropped.height != height)
                Bitmap.createScaledBitmap(cropped, width, height, true) else cropped
            val started = SystemClock.elapsedRealtimeNanos()
            val bytes = ByteArrayOutputStream().use { stream ->
                output.compress(Bitmap.CompressFormat.JPEG, 80, stream)
                stream.toByteArray()
            }
            encodeMillis = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000
            latest.publish(bytes)
            lastCapture.set(SystemClock.elapsedRealtime())
            publishStats()
            if (output !== cropped) output.recycle()
            if (cropped !== padded) cropped.recycle()
            padded.recycle()
        } catch (e: Exception) {
            // A transient invalid frame after rotation is discarded; next latest image wins.
            logWarning("Frame capture or JPEG encoding failed", e)
        } finally { image.close() }
    }

    private fun registerNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { bindServer(cm, network) }
            override fun onLost(network: Network) { stopSession() }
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
        } catch (e: Exception) { logError("HTTP server startup failed", e); stopSession() }
    }

    @Synchronized private fun onServed(bytes: Int) {
        servedFrames++
        servedBytes += bytes
        publishStats()
    }

    @Synchronized private fun publishStats() {
        val now = SystemClock.elapsedRealtime()
        val elapsed = (now - statsAt).coerceAtLeast(1)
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
            if (SessionLifecycle.shouldStop(now - startedAt, now - lastRequest, GRACE_MS, IDLE_MS)) stopSession()
            else handler.postDelayed(this, 2000)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() { stopSession() }
    }

    private fun notification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "PixelStream", NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(this, 1, Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val url = streamUrl()
        return Notification.Builder(this, CHANNEL).setContentTitle("PixelStream")
            .setContentText(if (url.isEmpty()) text else "Streaming at $url")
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

    private fun stopSession() {
        if (projection == null && http == null) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return }
        handler.removeCallbacks(inactivityCheck)
        orientation?.disable(); orientation = null
        try { networkCallback?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } } catch (_: Exception) {}
        networkCallback = null
        http?.close(); http = null
        boundAddress = null
        display?.release(); display = null
        reader?.setOnImageAvailableListener(null, null); reader?.close(); reader = null
        projection?.unregisterCallback(projectionCallback); projection?.stop(); projection = null
        latest.clear()
        getSharedPreferences("session", MODE_PRIVATE).edit().remove("url").putBoolean("active", false).apply()
        synchronized(frameLock) { pendingImage?.close(); pendingImage = null }
        executor.shutdownNow()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() { stopSession(); super.onDestroy() }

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
        private const val FRAME_INTERVAL_MS = 1000L / 15L
    }
}
