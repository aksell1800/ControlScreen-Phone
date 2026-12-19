package com.remote.hp

import android.app.Activity
import android.content.ClipboardManager
import java.util.concurrent.CountDownLatch

object ClipHolder {
    @Volatile var text: String? = null
    @Volatile var latch: CountDownLatch? = null
    fun deliver(t: String) { text = t; latch?.countDown() }
}

// Activity transparan yang hidup sekejap saja. Android hanya mengizinkan membaca clipboard
// saat ada jendela yang sedang fokus, jadi pembacaan dilakukan di sini lalu langsung ditutup.
class ClipActivity : Activity() {
    private var done = false
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || done) return
        done = true
        val t = try {
            getSystemService(ClipboardManager::class.java).primaryClip
                ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
        } catch (_: Exception) { "" }
        ClipHolder.deliver(t)
        finish()
        overridePendingTransition(0, 0)
    }
}
