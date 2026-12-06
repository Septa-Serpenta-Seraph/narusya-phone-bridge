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
            textSize = 26f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val msgView = TextView(this).apply {
            text = message
            textSize = 18f
            setTextColor(Color.parseColor("#FFE8E8F5"))
            gravity = Gravity.CENTER
        }
        val dismiss = Button(this).apply {
            text = "Dismiss"
            setOnClickListener { finish() }
        }

        card.addView(titleView)
        val spacer = android.view.View(this)
        spacer.layoutParams = LinearLayout.LayoutParams(1, (16 * dp).toInt())
        card.addView(spacer)
        card.addView(msgView)
        val spacer2 = android.view.View(this)
        spacer2.layoutParams = LinearLayout.LayoutParams(1, (20 * dp).toInt())
        card.addView(spacer2)
        card.addView(dismiss)
        root.addView(card)
        setContentView(root)

        Handler(Looper.getMainLooper()).postDelayed({ finish() }, durationMs)
    }
}
