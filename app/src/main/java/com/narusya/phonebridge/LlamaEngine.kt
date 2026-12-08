package com.narusya.phonebridge

import android.content.Context
import android.os.PowerManager
import android.util.Log
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

fun interface TokenCallback {
    fun onToken(piece: String)
}

object LlamaEngine {
    private const val TAG = "LlamaEngine"

    val available: Boolean = try {
        System.loadLibrary("llama_jni")
        true
    } catch (e: Throwable) {
        Log.e(TAG, "libllama_jni unavailable in this build", e)
        false
    }

    private val lock = ReentrantLock()

    @Volatile var loadedPath: String? = null
        private set
    @Volatile var loadedCtx: Int = 0
        private set

    @Volatile var loading: Boolean = false
        private set

    @Volatile var lastLoadError: String? = null
        private set

    @Volatile private var appCtx: android.content.Context? = null

    private var initialized: Boolean = false

    /** 0 = ok. Loads backend variants from the app lib dir, then llama_backend_init. */
    fun init(ctx: Context): Int {
        if (!available) return -1
        appCtx = ctx.applicationContext
        return lock.withLock {
            if (initialized) return@withLock 0
            val r = nativeInit(ctx.applicationInfo.nativeLibraryDir, logFile(ctx).absolutePath)
            if (r == 0) initialized = true
            r
        }
    }

    private fun logFile(ctx: Context): java.io.File = java.io.File(ctx.filesDir, "llama_log.txt")

    fun lastErrorCode(): Int = if (available && initialized) nativeLastErrorCode() else 0

    fun isLoaded(): Boolean = available && loadedPath != null && nativeIsLoaded()

    /** Loads [path]. Returns 0 on success, negative/nonzero native codes otherwise. */
    fun load(ctx: Context, path: String, nThreads: Int, nCtx: Int): Int {
        if (!available) return -1
        appCtx = ctx.applicationContext
        loading = true
        lastLoadError = null
        stop()
        try {
            return lock.withLock {
                if (!initialized) {
                    val ir = nativeInit(ctx.applicationInfo.nativeLibraryDir, logFile(ctx).absolutePath)
                    if (ir != 0) {
                        lastLoadError = "native init failed (code $ir)"
                        return@withLock ir
                    }
                    initialized = true
                }
                if (loadedPath != null) {
                    nativeUnload()
                    loadedPath = null
                    loadedCtx = 0
                }
                val code = nativeLoad(path, nThreads, nCtx)
                if (code == 0) {
                    loadedPath = path
                    loadedCtx = nCtx
                    lastLoadError = null
                } else {
                    lastLoadError = summarizeLog(nativeLastLog())
                }
                code
            }
        } finally {
            loading = false
        }
    }

    fun nativeLogTail(): String {
        if (available && initialized) return nativeLastLog()
        val ctx = appCtx ?: return ""
        return try {
            val f = logFile(ctx)
            if (f.exists() && f.length() > 0) f.readText().takeLast(4000) else ""
        } catch (e: Exception) { "" }
    }

    private fun summarizeLog(log: String): String {
        if (log.isBlank()) return "model load failed (no native log captured)"
        val lines = log.lineSequence().filter { it.isNotBlank() }.toList()
        val critical = lines.lastOrNull { it.contains("no backends are loaded") }
            ?: lines.lastOrNull { it.contains("failed to load", ignoreCase = true) }
            ?: lines.lastOrNull { it.contains("dlopen", ignoreCase = true) }
            ?: lines.lastOrNull { it.contains("error", ignoreCase = true) || it.contains("fail", ignoreCase = true) }
        val pick = critical ?: lines.lastOrNull() ?: "model load failed"
        return pick.trim().take(240)
    }

    fun unload() {
        if (!available) return
        stop()
        lock.withLock {
            if (initialized) nativeUnload()
            loadedPath = null
            loadedCtx = 0
            lastLoadError = null
        }
    }

    fun stop() {
        if (available) nativeStop()
    }

    fun lastCounts(): IntArray =
        if (available && initialized) nativeLastCounts() else intArrayOf(0, 0)

    /**
     * Runs one stateless chat completion. Returns assistant text, or null on
     * failure / when nothing is loaded. Holds a timed partial wakelock so a
     * long generation is not dozed mid-flight.
     */
    fun generate(
        ctx: Context,
        roles: Array<String>,
        contents: Array<String>,
        temp: Float,
        topP: Float,
        topK: Int,
        maxTokens: Int,
        seed: Int
    ): String? {
        if (!available || loadedPath == null) return null
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "narusya:llm_generate")
        wl.setReferenceCounted(false)
        try {
            wl.acquire(10 * 60 * 1000L)
        } catch (e: Exception) {
            Log.w(TAG, "wakelock acquire failed", e)
        }
        try {
            return lock.withLock {
                if (loadedPath == null) null
                else nativeGenerate(roles, contents, temp, topP, topK, maxTokens, seed)
            }
        } finally {
            try {
                if (wl.isHeld) wl.release()
            } catch (e: Exception) { }
        }
    }

    fun generateStream(
        ctx: Context,
        roles: Array<String>,
        contents: Array<String>,
        temp: Float,
        topP: Float,
        topK: Int,
        maxTokens: Int,
        seed: Int,
        sink: (String) -> Unit
    ): Int {
        if (!available || loadedPath == null) return -1
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "narusya:llm_generate")
        wl.setReferenceCounted(false)
        try {
            wl.acquire(10 * 60 * 1000L)
        } catch (e: Exception) {
            Log.w(TAG, "wakelock acquire failed", e)
        }
        try {
            return lock.withLock {
                if (loadedPath == null) -1
                else nativeGenerateStream(roles, contents, temp, topP, topK, maxTokens, seed, TokenCallback { piece -> sink(piece) })
            }
        } finally {
            try {
                if (wl.isHeld) wl.release()
            } catch (e: Exception) { }
        }
    }

    private external fun nativeGenerateStream(
        roles: Array<String>,
        contents: Array<String>,
        temp: Float,
        topP: Float,
        topK: Int,
        maxTokens: Int,
        seed: Int,
        cb: TokenCallback
    ): Int

    private external fun nativeInit(libDir: String, logPath: String): Int
    private external fun nativeLoad(path: String, nThreads: Int, nCtx: Int): Int
    private external fun nativeUnload()
    private external fun nativeIsLoaded(): Boolean
    private external fun nativeLoadedPath(): String
    private external fun nativeStop()
    private external fun nativeLastCounts(): IntArray
    private external fun nativeLastLog(): String
    private external fun nativeLastErrorCode(): Int
    private external fun nativeGenerate(
        roles: Array<String>,
        contents: Array<String>,
        temp: Float,
        topP: Float,
        topK: Int,
        maxTokens: Int,
        seed: Int
    ): String?
}
