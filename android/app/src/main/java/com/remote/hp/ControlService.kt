package com.remote.hp

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.content.Intent
import android.graphics.Path
import android.net.Uri
import android.os.SystemClock
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject

class ControlService : AccessibilityService() {
    companion object {
        @Volatile var instance: ControlService? = null
        @Volatile var blockShowing = false
        val snooze = HashMap<String, Long>()
    }
    override fun onServiceConnected() { instance = this }
    override fun onDestroy() { instance = null; super.onDestroy() }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || blockShowing) return
        val pkg = event.packageName?.toString() ?: return
        val blocked = getSharedPreferences("c", 0).getStringSet("blocked", null) ?: return
        if (pkg !in blocked || pkg in Api.unblockable(this)) return
        if (SystemClock.elapsedRealtime() < (snooze[pkg] ?: 0L)) return
        blockShowing = true
        try { startActivity(Intent(this, BlockActivity::class.java).putExtra("pkg", pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)) }
        catch (_: Exception) { blockShowing = false }
    }
    override fun onInterrupt() {}

    private var stroke: StrokeDescription? = null
    private var active = false; private var busy = false; private var up = false
    private var gen = 0; private var busySince = 0L
    private var lx = 0f; private var ly = 0f; private var tx = 0f; private var ty = 0f

    private fun px(c: JSONObject, k: String, max: Int) = (c.getDouble(k) * (max - 1)).toFloat().coerceAtLeast(0f)

    fun run(c: JSONObject) {
        when (c.optString("a")) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recent" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "vol" -> getSystemService(AudioManager::class.java).adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (c.getInt("d") > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI)
            "open" -> packageManager.getLaunchIntentForPackage(c.getString("pkg"))
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { startActivity(it) }
            "url" -> {
                var u = c.optString("u").trim()
                if (u.isNotEmpty()) {
                    if (!Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(u)) u = "https://$u"
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                }
            }
            "touch" -> {
                val s = Point()
                @Suppress("DEPRECATION")
                getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(s)
                val x = px(c, "x", s.x); val y = px(c, "y", s.y)
                when (c.getString("p")) {
                    "d" -> { gen++; busy = false; active = true; up = false; stroke = null; lx = x; ly = y; tx = x; ty = y; dispatch() }
                    "m" -> { tx = x; ty = y; if (busy && System.currentTimeMillis() - busySince > 1000) busy = false; if (!busy) dispatch() }
                    "u" -> { tx = x; ty = y; up = true; if (busy && System.currentTimeMillis() - busySince > 1000) busy = false; if (!busy) dispatch() }
                }
            }
        }
    }

    // Jari tetap "menempel" (willContinue) sehingga drag mengikuti kursor secara langsung.
    private fun dispatch() {
        if (!active) return
        val path = Path().apply { moveTo(lx, ly); lineTo(tx, ty) }
        val last = up
        val myGen = gen
        val s = stroke?.continueStroke(path, 0, 16, !last) ?: StrokeDescription(path, 0, 16, !last)
        stroke = s; lx = tx; ly = ty; busy = true; busySince = System.currentTimeMillis()
        val sent = dispatchGesture(GestureDescription.Builder().addStroke(s).build(), object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                if (myGen != gen) return
                busy = false
                if (last) { active = false; stroke = null }
                else if (up || tx != lx || ty != ly) dispatch()
            }
            override fun onCancelled(g: GestureDescription?) { if (myGen != gen) return; busy = false; active = false; stroke = null }
        }, null)
        if (!sent) { busy = false; active = false; stroke = null }
    }
}
