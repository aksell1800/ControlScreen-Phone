package com.remote.hp

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.camera2.CameraCharacteristics
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.hardware.camera2.CameraManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import android.telecom.TelecomManager
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

// Semua fungsi di sini hanya membaca data perangkat tempat app ini berjalan.
object Api {
    private val FILES: Uri = MediaStore.Files.getContentUri("external")
    private const val T_IMAGE = MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE
    private const val T_VIDEO = MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO

    fun ip(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }?.hostAddress
    } catch (_: Exception) { null }

    fun info(ctx: Context): String {
        // Level baterai: tanya langsung ke BatteryManager (andal di Android baru), siaran sticky hanya cadangan.
        var lvl = -1
        var charging = false
        try {
            val bm = ctx.getSystemService(BatteryManager::class.java)
            val c = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (c in 0..100) lvl = c
            charging = bm.isCharging
        } catch (_: Exception) {}
        if (lvl < 0) try {
            val bi = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val l = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val sc = bi?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            if (l >= 0 && sc > 0) lvl = l * 100 / sc
            val st = bi?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            charging = charging || st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        } catch (_: Exception) {}
        var net = "Tidak diketahui"
        try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            net = when {
                caps == null -> "Tidak terhubung"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Seluler"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                else -> "Lainnya"
            }
        } catch (_: Exception) {}
        var ssid = ""
        if (net == "Wi-Fi") try {
            @Suppress("DEPRECATION")
            ssid = (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo?.ssid?.trim('"') ?: ""
            if (ssid == "<unknown ssid>") ssid = ""
        } catch (_: Exception) {}
        val brand = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        return JSONObject().put("model", "$brand ${Build.MODEL}").put("android", Build.VERSION.RELEASE)
            .put("bat", lvl).put("chg", charging)
            .put("net", net).put("ssid", ssid).put("ip", ip() ?: "").toString()
    }

    // Aplikasi yang tidak boleh diblokir: app ini, sistem, peluncur (supaya tidak terjebak) dan aplikasi telepon.
    fun unblockable(ctx: Context): Set<String> {
        val s = mutableSetOf(ctx.packageName, "com.android.systemui", "android")
        try { ctx.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName?.let { s.add(it) } } catch (_: Exception) {}
        try { ctx.getSystemService(TelecomManager::class.java)?.defaultDialerPackage?.let { s.add(it) } } catch (_: Exception) {}
        return s
    }

    // ---- Senter ----
    @Volatile private var torchOn = false
    private var torchReg = false
    fun torch(ctx: Context, cmd: String?): String {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
            ?: return """{"ok":false,"on":false,"err":"HP ini tidak punya senter"}"""
        if (!torchReg) {
            torchReg = true
            cm.registerTorchCallback(object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(c: String, enabled: Boolean) { if (c == id) torchOn = enabled }
            }, Handler(Looper.getMainLooper()))
        }
        if (cmd != null) {
            val want = when (cmd) { "1" -> true; "0" -> false; else -> !torchOn }
            try { cm.setTorchMode(id, want); torchOn = want }
            catch (e: Exception) { return """{"ok":false,"on":$torchOn,"err":"Senter sedang dipakai kamera"}""" }
        }
        return """{"ok":true,"on":$torchOn}"""
    }

    // Orientasi sensor kamera, dipakai web untuk memutar gambar ke posisi tegak.
    fun camRot(ctx: Context, front: Boolean = false): Int = try {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val ids = cm.cameraIdList
        val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val id = ids.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want } ?: ids.first()
        cm.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    } catch (_: Exception) { 90 }

    // ---- Galeri (hanya foto dan video yang terindeks MediaStore) ----
    fun gallery(ctx: Context, offset: Int, limit: Int): String {
        val items = JSONArray()
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (?,?)")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(T_IMAGE.toString(), T_VIDEO.toString()))
            putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "${MediaStore.Files.FileColumns.DATE_ADDED} DESC")
            putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
            putInt(ContentResolver.QUERY_ARG_OFFSET, offset)
        }
        val proj = arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.MEDIA_TYPE, MediaStore.Files.FileColumns.DATE_ADDED)
        try {
            ctx.contentResolver.query(FILES, proj, args, null)?.use { c ->
                while (c.moveToNext()) items.put(JSONObject().put("id", c.getLong(0)).put("name", c.getString(1) ?: "")
                    .put("video", c.getInt(2) == T_VIDEO).put("t", c.getLong(3)))
            }
        } catch (e: SecurityException) { return """{"err":"Izin galeri belum diberikan di HP itu"}""" }
        return JSONObject().put("items", items).toString()
    }

    fun media(ctx: Context, id: Long): Triple<Uri, String, Long>? {
        val uri = ContentUris.withAppendedId(FILES, id)
        try {
            ctx.contentResolver.query(uri, arrayOf(MediaStore.Files.FileColumns.MIME_TYPE, MediaStore.Files.FileColumns.SIZE),
                "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN ($T_IMAGE,$T_VIDEO)", null, null)?.use { c ->
                if (c.moveToFirst()) return Triple(uri, c.getString(0) ?: "application/octet-stream", c.getLong(1))
            }
        } catch (_: Exception) {}
        return null
    }

    fun thumb(ctx: Context, id: Long): ByteArray? {
        val uri = (media(ctx, id) ?: return null).first
        return try {
            val bmp: Bitmap? = if (Build.VERSION.SDK_INT >= 29) ctx.contentResolver.loadThumbnail(uri, Size(256, 256), null)
            else ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 4 }) }
            bmp?.let { val o = ByteArrayOutputStream(); it.compress(Bitmap.CompressFormat.JPEG, 70, o); o.toByteArray() }
        } catch (_: Exception) { null }
    }

    // ---- File manager (hanya baca, dibatasi di penyimpanan internal) ----
    private fun root(): File = Environment.getExternalStorageDirectory().canonicalFile

    fun resolve(path: String?): File? {
        val r = root()
        val f = try { if (path.isNullOrEmpty()) r else File(path).canonicalFile } catch (_: Exception) { return null }
        return if (f.path == r.path || f.path.startsWith(r.path + File.separator)) f else null
    }

    fun files(path: String?): String {
        val f = resolve(path) ?: return """{"err":"Path tidak diizinkan"}"""
        val list = f.listFiles() ?: return """{"err":"Tidak ada izin akses file, atau folder tidak bisa dibuka"}"""
        val arr = JSONArray()
        list.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() })).forEach {
            arr.put(JSONObject().put("name", it.name).put("dir", it.isDirectory).put("size", if (it.isDirectory) 0L else it.length()))
        }
        val r = root()
        val o = JSONObject().put("path", f.path).put("root", r.path).put("items", arr)
        if (f.path != r.path) o.put("parent", f.parent)
        return o.toString()
    }
}

// Membunyikan HP dengan volume alarm maksimal (tetap bunyi walau mode senyap). Berhenti otomatis setelah 2 menit.
object Ring {
    @Volatile var on = false
    private var mp: MediaPlayer? = null
    private var oldVol = -1
    private var app: Context? = null
    private val h = Handler(Looper.getMainLooper())
    private val auto = Runnable { stop() }

    fun start(ctx: Context) {
        app = ctx.applicationContext
        h.post {
            if (on) return@post
            try {
                val am = ctx.getSystemService(AudioManager::class.java)
                oldVol = am.getStreamVolume(AudioManager.STREAM_ALARM)
                am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
                val uri = RingtoneManager.getActualDefaultRingtoneUri(ctx, RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                mp = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    setDataSource(ctx, uri)
                    isLooping = true
                    prepare()
                    start()
                }
                try { ctx.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 700, 300), 0)) } catch (_: Exception) {}
                on = true
                h.removeCallbacks(auto); h.postDelayed(auto, 120_000)
                Logs.add("HP dibunyikan dari web")
            } catch (e: Exception) { Logs.add("Gagal membunyikan HP: ${e.message}"); stop() }
        }
    }

    fun stop() {
        h.post {
            h.removeCallbacks(auto)
            try { mp?.stop() } catch (_: Exception) {}
            try { mp?.release() } catch (_: Exception) {}
            mp = null
            app?.let { c ->
                try { c.getSystemService(Vibrator::class.java)?.cancel() } catch (_: Exception) {}
                if (oldVol >= 0) try { c.getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_ALARM, oldVol, 0) } catch (_: Exception) {}
            }
            oldVol = -1
            if (on) Logs.add("Bunyi dihentikan")
            on = false
        }
    }
}
