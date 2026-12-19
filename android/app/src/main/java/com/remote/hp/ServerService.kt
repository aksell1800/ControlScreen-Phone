package com.remote.hp

import android.Manifest
import android.app.*
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.graphics.Point
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.*
import android.provider.MediaStore
import android.provider.Settings
import android.view.Display
import android.webkit.MimeTypeMap
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.Response.Status
import fi.iki.elonen.NanoHTTPD.newChunkedResponse
import fi.iki.elonen.NanoHTTPD.newFixedLengthResponse
import fi.iki.elonen.NanoWSD
import fi.iki.elonen.NanoWSD.WebSocket
import fi.iki.elonen.NanoWSD.WebSocketFrame
import fi.iki.elonen.NanoWSD.WebSocketFrame.CloseCode
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object Logs {
    val lines = ArrayList<String>()
    @Volatile var listener: ((String) -> Unit)? = null
    fun add(s: String) { synchronized(lines) { lines.add(s); if (lines.size > 200) lines.removeAt(0) }; listener?.invoke(s) }
}

// ID unik perangkat ini, dibuat sekali per proses.
private val DEVICE_ID: String = (100000000..999999999).random().toString()

// Hanya sumber yang boleh memanggil API sensitif (galeri, file) dari halaman web: alamat jaringan lokal.
private val LAN_ORIGIN = Regex("""^http://(localhost|127\.0\.0\.1|192\.168\.\d+\.\d+|10\.\d+\.\d+\.\d+|172\.(1[6-9]|2\d|3[01])\.\d+\.\d+|100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.\d+\.\d+)(:\d+)?$""")

// Endpoint ini SELALU meminta password aplikasi, walau saklar password umum dimatikan.
private val STRICT = setOf("/api/notif", "/api/notifclear")

// Menangkap live camera (Camera2) dalam format YUV lalu mengompres ke JPEG di sini.
// Jauh lebih ringan dibanding meminta JPEG langsung dari sensor, jadi gambar lebih lancar.
private class CameraCapturer(private val ctx: android.content.Context, private val front: Boolean, private val onFrame: (ByteArray) -> Unit) {
    private val cm = ctx.getSystemService(CameraManager::class.java)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var ht: HandlerThread? = null
    @Volatile var active = false
    private var lastSent = 0L
    private var nv21 = ByteArray(0)
    private val out = ByteArrayOutputStream(1 shl 16)

    fun start() {
        if (ctx.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) { Logs.add("Izin kamera belum diberikan"); return }
        ht = HandlerThread("cam").also { it.start() }
        val handler = Handler(ht!!.looper)
        val ids = cm.cameraIdList
        val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val id = ids.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want } ?: ids.firstOrNull()
        if (id == null) { Logs.add("Kamera tidak ditemukan"); return }
        val sizes = cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.YUV_420_888)
        val size = sizes?.filter { it.width <= 960 && it.height <= 720 }?.maxByOrNull { it.width * it.height }
            ?: sizes?.minByOrNull { it.width * it.height }
        if (size == null) { Logs.add("Ukuran kamera tidak tersedia"); return }
        nv21 = ByteArray(size.width * size.height * 3 / 2)
        reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).also {
            it.setOnImageAvailableListener({ r -> onImage(r) }, handler)
        }
        try {
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    try {
                        val surface = reader!!.surface
                        d.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                try {
                                    session = s
                                    val req = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(surface)
                                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                    }
                                    s.setRepeatingRequest(req.build(), null, handler)
                                    active = true
                                } catch (e: Exception) { Logs.add("Gagal mulai kamera: ${e.message}") }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) { Logs.add("Gagal konfigurasi kamera") }
                        }, handler)
                    } catch (e: Exception) { Logs.add("Gagal buka sesi kamera: ${e.message}") }
                }
                override fun onDisconnected(d: CameraDevice) { d.close() }
                override fun onError(d: CameraDevice, e: Int) { d.close(); Logs.add("Error kamera: $e") }
            }, handler)
        } catch (e: SecurityException) { Logs.add("Izin kamera ditolak") }
    }

    private fun onImage(r: ImageReader) {
        val img = r.acquireLatestImage() ?: return
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastSent < 50) return
            lastSent = now
            val w = img.width; val h = img.height
            toNv21(img)
            out.reset()
            YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 55, out)
            onFrame(out.toByteArray())
        } catch (e: Exception) { Logs.add("Frame kamera gagal: ${e.message}") }
        finally { img.close() }
    }

    private fun toNv21(img: Image) {
        val w = img.width; val h = img.height
        val yp = img.planes[0]; val up = img.planes[1]; val vp = img.planes[2]
        val yb = yp.buffer; val ub = up.buffer; val vb = vp.buffer
        var pos = 0
        if (yp.rowStride == w) { yb.position(0); yb.get(nv21, 0, w * h); pos = w * h }
        else for (r in 0 until h) { yb.position(r * yp.rowStride); yb.get(nv21, pos, w); pos += w }
        for (r in 0 until h / 2) {
            var ui = r * up.rowStride; var vi = r * vp.rowStride
            for (c in 0 until w / 2) {
                nv21[pos++] = vb.get(vi); nv21[pos++] = ub.get(ui)
                ui += up.pixelStride; vi += vp.pixelStride
            }
        }
    }

    fun stop() {
        active = false
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        ht?.quitSafely()
        session = null; device = null; reader = null
    }
}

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

    // ---- Live Cam ----
    private val camClients = CopyOnWriteArrayList<Ws>()
    private var camCap: CameraCapturer? = null
    @Volatile private var lastCam: ByteArray? = null

    private val camLock = Object()
    @Volatile private var camLatest: ByteArray? = null
    private var camSender: Thread? = null
    @Volatile private var camFront = false

    // Kamera hanya menyala saat ada yang menonton. Frame dikirim lewat thread sendiri
    // dengan pola "hanya frame terbaru" supaya klien lambat tidak membuat antrean dan lag.
    private fun ensureCamStarted() {
        if (camCap != null) return
        camSender = Thread {
            try {
                while (true) {
                    val f: ByteArray
                    synchronized(camLock) { while (camLatest == null) camLock.wait(); f = camLatest!!; camLatest = null }
                    for (c in camClients) c.offer(f)
                }
            } catch (_: InterruptedException) {}
        }.also { it.start() }
        camCap = newCap().also { it.start() }
    }

    private fun newCap() = CameraCapturer(this, camFront) { jpg ->
        lastCam = jpg
        synchronized(camLock) { camLatest = jpg; camLock.notify() }
    }

    private fun maybeStopCam() {
        if (camClients.isEmpty()) { camCap?.stop(); camCap = null; lastCam = null; camSender?.interrupt(); camSender = null; camLatest = null; camFront = false }
    }

    // Ganti kamera depan/belakang tanpa memutus koneksi penonton.
    private fun switchCam(front: Boolean) {
        if (camClients.isEmpty() || camFront == front) return
        camFront = front
        camCap?.stop(); camCap = null; lastCam = null
        camCap = newCap().also { it.start() }
        val m = """{"t":"cam","rot":${Api.camRot(this, front)},"front":$front}"""
        for (c in camClients) c.offerMeta(m)
    }

    // ---- GPS (lokal: hanya membaca lokasi perangkat tempat layanan ini berjalan) ----
    // Pembaruan lokasi hanya dinyalakan saat web sedang menanyakan lokasi (dan mati sendiri 60 detik
    // setelah permintaan terakhir) supaya baterai hemat. Listener didaftarkan walau GPS sedang mati,
    // jadi begitu GPS dinyalakan, lokasi langsung terdeteksi tanpa perlu menjalankan ulang layanan.
    private var locMgr: LocationManager? = null
    @Volatile private var lastLoc: Location? = null
    @Volatile private var locOn = false
    private val locStopper = Runnable { stopLocation() }
    private val locListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val c = lastLoc
            // Jangan biarkan titik jaringan yang kurang akurat menimpa titik GPS yang baru.
            if (c == null || location.provider == LocationManager.GPS_PROVIDER || location.time - c.time > 30_000 || location.accuracy <= c.accuracy) lastLoc = location
        }
        @Deprecated("") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    // Dipanggil dari thread server setiap ada permintaan lokasi.
    private fun ensureLocation() {
        main.removeCallbacks(locStopper)
        main.postDelayed(locStopper, 60_000)
        if (!locOn) main.post { startLocation() }
    }

    private fun startLocation() {
        if (locOn || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val lm = getSystemService(LocationManager::class.java) ?: return
        locMgr = lm
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                lm.requestLocationUpdates(p, 2000L, 0f, locListener, main.looper)
                locOn = true
                val k = lm.getLastKnownLocation(p)
                val c = lastLoc
                if (k != null && (c == null || k.time > c.time)) lastLoc = k
            } catch (_: Exception) {}
        }
    }

    private fun stopLocation() {
        try { locMgr?.removeUpdates(locListener) } catch (_: Exception) {}
        locOn = false
    }

    private fun gpsJson(): String {
        ensureLocation()
        val perm = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val enabled = try {
            val lm = getSystemService(LocationManager::class.java)
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) { false }
        val o = JSONObject().put("perm", perm).put("off", !enabled)
        val l = lastLoc
        if (l != null) o.put("ok", true).put("lat", l.latitude).put("lng", l.longitude).put("acc", l.accuracy).put("time", l.time)
        else o.put("ok", false)
        return o.toString()
    }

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
                    for (c in clients) c.offer(f)
                }
            } catch (_: InterruptedException) {}
        }.also { it.start() }

        try { srv = Srv().also { it.start(0, false) } }
        catch (e: IOException) { Logs.add("Gagal start server: ${e.message}"); stopSelf(); return START_NOT_STICKY }
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "remote:srv").apply { acquire() }
        startDiscovery()
        NotifStore.init(applicationContext)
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
                for (c in clients) c.offerMeta(meta)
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

    private fun qi(s: IHTTPSession, k: String, d: Int) = s.parameters[k]?.firstOrNull()?.toIntOrNull() ?: d
    private fun ql(s: IHTTPSession, k: String) = s.parameters[k]?.firstOrNull()?.toLongOrNull() ?: -1L
    private fun notFound(): Response = newFixedLengthResponse(Status.NOT_FOUND, "text/plain", "404")

    private fun mediaResp(s: IHTTPSession): Response {
        val m = Api.media(this, ql(s, "id")) ?: return notFound()
        val st = contentResolver.openInputStream(m.first) ?: return notFound()
        val r = if (m.third > 0) newFixedLengthResponse(Status.OK, m.second, st, m.third) else newChunkedResponse(Status.OK, m.second, st)
        if (s.parameters["dl"] != null) r.addHeader("Content-Disposition", "attachment")
        return r
    }

    private fun downloadResp(s: IHTTPSession): Response {
        val f = Api.resolve(s.parameters["path"]?.firstOrNull())?.takeIf { it.isFile } ?: return notFound()
        return try {
            val r = newFixedLengthResponse(Status.OK, "application/octet-stream", FileInputStream(f), f.length())
            r.addHeader("Content-Disposition", "attachment; filename*=UTF-8''" + Uri.encode(f.name))
            r
        } catch (e: Exception) { newFixedLengthResponse(Status.FORBIDDEN, "text/plain", "File tidak bisa dibaca") }
    }

    private fun openResp(s: IHTTPSession): Response {
        val pkg = s.parameters["pkg"]?.firstOrNull() ?: return notFound()
        val ok = ControlService.instance != null
        if (ok) main.post { try { ControlService.instance?.run(JSONObject().put("a", "open").put("pkg", pkg)) } catch (_: Exception) {} }
        return newFixedLengthResponse(Status.OK, "application/json", """{"ok":$ok}""")
    }

    // Isi body PUT sebagai berkas sementara (untuk file besar, tidak dimuat ke memori).
    private fun putFile(s: IHTTPSession): File? {
        if (s.method != Method.PUT) return null
        val files = HashMap<String, String>()
        return try { s.parseBody(files); files["content"]?.let { File(it) } } catch (e: Exception) { null }
    }

    private fun uploadResp(s: IHTTPSession): Response {
        val tmp = putFile(s) ?: return json("""{"ok":false,"err":"Isi file tidak terbaca"}""")
        try {
            val given = File(s.parameters["name"]?.firstOrNull().orEmpty()).name
            var name = given.map { if (it in "\\/:*?\"<>|" || it < ' ') '_' else it }.joinToString("").take(120)
            if (name.isBlank()) name = "file"
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
            val where: String
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Control Screen Phone")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    ?: return json("""{"ok":false,"err":"Gagal membuat file di HP"}""")
                contentResolver.openOutputStream(uri)?.use { out -> FileInputStream(tmp).use { it.copyTo(out) } }
                cv.clear(); cv.put(MediaStore.MediaColumns.IS_PENDING, 0)
                contentResolver.update(uri, cv, null, null)
                where = "Download/Control Screen Phone"
            } else {
                val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                tmp.copyTo(File(dir, name), overwrite = true)
                where = dir.path
            }
            Logs.add("File diterima: $name")
            return json(JSONObject().put("ok", true).put("name", name).put("where", where).toString())
        } catch (e: Exception) {
            return json(JSONObject().put("ok", false).put("err", "Gagal menyimpan: ${e.message}").toString())
        } finally { tmp.delete() }
    }

    private fun ringResp(s: IHTTPSession): Response {
        val want = when (s.parameters["on"]?.firstOrNull()) { "1" -> true; "0" -> false; "toggle" -> !Ring.on; else -> Ring.on }
        if (want != Ring.on) { if (want) Ring.start(this) else Ring.stop() }
        return json("""{"ok":true,"on":$want}""")
    }

    private fun blockedJson(): String {
        val p = getSharedPreferences("c", 0)
        return JSONObject().put("list", JSONArray((p.getStringSet("blocked", emptySet()) ?: emptySet()).toList()))
            .put("mode", p.getString("blockMode", "home")).toString()
    }

    private fun blockResp(s: IHTTPSession): Response {
        val pkg = s.parameters["pkg"]?.firstOrNull().orEmpty()
        val on = s.parameters["on"]?.firstOrNull() == "1"
        if (pkg.isEmpty()) return json("""{"ok":false,"err":"Paket kosong"}""")
        if (on && pkg in Api.unblockable(this)) return json("""{"ok":false,"err":"Aplikasi ini tidak boleh diblokir (peluncur, telepon, atau sistem)"}""")
        val p = getSharedPreferences("c", 0)
        val set = HashSet<String>(p.getStringSet("blocked", emptySet()) ?: emptySet())
        if (on) set.add(pkg) else set.remove(pkg)
        p.edit().putStringSet("blocked", set).apply()
        return json("""{"ok":true}""")
    }

    private fun notifEnabled(): Boolean =
        Settings.Secure.getString(contentResolver, "enabled_notification_listeners")?.contains(packageName) == true

    private fun json(s: String): Response = newFixedLengthResponse(Status.OK, "application/json", s)

    // Isi body PUT disimpan NanoHTTPD ke berkas sementara; dibaca lalu dihapus.
    private fun putBody(s: IHTTPSession): ByteArray? {
        if (s.method != Method.PUT) return null
        val files = HashMap<String, String>()
        return try {
            s.parseBody(files)
            val f = files["content"]?.let { File(it) } ?: return null
            try { f.readBytes() } finally { f.delete() }
        } catch (e: Exception) { null }
    }

    private fun clipSet(s: IHTTPSession): Response {
        val body = putBody(s) ?: return json("""{"ok":false,"err":"Gunakan PUT dengan isi teks"}""")
        val text = String(body, Charsets.UTF_8)
        main.post { try { getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Control Screen Phone", text)) } catch (_: Exception) {} }
        return json("""{"ok":true}""")
    }

    private fun clipGet(): Response {
        val inst = ControlService.instance ?: return json("""{"ok":false,"err":"Aksesibilitas belum aktif di HP itu"}""")
        val latch = CountDownLatch(1)
        ClipHolder.text = null; ClipHolder.latch = latch
        main.post { try { inst.startActivity(Intent(inst, ClipActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { latch.countDown() } }
        latch.await(2500, TimeUnit.MILLISECONDS)
        val t = ClipHolder.text
        return json(JSONObject().put("ok", t != null).put("text", t ?: "")
            .put("err", if (t == null) "Gagal membaca clipboard. Pastikan izin tampil di atas aplikasi lain aktif." else "").toString())
    }

    private fun urlResp(s: IHTTPSession): Response {
        val u = s.parameters["u"]?.firstOrNull()?.trim().orEmpty()
        if (u.isEmpty()) return json("""{"ok":false,"err":"Alamat kosong"}""")
        val ok = ControlService.instance != null
        if (ok) main.post { try { ControlService.instance?.run(JSONObject().put("a", "url").put("u", u)) } catch (_: Exception) {} }
        return json("""{"ok":$ok}""")
    }

    private fun wallpaperResp(s: IHTTPSession): Response {
        val body = putBody(s) ?: return json("""{"ok":false,"err":"Gunakan PUT dengan isi gambar"}""")
        val bmp = BitmapFactory.decodeByteArray(body, 0, body.size) ?: return json("""{"ok":false,"err":"Gambar tidak valid"}""")
        val flags = when (s.parameters["which"]?.firstOrNull()) {
            "home" -> WallpaperManager.FLAG_SYSTEM
            "lock" -> WallpaperManager.FLAG_LOCK
            else -> WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
        }
        return try {
            WallpaperManager.getInstance(this).setBitmap(bmp, null, true, flags)
            json("""{"ok":true}""")
        } catch (e: Exception) { json(JSONObject().put("ok", false).put("err", "Gagal mengganti wallpaper: ${e.message}").toString()) }
    }

    inner class Srv : NanoWSD(PORT) {
        override fun serveHttp(s: IHTTPSession): Response {
            val prefs = getSharedPreferences("c", 0)
            val ok = !prefs.getBoolean("pwOn", true) || s.parameters["pw"]?.firstOrNull() == prefs.getString("pw", "")
            val resp = when {
                s.method == Method.OPTIONS -> newFixedLengthResponse(Status.NO_CONTENT, "text/plain", "")
                s.uri == "/" -> newFixedLengthResponse(Status.OK, "text/html; charset=utf-8", File(filesDir, "web/index.html").readText())
                !ok -> newFixedLengthResponse(Status.UNAUTHORIZED, "text/plain", "password salah")
                s.uri in STRICT && s.parameters["pw"]?.firstOrNull() != prefs.getString("pw", "") -> newFixedLengthResponse(Status.UNAUTHORIZED, "text/plain", "password salah")
                s.uri == "/api/apps" -> newFixedLengthResponse(Status.OK, "application/json", apps())
                s.uri == "/api/devices" -> newFixedLengthResponse(Status.OK, "application/json", devicesJson())
                s.uri == "/api/ping" -> json("""{"ok":true}""")
                s.uri == "/api/gps" -> newFixedLengthResponse(Status.OK, "application/json", gpsJson())
                s.uri == "/api/info" -> newFixedLengthResponse(Status.OK, "application/json", Api.info(this@ServerService))
                s.uri == "/api/torch" -> newFixedLengthResponse(Status.OK, "application/json", Api.torch(this@ServerService, s.parameters["on"]?.firstOrNull()))
                s.uri == "/api/open" -> openResp(s)
                s.uri == "/api/gallery" -> newFixedLengthResponse(Status.OK, "application/json", Api.gallery(this@ServerService, qi(s, "offset", 0), qi(s, "limit", 60).coerceIn(1, 200)))
                s.uri == "/api/thumb" -> Api.thumb(this@ServerService, ql(s, "id"))?.let { newFixedLengthResponse(Status.OK, "image/jpeg", ByteArrayInputStream(it), it.size.toLong()) } ?: notFound()
                s.uri == "/api/media" -> mediaResp(s)
                s.uri == "/api/files" -> newFixedLengthResponse(Status.OK, "application/json", Api.files(s.parameters["path"]?.firstOrNull()))
                s.uri == "/api/download" -> downloadResp(s)
                s.uri == "/api/url" -> urlResp(s)
                s.uri == "/api/clip" -> if (s.method == Method.PUT) clipSet(s) else clipGet()
                s.uri == "/api/wallpaper" -> wallpaperResp(s)
                s.uri == "/api/notif" -> json(JSONObject().put("enabled", notifEnabled()).put("items", NotifStore.json()).toString())
                s.uri == "/api/notifclear" -> { NotifStore.clear(); json("""{"ok":true}""") }
                s.uri == "/api/upload" -> uploadResp(s)
                s.uri == "/api/ring" -> ringResp(s)
                s.uri == "/api/blocked" -> json(blockedJson())
                s.uri == "/api/block" -> blockResp(s)
                s.uri == "/api/blockmode" -> { prefs.edit().putString("blockMode", if (s.parameters["m"]?.firstOrNull() == "allow") "allow" else "home").apply(); json("""{"ok":true}""") }
                else -> newFixedLengthResponse(Status.NOT_FOUND, "text/plain", "404")
            }
            // Izinkan halaman dari HP lain (daftar perangkat) memanggil API HP ini.
            val origin = s.headers["origin"]
            if (origin != null && LAN_ORIGIN.matches(origin)) { resp.addHeader("Access-Control-Allow-Origin", origin); resp.addHeader("Vary", "Origin"); resp.addHeader("Access-Control-Allow-Methods", "GET, PUT, OPTIONS"); resp.addHeader("Access-Control-Allow-Headers", "Content-Type") }
            return resp
        }
        override fun openWebSocket(h: IHTTPSession): WebSocket = Ws(h)
    }

    inner class Ws(h: IHTTPSession) : WebSocket(h) {
        private val mode = h.parameters["mode"]?.firstOrNull() ?: "screen"

        // Setiap klien punya thread pengirim sendiri dengan slot "frame terbaru".
        // Klien yang lambat atau macet hanya melewatkan frame miliknya, tidak menahan klien lain
        // dan tidak menahan thread penangkap layar/kamera.
        private val slot = Object()
        @Volatile private var next: ByteArray? = null
        @Volatile private var metaNext: String? = null
        @Volatile private var pumpOn = false

        fun offer(f: ByteArray) { synchronized(slot) { next = f; slot.notifyAll() } }
        fun offerMeta(m: String) { synchronized(slot) { metaNext = m; slot.notifyAll() } }

        private fun startPump() {
            if (pumpOn) return
            pumpOn = true
            Thread {
                try {
                    while (pumpOn) {
                        var m: String? = null
                        var f: ByteArray? = null
                        synchronized(slot) {
                            while (pumpOn && next == null && metaNext == null) slot.wait()
                            m = metaNext; metaNext = null
                            f = next; next = null
                        }
                        m?.let { send(it) }
                        f?.let { send(it) }
                    }
                } catch (_: Exception) {
                    pumpOn = false; clients.remove(this@Ws); camClients.remove(this@Ws)
                }
            }.also { it.isDaemon = true; it.start() }
        }

        private fun stopPump() { pumpOn = false; synchronized(slot) { slot.notifyAll() } }
        override fun onOpen() {
            val pr = getSharedPreferences("c", 0)
            if (pr.getBoolean("pwOn", true) && handshakeRequest.parameters["pw"]?.firstOrNull() != pr.getString("pw", "")) { close(CloseCode.PolicyViolation, "pw", false); return }
            startPump()
            if (mode == "cam") {
                camClients.add(this); ensureCamStarted(); Logs.add("Klien live cam terhubung (${camClients.size})")
                try { send("""{"t":"cam","rot":${Api.camRot(this@ServerService, camFront)},"front":$camFront}"""); lastCam?.let { send(it) } } catch (_: IOException) {}
            } else {
                clients.add(this); Logs.add("Klien layar terhubung (${clients.size})")
                try { send(meta); last?.let { send(it) } } catch (_: IOException) {}
            }
        }
        override fun onClose(c: CloseCode?, r: String?, remote: Boolean) {
            stopPump()
            if (mode == "cam") { camClients.remove(this); maybeStopCam(); Logs.add("Klien live cam putus") }
            else { clients.remove(this); Logs.add("Klien layar putus") }
        }
        override fun onMessage(m: WebSocketFrame) {
            m.setUnmasked()
            try {
                val j = JSONObject(m.textPayload)
                if (j.optString("a") == "cam") main.post { switchCam(j.optString("facing") == "front") }
                else main.post { try { ControlService.instance?.run(j) } catch (_: Exception) {} }
            } catch (_: Exception) {}
        }
        override fun onPong(p: WebSocketFrame?) {}
        override fun onException(e: IOException?) { stopPump(); clients.remove(this); camClients.remove(this) }
    }

    override fun onDestroy() {
        running = false
        stopDiscovery(); stopLocation()
        camCap?.stop(); camCap = null; camSender?.interrupt()
        sender?.interrupt(); srv?.stop()
        display?.release(); reader?.close(); projection?.stop(); ht?.quitSafely()
        wake?.let { if (it.isHeld) it.release() }
        Ring.stop()
        Logs.add("Layanan dimatikan")
        super.onDestroy()
    }
}
