package app.tapir.agent.llm.core

import java.io.File

/**
 * The order in which accelerators are tried. Safe default: NPU only for a model built for it on a
 * device that has the NPU libraries, then GPU, then CPU. A GPU start that never finished before
 * (the process died inside it — a native crash or the system killing us) is not retried by AUTO.
 */
object AcceleratorPlan {
    data class Plan(val order: List<Accelerator>, val skipped: List<AcceleratorAttempt>)

    private val AUTO_ORDER = listOf(Accelerator.NPU, Accelerator.GPU, Accelerator.CPU)

    fun plan(
        preference: AcceleratorPreference,
        strict: Boolean,
        /** What the model file lists for text, in its own priority order; empty = not stated. */
        modelBackends: List<Accelerator>,
        npuAvailable: Boolean,
        gpuInitUnfinished: Boolean,
    ): Plan {
        val supported = modelBackends.ifEmpty { listOf(Accelerator.GPU, Accelerator.CPU) }.toSet()
        val skipped = ArrayList<AcceleratorAttempt>()
        val order = ArrayList<Accelerator>()
        fun consider(a: Accelerator, explicit: Boolean) {
            when {
                a in order -> Unit
                a !in supported -> skipped += AcceleratorAttempt(a, AttemptOutcome.SKIPPED_UNSUPPORTED)
                a == Accelerator.NPU && !npuAvailable -> skipped += AcceleratorAttempt(a, AttemptOutcome.SKIPPED_NOT_AVAILABLE)
                a == Accelerator.GPU && gpuInitUnfinished && !explicit -> skipped += AcceleratorAttempt(a, AttemptOutcome.SKIPPED_PREVIOUS_INIT_UNFINISHED)
                else -> order += a
            }
        }
        val first = when (preference) {
            AcceleratorPreference.AUTO -> null
            AcceleratorPreference.GPU -> Accelerator.GPU
            AcceleratorPreference.CPU -> Accelerator.CPU
            AcceleratorPreference.NPU -> Accelerator.NPU
        }
        if (first != null) consider(first, explicit = true)
        if (first == null || !strict) {
            // AUTO: NPU only when the model's own first choice is NPU (an NPU-compiled file).
            val autoNpu = modelBackends.firstOrNull() == Accelerator.NPU
            for (a in AUTO_ORDER) {
                if (a == first) continue
                if (a == Accelerator.NPU && !autoNpu) continue
                consider(a, explicit = false)
            }
        }
        return Plan(order, skipped.distinctBy { it.accelerator })
    }
}

/** Remembers "a GPU start began" across process death. One small file per model. */
interface InitMarkers {
    fun isPending(modelId: String): Boolean
    fun set(modelId: String)
    fun clear(modelId: String)
    fun clearAll()

    class InMemory : InitMarkers {
        private val set = HashSet<String>()
        @Synchronized override fun isPending(modelId: String) = modelId in set
        @Synchronized override fun set(modelId: String) { set += modelId }
        @Synchronized override fun clear(modelId: String) { set -= modelId }
        @Synchronized override fun clearAll() = set.clear()
    }

    class Files(private val dir: File) : InitMarkers {
        private fun f(id: String): File {
            require(ModelIds.isValid(id)) { "id" }
            return File(dir, "gpu-init-$id")
        }
        override fun isPending(modelId: String) = f(modelId).exists()
        override fun set(modelId: String) {
            dir.mkdirs()
            f(modelId).writeText("1")
        }
        override fun clear(modelId: String) { f(modelId).delete() }
        override fun clearAll() { dir.listFiles()?.forEach { if (it.name.startsWith("gpu-init-")) it.delete() } }
    }
}

enum class MemoryFit {
    /** Fits with room to spare. */
    COMFORTABLE,
    /** Fits, but Android may stop the app (or others) under memory pressure. */
    TIGHT,
    /** Expected to fail or be killed on this device. */
    NOT_ADVISED,
    UNKNOWN,
}

data class MemoryAssessment(
    val fit: MemoryFit,
    val estimateBytes: Long?,
    val deviceTotalBytes: Long?,
    /** Memory available right now (Android's estimate), if asked at load time. */
    val availableBytes: Long?,
    val estimateIsHeuristic: Boolean,
)

/**
 * A rough, honest memory check. Bands are shares of the device's total RAM: Android itself and
 * the launcher use a large part of it, and the low-memory killer acts well before RAM is "full".
 * Calibration: Google's Gallery app asks for 8 GB devices for Gemma 4 E2B and 12 GB for E4B.
 */
object MemoryAdvisor {
    const val COMFORTABLE_SHARE = 0.30
    const val TIGHT_SHARE = 0.50

    fun fit(estimateBytes: Long?, totalBytes: Long?): MemoryFit {
        if (estimateBytes == null || totalBytes == null || totalBytes <= 0) return MemoryFit.UNKNOWN
        val share = estimateBytes.toDouble() / totalBytes.toDouble()
        return when {
            share <= COMFORTABLE_SHARE -> MemoryFit.COMFORTABLE
            share <= TIGHT_SHARE -> MemoryFit.TIGHT
            else -> MemoryFit.NOT_ADVISED
        }
    }

    fun assess(estimateBytes: Long?, heuristic: Boolean, totalBytes: Long?, availableBytes: Long? = null) =
        MemoryAssessment(fit(estimateBytes, totalBytes), estimateBytes, totalBytes, availableBytes, heuristic)

    /** For files without a published figure: weights mostly resident plus runtime and KV cache. */
    fun heuristicEstimate(fileSizeBytes: Long): Long = fileSizeBytes + 384L * 1024 * 1024
}

object ModelIds {
    private val ID = Regex("^[a-z0-9][a-z0-9-]{0,47}$")
    fun isValid(id: String) = ID.matches(id)
}
