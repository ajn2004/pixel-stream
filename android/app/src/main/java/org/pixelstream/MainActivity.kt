package org.pixelstream

import android.app.Activity
import android.app.AlertDialog
import android.content.*
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.widget.*
import android.os.Handler
import android.os.Looper
import android.Manifest
import android.content.pm.PackageManager
import java.net.Inet4Address
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.view.View
import android.util.Log
import java.net.InetAddress
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var url: TextView
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var copy: Button
    private lateinit var stats: TextView
    private lateinit var receiverList: LinearLayout
    private lateinit var discoveryStatus: TextView
    private val discoveryExecutor = Executors.newSingleThreadExecutor()
    private val receivers = linkedMapOf<String, Receiver>()
    private var selectedReceiver: Receiver? = null
    private var connectionStatus = "Stopped"
    private var streamHandoffPending = false
    private var streamReadyDeadline = 0L
    private val uiHandler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() { render(); uiHandler.postDelayed(this, 1000) }
    }
    private val projectionRequest = registerForActivityResultCompat()

    private fun registerForActivityResultCompat() = object {
        fun launch() {
            val manager = getSystemService(MediaProjectionManager::class.java)
            startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_PERMISSION)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
        }
        layout.addView(TextView(this).apply { text = "PixelStream"; textSize = 26f })
        status = TextView(this).apply { textSize = 16f; text = connectionStatus }
        layout.addView(status)
        layout.addView(TextView(this).apply { text = "Available displays"; textSize = 20f })
        discoveryStatus = TextView(this).apply { text = "Searching your local network…" }
        layout.addView(discoveryStatus)
        receiverList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        layout.addView(receiverList)
        layout.addView(Button(this).apply {
            text = "Refresh discovery"
            setOnClickListener { discoverReceivers() }
        })
        layout.addView(Button(this).apply {
            text = "Enter receiver IP"
            setOnClickListener { promptForReceiverIp() }
        })
        layout.addView(TextView(this).apply {
            text = "To connect, open PixelStream on the Roku and leave its ready screen visible."
        })
        layout.addView(Button(this).apply {
            text = "Stop Streaming"
            setOnClickListener {
                ReceiverControl.instance.stop("Android stop button")
                stopService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
                connectionStatus = "Stopped"
                status.text = connectionStatus
            }
        })
        val developer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        developer.visibility = View.GONE
        developer.addView(TextView(this).apply { text = "Advanced developer tools"; textSize = 18f })
        layout.addView(Button(this).apply {
            text = "Advanced developer tools"
            setOnClickListener {
                developer.visibility = if (developer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        })
        url = TextView(this).apply { setTextIsSelectable(true) }
        developer.addView(url)
        stats = TextView(this)
        developer.addView(stats)
        val prefs = getSharedPreferences("session", MODE_PRIVATE)
        developer.addView(TextView(this).apply { text = "Capture profile" })
        val profile = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                arrayOf("720p", "1080p"))
            setSelection(if (prefs.getString("profile", "720p") == "1080p") 1 else 0)
            onItemSelectedListener = settingListener { prefs.edit().putString("profile", it).apply() }
        }
        developer.addView(profile)
        developer.addView(TextView(this).apply { text = "Target FPS" })
        val fps = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                arrayOf("15", "20", "30 (experimental)"))
            setSelection(when (prefs.getInt("targetFps", 15)) { 20 -> 1; 30 -> 2; else -> 0 })
            onItemSelectedListener = settingListener { prefs.edit().putInt("targetFps", it.substringBefore(' ').toInt()).apply() }
        }
        developer.addView(fps)
        developer.addView(TextView(this).apply { text = "JPEG quality" })
        val quality = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                arrayOf("60", "70", "80", "90"))
            setSelection(when (prefs.getInt("jpegQuality", 80)) { 60 -> 0; 70 -> 1; 90 -> 3; else -> 2 })
            onItemSelectedListener = settingListener { prefs.edit().putInt("jpegQuality", it.toInt()).apply() }
        }
        developer.addView(quality)
        start = Button(this).apply { text = "Start capture test"; setOnClickListener { projectionRequest.launch() } }
        stop = Button(this).apply { text = "Stop capture test"; setOnClickListener {
            ReceiverControl.instance.stop("Android developer stop")
            stopService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
            connectionStatus = "Stopped"
            render()
        } }
        copy = Button(this).apply { text = "Copy URL"; setOnClickListener {
            val value = url.text.toString()
            if (value.startsWith("http")) {
                (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("PixelStream URL", value))
                Toast.makeText(this@MainActivity, "Stream URL copied", Toast.LENGTH_SHORT).show()
            }
        } }
        developer.addView(start); developer.addView(stop); developer.addView(copy)
        layout.addView(developer)
        restoreRememberedReceiver()
        setContentView(ScrollView(this).apply { addView(layout) })
        discoverReceivers()
    }

    private fun settingListener(onSelected: (String) -> Unit) = object : android.widget.AdapterView.OnItemSelectedListener {
        override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
            parent?.getItemAtPosition(position)?.toString()?.let(onSelected)
        }
    }

    private fun discoverReceivers() {
        discoveryStatus.text = "Searching local network…"
        discoveryExecutor.execute {
            val found = try { ReceiverDiscovery.discover() } catch (_: Exception) { emptyList() }
            runOnUiThread {
                val remembered = getSharedPreferences("receivers", MODE_PRIVATE)
                    .getString("selected", null)?.let { runCatching { Receiver.fromJson(org.json.JSONObject(it)) }.getOrNull() }
                receivers.clear()
                found.forEach { receivers[it.id] = it }
                receiverList.removeAllViews()
                val known = linkedSetOf<String>()
                found.forEach { receiver ->
                    known += receiver.id
                    addReceiverRow(receiver)
                }
                if (remembered != null && remembered.id !in known) addReceiverRow(remembered.copy(available = false))
                discoveryStatus.text = when {
                    found.isNotEmpty() -> "${found.size} display(s) found"
                    remembered != null -> "No displays found. Previously selected display is offline."
                    else -> "No displays found. Check Wi-Fi or enter an IP address."
                }
            }
        }
    }

    private fun addReceiverRow(receiver: Receiver) {
        val row = Button(this)
        row.text = "${receiver.name} (${receiver.host}) — ${if (receiver.available) receiver.resolution else "PixelStream not ready"}"
        row.isEnabled = receiver.available
        row.setOnClickListener {
            selectedReceiver = receiver
            getSharedPreferences("receivers", MODE_PRIVATE).edit()
                .putString("selected", receiver.toJson().toString()).apply()
            beginConnection(receiver)
        }
        receiverList.addView(row)
    }

    private fun beginConnection(receiver: Receiver) {
        ReceiverControl.instance.stop("starting a new connection attempt")
        stopService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
        getSharedPreferences("session", MODE_PRIVATE).edit()
            .remove("url").putBoolean("active", false).putBoolean("ready", false).apply()
        streamHandoffPending = false
        connectionStatus = "Connecting"
        render()
        Log.i("PixelStreamControl", "stage=connecting host=${receiver.host} port=${receiver.controlPort}")
        ReceiverControl.instance.connect(receiver, object : ReceiverControl.Listener {
            override fun onStatus(value: String) = updateStatus(value)
            override fun onApproved() {
                runOnUiThread {
                    requestProjectionAfterPreviousSessionStops(SystemClock.elapsedRealtime() + 5000)
                }
            }
            override fun onReceiverStopped() {
                runOnUiThread {
                    stopService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
                    connectionStatus = "Stopped by Roku"
                    status.text = connectionStatus
                }
            }
            override fun onFailure(reason: String) {
                runOnUiThread {
                    stopService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
                    connectionStatus = "Connection Failed: $reason"
                    status.text = connectionStatus
                    getSharedPreferences("session", MODE_PRIVATE).edit().putBoolean("ready", false).apply()
                    streamHandoffPending = false
                }
            }
        })
    }

    private fun updateStatus(value: String) {
        runOnUiThread {
            connectionStatus = value
            status.text = value
        }
    }

    private fun requestProjectionAfterPreviousSessionStops(deadline: Long) {
        val prefs = getSharedPreferences("session", MODE_PRIVATE)
        if (!prefs.getBoolean("capturing", false)) {
            connectionStatus = "Awaiting Screen Capture Permission"
            status.text = connectionStatus
            Log.i("PixelStreamControl", "stage=awaiting_screen_capture_permission")
            projectionRequest.launch()
            return
        }
        if (SystemClock.elapsedRealtime() >= deadline) {
            ReceiverControl.instance.stop("previous capture session did not stop")
            connectionStatus = "Connection Failed: previous capture session did not stop"
            status.text = connectionStatus
            return
        }
        uiHandler.postDelayed({ requestProjectionAfterPreviousSessionStops(deadline) }, 100)
    }

    private fun restoreRememberedReceiver() {
        selectedReceiver = getSharedPreferences("receivers", MODE_PRIVATE).getString("selected", null)
            ?.let { runCatching { Receiver.fromJson(org.json.JSONObject(it)) }.getOrNull() }
    }

    private fun promptForReceiverIp() {
        val input = EditText(this).apply { hint = "192.168.1.20"; inputType = 0x00001002 }
        AlertDialog.Builder(this).setTitle("Receiver IP address").setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Add") { _, _ ->
                val value = input.text.toString().trim()
                discoveryExecutor.execute {
                    val valid = value.matches(Regex("""(?:\d{1,3}\.){3}\d{1,3}""")) &&
                        try { InetAddress.getByName(value).hostAddress == value } catch (_: Exception) { false }
                    runOnUiThread {
                        if (valid) {
                            val receiver = Receiver("manual:$value", "Roku", value, available = true)
                            receivers[receiver.id] = receiver
                            selectedReceiver = receiver
                            getSharedPreferences("receivers", MODE_PRIVATE).edit()
                                .putString("selected", receiver.toJson().toString()).apply()
                            addReceiverRow(receiver)
                        } else Toast.makeText(this, "Enter a valid IP address", Toast.LENGTH_SHORT).show()
                    }
                }
            }.show()
    }

    @Deprecated("MediaProjection permission result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTURE) return
        if (requestCode == REQUEST_CAPTURE && resultCode == RESULT_OK && data != null) {
            connectionStatus = "Starting Stream"
            status.text = connectionStatus
            streamHandoffPending = true
            streamReadyDeadline = SystemClock.elapsedRealtime() + STREAM_READY_TIMEOUT_MS
            getSharedPreferences("session", MODE_PRIVATE).edit().putBoolean("ready", false).apply()
            Log.i("PixelStreamControl", "stage=starting_capture_service")
            val intent = Intent(this, CaptureService::class.java)
                .putExtra(CaptureService.EXTRA_RESULT, resultCode)
                .putExtra(CaptureService.EXTRA_DATA, data)
                .putExtra(CaptureService.EXTRA_CONTROL_SESSION, ReceiverControl.instance.activeSessionId)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        } else {
            Log.i("PixelStreamControl", "stage=screen_capture_denied")
            ReceiverControl.instance.stop("screen capture permission denied")
            connectionStatus = "Connection Failed: Screen capture permission denied"
            status.text = connectionStatus
        }
    }

    override fun onResume() { super.onResume(); uiHandler.post(refresh) }
    override fun onPause() { uiHandler.removeCallbacks(refresh); super.onPause() }
    override fun onDestroy() { discoveryExecutor.shutdownNow(); super.onDestroy() }
    private fun render() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork
        val isWifi = network != null && cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val address = if (isWifi) cm.getLinkProperties(network)?.linkAddresses?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress else null
        val prefs = getSharedPreferences("session", MODE_PRIVATE)
        val active = prefs.getBoolean("active", false)
        val ready = prefs.getBoolean("ready", false)
        if (streamHandoffPending && SystemClock.elapsedRealtime() >= streamReadyDeadline) {
            streamHandoffPending = false
            ReceiverControl.instance.stop("framebuffer endpoint readiness timeout")
            stopService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
            connectionStatus = "Connection Failed: framebuffer endpoint did not become ready"
            Log.w("PixelStreamControl", "stage=framebuffer_endpoint_timeout")
        }
        if (streamHandoffPending && ready) {
            val streamUrl = prefs.getString("url", null)
            if (!streamUrl.isNullOrBlank()) {
                try {
                    Log.i("PixelStreamControl", "stage=framebuffer_endpoint_ready")
                    ReceiverControl.instance.sendStream(streamUrl)
                    streamHandoffPending = false
                    Log.i("PixelStreamControl", "stage=stream_url_handed_off")
                } catch (e: Exception) {
                    streamHandoffPending = false
                    connectionStatus = "Connection Failed: ${e.message ?: "session handoff failed"}"
                    stopService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
                }
            }
        }
        if (!active && connectionStatus == "Streaming") connectionStatus = "Connection Failed: capture service stopped"
        else if (address == null && !active && connectionStatus == "Stopped") connectionStatus = "Connect to Wi-Fi to stream"
        status.text = connectionStatus
        url.text = prefs.getString("url", "") ?: ""
        stats.text = prefs.getString("stats", "") ?: ""
    }

    companion object {
        private const val REQUEST_CAPTURE = 4201
        private const val NOTIFICATION_PERMISSION = 4202
        private const val STREAM_READY_TIMEOUT_MS = 45_000L
    }
}
