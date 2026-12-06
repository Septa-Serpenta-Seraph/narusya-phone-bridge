package com.narusya.phonebridge

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class AlertActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val title = intent.getStringExtra("title") ?: "Narusya"
        val message = intent.getStringExtra("message") ?: ""
        val durationMs = intent.getLongExtra("duration_ms", 12000L).coerceIn(3000L, 30000L)
        val chatUrl = intent.getStringExtra("url") ?: ""
        val chatPackage = intent.getStringExtra("package") ?: ""

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val dp = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#B3000000"))
            val pad = (24 * dp).toInt()
            setPadding(pad, pad, pad, pad)
        }

        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 36f
            setColor(Color.parseColor("#FF1B1B2F"))
            setStroke((2 * dp).toInt(), Color.parseColor("#FFD4AF37"))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = cardBg
            val pad = (28 * dp).toInt()
            setPadding(pad, pad, pad, pad)
        }

        val titleView = TextView(this).apply {
            text = title
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val msgView = TextView(this).apply {
            text = message
            textSize = 15f
            setTextColor(Color.parseColor("#FFE8E8F5"))
            gravity = Gravity.CENTER
            maxLines = 6
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val dismiss = Button(this).apply {
            text = "Dismiss"
            setOnClickListener {
                stopRingViaBridge()
                finish()
            }
        }
        val openChat = Button(this).apply {
            text = "Open chat"
            setOnClickListener {
                stopRingViaBridge()
                var launched = false
                if (chatPackage.isNotEmpty()) {
                    try {
                        val li = packageManager.getLaunchIntentForPackage(chatPackage)
                        if (li != null) {
                            li.flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                            startActivity(li)
                            launched = true
                        }
                    } catch (e: Exception) { }
                }
                if (!launched && chatUrl.isNotEmpty()) {
                    try {
                        val view = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(chatUrl))
                        view.flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                        startActivity(view)
                    } catch (e: Exception) { }
                }
                finish()
            }
        }

        card.addView(titleView)
        val spacer = android.view.View(this)
        spacer.layoutParams = LinearLayout.LayoutParams(1, (16 * dp).toInt())
        card.addView(spacer)
        card.addView(msgView)
        val spacer2 = android.view.View(this)
        spacer2.layoutParams = LinearLayout.LayoutParams(1, (20 * dp).toInt())
        card.addView(spacer2)
        if (chatUrl.isNotEmpty() || chatPackage.isNotEmpty()) {
            card.addView(openChat)
            val spacer3 = android.view.View(this)
            spacer3.layoutParams = LinearLayout.LayoutParams(1, (12 * dp).toInt())
            card.addView(spacer3)
        }
        card.addView(dismiss)
        card.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        root.addView(card)
        setContentView(root)

        Handler(Looper.getMainLooper()).postDelayed({ finish() }, durationMs)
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
