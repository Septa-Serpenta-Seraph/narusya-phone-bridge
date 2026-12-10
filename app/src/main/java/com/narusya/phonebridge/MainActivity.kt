package com.narusya.phonebridge

import android.app.Activity
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.content.Intent
import android.graphics.drawable.AnimationDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ProgressBar
import android.widget.Spinner
import android.view.View
import java.net.HttpURLConnection
import java.net.URL
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var statusDot: View
    private lateinit var batteryText: TextView
    private lateinit var lastMessage: TextView
    private lateinit var petView: ImageView
    private lateinit var llmDeviceText: TextView
    private lateinit var llmSpinner: Spinner
    private lateinit var llmPresetInfo: TextView
    private lateinit var llmStatusText: TextView
    private lateinit var llmProgress: ProgressBar
    private lateinit var btnLlmDownload: Button
    private lateinit var btnLlmLoad: Button
    private lateinit var btnLlmDelete: Button
    private var llmEvals: List<ModelEvaluation> = emptyList()
    private var llmSpecs: DeviceSpecs? = null
    private val llmTick = object : Runnable {
        override fun run() {
            if (::llmSpinner.isInitialized) refreshLlmUi()
            handler.postDelayed(this, 700)
        }
    }
    private var isServiceRunning = false
    private val handler = Handler(Looper.getMainLooper())
    private val PERMISSIONS = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.SEND_SMS,
        Manifest.permission.READ_SMS,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_AUDIO,
        Manifest.permission.CALL_PHONE,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.VIBRATE
    )

    private val PERMISSION_REQUEST_CODE = 1001
    private val token: String get() = effectiveBridgeToken(this)
    enum class PetState { IDLE, EXCITED, THINKING, SLEEPING }

    private var currentPetState = PetState.SLEEPING
    private var petEnabled = true
    private var reactToEvents = true
    private var animationSpeed = 1.0f // 1.0 = normal, 0.5 = slow, 2.0 = fast

    private fun setPetState(state: PetState) {
        currentPetState = state
        getSharedPreferences("pet_settings", MODE_PRIVATE).edit().putString("current_pet_state", state.name).apply()
        refreshWidgets()
        if (!petEnabled) return
        val useCustom = getSharedPreferences("pet_settings", MODE_PRIVATE).getBoolean("custom_avatar", true)
        if (useCustom) {
            when (state) {
                PetState.IDLE -> petView.setBackgroundResource(R.drawable.nar_idle)
                PetState.EXCITED -> {
                    petView.setBackgroundResource(R.drawable.nar_excited)
                    handler.postDelayed({
                        if (currentPetState == PetState.EXCITED) {
                            setPetState(PetState.IDLE)
                        }
                    }, 3000)
                }
                PetState.THINKING -> petView.setBackgroundResource(R.drawable.nar_thinking)
                PetState.SLEEPING -> petView.setBackgroundResource(R.drawable.nar_sleeping)
            }
            return
        }
        when (state) {
            PetState.IDLE -> {
                petView.setBackgroundResource(R.drawable.pet_idle)
                (petView.background as? AnimationDrawable)?.start()
            }
            PetState.EXCITED -> {
                petView.setBackgroundResource(R.drawable.pet_excited_anim)
                (petView.background as? AnimationDrawable)?.start()
                // Return to idle after 3 seconds
                handler.postDelayed({
                    if (currentPetState == PetState.EXCITED) {
                        setPetState(PetState.IDLE)
                    }
                }, 3000)
            }
            PetState.THINKING -> {
                petView.setBackgroundResource(R.drawable.pet_thinking_anim)
                (petView.background as? AnimationDrawable)?.start()
            }
            PetState.SLEEPING -> {
                petView.setBackgroundResource(R.drawable.pet_sleeping)
            }
        }
    }

    private fun requestPermissionsIfNeeded() {
        val needed = PERMISSIONS.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), PERMISSION_REQUEST_CODE)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_CODE) {
            val denied = permissions.toList().zip(grantResults.toList()).filter { it.second != PackageManager.PERMISSION_GRANTED }
            if (denied.isEmpty()) {
                lastMessage.text = "All permissions granted! 🐍"
                updateStatus("Ready to start", false)
            } else {
                lastMessage.text = "Some permissions denied: ${denied.map { it.first.split(".").last() }.joinToString()}"
            }
        }
    }

    override fun onResume() {
        super.onResume()
        syncPetFromGateway()
        if (::llmSpinner.isInitialized) {
            refreshLlmUi()
            handler.removeCallbacks(llmTick)
            handler.postDelayed(llmTick, 700)
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(llmTick)
    }

    private fun syncPetFromGateway() {
        Thread {
            val st = fetchGatewayState() ?: return@Thread
            val ps = when (st) {
                "thinking", "waiting" -> PetState.THINKING
                "sleeping" -> PetState.SLEEPING
                else -> PetState.IDLE
            }
            handler.post { if (!isFinishing && !isDestroyed && currentPetState != ps) setPetState(ps) }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        statusDot = findViewById(R.id.statusDot)
        batteryText = findViewById(R.id.batteryText)
        lastMessage = findViewById(R.id.lastMessage)
        petView = findViewById(R.id.petView)

        handler.postDelayed({
            requestPermissionsIfNeeded()
        }, 500)

        val btnStart = findViewById<Button>(R.id.btnStart)
        val btnStop = findViewById<Button>(R.id.btnStop)
        val btnToast = findViewById<Button>(R.id.btnToast)
        val btnPing = findViewById<Button>(R.id.btnPing)
        val btnLocation = findViewById<Button>(R.id.btnLocation)
        val btnCamera = findViewById<Button>(R.id.btnCamera)
        val btnSettings = findViewById<Button>(R.id.btnSettings)
        val btnCall = findViewById<Button>(R.id.btnCall)
        val btnSpeak = findViewById<Button>(R.id.btnSpeak)

        btnCall.setOnClickListener {
            setPetState(PetState.THINKING)
            // Use a hardcoded test number or ask
            lastMessage.text = "Call: enter number via API /call"
            setPetState(PetState.IDLE)
        }

        btnSpeak.setOnClickListener {
            setPetState(PetState.THINKING)
            sendCommand("/speak", """{"text":"Hello from Narusya"}""") { result ->
                lastMessage.text = "Speak: $result"
                setPetState(PetState.IDLE)
            }
        }

        setupLlmSection()

        btnSettings.setOnClickListener {
            showSettingsDialog()
        }

        // Start pet animation
        startPetAnimation()

        handler.postDelayed({ checkForUpdate() }, 2500)

        btnStart.setOnClickListener {
            val intent = Intent(this, PhoneBridgeService::class.java)
            startForegroundService(intent)
            isServiceRunning = true
            getSharedPreferences("pet_settings", MODE_PRIVATE).edit().putBoolean("user_stopped", false).apply()
            updateStatus("Service running on port 8765", true)
            setPetState(PetState.IDLE)
            startPolling()
            handler.removeCallbacks(llmTick)
            handler.postDelayed(llmTick, 700)
        }

        btnStop.setOnClickListener {
            val intent = Intent(this, PhoneBridgeService::class.java)
            stopService(intent)
            isServiceRunning = false
            getSharedPreferences("pet_settings", MODE_PRIVATE).edit().putBoolean("user_stopped", true).apply()
            updateStatus("Service stopped", false)
            setPetState(PetState.SLEEPING)
            stopPolling()
        }

        btnToast.setOnClickListener {
            setPetState(PetState.THINKING)
            sendCommand("/toast", """{"message":"Hello from Narusya! 🐍"}""") {
                setPetState(PetState.IDLE)
            }
        }

        btnPing.setOnClickListener {
            setPetState(PetState.THINKING)
            sendCommand("/notify", """{"title":"Narusya","message":"Ping from phone!"}""") {
                setPetState(PetState.EXCITED)
            }
            lastMessage.text = "Ping sent!"
        }

        btnLocation.setOnClickListener {
            setPetState(PetState.THINKING)
            sendCommand("/location", null) { result ->
                lastMessage.text = "Location: $result"
                setPetState(PetState.IDLE)
            }
        }

        btnCamera.setOnClickListener {
            setPetState(PetState.THINKING)
            sendCommand("/camera", null) { result ->
                lastMessage.text = "Camera: $result"
                setPetState(PetState.IDLE)
            }
        }

        // Check if service is already running
        try {
            val url = URL("http://127.0.0.1:8765/device")
            val conn = url.openConnection() as HttpURLConnection
            conn.setRequestProperty("X-Auth-Token", token)
            conn.connectTimeout = 2000
            if (conn.responseCode == 200) {
                isServiceRunning = true
                updateStatus("Service running on port 8765", true)
                startPolling()
            }
        } catch (e: Exception) {
            isServiceRunning = false
            val userStopped = getSharedPreferences("pet_settings", MODE_PRIVATE).getBoolean("user_stopped", false)
            val locGranted = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (!userStopped && locGranted) {
                try {
                    val intent = Intent(this, PhoneBridgeService::class.java)
                    startForegroundService(intent)
                    isServiceRunning = true
                    updateStatus("Service running on port 8765", true)
                    setPetState(PetState.IDLE)
                    startPolling()
                } catch (e2: Exception) {
                    updateStatus("Service not running", false)
                }
            } else {
                updateStatus("Service not running", false)
            }
        }
    }

    private fun fmtGb(bytes: Long): String = String.format(java.util.Locale.US, "%.1f", bytes / 1e9)

    private fun setupLlmSection() {
        llmDeviceText = findViewById(R.id.llmDeviceText)
        llmSpinner = findViewById(R.id.llmSpinner)
        llmPresetInfo = findViewById(R.id.llmPresetInfo)
        llmStatusText = findViewById(R.id.llmStatusText)
        llmProgress = findViewById(R.id.llmProgress)
        btnLlmDownload = findViewById(R.id.btnLlmDownload)
        btnLlmLoad = findViewById(R.id.btnLlmLoad)
        btnLlmDelete = findViewById(R.id.btnLlmDelete)

        val specs = DeviceSpecs.capture(this, ModelStore.modelsDir(this))
        llmSpecs = specs
        llmEvals = ModelCatalog.recommendations(specs)
        llmDeviceText.text = "${specs.model} · ${fmtGb(specs.totalRamBytes)} GB RAM · ${specs.cores} cores · ${fmtGb(specs.freeStorageBytes)} GB free\n${specs.soc} · ${specs.abi}"
        val labels = llmEvals.map { e -> "${e.tier.label} · ${e.preset.displayName} (${fmtGb(e.preset.sizeBytes)} GB)" }
        llmSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        llmSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                refreshLlmUi()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        btnLlmDownload.setOnClickListener {
            val preset = selectedPreset() ?: return@setOnClickListener
            if (ModelStore.state.running || ModelStore.downloaded(this, preset)) {
                refreshLlmUi()
                return@setOnClickListener
            }
            ModelStore.download(this, preset,
                onProgress = { handler.post { refreshLlmUi() } },
                onDone = { _, _ -> handler.post { refreshLlmUi() } })
            refreshLlmUi()
        }

        btnLlmLoad.setOnClickListener {
            val preset = selectedPreset() ?: return@setOnClickListener
            val sp = llmSpecs ?: return@setOnClickListener
            val loadedHere = LlamaEngine.loadedPath != null && java.io.File(LlamaEngine.loadedPath!!).name == preset.fileName
            if (loadedHere) {
                Thread {
                    LlamaEngine.unload()
                    handler.post { refreshLlmUi() }
                }.start()
                return@setOnClickListener
            }
            Thread {
                LlamaEngine.load(this@MainActivity, ModelStore.fileFor(this@MainActivity, preset).absolutePath, sp.recommendedThreads(), sp.recommendedCtxFor(preset.paramsB))
                handler.post { refreshLlmUi() }
            }.start()
        }

        btnLlmDelete.setOnClickListener {
            val preset = selectedPreset() ?: return@setOnClickListener
            val loadedHere = LlamaEngine.loadedPath != null && java.io.File(LlamaEngine.loadedPath!!).name == preset.fileName
            if (loadedHere) return@setOnClickListener
            Thread {
                ModelStore.delete(this@MainActivity, preset)
                handler.post { refreshLlmUi() }
            }.start()
        }
        refreshLlmUi()
    }

    private fun selectedPreset(): ModelPreset? =
        llmEvals.getOrNull(llmSpinner.selectedItemPosition)?.preset

    private fun refreshLlmUi() {
        if (!::llmSpinner.isInitialized) return
        val eval = llmEvals.getOrNull(llmSpinner.selectedItemPosition)
        val preset = eval?.preset
        val sp = llmSpecs
        val st = ModelStore.state
        val dlNow = preset != null && ModelStore.downloaded(this, preset)
        val partBytes = if (preset != null) ModelStore.partialBytes(this, preset) else 0L
        if (preset != null && sp != null && eval != null) {
            val dl = dlNow
            val sb = StringBuilder()
            sb.append(preset.fileName).append("\n")
            sb.append(eval.reason).append("\n")
            sb.append("Est. RAM ${fmtGb(eval.estBytes)} GB · ctx ${minOf(sp.recommendedCtxFor(preset.paramsB), preset.trainedCtx)} · ${sp.recommendedThreads()} threads")
            if (dl) sb.append("\nDownloaded ✓")
            llmPresetInfo.text = sb.toString()
        }
        val loadedPath = LlamaEngine.loadedPath
        val loadedName = if (loadedPath != null) java.io.File(loadedPath).name else null
        val isLoadedHere = preset != null && loadedName == preset.fileName
        val busy = st.running
        val busyThis = busy && preset != null && st.presetId == preset.id
        llmProgress.visibility = if (busyThis) View.VISIBLE else View.GONE
        if (busyThis) llmProgress.progress = st.percent
        llmStatusText.text = when {
            !LlamaEngine.available -> "Native engine unavailable in this build"
            LlamaEngine.loading -> "Loading model… (first load can take ~30s)"
            busyThis -> "Downloading ${preset!!.displayName}: ${st.percent}% (${fmtGb(st.downloadedBytes)} / ${fmtGb(st.totalBytes)} GB) — safe to switch apps"
            busy -> "Downloading another model in the background…"
            isLoadedHere -> "Loaded: ${preset!!.fileName}"
            loadedName != null -> "Loaded: $loadedName"
            dlNow && LlamaEngine.lastLoadError != null -> "Load failed — tap Load to retry. ${LlamaEngine.lastLoadError}"
            dlNow -> "Downloaded — tap Load"
            preset != null && st.error != null && st.presetId == preset.id -> "Download failed: ${st.error} — tap Download to resume"
            preset != null && partBytes > 0 && preset.sizeBytes > 0 -> "Download interrupted at ${fmtGb(partBytes)} GB — tap Download to resume"
            else -> "Not downloaded"
        }
        btnLlmDownload.isEnabled = preset != null && !dlNow && !busy
        btnLlmDownload.text = if (busyThis) "Downloading…" else "Download"
        btnLlmLoad.isEnabled = dlNow && !busy && !LlamaEngine.loading
        btnLlmLoad.text = when {
            LlamaEngine.loading -> "Loading…"
            isLoadedHere -> "Unload"
            else -> "Load"
        }
        btnLlmDelete.isEnabled = dlNow && !isLoadedHere && !busy
    }

    private fun startPetAnimation() {
        petView.setBackgroundResource(R.drawable.pet_idle)
        val anim = petView.background as? AnimationDrawable
        anim?.start()
    }

    private fun refreshWidgets() {
        try {
            val cm = android.appwidget.AppWidgetManager.getInstance(this)
            val ids = cm.getAppWidgetIds(android.content.ComponentName(this, BridgeWidgetProvider::class.java))
            if (ids.isNotEmpty()) {
                val intent = Intent(this, BridgeWidgetProvider::class.java).apply {
                    action = android.appwidget.AppWidgetManager.ACTION_APPWIDGET_UPDATE
                    putExtra(android.appwidget.AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
                }
                sendBroadcast(intent)
            }
        } catch (e: Exception) { }
    }

    private fun updateStatus(text: String, running: Boolean) {
        statusText.text = text
        statusDot.setBackgroundResource(if (running) R.drawable.status_dot_on else R.drawable.status_dot_off)
        if (running) {
            petView.setBackgroundResource(R.drawable.pet_idle)
            (petView.background as? AnimationDrawable)?.start()
        } else {
            petView.setBackgroundResource(R.drawable.pet_sleeping)
        }
    }

    private fun startPolling() {
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (isServiceRunning) {
                    pollBattery()
                    handler.postDelayed(this, 10000)
                }
            }
        }, 5000)
    }

    private fun stopPolling() {
        handler.removeCallbacksAndMessages(null)
    }

    private fun pollBattery() {
        Thread {
            try {
                val url = URL("http://127.0.0.1:8765/battery")
                val conn = url.openConnection() as HttpURLConnection
                conn.setRequestProperty("X-Auth-Token", token)
                conn.connectTimeout = 3000
                val response = conn.inputStream.bufferedReader().readText()
                handler.post {
                    try {
                        val json = org.json.JSONObject(response)
                        val level = json.optInt("level", -1)
                        val charging = json.optBoolean("charging", false)
                        batteryText.text = "🔋 $level%${if (charging) " ⚡" else ""}"
                    } catch (e: Exception) {
                        batteryText.text = "🔋 --%"
                    }
                }
            } catch (e: Exception) {
                handler.post {
                    batteryText.text = "🔋 --%"
                }
            }
        }.start()
    }

    private fun sendCommand(endpoint: String, body: String?, callback: ((String) -> Unit)? = null) {
        Thread {
            try {
                val url = URL("http://127.0.0.1:8765$endpoint")
                val conn = url.openConnection() as HttpURLConnection
                conn.setRequestProperty("X-Auth-Token", token)
                conn.connectTimeout = 5000
                conn.readTimeout = 15000
                if (body != null) {
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.doOutput = true
                    conn.outputStream.write(body.toByteArray())
                }
                val response = conn.inputStream.bufferedReader().readText()
                handler.post {
                    callback?.invoke(response)
                    if (callback == null) {
                        lastMessage.text = "Response: ${response.take(100)}"
                    }
                }
            } catch (e: Exception) {
                handler.post {
                    lastMessage.text = "Error: ${e.message}"
                }
            }
        }.start()
    }

    private fun checkForUpdate() {
        Thread {
            try {
                val url = URL("https://api.github.com/repos/Septa-Serpenta-Seraph/narusya-phone-bridge-releases/releases/latest")
                val conn = url.openConnection() as HttpURLConnection
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.setRequestProperty("User-Agent", "NarusyaPhoneBridge")
                conn.connectTimeout = 8000
                conn.readTimeout = 15000
                if (conn.responseCode != 200) return@Thread
                val text = conn.inputStream.bufferedReader().readText()
                val json = org.json.JSONObject(text)
                val tag = json.optString("tag_name", "")
                val remoteCode = tag.removePrefix("v").trim().toIntOrNull() ?: return@Thread
                @Suppress("DEPRECATION")
                val currentCode = try { packageManager.getPackageInfo(packageName, 0).versionCode } catch (e: Exception) { 0 }
                if (remoteCode <= currentCode) return@Thread
                val assets = json.optJSONArray("assets") ?: return@Thread
                var apkUrl: String? = null
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    if (a.optString("name").endsWith(".apk")) {
                        apkUrl = a.optString("browser_download_url")
                        break
                    }
                }
                if (apkUrl.isNullOrEmpty()) return@Thread
                val prefs = getSharedPreferences("updates", MODE_PRIVATE)
                if (prefs.getInt("dismissed_code", -1) >= remoteCode) return@Thread
                val notes = json.optString("body", "")
                val finalUrl = apkUrl
                handler.post { showUpdateDialog(finalUrl, tag, remoteCode, notes) }
            } catch (e: Exception) { }
        }.start()
    }

    private fun showUpdateDialog(apkUrl: String, tag: String, remoteCode: Int, notes: String) {
        val msg = StringBuilder("Bridge $tag is available.")
        if (notes.isNotBlank()) msg.append("\n\n").append(notes.take(400))
        android.app.AlertDialog.Builder(this)
            .setTitle("Update available \uD83D\uDC0D")
            .setMessage(msg.toString())
            .setPositiveButton("Install") { _, _ -> downloadAndInstall(apkUrl) }
            .setNegativeButton("Later") { _, _ ->
                getSharedPreferences("updates", MODE_PRIVATE).edit().putInt("dismissed_code", remoteCode).apply()
            }
            .show()
    }

    private fun downloadAndInstall(apkUrl: String) {
        lastMessage.text = "Downloading update\u2026"
        Thread {
            try {
                val dir = File(cacheDir, "updates").apply { mkdirs() }
                val out = File(dir, "update.apk")
                val conn = URL(apkUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 60000
                conn.inputStream.use { input -> out.outputStream().use { input.copyTo(it) } }
                handler.post {
                    lastMessage.text = "Update downloaded \u2014 opening installer\u2026"
                    installApk(out)
                }
            } catch (e: Exception) {
                handler.post { lastMessage.text = "Update failed: ${e.message}" }
            }
        }.start()
    }

    private fun installApk(file: File) {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            lastMessage.text = "Allow installs for Bridge in Settings, then tap Install again."
            try {
                val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                startActivity(intent)
            } catch (e: Exception) { }
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            lastMessage.text = "Couldn't open installer: ${e.message}"
        }
    }

    private fun showTokenDialog() {
        val input = android.widget.EditText(this)
        input.setText(effectiveBridgeToken(this))
        input.hint = "Bridge token"
        input.setSelection(input.text.length)
        android.app.AlertDialog.Builder(this)
            .setTitle("Bridge token")
            .setMessage("Your agent must use this exact value to talk to this phone. Copy it to them, or set your own:")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val v = input.text.toString().trim()
                if (v.isNotEmpty()) {
                    getSharedPreferences("pet_settings", MODE_PRIVATE).edit().putString("bridge_token", v).apply()
                    lastMessage.text = "Bridge token saved"
                }
            }
            .setNeutralButton("Generate new") { _, _ ->
                val gen = java.util.UUID.randomUUID().toString()
                getSharedPreferences("pet_settings", MODE_PRIVATE).edit().putString("bridge_token", gen).apply()
                lastMessage.text = "New bridge token generated"
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSettingsDialog() {
        val prefs = getSharedPreferences("pet_settings", MODE_PRIVATE)
        petEnabled = prefs.getBoolean("pet_enabled", true)
        reactToEvents = prefs.getBoolean("react_to_events", true)

        val options = arrayOf(
            "Pet: ${if (petEnabled) "ON" else "OFF"}",
            "React to events: ${if (reactToEvents) "ON" else "OFF"}",
            "Reset pet state",
            "Bridge token"
        )

        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Pet Settings 🐍")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        petEnabled = !petEnabled
                        prefs.edit().putBoolean("pet_enabled", petEnabled).apply()
                        if (petEnabled) {
                            petView.visibility = android.view.View.VISIBLE
                            setPetState(PetState.IDLE)
                            lastMessage.text = "Pet enabled! 🐍"
                        } else {
                            petView.visibility = android.view.View.INVISIBLE
                            lastMessage.text = "Pet disabled"
                        }
                        showSettingsDialog()
                    }
                    1 -> {
                        reactToEvents = !reactToEvents
                        prefs.edit().putBoolean("react_to_events", reactToEvents).apply()
                        lastMessage.text = "React to events: ${if (reactToEvents) "ON" else "OFF"}"
                        showSettingsDialog()
                    }
                    2 -> {
                        setPetState(PetState.IDLE)
                        lastMessage.text = "Pet state reset"
                    }
                    3 -> {
                        showTokenDialog()
                    }
                }
            }
            .setNegativeButton("Close", null)
            .create()
        dialog.show()
    }
}