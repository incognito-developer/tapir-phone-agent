package app.tapir.agent.llm.core

/**
 * Which per-image token budgets a model offers, from what the file says.
 *
 * LiteRT-LM (0.19.1): the budget scales an image down to at most budget x pooling² patches before
 * encoding (runtime/conversation/model_data_processor/multimodal_processor_helper.cc) and the
 * vision encoder runs one of the fixed-size graphs ("signatures") stored in the file, one per
 * token count (schema/model_info/model_info.cc, ExtractVisionSignatureLengths). Only those sizes
 * can work, and the per-turn budget is honoured only for the Gemma 4 family (JNI
 * GetDataProcessorArguments), so nothing is offered for any other model.
 */
object ImageBudgets {
    data class Offer(val budgets: List<Int>, val default: Int?) {
        companion object {
            val NONE = Offer(emptyList(), null)
        }
    }

    /**
     * [patching]: from the file's metadata (null = not a family with a choosable budget).
     * [signatureTokens]: the vision encoder's graph sizes (ModelInfo.visionSignatureSelection).
     * [engineMax]: the engine's own maximum (ModelInfo.maxVisionTokenBudget, -1 = unknown).
     */
    fun offer(patching: LiteRtLmContainer.VisionPatching?, signatureTokens: IntArray?, engineMax: Int): Offer {
        if (patching == null || patching.family != "gemma4") return Offer.NONE
        val default = engineMax.takeIf { it > 0 } ?: patching.defaultTokens.takeIf { it > 0 } ?: return Offer.NONE
        val sizes = signatureTokens?.filter { it in 1..MAX_TOKENS }?.distinct()?.sorted().orEmpty()
        // Without the graph sizes only the default is known to work.
        if (sizes.isEmpty()) return Offer(listOf(default), default)
        return Offer(sizes, default.takeIf { it in sizes } ?: sizes.filter { it <= default }.lastOrNull() ?: sizes.first())
    }

    /** Sanity cap on a graph size read from a file. */
    const val MAX_TOKENS = 16_384
}
