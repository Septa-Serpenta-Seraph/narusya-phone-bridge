package com.narusya.phonebridge

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle

class RingTapActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val stopOnly = intent.getBooleanExtra("stop_only", false)
        val pkg = intent.getStringExtra("package") ?: ""
        val url = intent.getStringExtra("url") ?: ""

        stopRingViaBridge()

        if (!stopOnly) {
            var launched = false
            if (pkg.isNotEmpty()) {
                try {
                    val li = packageManager.getLaunchIntentForPackage(pkg)
                    if (li != null) {
                        li.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        startActivity(li)
                        launched = true
                    }
                } catch (e: Exception) { }
            }
            if (!launched && url.isNotEmpty()) {
                try {
                    val view = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    view.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    startActivity(view)
                } catch (e: Exception) { }
            }
        }
        finish()
    }

    private fun stopRingViaBridge() {
        Thread {
            try {
                val u = java.net.URL("http://127.0.0.1:8765/ring_stop?token=" + effectiveBridgeToken(this))
                (u.openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 2000
                    readTimeout = 2000
                    try { inputStream?.close() } catch (e: Exception) { }
                    disconnect()
                }
            } catch (e: Exception) { }
        }.start()
    }
}
