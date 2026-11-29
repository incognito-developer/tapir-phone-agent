package app.tapir.agent.llm.core

// The model catalog: what the user added, where it came from, and what is on the phone.
// Persisted as JSON in app-private storage that is excluded from backup (see ModelStore).

enum class SourceKind {
    /** One of [BuiltInModels]: a fixed file at a fixed commit, with a pinned SHA-256. */
    BUILT_IN,
    /** A file chosen from a Hugging Face repository listing, pinned to the listed commit. */
    HUB,
    /** A direct HTTPS URL typed by the user. */
    URL,
    /** A file the user picked on the phone. */
    LOCAL_FILE,
}

/**
 * Where a model comes from. [url] is the download address (HTTPS, validated); it is user data:
 * shown only as [displayLocation], never logged.
 */
data class ModelSource(
    val kind: SourceKind,
    val repo: String? = null,
    val commit: String? = null,
    val path: String? = null,
    val url: String? = null,
    val builtInId: String? = null,
) {
    /** "owner/name · file" or "host" (never a full URL with its query). */
    val displayLocation: String
        get() = when (kind) {
            SourceKind.BUILT_IN, SourceKind.HUB -> listOfNotNull(repo, path?.substringAfterLast('/')).joinToString(" · ")
            SourceKind.URL -> url?.let { SafeUrl.parse(it).getOrNull()?.host } ?: "?"
            SourceKind.LOCAL_FILE -> "file"
        }

    override fun toString() = "ModelSource($kind, $displayLocation)"
}

/** What the SHA-256 check proved. Only a pinned built-in counts as verified. */
enum class Verification {
    /** Matched the checksum pinned in this app for a built-in model. */
    PINNED,
    /**
     * Matched the SHA-256 the Hub lists for the file: the bytes are the ones in the repository,
     * but nobody here vetted the repository or its publisher. Not "verified".
     */
    HUB_CHECKSUM_MATCHED,
    /** No trustworthy checksum exists (direct URL, local file, or none listed). Unverified. */
    NOT_VERIFIED,
}

enum class InstallState {
    /** In the catalog, no bytes on the phone. */
    NOT_DOWNLOADED,
    DOWNLOADING,
    /** Part of the file is on the phone; the download can resume. */
    PARTIAL,
    /** Download finished, the checksum is being computed. */
    VERIFYING,
    /** A picked file is being copied in. */
    IMPORTING,
    INSTALLED,
    /** The last download or import failed and nothing is kept; see [ModelEntry.lastFailure]. */
    FAILED,
}

data class ModelEntry(
    val id: String,
    val name: String,
    val source: ModelSource,
    val format: ModelFormat,
    /** Expected size in bytes (from the pin or the Hub listing), or the actual size once known. */
    val sizeBytes: Long?,
    /** Expected SHA-256 (pinned, or listed by the Hub), or null. */
    val expectedSha256: String?,
    /** Whether the expected checksum is the app's own pin (true) or the Hub's listing (false). */
    val checksumPinned: Boolean,
    /** Vision encoder in the file (null = not known before download). */
    val vision: Boolean?,
    val maxContextTokens: Int?,
    /** Rough peak memory need; null = use the heuristic from the file size. */
    val memoryEstimateBytes: Long?,
    /** Publisher's minimum device RAM (Google's Gallery app list), for the built-ins. */
    val minDeviceRamBytes: Long?,
    val reasoning: ReasoningCapability,
    /** "length:lastModified" of the file the reasoning was derived from; null = not from the file. */
    val reasoningStamp: String?,
    val state: InstallState,
    val downloadedBytes: Long,
    val verification: Verification,
    /** SHA-256 of the installed file, as computed here. */
    val actualSha256: String?,
    /** Strong ETag or Last-Modified of a partial download (If-Range on resume). */
    val resumeValidator: String?,
    val lastFailure: FailureKind?,
    val addedAtMillis: Long,
) {
    val installed: Boolean get() = state == InstallState.INSTALLED

    /** User-supplied sources cannot be verified: the UI must warn. */
    val userSupplied: Boolean get() = source.kind == SourceKind.URL || source.kind == SourceKind.LOCAL_FILE || source.kind == SourceKind.HUB

    override fun toString() = "ModelEntry($id, $state, ${source.kind})"
}

/** How a model is expected to fit this phone's memory, and why. */
data class Advice(
    val fit: MemoryFit,
    val estimateBytes: Long?,
    val estimateIsHeuristic: Boolean,
    /** The device has less RAM than the publisher's stated minimum for this model. */
    val belowPublisherMinimum: Boolean,
)

object CatalogCodec {
    const val VERSION = 1

    fun encode(entries: List<ModelEntry>, activeId: String?): String = Json.write(
        linkedMapOf(
            "version" to VERSION,
            "active" to activeId,
            "models" to entries.map { entry(it) },
        ),
    )

    /** Null when the text is not a catalog this version understands (caller keeps it aside). */
    fun decode(text: String): Pair<List<ModelEntry>, String?>? {
        val root = try {
            Json.parse(text).asObject()
        } catch (e: JsonException) {
            null
        } ?: return null
        if (root.long("version") != VERSION.toLong()) return null
        val models = root.arr("models") ?: return null
        val out = ArrayList<ModelEntry>()
        val ids = HashSet<String>()
        for (m in models) {
            val e = m.asObject()?.let { entryOf(it) } ?: return null
            if (!ids.add(e.id)) return null
            out += e
        }
        val active = root.str("active")?.takeIf { it in ids }
        return out to active
    }

    private fun entry(e: ModelEntry): Map<String, Any?> = linkedMapOf(
        "id" to e.id,
        "name" to e.name,
        "source" to linkedMapOf(
            "kind" to e.source.kind.name,
            "repo" to e.source.repo,
            "commit" to e.source.commit,
            "path" to e.source.path,
            "url" to e.source.url,
            "builtIn" to e.source.builtInId,
        ),
        "format" to e.format.name,
        "size" to e.sizeBytes,
        "sha256" to e.expectedSha256,
        "pinned" to e.checksumPinned,
        "vision" to e.vision,
        "maxContext" to e.maxContextTokens?.toLong(),
        "memory" to e.memoryEstimateBytes,
        "minRam" to e.minDeviceRamBytes,
        "reasoning" to capability(e.reasoning),
        "reasoningStamp" to e.reasoningStamp,
        "state" to e.state.name,
        "downloaded" to e.downloadedBytes,
        "verification" to e.verification.name,
        "actualSha256" to e.actualSha256,
        "validator" to e.resumeValidator,
        "failure" to e.lastFailure?.name,
        "added" to e.addedAtMillis,
    )

    private fun entryOf(o: Map<String, Any?>): ModelEntry? {
        val id = o.str("id")?.takeIf { ModelIds.isValid(it) } ?: return null
        val src = o.obj("source") ?: return null
        val kind = enumOf<SourceKind>(src.str("kind")) ?: return null
        val url = src.str("url")?.takeIf { SafeUrl.parse(it) is LlmResult.Ok }
        val source = ModelSource(kind, src.str("repo"), src.str("commit"), src.str("path")?.let { Hub.safeRepoPath(it) }, url, src.str("builtIn"))
        return ModelEntry(
            id = id,
            name = DisplayNames.clean(o.str("name") ?: id),
            source = source,
            format = enumOf<ModelFormat>(o.str("format")) ?: return null,
            sizeBytes = o.long("size")?.takeIf { it > 0 },
            expectedSha256 = o.str("sha256")?.takeIf { Checksums.isSha256Hex(it) },
            checksumPinned = o.bool("pinned") ?: false,
            vision = o.bool("vision"),
            maxContextTokens = o.long("maxContext")?.takeIf { it in 1..10_000_000 }?.toInt(),
            memoryEstimateBytes = o.long("memory")?.takeIf { it > 0 },
            minDeviceRamBytes = o.long("minRam")?.takeIf { it > 0 },
            reasoning = o.obj("reasoning")?.let { capabilityOf(it) } ?: ReasoningCapability.NONE,
            reasoningStamp = o.str("reasoningStamp"),
            state = enumOf<InstallState>(o.str("state")) ?: return null,
            downloadedBytes = o.long("downloaded")?.coerceAtLeast(0) ?: 0,
            verification = enumOf<Verification>(o.str("verification")) ?: Verification.NOT_VERIFIED,
            actualSha256 = o.str("actualSha256")?.takeIf { Checksums.isSha256Hex(it) },
            resumeValidator = o.str("validator")?.takeIf { it.length <= 256 },
            lastFailure = enumOf<FailureKind>(o.str("failure")),
            addedAtMillis = o.long("added") ?: 0,
        )
    }

    fun capability(c: ReasoningCapability): Map<String, Any?> = linkedMapOf(
        "support" to c.support.name,
        "switch" to c.switchVariable,
        "switchDefault" to c.switchDefault,
        "level" to c.level?.let { l ->
            linkedMapOf("variable" to l.variable, "kind" to l.kind.name, "values" to l.values, "default" to l.default)
        },
        "thoughts" to when (val t = c.thoughts) {
            ThoughtFormat.None -> null
            is ThoughtFormat.EngineChannel -> linkedMapOf("channel" to t.channel)
            is ThoughtFormat.Inline -> linkedMapOf("open" to t.open, "close" to t.close, "startsInside" to t.startsInside.name)
        },
        "source" to c.source.name,
    )

    fun capabilityOf(o: Map<String, Any?>): ReasoningCapability? {
        val support = enumOf<ReasoningSupport>(o.str("support")) ?: return null
        val level = o.obj("level")?.let { l ->
            val variable = l.str("variable")?.takeIf { it.length <= 64 } ?: return null
            val kind = enumOf<LevelKind>(l.str("kind")) ?: return null
            val values = l.arr("values")?.mapNotNull { it as? String }?.take(64) ?: emptyList()
            ReasoningLevelOption(variable, kind, values, l.str("default"))
        }
        val t = o.obj("thoughts")
        val thoughts: ThoughtFormat = when {
            t == null -> ThoughtFormat.None
            t.str("channel") != null -> ThoughtFormat.EngineChannel(t.str("channel")!!)
            t.str("open") != null && t.str("close") != null ->
                ThoughtFormat.Inline(t.str("open")!!, t.str("close")!!, enumOf<StartsInside>(t.str("startsInside")) ?: StartsInside.NEVER)
            else -> ThoughtFormat.None
        }
        return ReasoningCapability(
            support = support,
            switchVariable = o.str("switch")?.takeIf { it.length <= 64 },
            switchDefault = o.bool("switchDefault"),
            level = level,
            thoughts = thoughts,
            source = enumOf<CapabilitySource>(o.str("source")) ?: CapabilitySource.NONE,
        )
    }

    private inline fun <reified E : Enum<E>> enumOf(name: String?): E? =
        name?.let { n -> enumValues<E>().firstOrNull { it.name == n } }
}

/** Names shown in the UI come from untrusted repositories, URLs and file pickers. */
object DisplayNames {
    const val MAX_CHARS = 80

    fun clean(raw: String): String {
        val sb = StringBuilder()
        for (c in raw) {
            if (sb.length >= MAX_CHARS) break
            when {
                c.code < 0x20 || c.code == 0x7f || Hub.isBidiOrInvisible(c) -> Unit
                c.isSurrogate() -> Unit
                else -> sb.append(c)
            }
        }
        return sb.toString().trim().ifEmpty { "model" }
    }

    /** A display name from a file name: drops the extension. */
    fun fromFileName(fileName: String): String {
        val base = fileName.substringAfterLast('/')
        val noExt = ModelFormat.fromFileName(base)?.let { base.dropLast(it.extension.length) } ?: base
        return clean(noExt)
    }
}
