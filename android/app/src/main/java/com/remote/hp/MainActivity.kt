package com.remote.hp

import android.app.Activity
import android.app.AlertDialog
import android.content.*
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.*
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : Activity() {
    private lateinit var p: SharedPreferences
    private lateinit var status: TextView; private lateinit var link: TextView; private lateinit var term: TextView
    private lateinit var scroll: ScrollView; private lateinit var run: Button; private lateinit var stop: Button
    private var starting = false
    private val ui = Handler(Looper.getMainLooper())
    private fun installed() = File(filesDir, "web/index.html").exists()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        p = getSharedPreferences("c", 0)
        if (!p.contains("pw")) p.edit().putString("pw", (100000..999999).random().toString()).apply()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 80, 40, 40) }
        fun add(v: android.view.View) = box.addView(v)
        status = TextView(this).apply { textSize = 18f }; add(status)
        run = Button(this).apply { text = "Jalankan Layanan"; setOnClickListener { starting = true; next() } }; add(run)
        stop = Button(this).apply { text = "Matikan Layanan"; setOnClickListener { stopService(Intent(this@MainActivity, ServerService::class.java)); refresh() } }; add(stop)
        add(Button(this).apply { text = "Izin tambahan (kamera, lokasi, galeri, file)"; setOnClickListener { askExtra() } })
        add(Button(this).apply { text = "Aktifkan akses notifikasi (riwayat notif)"; setOnClickListener { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } })
        add(Button(this).apply { text = "Matikan aksesibilitas (opsional)"; setOnClickListener { ControlService.instance?.disableSelf(); Toast.makeText(context, "Aksesibilitas dimatikan", Toast.LENGTH_SHORT).show() } })
        link = TextView(this).apply {
            textSize = 16f; setPadding(0, 24, 0, 24)
            setOnClickListener {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("link", text))
                Toast.makeText(this@MainActivity, "Link disalin", Toast.LENGTH_SHORT).show()
            }
        }; add(link)
        val sw = Switch(this).apply {
            text = "Password"; isChecked = p.getBoolean("pwOn", true)
            setOnCheckedChangeListener { _, on -> p.edit().putBoolean("pwOn", on).apply() }
        }; add(sw)
        val pw = EditText(this).apply { setText(p.getString("pw", "")); inputType = InputType.TYPE_CLASS_TEXT }; add(pw)
        add(Button(this).apply { text = "Simpan password"; setOnClickListener {
            if (pw.text.isNotBlank()) { p.edit().putString("pw", pw.text.toString().trim()).apply(); Toast.makeText(context, "Tersimpan", Toast.LENGTH_SHORT).show() }
        } })
        TextView(this).apply { text = "Terminal (dijalankan sebagai aplikasi ini, bukan root)"; setPadding(0, 24, 0, 0) }.also { add(it) }
        scroll = ScrollView(this)
        term = TextView(this).apply { typeface = android.graphics.Typeface.MONOSPACE; textSize = 12f; setTextIsSelectable(true) }
        scroll.addView(term); box.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val cmd = EditText(this).apply { hint = "\$ perintah"; inputType = InputType.TYPE_CLASS_TEXT; setSingleLine() }
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        fun go() { val c = cmd.text.toString(); if (c.isNotBlank()) { cmd.setText(""); exec(c) } }
        cmd.setOnEditorActionListener { _, _, _ -> go(); true }
        row.addView(cmd, LinearLayout.LayoutParams(0, -2, 1f)); row.addView(Button(this).apply { text = "Run"; setOnClickListener { go() } }); add(row)
        setContentView(box)

        synchronized(Logs.lines) { term.text = Logs.lines.joinToString("\n") + "\n" }
        Logs.listener = { l -> runOnUiThread { term.append(l + "\n"); scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) } } }
        if (!installed()) AlertDialog.Builder(this).setTitle("Install Layanan Control Screen Phone")
            .setMessage("Menyiapkan file server web di dalam aplikasi ini. Tidak perlu Termux.")
            .setCancelable(false)
            .setPositiveButton("Install") { _, _ -> install() }
            .setNegativeButton("Batal") { _, _ -> finish() }.show()
    }

    private fun install() {
        Logs.add("Menginstal layanan...")
        Thread {
            try {
                File(filesDir, "web").mkdirs()
                assets.open("web/index.html").use { i -> File(filesDir, "web/index.html").outputStream().use { i.copyTo(it) } }
                Logs.add("Layanan terinstal.")
            } catch (e: Exception) { Logs.add("Gagal install: ${e.message}") }
            runOnUiThread { refresh() }
        }.start()
    }

    private fun exec(c: String) {
        Logs.add("$ $c")
        Thread {
            try {
                val pr = ProcessBuilder("sh", "-c", c).directory(filesDir).redirectErrorStream(true).start()
                pr.inputStream.bufferedReader().forEachLine { Logs.add(it) }
            } catch (e: Exception) { Logs.add("error: ${e.message}") }
        }.start()
    }

    private fun ip() = try {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }?.hostAddress
    } catch (_: Exception) { null }

    private fun refresh() {
        val on = ServerService.running
        status.text = if (on) "Layanan aktif" else if (installed()) "Layanan mati" else "Layanan belum terinstal"
        run.isEnabled = !on && installed(); stop.isEnabled = on
        link.text = if (on) "http://${ip() ?: "IP-HP"}:${ServerService.PORT}  (ketuk untuk salin)" else ""
    }

    private fun next() {
        if (!starting) return
        val pm = getSystemService(PowerManager::class.java)
        when {
            Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED ->
                requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 2)
            !pm.isIgnoringBatteryOptimizations(packageName) ->
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            !Settings.canDrawOverlays(this) -> {
                Toast.makeText(this, "Izinkan agar aplikasi bisa dibuka dari website", Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
            ControlService.instance == null -> {
                Toast.makeText(this, "Aktifkan \"Control Screen Phone\" di Aksesibilitas", Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            !ServerService.running -> {
                val mpm = getSystemService(MediaProjectionManager::class.java)
                // Android 14+: paksa "seluruh layar" supaya tidak ada pilihan "bagikan satu aplikasi".
                val i = if (Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
                else mpm.createScreenCaptureIntent()
                startActivityForResult(i, 1)
            }
            else -> starting = false
        }
    }

    // Izin opsional untuk Live Cam, GPS, Galeri, dan File Manager. Jika ditolak, Jalankan Layanan tetap jalan.
    private fun askExtra() {
        val want = mutableListOf(android.Manifest.permission.CAMERA, android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) { want.add("android.permission.READ_MEDIA_IMAGES"); want.add("android.permission.READ_MEDIA_VIDEO") }
        else want.add(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        val need = want.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 5) else allFiles()
    }

    private fun allFiles() {
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager())
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        else Toast.makeText(this, "Izin tambahan sudah lengkap", Toast.LENGTH_SHORT).show()
    }

    override fun onRequestPermissionsResult(r: Int, perms: Array<out String>, res: IntArray) { if (r == 5) allFiles() else next() }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        starting = false
        if (req != 1 || res != RESULT_OK || data == null) return
        startForegroundService(Intent(this, ServerService::class.java).putExtra("code", res).putExtra("data", data))
        ui.postDelayed({ refresh() }, 800)
    }

    override fun onResume() { super.onResume(); refresh(); ui.postDelayed({ next() }, 300) }
    override fun onDestroy() { Logs.listener = null; super.onDestroy() }
}
