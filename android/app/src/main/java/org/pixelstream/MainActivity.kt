package org.pixelstream

import android.app.Activity
import android.content.*
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.*
import android.os.Handler
import android.os.Looper
import android.Manifest
import android.content.pm.PackageManager
import java.net.Inet4Address
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var url: TextView
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var copy: Button
    private lateinit var stats: TextView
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
        status = TextView(this).apply { textSize = 16f; text = "Stopped" }
        layout.addView(status)
        url = TextView(this).apply { setTextIsSelectable(true) }
        layout.addView(url)
        stats = TextView(this)
        layout.addView(stats)
        val prefs = getSharedPreferences("session", MODE_PRIVATE)
        layout.addView(TextView(this).apply { text = "Capture profile" })
        val profile = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                arrayOf("720p", "1080p"))
            setSelection(if (prefs.getString("profile", "720p") == "1080p") 1 else 0)
            onItemSelectedListener = settingListener { prefs.edit().putString("profile", it).apply() }
        }
        layout.addView(profile)
        layout.addView(TextView(this).apply { text = "Target FPS" })
        val fps = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                arrayOf("15", "20", "30 (experimental)"))
            setSelection(when (prefs.getInt("targetFps", 15)) { 20 -> 1; 30 -> 2; else -> 0 })
            onItemSelectedListener = settingListener { prefs.edit().putInt("targetFps", it.substringBefore(' ').toInt()).apply() }
        }
        layout.addView(fps)
        layout.addView(TextView(this).apply { text = "JPEG quality" })
        val quality = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                arrayOf("60", "70", "80", "90"))
            setSelection(when (prefs.getInt("jpegQuality", 80)) { 60 -> 0; 70 -> 1; 90 -> 3; else -> 2 })
            onItemSelectedListener = settingListener { prefs.edit().putInt("jpegQuality", it.toInt()).apply() }
        }
        layout.addView(quality)
        start = Button(this).apply { text = "Start Streaming"; setOnClickListener { projectionRequest.launch() } }
        stop = Button(this).apply { text = "Stop Streaming"; setOnClickListener { stopService(Intent(this@MainActivity, CaptureService::class.java)); render() } }
        copy = Button(this).apply { text = "Copy URL"; setOnClickListener {
            val value = url.text.toString()
            if (value.startsWith("http")) {
                (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("PixelStream URL", value))
                Toast.makeText(this@MainActivity, "Stream URL copied", Toast.LENGTH_SHORT).show()
            }
        } }
        layout.addView(start); layout.addView(stop); layout.addView(copy)
        setContentView(ScrollView(this).apply { addView(layout) })
    }

    private fun settingListener(onSelected: (String) -> Unit) = object : android.widget.AdapterView.OnItemSelectedListener {
        override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
            parent?.getItemAtPosition(position)?.toString()?.let(onSelected)
        }
    }

    @Deprecated("MediaProjection permission result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CAPTURE && resultCode == RESULT_OK && data != null) {
            val intent = Intent(this, CaptureService::class.java)
                .putExtra(CaptureService.EXTRA_RESULT, resultCode)
                .putExtra(CaptureService.EXTRA_DATA, data)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        } else status.text = "Screen capture permission denied"
    }

    override fun onResume() { super.onResume(); uiHandler.post(refresh) }
    override fun onPause() { uiHandler.removeCallbacks(refresh); super.onPause() }
    private fun render() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork
        val isWifi = network != null && cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val address = if (isWifi) cm.getLinkProperties(network)?.linkAddresses?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress else null
        val prefs = getSharedPreferences("session", MODE_PRIVATE)
        val active = prefs.getBoolean("active", false)
        status.text = if (active) "Streaming — $address:8766" else if (address == null)
            "Stopped — connect to Wi-Fi to stream" else "Stopped — ready on $address:8766"
        url.text = prefs.getString("url", "") ?: ""
        stats.text = prefs.getString("stats", "") ?: ""
    }

    companion object {
        private const val REQUEST_CAPTURE = 4201
        private const val NOTIFICATION_PERMISSION = 4202
    }
}
