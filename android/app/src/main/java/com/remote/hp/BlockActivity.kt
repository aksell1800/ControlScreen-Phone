package com.remote.hp

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

// Layar penuh yang muncul saat aplikasi yang diblokir dibuka. Sengaja jelas terlihat di HP.
// Tombol OK: mode "home" = kembali ke layar utama, mode "allow" = tutup pesan dan boleh lanjut 60 detik.
class BlockActivity : Activity() {
    private var pkg = ""

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        pkg = intent.getStringExtra("pkg") ?: ""
        val label = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(64, 64, 64, 64); setBackgroundColor(Color.parseColor("#13302b"))
        }
        box.addView(TextView(this).apply { text = label; textSize = 16f; setTextColor(Color.parseColor("#b9c8c3")); gravity = Gravity.CENTER })
        box.addView(TextView(this).apply {
            text = "Aplikasi Ini diblokir sementara"; textSize = 24f; setTextColor(Color.WHITE)
            gravity = Gravity.CENTER; setPadding(0, 24, 0, 48)
        })
        box.addView(Button(this).apply { text = "OK"; setOnClickListener { dismiss() } })
        setContentView(box)
    }

    private fun dismiss() {
        if (getSharedPreferences("c", 0).getString("blockMode", "home") == "allow")
            ControlService.snooze[pkg] = SystemClock.elapsedRealtime() + 60_000
        else ControlService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { dismiss() }

    override fun onDestroy() { ControlService.blockShowing = false; super.onDestroy() }
}
