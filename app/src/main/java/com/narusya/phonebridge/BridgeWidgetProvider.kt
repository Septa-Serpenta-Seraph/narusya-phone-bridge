package com.narusya.phonebridge

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import org.json.JSONObject
import java.io.File
import java.util.Locale

class BridgeWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        for (id in ids) {
            val pi = openPendingIntent(context)
            // Instant paint from local presence so the widget is never blank.
            manager.updateAppWidget(id, buildViews(context, pi, null))
            // Refine with the live gateway state from the VM over Tailscale.
            Thread {
                val gs = fetchGatewayState()
                manager.updateAppWidget(id, buildViews(context, pi, gs))
            }.start()
        }
    }

    private fun buildViews(context: Context, pi: PendingIntent, gatewayState: String?): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_bridge)
        views.setOnClickPendingIntent(R.id.widget_root, pi)
        views.setTextViewText(R.id.widget_location, lastLocationText(context))
        val (frame, status) = hudFor(context, gatewayState)
        views.setTextViewText(R.id.widget_status, status)
        views.setImageViewResource(R.id.widget_pet, frame)
        return views
    }

    private fun hudFor(context: Context, gatewayState: String?): Pair<Int, String> {
        return when (gatewayState) {
            "thinking" -> Pair(R.drawable.pet_thinking_0, "working\u2026")
            "waiting" -> Pair(R.drawable.pet_thinking_0, "waiting on you")
            "sleeping" -> Pair(R.drawable.pet_sleeping, "away")
            "idle" -> Pair(R.drawable.pet_frame_0, "here \u00B7 with you")
            else -> if (serviceRunningCached(context)) Pair(R.drawable.pet_frame_0, "Bridge running \uD83D\uDC0D")
                    else Pair(R.drawable.pet_sleeping, "Bridge off")
        }
    }

    private fun openPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        return PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun serviceRunningCached(context: Context): Boolean {
        return try {
            @Suppress("DEPRECATION")
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            am.getRunningServices(Int.MAX_VALUE).any {
                it.service.className == PhoneBridgeService::class.java.name
            }
        } catch (e: Exception) { false }
    }

    private fun lastLocationText(context: Context): String {
        return try {
            val f: File = bridgeLocationLogFile(context)
            if (!f.exists()) return "no fix yet"
            val last = f.readLines().lastOrNull { it.isNotBlank() } ?: return "no fix yet"
            val o = JSONObject(last)
            String.format(Locale.US, "\uD83D\uDCCD %.3f, %.3f", o.optDouble("lat"), o.optDouble("lng"))
        } catch (e: Exception) {
            "no fix yet"
        }
    }
}
