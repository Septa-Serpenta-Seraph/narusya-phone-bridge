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
        val token = session.headers["x-auth-token"] ?: params["token"]?.firstOrNull() ?: session.headers["authorization"]?.let { if (it.startsWith("Bearer ")) it.substring(7).trim() else null }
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
            "/v1/models" -> handleLlmModels()
            "/v1/chat/completions" -> handleChatCompletions(session)
            "/llm/status" -> handleLlmStatus()
            "/llm/load" -> handleLlmLoad(session)
            "/llm/unload" -> handleLlmUnload()
            "/llm/download" -> handleLlmDownload(session)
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

    private fun llmErrorJson(message: String, type: String = "server_error", code: String? = null): JSONObject {
        val err = JSONObject()
        err.put("message", message)
        err.put("type", type)
        if (code != null) err.put("code", code)
        return JSONObject().put("error", err)
    }

    private fun handleLlmModels(): Response {
        val data = JSONArray()
        for (f in ModelStore.downloadedFiles(context)) {
            val o = JSONObject()
            o.put("id", f.name)
            o.put("object", "model")
            o.put("created", 0)
            o.put("owned_by", "narusya-bridge")
            data.put(o)
        }
        val json = JSONObject()
        json.put("object", "list")
        json.put("data", data)
        return jsonResponse(json)
    }

    private fun handleLlmStatus(): Response {
        val specs = DeviceSpecs.capture(context, ModelStore.modelsDir(context))
        val json = JSONObject()
        json.put("available", LlamaEngine.available)
        json.put("loaded", LlamaEngine.isLoaded())
        val lp = LlamaEngine.loadedPath
        json.put("model", if (lp != null) java.io.File(lp).name else JSONObject.NULL)
        json.put("ctx", LlamaEngine.loadedCtx)
        json.put("loading", LlamaEngine.loading)
        json.put("last_load_error", LlamaEngine.lastLoadError ?: JSONObject.NULL)
        json.put("native_log_tail", LlamaEngine.nativeLogTail().takeLast(4000))
        val dev = JSONObject()
        dev.put("model", specs.model)
        dev.put("soc", specs.soc)
        dev.put("abi", specs.abi)
        dev.put("total_ram_gb", ModelCatalog.gb(specs.totalRamBytes))
        dev.put("avail_ram_gb", ModelCatalog.gb(specs.availRamBytes))
        dev.put("cores", specs.cores)
        dev.put("free_storage_gb", ModelCatalog.gb(specs.freeStorageBytes))
        dev.put("recommended_threads", specs.recommendedThreads())
        dev.put("recommended_ctx", specs.recommendedCtx())
        json.put("device", dev)
        val files = JSONArray()
        for (f in ModelStore.downloadedFiles(context)) {
            val o = JSONObject()
            o.put("name", f.name)
            o.put("size_bytes", f.length())
            files.put(o)
        }
        json.put("downloaded", files)
        json.put("downloading", ModelStore.downloading)
        val dlState = ModelStore.state
        val dlObj = JSONObject()
        dlObj.put("preset", dlState.presetId ?: JSONObject.NULL)
        dlObj.put("running", dlState.running)
        dlObj.put("percent", dlState.percent)
        dlObj.put("downloaded_bytes", dlState.downloadedBytes)
        dlObj.put("total_bytes", dlState.totalBytes)
        dlObj.put("error", dlState.error ?: JSONObject.NULL)
        json.put("download", dlObj)
        val recs = JSONArray()
        for (e in ModelCatalog.recommendations(specs)) {
            val o = JSONObject()
            o.put("id", e.preset.id)
            o.put("tier", e.tier.name)
            o.put("size_gb", ModelCatalog.gb(e.preset.sizeBytes))
            recs.put(o)
        }
        json.put("recommendations", recs)
        return jsonResponse(json)
    }

    private fun handleLlmLoad(session: IHTTPSession): Response {
        if (!LlamaEngine.available) {
            return jsonResponse(llmErrorJson("native engine unavailable in this build", "server_error", "engine_unavailable"))
        }
        val files = HashMap<String, String>()
        try { session.parseBody(files) } catch (e: Exception) { }
        val body = try { JSONObject(files["postData"] ?: "{}") } catch (e: Exception) { JSONObject() }
        val safeName = java.io.File(body.optString("file", "")).name
        if (safeName.isEmpty() || !safeName.endsWith(".gguf")) {
            return jsonResponse(llmErrorJson("file must be a .gguf model in the models dir", "invalid_request_error", "bad_file"))
        }
        val f = java.io.File(ModelStore.modelsDir(context), safeName)
        if (!f.exists()) {
            return jsonResponse(llmErrorJson("model file not downloaded: $safeName", "invalid_request_error", "not_downloaded"))
        }
        val specs = DeviceSpecs.capture(context, ModelStore.modelsDir(context))
        val threads = body.optInt("threads", specs.recommendedThreads())
        val presetForCtx = ModelCatalog.PRESETS.firstOrNull { it.fileName == safeName }
        val defaultCtx = if (presetForCtx != null) specs.recommendedCtxFor(presetForCtx.paramsB) else specs.recommendedCtx()
        val ctxSize = body.optInt("ctx", defaultCtx)
        val code = LlamaEngine.load(context, f.absolutePath, threads, ctxSize)
        val json = JSONObject()
        json.put("status", if (code == 0) "loaded" else "error")
        json.put("code", code)
        json.put("model", safeName)
        json.put("ctx", ctxSize)
        json.put("threads", threads)
        return jsonResponse(json)
    }

    private fun handleLlmUnload(): Response {
        LlamaEngine.unload()
        return jsonResponse(JSONObject().put("status", "ok"))
    }

    private fun handleLlmDownload(session: IHTTPSession): Response {
        val files = HashMap<String, String>()
        try { session.parseBody(files) } catch (e: Exception) { }
        val body = try { JSONObject(files["postData"] ?: "{}") } catch (e: Exception) { JSONObject() }
        val preset = ModelCatalog.presetById(body.optString("preset", ""))
            ?: return jsonResponse(llmErrorJson("unknown preset", "invalid_request_error", "bad_preset"))
        if (ModelStore.downloaded(context, preset)) {
            return jsonResponse(JSONObject().put("status", "already_downloaded").put("preset", preset.id))
        }
        val started = ModelStore.download(context, preset, { _ -> }, { _, _ -> })
        val json = JSONObject()
        json.put("status", if (started) "started" else "busy")
        json.put("preset", preset.id)
        return jsonResponse(json)
    }

    private fun handleChatCompletions(session: IHTTPSession): Response {
        val files = HashMap<String, String>()
        try { session.parseBody(files) } catch (e: Exception) { }
        val body = try { JSONObject(files["postData"] ?: "{}") } catch (e: Exception) { JSONObject() }
        if (!LlamaEngine.available || !LlamaEngine.isLoaded()) {
            return newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, "application/json",
                llmErrorJson("no model loaded on phone bridge — load one in the app (Local Model) or POST /llm/load", "server_error", "model_not_loaded").toString())
        }
        val loadedName = java.io.File(LlamaEngine.loadedPath ?: "").name
        val wantModel = body.optString("model", "")
        if (wantModel.isNotBlank() && wantModel != loadedName) {
            return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
                llmErrorJson("model '$wantModel' is not loaded; loaded model is '$loadedName'", "invalid_request_error", "model_not_loaded").toString())
        }
        val msgsArr = body.optJSONArray("messages") ?: JSONArray()
        val roles = ArrayList<String>()
        val contents = ArrayList<String>()
        for (i in 0 until msgsArr.length()) {
            val m = msgsArr.optJSONObject(i) ?: continue
            val role = m.optString("role", "user")
            var content = m.optString("content", "")
            if (content.isEmpty()) {
                val parts = m.optJSONArray("content")
                if (parts != null) {
                    val sb = StringBuilder()
                    for (j in 0 until parts.length()) {
                        val part = parts.optJSONObject(j) ?: continue
                        if (part.optString("type") == "text") sb.append(part.optString("text", ""))
                    }
                    content = sb.toString()
                }
            }
            roles.add(role)
            contents.add(content)
        }
        if (roles.isEmpty()) {
            return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
                llmErrorJson("messages must not be empty", "invalid_request_error", "bad_messages").toString())
        }
        val temp = body.optDouble("temperature", 0.7).toFloat().coerceIn(0f, 2f)
        val topP = body.optDouble("top_p", 0.95).toFloat().coerceIn(0.01f, 1f)
        val topK = body.optInt("top_k", 40)
        val maxTokens = body.optInt("max_tokens", 512).coerceIn(1, 2048)
        val seed = body.optInt("seed", -1)
        val stream = body.optBoolean("stream", false)
        val created = (System.currentTimeMillis() / 1000).toInt()
        if (stream) {
            val pipedIn = java.io.PipedInputStream(65536)
            val pipedOut = java.io.PipedOutputStream(pipedIn)
            val writer = Thread {
                try {
                    fun writeChunk(delta: JSONObject, finish: String?) {
                        val choice = JSONObject()
                        choice.put("index", 0)
                        choice.put("delta", delta)
                        choice.put("finish_reason", finish ?: JSONObject.NULL)
                        val o = JSONObject()
                        o.put("id", "chatcmpl-bridge")
                        o.put("object", "chat.completion.chunk")
                        o.put("created", created)
                        o.put("model", loadedName)
                        o.put("choices", JSONArray().put(choice))
                        pipedOut.write(("data: " + o.toString() + "\n\n").toByteArray(Charsets.UTF_8))
                        pipedOut.flush()
                    }
                    writeChunk(JSONObject().put("role", "assistant").put("content", ""), null)
                    val code = LlamaEngine.generateStream(context, roles.toTypedArray(), contents.toTypedArray(), temp, topP, topK, maxTokens, seed) { piece ->
                        try {
                            writeChunk(JSONObject().put("content", piece), null)
                        } catch (e: Exception) {
                            LlamaEngine.stop()
                            throw e
                        }
                    }
                    val counts = LlamaEngine.lastCounts()
                    val ct = if (counts.size > 1) counts[1] else 0
                    val finishReason = if (code == 0 && ct >= maxTokens) "length" else "stop"
                    writeChunk(JSONObject(), finishReason)
                    pipedOut.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                    pipedOut.flush()
                } catch (e: Exception) {
                    try { LlamaEngine.stop() } catch (ex: Exception) { }
                } finally {
                    try { pipedOut.close() } catch (e: Exception) { }
                }
            }
            writer.isDaemon = true
            writer.start()
            return newChunkedResponse(Response.Status.OK, "text/event-stream", pipedIn)
        }
        val text = LlamaEngine.generate(context, roles.toTypedArray(), contents.toTypedArray(), temp, topP, topK, maxTokens, seed)
        if (text == null) {
            val errCode = LlamaEngine.lastErrorCode()
            return if (errCode == 2) {
                newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
                    llmErrorJson("prompt too long for on-device context (ctx ${LlamaEngine.loadedCtx}); use a shorter prompt or a larger model context", "invalid_request_error", "prompt_too_long").toString())
            } else {
                newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                    llmErrorJson("generation failed or was stopped", "server_error", "generation_failed").toString())
            }
        }
        val counts = LlamaEngine.lastCounts()
        val promptTokens = if (counts.size > 0) counts[0] else 0
        val completionTokens = if (counts.size > 1) counts[1] else 0
        val finishReason = if (completionTokens >= maxTokens) "length" else "stop"
        val choice = JSONObject()
        choice.put("index", 0)
        choice.put("message", JSONObject().put("role", "assistant").put("content", text))
        choice.put("finish_reason", finishReason)
        val usage = JSONObject()
        usage.put("prompt_tokens", promptTokens)
        usage.put("completion_tokens", completionTokens)
        usage.put("total_tokens", promptTokens + completionTokens)
        val json = JSONObject()
        json.put("id", "chatcmpl-bridge")
        json.put("object", "chat.completion")
        json.put("created", created)
        json.put("model", loadedName)
        json.put("choices", JSONArray().put(choice))
        json.put("usage", usage)
        return jsonResponse(json)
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