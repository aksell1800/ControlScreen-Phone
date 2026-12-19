package com.remote.hp

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// Riwayat notifikasi disimpan di HP ini saja (berkas notif.json di penyimpanan app).
// Dibatasi MAX entri terbaru supaya tidak membengkak; yang lama otomatis terbuang.
object NotifStore {
    private const val MAX = 200
    private val items = ArrayDeque<JSONObject>()
    private var file: File? = null

    @Synchronized fun init(ctx: Context) {
        if (file != null) return
        file = File(ctx.filesDir, "notif.json")
        try {
            val a = JSONArray(file!!.readText())
            for (i in 0 until a.length()) items.add(a.getJSONObject(i))
        } catch (_: Exception) {}
    }

    @Synchronized fun add(o: JSONObject) {
        val f = items.firstOrNull()
        // Abaikan duplikat beruntun (aplikasi yang memperbarui notifikasi yang sama berkali-kali).
        if (f != null && f.optString("pkg") == o.optString("pkg") && f.optString("title") == o.optString("title") &&
            f.optString("text") == o.optString("text") && o.optLong("t") - f.optLong("t") < 3000) return
        items.addFirst(o)
        while (items.size > MAX) items.removeLast()
        save()
    }

    @Synchronized fun clear() { items.clear(); save() }
    @Synchronized fun json(): JSONArray = JSONArray(items.toList())
    private fun save() { try { file?.writeText(JSONArray(items.toList()).toString()) } catch (_: Exception) {} }
}

class NotifService : NotificationListenerService() {
    override fun onCreate() { super.onCreate(); NotifStore.init(applicationContext) }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        val n = sbn.notification
        // Lewati notifikasi yang terus-menerus (musik, layanan latar) dan ringkasan grup.
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0 || (n.flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        val e = n.extras
        val title = e.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (e.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: e.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return
        val label = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString() }
            catch (_: Exception) { sbn.packageName }
        NotifStore.add(JSONObject().put("app", label).put("pkg", sbn.packageName)
            .put("title", title.take(200)).put("text", text.take(500)).put("t", sbn.postTime))
    }
}
