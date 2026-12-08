package com.narusya.phonebridge

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

object ModelStore {
    private const val TAG = "ModelStore"

    data class DownloadState(
        val presetId: String? = null,
        val running: Boolean = false,
        val percent: Int = 0,
        val downloadedBytes: Long = 0,
        val totalBytes: Long = 0,
        val error: String? = null,
        val finishedPresetId: String? = null
    )

    @Volatile var state: DownloadState = DownloadState()
        private set

    val downloading: Boolean get() = state.running

    @Volatile private var cancelRequested: Boolean = false

    @Volatile private var migrationStarted: Boolean = false

    fun modelsDir(ctx: Context): File {
        val internal = File(ctx.filesDir, "models").apply { mkdirs() }
        ensureMigration(ctx.applicationContext, internal)
        return internal
    }

    private fun ensureMigration(appCtx: Context, internal: File) {
        synchronized(this) {
            if (migrationStarted) return
            migrationStarted = true
        }
        Thread {
            try {
                val extBase = appCtx.getExternalFilesDir(null) ?: return@Thread
                val extDir = File(extBase, "models")
                if (!extDir.exists()) return@Thread
                val files = extDir.listFiles() ?: return@Thread
                for (f in files) {
                    if (!f.isFile) continue
                    if (!(f.name.endsWith(".gguf") || f.name.endsWith(".part"))) continue
                    val dest = File(internal, f.name)
                    if (dest.exists()) continue
                    try {
                        val moved = f.renameTo(dest)
                        if (!moved) {
                            f.inputStream().use { input -> dest.outputStream().use { out -> input.copyTo(out) } }
                            f.delete()
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "migration failed for ${f.name}", e)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "model migration failed", e)
            }
        }.start()
    }

    fun fileFor(ctx: Context, preset: ModelPreset): File = File(modelsDir(ctx), preset.fileName)

    fun partFileFor(ctx: Context, preset: ModelPreset): File = File(modelsDir(ctx), preset.fileName + ".part")

    fun partialBytes(ctx: Context, preset: ModelPreset): Long {
        val p = partFileFor(ctx, preset)
        return if (p.exists()) p.length() else 0L
    }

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
    private fun tryStart(preset: ModelPreset, existingBytes: Long, total: Long): Boolean {
        if (state.running) return false
        cancelRequested = false
        val pct = if (total > 0) (existingBytes * 100 / total).toInt().coerceIn(0, 100) else 0
        state = DownloadState(
            presetId = preset.id, running = true, percent = pct,
            downloadedBytes = existingBytes, totalBytes = total
        )
        return true
    }

    /**
     * Downloads [preset] on a background thread, resuming from any existing
     * .part file via HTTP Range. Progress/error live in [state] (process-level,
     * survives Activity recreation); callbacks are best-effort UI hints only.
     * Returns false immediately if a download is already running.
     */
    fun download(
        ctx: Context,
        preset: ModelPreset,
        onProgress: (Int) -> Unit,
        onDone: (Boolean, String?) -> Unit
    ): Boolean {
        val appCtx = ctx.applicationContext
        val dir = modelsDir(appCtx)
        val part = File(dir, preset.fileName + ".part")
        val existing = if (part.exists()) part.length() else 0L
        if (!tryStart(preset, existing, preset.sizeBytes)) {
            onDone(false, "download already in progress")
            return false
        }
        Thread {
            var finished = false
            fun done(ok: Boolean, msg: String?) {
                if (finished) return
                finished = true
                state = state.copy(
                    running = false,
                    error = if (ok) null else msg,
                    finishedPresetId = if (ok) preset.id else state.finishedPresetId
                )
                onDone(ok, msg)
            }
            try {
                val target = File(dir, preset.fileName)
                var doneBytes = existing
                var append = false

                if (preset.sizeBytes > 0 && doneBytes >= preset.sizeBytes) {
                    // .part already complete (interrupted after download, before rename)
                    if (target.exists()) target.delete()
                    if (!part.renameTo(target)) {
                        done(false, "could not finalize file")
                        return@Thread
                    }
                    state = state.copy(percent = 100, downloadedBytes = preset.sizeBytes, totalBytes = preset.sizeBytes)
                    done(true, null)
                    return@Thread
                }

                val conn = URL(preset.url).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 30000
                conn.readTimeout = 120000
                conn.setRequestProperty("User-Agent", "NarusyaPhoneBridge/1.29")
                if (doneBytes > 0 && preset.sizeBytes > 0 && doneBytes < preset.sizeBytes) {
                    conn.setRequestProperty("Range", "bytes=$doneBytes-")
                }
                val code = conn.responseCode
                when (code) {
                    HttpURLConnection.HTTP_OK -> {
                        append = false
                        doneBytes = 0L
                    }
                    206 -> append = true // partial content: resume honored
                    416 -> {
                        // range not satisfiable; treat existing part as complete if size matches
                        if (preset.sizeBytes > 0 && doneBytes >= preset.sizeBytes) {
                            if (target.exists()) target.delete()
                            if (!part.renameTo(target)) {
                                done(false, "could not finalize file")
                                return@Thread
                            }
                            done(true, null)
                            return@Thread
                        }
                        done(false, "HTTP 416")
                        return@Thread
                    }
                    else -> {
                        done(false, "HTTP $code")
                        return@Thread
                    }
                }
                val total = if (preset.sizeBytes > 0) preset.sizeBytes
                    else doneBytes + conn.contentLengthLong.coerceAtLeast(0L)
                state = state.copy(
                    presetId = preset.id, running = true,
                    percent = if (total > 0) (doneBytes * 100 / total).toInt().coerceIn(0, 100) else 0,
                    downloadedBytes = doneBytes, totalBytes = total
                )
                var lastPct = state.percent
                conn.inputStream.use { input ->
                    FileOutputStream(part, append).use { out ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (cancelRequested) {
                                done(false, "cancelled")
                                return@Thread
                            }
                            out.write(buf, 0, n)
                            doneBytes += n
                            val pct = if (total > 0) (doneBytes * 100 / total).toInt().coerceIn(0, 100) else 0
                            if (pct != lastPct) {
                                lastPct = pct
                                state = state.copy(percent = pct, downloadedBytes = doneBytes, totalBytes = total)
                                onProgress(pct)
                            }
                        }
                    }
                }
                if (preset.sizeBytes > 0 && part.length() != preset.sizeBytes) {
                    part.delete()
                    done(false, "size mismatch: got ${part.length()} expected ${preset.sizeBytes}")
                    return@Thread
                }
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) {
                    done(false, "could not finalize file")
                    return@Thread
                }
                state = state.copy(percent = 100, downloadedBytes = doneBytes, totalBytes = total)
                done(true, null)
            } catch (e: Exception) {
                Log.e(TAG, "download failed", e)
                done(false, e.message ?: "download failed")
            }
        }.start()
        return true
    }

    fun delete(ctx: Context, preset: ModelPreset): Boolean {
        val appCtx = ctx.applicationContext
        val f = fileFor(appCtx, preset)
        val p = partFileFor(appCtx, preset)
        return try {
            val a = if (f.exists()) f.delete() else true
            val b = if (p.exists()) p.delete() else true
            a && b
        } catch (e: Exception) {
            false
        }
    }
}
