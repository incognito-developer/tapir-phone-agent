package app.tapir.agent.llm.core

/**
 * The models offered without typing an address: Google's Gemma 4 E2B and E4B instruction-tuned
 * models in LiteRT-LM format, from the litert-community organisation on Hugging Face (the same
 * files and commits Google's AI Edge Gallery app downloads; Apache-2.0).
 *
 * Pins (looked up 2026-11-22, see the report): the commit is the one that last changed the file;
 * size and SHA-256 are the Hub's LFS metadata for that commit (`/api/models/<repo>/paths-info/<commit>`
 * and the `X-Linked-Size` / `X-Linked-ETag` headers of the resolve URL agree). The checksum was
 * not computed here over the bytes (multi-gigabyte download); the phone computes it after every
 * download and refuses the file on a mismatch.
 */
object BuiltInModels {
    data class BuiltIn(
        val id: String,
        val name: String,
        val repo: String,
        val commit: String,
        val path: String,
        val sizeBytes: Long,
        val sha256: String,
        val vision: Boolean,
        val maxContextTokens: Int,
        /** Peak memory estimate (see [estimateNote]). */
        val memoryEstimateBytes: Long,
        /** Gallery's minimum device RAM for this model. */
        val minDeviceRamBytes: Long,
        /** Reasoning controls from the template embedded in this exact file (re-derived after download). */
        val reasoning: ReasoningCapability,
    ) {
        val url: String get() = "https://huggingface.co/$repo/resolve/$commit/$path"
    }

    private const val GB = 1_000_000_000L
    private const val MIB = 1024L * 1024

    /**
     * Gemma 4's template: `enable_thinking` (default off: inserted only when defined and true) adds
     * the `<|think|>` control token to the first system turn; the file declares the "thought"
     * channel (`<|channel>thought\n` … `<channel|>`), which LiteRT-LM separates itself.
     */
    private val GEMMA4_REASONING = ReasoningCapability(
        support = ReasoningSupport.SWITCHABLE,
        switchVariable = "enable_thinking",
        switchDefault = false,
        level = null,
        thoughts = ThoughtFormat.EngineChannel("thought"),
        source = CapabilitySource.BUILT_IN,
    )

    /**
     * Memory estimates: the model card's peak RSS on the CPU backend (the larger of its two
     * figures; on phones GPU buffers share the same RAM) plus 384 MiB for the KV cache, runtime and
     * the app. E2B 1,733 MB, E4B 3,283 MB (Samsung S26 Ultra, litert-community model cards).
     */
    const val estimateNote = "model-card peak RSS (CPU backend) + 384 MiB"

    val E2B = BuiltIn(
        id = "gemma-4-e2b",
        name = "Gemma 4 E2B",
        repo = "litert-community/gemma-4-E2B-it-litert-lm",
        commit = "6e5c4f1e395deb959c494953478fa5cec4b8008f",
        path = "gemma-4-E2B-it.litertlm",
        sizeBytes = 2_588_147_712L,
        sha256 = "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
        vision = true,
        maxContextTokens = 32_768,
        memoryEstimateBytes = 1_733_000_000L + 384 * MIB,
        minDeviceRamBytes = 8 * GB,
        reasoning = GEMMA4_REASONING,
    )

    val E4B = BuiltIn(
        id = "gemma-4-e4b",
        name = "Gemma 4 E4B",
        repo = "litert-community/gemma-4-E4B-it-litert-lm",
        commit = "28299f30ee4d43294517a4ac93abd6163412f07f",
        path = "gemma-4-E4B-it.litertlm",
        sizeBytes = 3_659_530_240L,
        sha256 = "0b2a8980ce155fd97673d8e820b4d29d9c7d99b8fa6806f425d969b145bd52e0",
        vision = true,
        maxContextTokens = 32_768,
        memoryEstimateBytes = 3_283_000_000L + 384 * MIB,
        minDeviceRamBytes = 12 * GB,
        reasoning = GEMMA4_REASONING,
    )

    val ALL = listOf(E2B, E4B)

    fun byId(id: String): BuiltIn? = ALL.firstOrNull { it.id == id }
}
