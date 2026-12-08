package com.narusya.phonebridge

import android.content.Context
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object ModelStore {
    private const val TAG = "ModelStore"

    @Volatile var downloading: Boolean = false
        private set
    @Volatile private var cancelRequested: Boolean = false

    fun modelsDir(ctx: Context): File {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        return File(base, "models").apply { mkdirs() }
    }

    fun fileFor(ctx: Context, preset: ModelPreset): File = File(modelsDir(ctx), preset.fileName)

    fun downloaded(ctx: Context, preset: ModelPreset): Boolean {
        val f = fileFor(ctx, preset)
        return f.exists() && f.length() == preset.sizeBytes
    }

    fun downloadedFiles(ctx: Context): List<File> =
        modelsDir(ctx).listFiles { f -> f.isFile && f.name.endsWith(".gguf") }
            ?.sortedBy { it.name } ?: emptyList()

    fun cancelDownload() {
        cancelRequested = true
    }

    @Synchronized
    private fun tryStart(): Boolean {
        if (downloading) return false
        downloading = true
        cancelRequested = false
        return true
    }

    /**
     * Downloads [preset] on a background thread. [onProgress] receives percent
     * 0..100 on the download thread (post to a handler before touching UI).
     * Returns false immediately if a download is already running.
     */
    fun download(
        ctx: Context,
        preset: ModelPreset,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String?) -> Unit
    ): Boolean {
        if (!tryStart()) {
            onDone(false, "download already in progress")
            return false
        }
        Thread {
            var part: File? = null
            try {
                val dir = modelsDir(ctx)
                val target = File(dir, preset.fileName)
                part = File(dir, preset.fileName + ".part")
                if (part.exists()) part.delete()

                val conn = URL(preset.url).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 30000
                conn.readTimeout = 120000
                conn.setRequestProperty("User-Agent", "NarusyaPhoneBridge/1.25")
                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_OK) {
                    onDone(false, "HTTP $code")
                    return@Thread
                }
                val total = if (preset.sizeBytes > 0) preset.sizeBytes else conn.contentLengthLong
                var doneBytes = 0L
                var lastPct = -1
                conn.inputStream.use { input ->
                    part!!.outputStream().use { out ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (cancelRequested) {
                                onDone(false, "cancelled")
                                return@Thread
                            }
                            out.write(buf, 0, n)
                            doneBytes += n
                            if (total > 0) {
                                val pct = (doneBytes * 100 / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                    }
                }
                if (preset.sizeBytes > 0 && part!!.length() != preset.sizeBytes) {
                    onDone(false, "size mismatch: got ${part!!.length()} expected ${preset.sizeBytes}")
                    return@Thread
                }
                if (target.exists()) target.delete()
                if (!part!!.renameTo(target)) {
                    onDone(false, "could not finalize file")
                    return@Thread
                }
                onProgress(100)
                onDone(true, null)
            } catch (e: Exception) {
                Log.e(TAG, "download failed", e)
                onDone(false, e.message ?: "download failed")
            } finally {
                downloading = false
                try {
                    if ((cancelRequested || !downloading) && part != null && part!!.exists()) {
                        // keep partial only on failure paths handled above; cleanup is
                        // intentionally left to next attempt (resume not supported in v1)
                    }
                } catch (e: Exception) { }
            }
        }.start()
        return true
    }

    fun delete(ctx: Context, preset: ModelPreset): Boolean {
        val f = fileFor(ctx, preset)
        return try {
            if (f.exists()) f.delete() else true
        } catch (e: Exception) {
            false
        }
    }
}
