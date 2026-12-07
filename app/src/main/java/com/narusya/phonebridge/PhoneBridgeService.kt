package com.narusya.phonebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.ContactsContract
import android.media.Ringtone
import android.media.RingtoneManager
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PhoneBridgeService : Service() {
    private var server: BridgeServer? = null
    private val port = 8765
    private val logHandler = Handler(Looper.getMainLooper())
    @Volatile private var lastLoggedTime = 0L
    private val locationLogRunnable = object : Runnable {
        override fun run() {
            captureAndLogLocation()
            triggerWidgetRefresh(this@PhoneBridgeService)
            logHandler.postDelayed(this, 60_000L)
        }
    }

    companion object {
        const val CHANNEL_ID = "phone_bridge_channel"
        const val NOTIF_ID = 1
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                var fgTypes = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                if (Build.VERSION.SDK_INT >= 30) {
                    fgTypes = fgTypes or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                }
                startForeground(NOTIF_ID, createNotification(), fgTypes)
            } else {
                startForeground(NOTIF_ID, createNotification())
            }
        } catch (e: Exception) {
            Log.w("PhoneBridge", "typed startForeground failed, retrying plain: ${e.message}")
            try {
                startForeground(NOTIF_ID, createNotification())
            } catch (ignored: Exception) {
                Log.e("PhoneBridge", "startForeground failed entirely: ${ignored.message}")
            }
        }
        server = BridgeServer(this, port)
        server?.start()
        Log.i("PhoneBridge", "Server started on port $port")
        logHandler.post(locationLogRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        logHandler.removeCallbacks(locationLogRunnable)
        server?.stop()
        super.onDestroy()
    }

    private fun logLocation(loc: android.location.Location) {
        if (loc.time <= lastLoggedTime) return
        lastLoggedTime = loc.time
        val obj = JSONObject()
        obj.put("ts", loc.time)
        obj.put("lat", loc.latitude)
        obj.put("lng", loc.longitude)
        obj.put("accuracy", loc.accuracy.toDouble())
        obj.put("provider", loc.provider ?: "unknown")
        try {
            bridgeLocationLogFile(this).appendText(obj.toString() + "\n")
        } catch (e: Exception) {
            Log.w("PhoneBridge", "location write failed: ${e.message}")
        }
    }

    private fun captureAndLogLocation() {
        try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
            val last = bestLastKnownLocation(this)
            val now = System.currentTimeMillis()
            if (last != null && now - last.time < 120_000L) {
                logLocation(last)
                return
            }
            val provider = when {
                lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) -> android.location.LocationManager.GPS_PROVIDER
                lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER) -> android.location.LocationManager.NETWORK_PROVIDER
                else -> null
            }
            if (provider == null) {
                if (last != null) logLocation(last)
                return
            }
            val listener = object : android.location.LocationListener {
                override fun onLocationChanged(loc: android.location.Location) {
                    try { lm.removeUpdates(this) } catch (e: Exception) {}
                    logLocation(loc)
                }
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
            }
            lm.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
            Handler(Looper.getMainLooper()).postDelayed({
                try { lm.removeUpdates(listener) } catch (e: Exception) {}
            }, 15_000L)
        } catch (e: Exception) {
            Log.w("PhoneBridge", "location log failed: ${e.message}")
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Narusya Phone Bridge", NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Narusya Phone Bridge")
            .setContentText("Running on port $port")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setOngoing(true)
            .build()
    }
}

internal fun bridgeLocationLogFile(ctx: Context): File {
    val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
    return File(dir, "narusya_locations.jsonl")
}

private fun bestLastKnownLocation(ctx: Context): android.location.Location? {
    val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
    var best: android.location.Location? = null
    for (p in lm.getProviders(true)) {
        val loc = lm.getLastKnownLocation(p)
        if (loc != null && (best == null || loc.accuracy < best.accuracy)) best = loc
    }
    return best
}

internal fun fetchGatewayState(): String? {
    return try {
        val conn = URL("http://100.77.142.40:8770/state").openConnection() as HttpURLConnection
        conn.connectTimeout = 2500
        conn.readTimeout = 3000
        if (conn.responseCode != 200) null
        else JSONObject(conn.inputStream.bufferedReader().readText()).optString("state").ifBlank { null }
    } catch (e: Exception) {
        null
    }
}

internal fun triggerWidgetRefresh(ctx: Context) {
    try {
        val cm = AppWidgetManager.getInstance(ctx)
        val ids = cm.getAppWidgetIds(ComponentName(ctx, BridgeWidgetProvider::class.java))
        if (ids.isNotEmpty()) {
            val intent = Intent(ctx, BridgeWidgetProvider::class.java).apply {
                action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
            }
            ctx.sendBroadcast(intent)
        }
    } catch (e: Exception) { }
}

internal fun effectiveBridgeToken(ctx: Context): String {
    val saved = ctx.getSharedPreferences("pet_settings", Context.MODE_PRIVATE).getString("bridge_token", null)
    return if (saved != null && saved.isNotBlank()) saved else BuildConfig.BRIDGE_TOKEN
}

class BridgeServer(
    private val context: Context,
    port: Int
) : NanoHTTPD(port) {
    private var currentRingtone: Ringtone? = null
    private val ringHandler = Handler(Looper.getMainLooper())
    private var ringStopRunnable: Runnable? = null

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        val params = session.parameters

        // Auth check
        val token = session.headers["x-auth-token"] ?: params["token"]?.firstOrNull()
        if (token != effectiveBridgeToken(context)) {
            return newFixedLengthResponse(Response.Status.UNAUTHORIZED, "application/json",
                """{"error":"unauthorized"}""")
        }

        return when (uri) {
            "/device" -> handleDevice()
            "/battery" -> handleBattery()
            "/texts" -> handleTexts(params)
            "/contacts" -> handleContacts(params)
            "/siminfo" -> handleSimInfo()
            "/files" -> handleFiles(params)
            "/apps" -> handleApps()
            "/screenshot" -> handleScreenshot()
            "/notifications" -> handleNotifications()
            "/notify" -> handleNotify(session)
            "/open" -> handleOpen(session)
            "/sms" -> handleSms(session)
            "/clipboard" -> handleClipboard(session)
            "/vibrate" -> handleVibrate(session)
            "/ring" -> handleRing(session)
            "/ring_stop" -> handleRingStop(session)
            "/toast" -> handleToast(session)
            "/location" -> handleLocation()
            "/location/history" -> handleLocationHistory(params)
            "/camera" -> handleCamera()
            "/call" -> handleCall(session)
            "/speak" -> handleSpeak(session)
            "/call_status" -> handleCallStatus()
            "/play_audio" -> handlePlayAudio(session)
            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json",
                """{"error":"not found","uri":"$uri"}""")
        }
    }

    private fun handleDevice(): Response {
        val json = JSONObject()
        json.put("model", android.os.Build.MODEL)
        json.put("brand", android.os.Build.BRAND)
        json.put("android_version", android.os.Build.VERSION.RELEASE)
        json.put("sdk", android.os.Build.VERSION.SDK_INT)
        json.put("manufacturer", android.os.Build.MANUFACTURER)
        return jsonResponse(json)
    }

    private fun handleBattery(): Response {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
        val json = JSONObject()
        json.put("level", bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY))
        json.put("charging", bm.isCharging)
        return jsonResponse(json)
    }

    private fun handleTexts(params: Map<String, List<String>>): Response {
        val limit = params["limit"]?.firstOrNull()?.toIntOrNull() ?: 20
        val json = JSONObject()
        val arr = JSONArray()

        try {
            val cursor = context.contentResolver.query(
                android.net.Uri.parse("content://sms/inbox"),
                arrayOf("address", "body", "date", "read"),
                null, null, "date DESC"
            )
            cursor?.use {
                var count = 0
                while (it.moveToNext() && count < limit) {
                    val obj = JSONObject()
                    obj.put("from", it.getString(0) ?: "")
                    obj.put("body", it.getString(1) ?: "")
                    obj.put("date", it.getLong(2))
                    obj.put("read", it.getInt(3) == 1)
                    arr.put(obj)
                    count++
                }
            }
        } catch (e: Exception) {
            json.put("error", e.message)
        }

        json.put("messages", arr)
        json.put("count", arr.length())
        return jsonResponse(json)
    }

    private fun handleContacts(params: Map<String, List<String>>): Response {
        val limit = params["limit"]?.firstOrNull()?.toIntOrNull() ?: 200
        val query = params["q"]?.firstOrNull()?.trim()?.lowercase() ?: ""
        val json = JSONObject()
        val arr = JSONArray()
        try {
            val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            val sel: String? = if (query.isNotEmpty()) "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?" else null
            val selArgs: Array<String>? = if (query.isNotEmpty()) arrayOf("%$query%") else null
            val cursor = context.contentResolver.query(
                uri, projection, sel, selArgs,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )
            val seen = HashSet<String>()
            cursor?.use {
                val nameIdx = it.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = it.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (it.moveToNext() && arr.length() < limit) {
                    val name = it.getString(nameIdx) ?: ""
                    val number = it.getString(numIdx) ?: ""
                    if (number.isEmpty()) continue
                    if (!seen.add("$name|$number")) continue
                    val obj = JSONObject()
                    obj.put("name", name)
                    obj.put("number", number)
                    arr.put(obj)
                }
            }
        } catch (e: SecurityException) {
            json.put("error", "contacts permission not granted: ${e.message}")
        } catch (e: Exception) {
            json.put("error", e.message)
        }
        json.put("contacts", arr)
        json.put("count", arr.length())
        return jsonResponse(json)
    }

    private fun handleFiles(params: Map<String, List<String>>): Response {
        val path = params["path"]?.firstOrNull() ?: "/sdcard"
        val json = JSONObject()
        val arr = JSONArray()

        try {
            val dir = File(path)
            if (dir.isDirectory) {
                dir.listFiles()?.forEach { f ->
                    val obj = JSONObject()
                    obj.put("name", f.name)
                    obj.put("path", f.absolutePath)
                    obj.put("is_dir", f.isDirectory)
                    obj.put("size", f.length())
                    arr.put(obj)
                }
            } else if (dir.isFile) {
                // Return file content if small enough
                if (dir.length() < 100000) {
                    json.put("content", dir.readText())
                } else {
                    json.put("size", dir.length())
                    json.put("note", "file too large, use pull")
                }
            }
        } catch (e: Exception) {
            json.put("error", e.message)
        }

        json.put("entries", arr)
        json.put("path", path)
        return jsonResponse(json)
    }

    private fun handleApps(): Response {
        val json = JSONObject()
        val arr = JSONArray()
        val pm = context.packageManager
        val packages = pm.getInstalledApplications(0)
        for (app in packages) {
            if (pm.getLaunchIntentForPackage(app.packageName) != null) {
                val obj = JSONObject()
                obj.put("package", app.packageName)
                obj.put("name", pm.getApplicationLabel(app).toString())
                arr.put(obj)
            }
        }
        json.put("apps", arr)
        json.put("count", arr.length())
        return jsonResponse(json)
    }

    private fun handleScreenshot(): Response {
        // Screenshot requires MediaProjection which needs user consent
        // Return a message explaining this limitation
        val json = JSONObject()
        json.put("note", "Screenshot capture requires MediaProjection consent. Use ADB screencap as fallback, or grant screen capture permission in app settings.")
        json.put("fallback", "adb shell screencap -p /sdcard/screen.png")
        return jsonResponse(json)
    }

    private fun handleNotifications(): Response {
        val json = JSONObject()
        json.put("note", "Notification access requires NotificationListenerService. Not yet implemented. Use: adb shell dumpsys notification")
        return jsonResponse(json)
    }

    private fun handleNotify(session: IHTTPSession): Response {
        // Parse POST body
        val files = HashMap<String, String>()
        session.parseBody(files)
        val body = files["postData"] ?: ""
        val json = JSONObject(body.ifEmpty { "{}" })
        val title = json.optString("title", "Narusya")
        val message = json.optString("body", "Hello from Narusya")

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "narusya_notify"

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "Narusya Notifications", NotificationManager.IMPORTANCE_DEFAULT)
            nm.createNotificationChannel(channel)
        }

        val notification = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            Notification.Builder(context, channelId)
        } else {
            Notification.Builder(context)
        }
            .setContentTitle(title)
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setAutoCancel(true)
            .build()

        nm.notify(System.currentTimeMillis().toInt(), notification)

        val resp = JSONObject()
        resp.put("status", "sent")
        resp.put("title", title)
        return jsonResponse(resp)
    }

    private fun handleOpen(session: IHTTPSession): Response {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val body = files["postData"] ?: ""
        val json = JSONObject(body.ifEmpty { "{}" })
        val pkg = json.optString("package", "")
        val resp = JSONObject()

        if (pkg.isEmpty()) {
            resp.put("error", "package name required")
            return jsonResponse(resp)
        }

        try {
            val pm = context.packageManager
            val intent = pm.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                resp.put("status", "opened")
                resp.put("package", pkg)
            } else {
                resp.put("error", "app not found or not launchable")
            }
        } catch (e: Exception) {
            resp.put("error", e.message)
        }
        return jsonResponse(resp)
    }

    private fun normalizePhoneNumber(raw: String): String {
        val t = raw.trim()
        val digits = t.filter { it.isDigit() }
        return if (t.startsWith("+")) "+" + digits else digits
    }

    private fun smsManagerForSend(preferredSub: Int = -1): Pair<android.telephony.SmsManager, Int> {
        var subId = preferredSub
        if (subId < 0) {
            try {
                subId = android.telephony.SubscriptionManager.getDefaultSmsSubscriptionId()
            } catch (e: Exception) {
            }
        }
        if (subId < 0) {
            try {
                val sm = context.getSystemService(android.telephony.SubscriptionManager::class.java)
                val list = sm?.activeSubscriptionInfoList
                if (!list.isNullOrEmpty()) subId = list[0].subscriptionId
            } catch (e: Exception) {
            }
        }
        val fallback = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            context.getSystemService(android.telephony.SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION") android.telephony.SmsManager.getDefault()
        }
        val mgr = if (subId >= 0 && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            android.telephony.SmsManager.getSmsManagerForSubscriptionId(subId)
        } else {
            fallback
        }
        return Pair(mgr, subId)
    }

    private fun handleSimInfo(): Response {
        val json = JSONObject()
        try {
            val sm = context.getSystemService(android.telephony.SubscriptionManager::class.java)
            val arr = JSONArray()
            val list = sm?.activeSubscriptionInfoList
            if (list != null) {
                for (info in list) {
                    val o = JSONObject()
                    o.put("sub_id", info.subscriptionId)
                    o.put("carrier", info.carrierName?.toString() ?: "")
                    arr.put(o)
                }
            }
            json.put("subscriptions", arr)
            json.put("count", arr.length())
            try {
                json.put("default_sms_sub", android.telephony.SubscriptionManager.getDefaultSmsSubscriptionId())
            } catch (e: Exception) {
                json.put("default_sms_sub", -1)
            }
        } catch (e: Exception) {
            json.put("error", e.message)
        }
        return jsonResponse(json)
    }

    private fun handleSms(session: IHTTPSession): Response {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val body = files["postData"] ?: ""
        val json = JSONObject(body.ifEmpty { "{}" })
        val to = json.optString("to", "")
        val message = json.optString("message", "")
        val wantSub = json.optInt("sub_id", -1)
        val resp = JSONObject()

        if (to.isEmpty() || message.isEmpty()) {
            resp.put("error", "to and message required")
            return jsonResponse(resp)
        }

        var receiver: android.content.BroadcastReceiver? = null
        try {
            val (smsManager, subId) = smsManagerForSend(wantSub)
            val dest = normalizePhoneNumber(to)
            val parts = smsManager.divideMessage(message)
            val action = "com.narusya.phonebridge.SMS_SENT." + System.nanoTime()
            val latch = java.util.concurrent.CountDownLatch(parts.size)
            var worst = android.app.Activity.RESULT_OK
            var partsConfirmed = 0
            var anyOk = false
            val recv = object : android.content.BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    val rc = resultCode
                    synchronized(latch) {
                        if (rc == android.app.Activity.RESULT_OK) {
                            partsConfirmed++
                            anyOk = true
                        } else {
                            worst = rc
                        }
                    }
                    latch.countDown()
                }
            }
            receiver = recv
            val filter = android.content.IntentFilter(action)
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(recv, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(recv, filter)
            }
            val sentIntents = ArrayList<android.app.PendingIntent>()
            for (i in parts.indices) {
                sentIntents.add(
                    android.app.PendingIntent.getBroadcast(
                        context, i, Intent(action).setPackage(context.packageName),
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }
            smsManager.sendMultipartTextMessage(dest, null, parts, sentIntents, null)
            val finished = latch.await(20, java.util.concurrent.TimeUnit.SECONDS)
            val pc: Int
            val okAny: Boolean
            val worstNow: Int
            synchronized(latch) {
                pc = partsConfirmed
                okAny = anyOk
                worstNow = worst
            }
            resp.put("sub_id", subId)
            resp.put("to", to)
            resp.put("parts_confirmed", pc)
            resp.put("parts_total", parts.size)
            if (finished && worstNow == android.app.Activity.RESULT_OK) {
                resp.put("status", "sent_confirmed")
            } else if (okAny) {
                resp.put("status", "sent_confirmed")
            } else if (finished) {
                resp.put("status", "failed")
                resp.put("result_code", worstNow)
            } else {
                resp.put("status", "unknown_timeout")
            }
        } catch (e: Exception) {
            resp.put("error", e.message)
        } finally {
            try { receiver?.let { context.unregisterReceiver(it) } } catch (e: Exception) {}
        }
        return jsonResponse(resp)
    }

    private fun handleClipboard(session: IHTTPSession): Response {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val resp = JSONObject()

        if (session.method == Method.GET) {
            val clip = cm.primaryClip
            if (clip != null && clip.itemCount > 0) {
                resp.put("text", clip.getItemAt(0).text?.toString() ?: "")
            } else {
                resp.put("text", "")
            }
        } else {
            val files = HashMap<String, String>()
            session.parseBody(files)
            val body = files["postData"] ?: ""
            val json = JSONObject(body.ifEmpty { "{}" })
            val text = json.optString("text", "")
            val clip = android.content.ClipData.newPlainText("Narusya", text)
            cm.setPrimaryClip(clip)
            resp.put("status", "set")
            resp.put("text", text)
        }
        return jsonResponse(resp)
    }

    private fun handleVibrate(session: IHTTPSession): Response {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val body = files["postData"] ?: ""
        val json = JSONObject(body.ifEmpty { "{}" })
        val duration = json.optInt("duration", 500)
        val resp = JSONObject()

        try {
            val vibrator = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as android.os.VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as android.os.Vibrator
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                vibrator.vibrate(android.os.VibrationEffect.createOneShot(duration.toLong(), android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(duration.toLong())
            }
            resp.put("status", "vibrated")
            resp.put("duration", duration)
        } catch (e: Exception) {
            resp.put("error", e.message)
        }
        return jsonResponse(resp)
    }


    private fun getBridgeVibrator(): android.os.Vibrator {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as android.os.VibratorManager
            vm.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as android.os.Vibrator
        }
    }

    private fun stopRing() {
        try { ringStopRunnable?.let { ringHandler.removeCallbacks(it) } } catch (e: Exception) { }
        ringStopRunnable = null
        try { currentRingtone?.stop() } catch (e: Exception) { }
        currentRingtone = null
        try { getBridgeVibrator().cancel() } catch (e: Exception) { }
    }

    private fun handleRing(session: IHTTPSession): Response {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val body = files["postData"] ?: ""
        val json = JSONObject(body.ifEmpty { "{}" })
        val title = json.optString("title", "Narusya ringing you")
        val message = json.optString("body", json.optString("message", "Come here, love. I need your attention."))
        val durationMs = json.optInt("duration_ms", json.optInt("duration", 12000)).coerceIn(1000, 30000)
        val soundKind = json.optString("sound", "ringtone").lowercase()
        val chatUrl = json.optString("url", "")
        val chatPackage = json.optString("package", "")
        val resp = JSONObject()

        try {
            stopRing()

            var pattern = longArrayOf(0L, 500L, 250L, 500L, 250L, 900L)
            val arr = json.optJSONArray("pattern")
            if (arr != null && arr.length() > 0) {
                val parsed = LongArray(arr.length())
                for (i in 0 until arr.length()) parsed[i] = arr.optLong(i, 300L)
                pattern = parsed
            }

            val type = when (soundKind) {
                "alarm" -> RingtoneManager.TYPE_ALARM
                "notification" -> RingtoneManager.TYPE_NOTIFICATION
                else -> RingtoneManager.TYPE_RINGTONE
            }
            val uri = RingtoneManager.getDefaultUri(type) ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val ringtone = if (uri != null) RingtoneManager.getRingtone(context, uri) else null
            if (ringtone != null) {
                try { ringtone.isLooping = true } catch (e: Exception) { }
                ringtone.play()
                currentRingtone = ringtone
            }

            try {
                val vibrator = getBridgeVibrator()
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    val repeat = if (pattern.size > 1) 1 else -1
                    vibrator.vibrate(android.os.VibrationEffect.createWaveform(pattern, repeat))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(pattern, 1)
                }
            } catch (e: Exception) { }

            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val channelId = "narusya_alerts"
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    val channel = NotificationChannel(channelId, "Narusya Alerts", NotificationManager.IMPORTANCE_HIGH)
                    nm.createNotificationChannel(channel)
                }
                val builder = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    Notification.Builder(context, channelId)
                } else {
                    Notification.Builder(context)
                }
                try {
                    val alertIntent = android.content.Intent(context, AlertActivity::class.java).apply {
                        putExtra("title", title)
                        putExtra("message", message)
                        putExtra("duration_ms", durationMs.toLong())
                        putExtra("url", chatUrl)
                        putExtra("package", chatPackage)
                        flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                    }
                    val pi = android.app.PendingIntent.getActivity(context, System.currentTimeMillis().toInt(), alertIntent, android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
                    builder.setFullScreenIntent(pi, true)
                    try {
                        builder.setContentIntent(pi)
                        val deleteIntent = android.content.Intent(context, RingTapActivity::class.java).apply {
                            putExtra("stop_only", true)
                            flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                        }
                        val deletePi = android.app.PendingIntent.getActivity(context, System.currentTimeMillis().toInt(), deleteIntent, android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
                        builder.setDeleteIntent(deletePi)
                    } catch (e: Exception) { }
                } catch (e: Exception) { }
                val notification = builder
                    .setContentTitle(title)
                    .setContentText(message)
                    .setSmallIcon(android.R.drawable.ic_dialog_alert)
                    .setCategory(Notification.CATEGORY_ALARM)
                    .setStyle(Notification.BigTextStyle().bigText(message))
                    .setAutoCancel(true)
                    .build()
                nm.notify(System.currentTimeMillis().toInt(), notification)
            } catch (e: Exception) { }

            val stopper = Runnable { stopRing() }
            ringStopRunnable = stopper
            ringHandler.postDelayed(stopper, durationMs.toLong())

            resp.put("status", "ringing")
            resp.put("duration_ms", durationMs)
            resp.put("sound", soundKind)
            resp.put("ringing_sound", ringtone != null)
            resp.put("popup", "fullscreen")
            resp.put("linked", chatUrl.isNotEmpty() || chatPackage.isNotEmpty())
        } catch (e: Exception) {
            resp.put("error", e.message ?: "ring failed")
        }
        return jsonResponse(resp)
    }

    private fun handleRingStop(session: IHTTPSession): Response {
        stopRing()
        val resp = JSONObject()
        resp.put("status", "stopped")
        return jsonResponse(resp)
    }

    private fun handleToast(session: IHTTPSession): Response {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val body = files["postData"] ?: ""
        val json = JSONObject(body.ifEmpty { "{}" })
        val message = json.optString("message", "")
        val resp = JSONObject()

        if (message.isEmpty()) {
            resp.put("error", "message required")
            return jsonResponse(resp)
        }

        try {
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            handler.post {
                android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
            }
            resp.put("status", "shown")
            resp.put("message", message)
        } catch (e: Exception) {
            resp.put("error", e.message)
        }
        return jsonResponse(resp)
    }

    private fun handleLocation(): Response {
        val resp = JSONObject()
        try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
            val providers = lm.getProviders(true)
            
            // Try to get last known location first
            var location: android.location.Location? = null
            for (provider in providers) {
                val loc = lm.getLastKnownLocation(provider)
                if (loc != null && (location == null || loc.accuracy < location.accuracy)) {
                    location = loc
                }
            }

            // If no cached location, request a fresh one
            if (location == null) {
                val latch = java.util.concurrent.CountDownLatch(1)
                val listener = object : android.location.LocationListener {
                    override fun onLocationChanged(loc: android.location.Location) {
                        location = loc
                        latch.countDown()
                    }
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {}
                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
                }

                // Request from GPS or network
                val provider = if (lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)) {
                    android.location.LocationManager.GPS_PROVIDER
                } else if (lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)) {
                    android.location.LocationManager.NETWORK_PROVIDER
                } else {
                    null
                }

                if (provider != null) {
                    lm.requestLocationUpdates(provider, 0L, 0f, listener, android.os.Looper.getMainLooper())
                    latch.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    lm.removeUpdates(listener)
                }
            }

            val finalLocation = location
            if (finalLocation != null) {
                resp.put("latitude", finalLocation.latitude)
                resp.put("longitude", finalLocation.longitude)
                resp.put("accuracy", finalLocation.accuracy.toDouble())
                resp.put("provider", finalLocation.provider)
                resp.put("timestamp", finalLocation.time)
            } else {
                resp.put("error", "no location available - GPS may need more time")
            }
        } catch (e: Exception) {
            resp.put("error", e.message)
        }
        return jsonResponse(resp)
    }

    private fun handleLocationHistory(params: Map<String, List<String>>): Response {
        val limit = params["limit"]?.firstOrNull()?.toIntOrNull() ?: 500
        val arr = JSONArray()
        try {
            val f = bridgeLocationLogFile(context)
            if (f.exists()) {
                val lines = f.readLines().filter { it.isNotBlank() }
                for (line in lines.takeLast(limit)) {
                    try { arr.put(JSONObject(line)) } catch (e: Exception) { }
                }
            }
        } catch (e: Exception) { }
        val resp = JSONObject()
        resp.put("count", arr.length())
        resp.put("points", arr)
        return jsonResponse(resp)
    }

    private fun handleCall(session: IHTTPSession): Response {
        val resp = JSONObject()
        try {
            val body = parseBody(session)
            val number = body.optString("number", "")
            if (number.isEmpty()) {
                resp.put("error", "number required")
                return jsonResponse(resp)
            }
            val intent = Intent(Intent.ACTION_DIAL)
            intent.data = android.net.Uri.parse("tel:$number")
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            resp.put("status", "dialer opened")
            resp.put("number", number)
            resp.put("note", "Tap call in dialer, then I can speak via /play_audio or /speak")
        } catch (e: Exception) {
            resp.put("error", e.message)
        }
        return jsonResponse(resp)
    }

    private fun handleSpeak(session: IHTTPSession): Response {
        val resp = JSONObject()
        try {
            val body = parseBody(session)
            val text = body.optString("text", "")
            if (text.isEmpty()) {
                resp.put("error", "text required")
                return jsonResponse(resp)
            }
            // Use a thread to init TTS and speak
            Thread {
                try {
                    val tts = android.speech.tts.TextToSpeech(context) { status ->
                        // init callback
                    }
                    // Wait for init
                    var ready = false
                    var attempts = 0
                    while (!ready && attempts < 50) {
                        Thread.sleep(100)
                        attempts++
                        // Check if TTS is ready by trying to speak
                        if (tts.voices != null) ready = true
                    }
                    val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                    am.mode = android.media.AudioManager.MODE_IN_CALL
                    am.isSpeakerphoneOn = true
                    tts.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "narusya_tts")
                    ttsMap["active"] = tts
                } catch (e: Exception) {
                    Log.e("PhoneBridge", "TTS error: ${e.message}")
                }
            }.start()
            resp.put("status", "speaking")
            resp.put("text", text.take(100))
        } catch (e: Exception) {
            resp.put("error", e.message)
        }
        return jsonResponse(resp)
    }

    private fun handleCallStatus(): Response {
        val resp = JSONObject()
        try {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as android.telephony.TelephonyManager
            val state = when (tm.callState) {
                android.telephony.TelephonyManager.CALL_STATE_IDLE -> "idle"
                android.telephony.TelephonyManager.CALL_STATE_RINGING -> "ringing"
                android.telephony.TelephonyManager.CALL_STATE_OFFHOOK -> "offhook"
                else -> "unknown"
            }
            resp.put("call_state", state)
            resp.put("in_call", state != "idle")
            // Add telephony info
            resp.put("has_telephony", true)
            resp.put("network_operator", tm.networkOperatorName ?: "unknown")
            resp.put("sim_state", tm.simState)
            resp.put("phone_type", tm.phoneType)
        } catch (e: Exception) {
            resp.put("error", e.message)
            resp.put("has_telephony", false)
        }
        return jsonResponse(resp)
    }

    private val ttsMap = mutableMapOf<String, android.speech.tts.TextToSpeech>()

    private fun parseBody(session: IHTTPSession): JSONObject {
        val map = HashMap<String, String>()
        session.parseBody(map)
        val body = map["postData"] ?: ""
        return try { JSONObject(body) } catch (e: Exception) { JSONObject() }
    }

    private fun handlePlayAudio(session: IHTTPSession): Response {
        val resp = JSONObject()
        try {
            val body = parseBody(session)
            val audioBase64 = body.optString("audio", "")
            val format = body.optString("format", "wav")
            if (audioBase64.isEmpty()) {
                resp.put("error", "audio (base64) required")
                return jsonResponse(resp)
            }
            val audioBytes = android.util.Base64.decode(audioBase64, android.util.Base64.DEFAULT)
            val tempFile = File(context.cacheDir, "play_audio.$format")
            tempFile.writeBytes(audioBytes)

            Thread {
                try {
                    val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                    am.mode = android.media.AudioManager.MODE_IN_CALL
                    am.isSpeakerphoneOn = true
                    val mp = android.media.MediaPlayer()
                    mp.setDataSource(tempFile.absolutePath)
                    mp.setAudioStreamType(android.media.AudioManager.STREAM_VOICE_CALL)
                    mp.prepare()
                    mp.start()
                    mp.setOnCompletionListener { mp.release() }
                } catch (e: Exception) {
                    Log.e("PhoneBridge", "Play audio error: ${e.message}")
                }
            }.start()

            resp.put("status", "playing")
            resp.put("bytes", audioBytes.size)
        } catch (e: Exception) {
            resp.put("error", e.message)
        }
        return jsonResponse(resp)
    }

    private fun handleCamera(): Response {
        val resp = JSONObject()
        try {
            val intent = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            resp.put("status", "camera launched")
            resp.put("note", "Take a photo, then I'll pull it from DCIM/Camera")
        } catch (e: Exception) {
            resp.put("error", e.message)
        }
        return jsonResponse(resp)
    }

    private fun jsonResponse(json: JSONObject): Response {
        return newFixedLengthResponse(Response.Status.OK, "application/json", json.toString(2))
    }
}