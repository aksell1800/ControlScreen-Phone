package com.remote.hp

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.*
import android.view.Display
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.Response.Status
import fi.iki.elonen.NanoHTTPD.newFixedLengthResponse
import fi.iki.elonen.NanoWSD
import fi.iki.elonen.NanoWSD.WebSocket
import fi.iki.elonen.NanoWSD.WebSocketFrame
import fi.iki.elonen.NanoWSD.WebSocketFrame.CloseCode
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

object Logs {
    val lines = ArrayList<String>()
    @Volatile var listener: ((String) -> Unit)? = null
    fun add(s: String) { synchronized(lines) { lines.add(s); if (lines.size > 200) lines.removeAt(0) }; listener?.invoke(s) }
}

// ID unik perangkat ini, dibuat sekali per proses.
private val DEVICE_ID: String = (100000000..999999999).random().toString()

class ServerService : Service() {
    companion object {
        @Volatile var running = false
        const val PORT = 8080
        const val DISCOVERY_PORT = 47800
    }

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var ht: HandlerThread? = null
    private var sender: Thread? = null
    private var srv: Srv? = null
    private var wake: PowerManager.WakeLock? = null
    private val clients = CopyOnWriteArrayList<Ws>()
    private val lock = Object()
    @Volatile private var latest: ByteArray? = null
    @Volatile private var last: ByteArray? = null
    @Volatile private var meta = "{}"
    private var bmp: Bitmap? = null
    private val out = ByteArrayOutputStream(1 shl 17)
    private var w = 0; private var h = 0; private var lastEnc = 0L

    // Perangkat lain yang terdeteksi lewat broadcast UDP: id -> (nama, ip, saat terakhir terlihat)
    private val peers = ConcurrentHashMap<String, Triple<String, String, Long>>()
    private var discThread: Thread? = null
    private var discSocket: DatagramSocket? = null
    @Volatile private var discRun = false

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (i == null || i.action == "stop") { stopSelf(); return START_NOT_STICKY }
        if (running) return START_NOT_STICKY
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("r", "Control Screen Phone", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, ServerService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "r").setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Layanan kontrol layar aktif (port $PORT)")
            .addAction(Notification.Action.Builder(null, "Matikan", stop).build()).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) else startForeground(1, n)

        @Suppress("DEPRECATION")
        val data = i.getParcelableExtra<Intent>("data")!!
        projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(i.getIntExtra("code", 0), data)
        projection!!.registerCallback(object : MediaProjection.Callback() { override fun onStop() { stopSelf() } }, main)
        ht = HandlerThread("cap").also { it.start() }
        startCapture()

        sender = Thread {
            try {
                while (true) {
                    val f: ByteArray
                    synchronized(lock) { while (latest == null) lock.wait(); f = latest!!; latest = null }
                    for (c in clients) try { c.send(f) } catch (e: Exception) { clients.remove(c) }
                }
            } catch (_: InterruptedException) {}
        }.also { it.start() }

        try { srv = Srv().also { it.start(0, false) } }
        catch (e: IOException) { Logs.add("Gagal start server: ${e.message}"); stopSelf(); return START_NOT_STICKY }
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "remote:srv").apply { acquire() }
        startDiscovery()
        running = true
        Logs.add("Server berjalan di port $PORT")
        return START_NOT_STICKY
    }

    private fun myName(): String = Build.MODEL ?: "HP"

    // Broadcast UDP: setiap HP yang sedang menjalankan layanan ini saling mengumumkan diri
    // supaya web bisa menampilkan daftar perangkat yang terhubung di jaringan yang sama.
    private fun startDiscovery() {
        discRun = true
        discThread = Thread {
            try {
                val s = DatagramSocket(null)
                s.reuseAddress = true
                s.broadcast = true
                s.bind(InetSocketAddress(DISCOVERY_PORT))
                discSocket = s
                val wifi = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager
                val mcLock = wifi?.createMulticastLock("rc")?.apply { setReferenceCounted(true); acquire() }
                val announce = Thread {
                    while (discRun) {
                        try {
                            val msg = JSONObject().put("id", DEVICE_ID).put("name", myName()).put("port", PORT).toString().toByteArray()
                            s.send(DatagramPacket(msg, msg.size, InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT))
                        } catch (_: Exception) {}
                        try { Thread.sleep(2500) } catch (_: InterruptedException) { return@Thread }
                    }
                }.also { it.isDaemon = true; it.start() }
                val buf = ByteArray(512)
                while (discRun) {
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        s.receive(p)
                        val j = JSONObject(String(p.data, 0, p.length))
                        val id = j.optString("id")
                        if (id.isNotEmpty() && id != DEVICE_ID)
                            peers[id] = Triple(j.optString("name", "HP"), p.address.hostAddress ?: "", SystemClock.elapsedRealtime())
                    } catch (e: Exception) { if (discRun) Logs.add("Deteksi perangkat berhenti sementara: ${e.message}") }
                }
                announce.interrupt(); mcLock?.release()
            } catch (e: Exception) { Logs.add("Gagal buka deteksi perangkat: ${e.message}") }
        }.also { it.start() }
    }

    private fun stopDiscovery() { discRun = false; discSocket?.close(); discThread?.interrupt() }

    private fun devicesJson(): String {
        val now = SystemClock.elapsedRealtime()
        val arr = JSONArray().put(JSONObject().put("id", DEVICE_ID).put("name", myName() + " (ini)").put("ip", selfIp() ?: "").put("port", PORT))
        for ((id, v) in peers) if (now - v.third < 8000) arr.put(JSONObject().put("id", id).put("name", v.first).put("ip", v.second).put("port", PORT))
        return JSONObject().put("t", "devices").put("list", arr).toString()
    }

    private fun selfIp(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }?.hostAddress
    } catch (_: Exception) { null }

    private fun startCapture() {
        val r = Point()
        @Suppress("DEPRECATION")
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(r)
        val sc = minOf(1f, 720f / minOf(r.x, r.y))
        w = (r.x * sc).toInt(); h = (r.y * sc).toInt()
        val old = reader
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).also { it.setOnImageAvailableListener({ onImage(it) }, Handler(ht!!.looper)) }
        val dpi = resources.displayMetrics.densityDpi
        if (display == null) display = projection!!.createVirtualDisplay("rc", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, null)
        else { display!!.resize(w, h, dpi); display!!.surface = reader!!.surface }
        old?.close(); bmp = null
    }

    override fun onConfigurationChanged(c: Configuration) { if (running) startCapture() }

    private fun onImage(r: ImageReader) {
        val img = r.acquireLatestImage() ?: return
        try {
            val now = SystemClock.elapsedRealtime()
            if (clients.isEmpty() && now - lastEnc < 1000) return
            lastEnc = now
            val p = img.planes[0]; val fw = p.rowStride / p.pixelStride
            var b = bmp
            if (b == null || b.width != fw || b.height != img.height) {
                b = Bitmap.createBitmap(fw, img.height, Bitmap.Config.ARGB_8888); bmp = b
                meta = """{"t":"meta","w":${img.width},"h":${img.height},"fw":$fw}"""
                for (c in clients) try { c.send(meta) } catch (_: Exception) {}
            }
            b.copyPixelsFromBuffer(p.buffer)
            out.reset(); b.compress(Bitmap.CompressFormat.JPEG, 60, out)
            val f = out.toByteArray()
            synchronized(lock) { latest = f; last = f; lock.notify() }
        } finally { img.close() }
    }

    private fun apps(): String {
        val pm = packageManager
        val list = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }.sortedBy { it.first.lowercase() }
        return JSONArray().apply { list.forEach { put(JSONObject().put("n", it.first).put("p", it.second)) } }.toString()
    }

    inner class Srv : NanoWSD(PORT) {
        override fun serveHttp(s: IHTTPSession): Response {
            val prefs = getSharedPreferences("c", 0)
            val ok = !prefs.getBoolean("pwOn", true) || s.parameters["pw"]?.firstOrNull() == prefs.getString("pw", "")
            return when {
                s.uri == "/" -> newFixedLengthResponse(Status.OK, "text/html; charset=utf-8", File(filesDir, "web/index.html").readText())
                !ok -> newFixedLengthResponse(Status.UNAUTHORIZED, "text/plain", "password salah")
                s.uri == "/api/apps" -> newFixedLengthResponse(Status.OK, "application/json", apps())
                s.uri == "/api/devices" -> newFixedLengthResponse(Status.OK, "application/json", devicesJson())
                else -> newFixedLengthResponse(Status.NOT_FOUND, "text/plain", "404")
            }
        }
        override fun openWebSocket(h: IHTTPSession): WebSocket = Ws(h)
    }

    inner class Ws(h: IHTTPSession) : WebSocket(h) {
        override fun onOpen() {
            val pr = getSharedPreferences("c", 0)
            if (pr.getBoolean("pwOn", true) && handshakeRequest.parameters["pw"]?.firstOrNull() != pr.getString("pw", "")) { close(CloseCode.PolicyViolation, "pw", false); return }
            clients.add(this); Logs.add("Klien terhubung (${clients.size})")
            try { send(meta); last?.let { send(it) } } catch (_: IOException) {}
        }
        override fun onClose(c: CloseCode?, r: String?, remote: Boolean) { clients.remove(this); Logs.add("Klien putus") }
        override fun onMessage(m: WebSocketFrame) {
            m.setUnmasked()
            try { val j = JSONObject(m.textPayload); main.post { try { ControlService.instance?.run(j) } catch (_: Exception) {} } } catch (_: Exception) {}
        }
        override fun onPong(p: WebSocketFrame?) {}
        override fun onException(e: IOException?) { clients.remove(this) }
    }

    override fun onDestroy() {
        running = false
        stopDiscovery()
        sender?.interrupt(); srv?.stop()
        display?.release(); reader?.close(); projection?.stop(); ht?.quitSafely()
        wake?.let { if (it.isHeld) it.release() }
        ControlService.instance?.disableSelf()
        Logs.add("Layanan dimatikan")
        super.onDestroy()
    }
}
