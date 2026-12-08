package com.narusya.phonebridge

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import java.io.File
import kotlin.math.min

data class ModelPreset(
    val id: String,
    val displayName: String,
    val fileName: String,
    val url: String,
    val sizeBytes: Long,
    val paramsB: Double,
    val quant: String,
    val trainedCtx: Int,
    val blurb: String
)

data class DeviceSpecs(
    val totalRamBytes: Long,
    val availRamBytes: Long,
    val lowRam: Boolean,
    val cores: Int,
    val freeStorageBytes: Long,
    val soc: String,
    val model: String,
    val abi: String
) {
    fun recommendedThreads(): Int = when {
        cores >= 8 -> 6
        cores >= 6 -> 5
        cores >= 4 -> 4
        else -> cores.coerceAtLeast(1)
    }

    fun recommendedCtx(): Int = when {
        totalRamBytes >= 12L * GIB -> 8192
        totalRamBytes >= 6L * GIB -> 4096
        else -> 2048
    }

    fun recommendedCtxFor(paramsB: Double): Int {
        val base = recommendedCtx()
        return if (paramsB >= 8.0 && totalRamBytes < 24L * GIB) minOf(base, 4096) else base
    }

    companion object {
        const val GIB: Long = 1L shl 30

        fun capture(ctx: Context, storageDir: File): DeviceSpecs {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val free = try {
                storageDir.usableSpace
            } catch (e: Exception) {
                0L
            }
            val soc = try {
                if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE
            } catch (e: Exception) {
                Build.HARDWARE
            }
            return DeviceSpecs(
                totalRamBytes = mi.totalMem,
                availRamBytes = mi.availMem,
                lowRam = mi.lowMemory,
                cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
                freeStorageBytes = free,
                soc = soc ?: Build.HARDWARE ?: "unknown",
                model = Build.MODEL ?: "unknown",
                abi = Build.SUPPORTED_ABIS?.firstOrNull() ?: "arm64-v8a"
            )
        }
    }
}

enum class FitTier(val label: String, val rank: Int) {
    RECOMMENDED("Best fit", 0),
    SAFE("Light & fast", 1),
    EXPERT("Expert / tight", 2),
    TOO_LARGE("Too large here", 3)
}

data class ModelEvaluation(
    val preset: ModelPreset,
    val tier: FitTier,
    val estBytes: Long,
    val reason: String
)

object ModelCatalog {

    private fun hf(repo: String, file: String) = "https://huggingface.co/$repo/resolve/main/$file"

    val PRESETS: List<ModelPreset> = listOf(
        ModelPreset("qwen3-0.6b-q8", "Qwen3 0.6B · Q8_0", "Qwen3-0.6B-Q8_0.gguf",
            hf("Qwen/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q8_0.gguf"), 639446688L, 0.6, "Q8_0", 32768,
            "Tiny test model — instant loads, basic chat."),
        ModelPreset("qwen3-1.7b-q8", "Qwen3 1.7B · Q8_0", "Qwen3-1.7B-Q8_0.gguf",
            hf("Qwen/Qwen3-1.7B-GGUF", "Qwen3-1.7B-Q8_0.gguf"), 1834426016L, 1.7, "Q8_0", 32768,
            "Small and capable; great low-RAM pick."),
        ModelPreset("qwen3-4b-q4", "Qwen3 4B · Q4_K_M", "Qwen3-4B-Q4_K_M.gguf",
            hf("Qwen/Qwen3-4B-GGUF", "Qwen3-4B-Q4_K_M.gguf"), 2497280256L, 4.0, "Q4_K_M", 32768,
            "Strong default for most phones."),
        ModelPreset("qwen3-4b-q5", "Qwen3 4B · Q5_K_M", "Qwen3-4B-Q5_K_M.gguf",
            hf("Qwen/Qwen3-4B-GGUF", "Qwen3-4B-Q5_K_M.gguf"), 2889513184L, 4.0, "Q5_K_M", 32768,
            "Higher quality than Q4 at similar size."),
        ModelPreset("qwen3-4b-q8", "Qwen3 4B · Q8_0", "Qwen3-4B-Q8_0.gguf",
            hf("Qwen/Qwen3-4B-GGUF", "Qwen3-4B-Q8_0.gguf"), 4280404704L, 4.0, "Q8_0", 32768,
            "Near-lossless 4B; heavier."),
        ModelPreset("qwen3-8b-q4", "Qwen3 8B · Q4_K_M", "Qwen3-8B-Q4_K_M.gguf",
            hf("Qwen/Qwen3-8B-GGUF", "Qwen3-8B-Q4_K_M.gguf"), 5027783488L, 8.0, "Q4_K_M", 32768,
            "Best quality that fits many 12–16 GB phones."),
        ModelPreset("qwen3-8b-q5", "Qwen3 8B · Q5_K_M", "Qwen3-8B-Q5_K_M.gguf",
            hf("Qwen/Qwen3-8B-GGUF", "Qwen3-8B-Q5_K_M.gguf"), 5851112224L, 8.0, "Q5_K_M", 32768,
            "8B with better quantization fidelity."),
        ModelPreset("qwen3-8b-q8", "Qwen3 8B · Q8_0", "Qwen3-8B-Q8_0.gguf",
            hf("Qwen/Qwen3-8B-GGUF", "Qwen3-8B-Q8_0.gguf"), 8709518112L, 8.0, "Q8_0", 32768,
            "Near-lossless 8B; needs lots of headroom."),
        ModelPreset("qwen3-14b-q4", "Qwen3 14B · Q4_K_M", "Qwen3-14B-Q4_K_M.gguf",
            hf("Qwen/Qwen3-14B-GGUF", "Qwen3-14B-Q4_K_M.gguf"), 9001752960L, 14.0, "Q4_K_M", 32768,
            "Needs a big-RAM phone and careful headroom."),
        ModelPreset("qwen3-30b-a3b-q4", "Qwen3 30B-A3B · Q4_K_M", "Qwen3-30B-A3B-Q4_K_M.gguf",
            hf("Qwen/Qwen3-30B-A3B-GGUF", "Qwen3-30B-A3B-Q4_K_M.gguf"), 18556685824L, 30.0, "Q4_K_M", 32768,
            "MoE (3B active): all weights live in RAM. Expert-only on phones.")
    )

    fun presetById(id: String): ModelPreset? = PRESETS.firstOrNull { it.id == id }

    fun ramBudgetBytes(s: DeviceSpecs): Long {
        val byTotal = s.totalRamBytes * 55 / 100
        return byTotal.coerceAtLeast(512L * 1024 * 1024)
    }

    fun estimatedMemoryBytes(p: ModelPreset, ctxTokens: Int): Long {
        val weights = (p.sizeBytes * 1.15).toLong()
        val kv = ctxTokens.toLong() * 131072L // ~128 KiB/token KV cache estimate
        val overhead = 256L * 1024 * 1024
        return weights + kv + overhead
    }

    fun gb(bytes: Long): Double = bytes / 1e9

    fun evaluate(p: ModelPreset, s: DeviceSpecs): ModelEvaluation {
        val ctx = min(s.recommendedCtx(), p.trainedCtx)
        val est = estimatedMemoryBytes(p, ctx)
        val budget = ramBudgetBytes(s)
        val reserve = 2L * DeviceSpecs.GIB
        val fitsStorage = p.sizeBytes <= (s.freeStorageBytes - reserve).coerceAtLeast(0L)
        val totalGb = String.format(java.util.Locale.US, "%.0f", gb(s.totalRamBytes))
        return when {
            !fitsStorage -> ModelEvaluation(p, FitTier.TOO_LARGE, est,
                "Not enough free storage here (needs %.1f GB + headroom; %.1f GB free).".format(gb(p.sizeBytes), gb(s.freeStorageBytes)))
            est > budget * 115 / 100 -> ModelEvaluation(p, FitTier.TOO_LARGE, est,
                "Too large for ${totalGb} GB RAM (needs ~${"%.1f".format(java.util.Locale.US, gb(est))} GB).")
            est > budget * 85 / 100 -> ModelEvaluation(p, FitTier.EXPERT, est,
                "Fits only with little headroom — close other apps before loading.")
            est > budget * 45 / 100 -> ModelEvaluation(p, FitTier.RECOMMENDED, est,
                "Best fit for this device: strong quality within ${totalGb} GB RAM.")
            else -> ModelEvaluation(p, FitTier.SAFE, est,
                "Light and fast on this device; lower quality ceiling.")
        }
    }

    fun recommendations(s: DeviceSpecs): List<ModelEvaluation> =
        PRESETS.map { evaluate(it, s) }.sortedWith(
            compareBy<ModelEvaluation> { it.tier.rank }
                .thenByDescending { it.preset.paramsB }
                .thenBy { it.preset.sizeBytes }
        )
}
