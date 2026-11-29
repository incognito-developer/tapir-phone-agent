package app.tapir.agent.llm.core

/** A Hugging Face model repository, "owner/name", validated. */
data class HubRepoId(val owner: String, val name: String) {
    override fun toString() = "$owner/$name"
}

/** What the user typed, understood: a repository and optionally a revision and a file in it. */
data class HubAddress(val repo: HubRepoId, val revision: String? = null, val path: String? = null)

/** One file of a repository that an engine here can run. */
data class HubFile(
    val path: String,
    val sizeBytes: Long?,
    /** SHA-256 reported by the Hub for LFS files (lower-case hex), or null. */
    val sha256: String?,
    val format: ModelFormat,
    val hint: FileHint,
)

/** A guess from the file name, so the UI can put the likely-right file first and warn on others. */
enum class FileHint {
    /** No hint that it is for one platform: the usual choice for CPU/GPU on Android. */
    GENERAL,
    /** Built for browsers (WebGPU). */
    WEB,
    /** Compiled for one NPU / SoC (Tensor, Qualcomm, MediaTek, Intel…); unlikely to run here. */
    DEVICE_SPECIFIC,
}

data class HubListing(
    val repo: HubRepoId,
    /** The commit the listing was taken at; downloads are pinned to it. */
    val commit: String,
    val gated: Boolean,
    val files: List<HubFile>,
    /** Files present but not offered (other formats, unsafe names, absurd sizes). */
    val ignoredFiles: Int,
    /** The repository has a top-level chat_template.jinja (a secondary reasoning source). */
    val hasChatTemplateFile: Boolean = false,
    /** The repository has a top-level tokenizer_config.json (may carry "chat_template"). */
    val hasTokenizerConfig: Boolean = false,
)

object Hub {
    const val HOST = "huggingface.co"
    const val MAX_LISTING_BYTES = 4 * 1024 * 1024
    const val MAX_FILE_BYTES = 32L * 1024 * 1024 * 1024
    const val CHAT_TEMPLATE_FILE = "chat_template.jinja"
    const val TOKENIZER_CONFIG_FILE = "tokenizer_config.json"
    const val MAX_TEMPLATE_FILE_BYTES = 1 shl 20
    const val MAX_TOKENIZER_CONFIG_BYTES = 8 shl 20
    private const val MAX_PATH_CHARS = 512
    private const val MAX_SEGMENTS = 16

    private val NAME = Regex("^[A-Za-z0-9](?:[A-Za-z0-9._-]{0,94}[A-Za-z0-9])?$")
    private val REVISION = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$")
    private val COMMIT = Regex("^[0-9a-f]{40}$")
    private val SHA256 = Regex("^[0-9a-f]{64}$")
    private val HOSTS = setOf("huggingface.co", "www.huggingface.co", "hf.co")
    private val NOT_MODELS = setOf("datasets", "spaces", "api", "docs", "collections", "papers", "organizations", "settings", "join", "login", "models")

    /**
     * Accepts "owner/name", "https://huggingface.co/owner/name" (also hf.co), with optional
     * "/tree/<rev>", "/blob/<rev>/<path>" or "/resolve/<rev>/<path>". Everything else is refused.
     */
    fun parseAddress(input: String): LlmResult<HubAddress> {
        val s = input.trim()
        if (s.isEmpty() || s.length > 1024 || !s.all { it in '!'..'~' } || s.contains('\\')) return err(FailureKind.INVALID_ADDRESS)
        val pathPart: String
        if (s.contains("://")) {
            val url = when (val r = SafeUrl.parse(s)) {
                is LlmResult.Ok -> r.value
                is LlmResult.Err -> return r
            }
            if (url.host !in HOSTS) return err(FailureKind.INVALID_ADDRESS)
            val full = url.toUrlString()
            val afterHost = full.substringAfter("://").substringAfter('/', "")
            pathPart = afterHost.substringBefore('?').substringBefore('#')
        } else {
            if (s.contains('?') || s.contains('#') || s.contains(':')) return err(FailureKind.INVALID_ADDRESS)
            pathPart = s
        }
        val segs = pathPart.split('/').filter { it.isNotEmpty() }.map { decodeSegment(it) ?: return err(FailureKind.INVALID_ADDRESS) }
        if (segs.size < 2) return err(FailureKind.INVALID_ADDRESS)
        if (segs[0].lowercase() in NOT_MODELS) return err(FailureKind.INVALID_ADDRESS)
        val repo = repoId(segs[0], segs[1]) ?: return err(FailureKind.INVALID_ADDRESS)
        if (segs.size == 2) return ok(HubAddress(repo))
        val kind = segs[2]
        if (kind !in setOf("tree", "blob", "resolve") || segs.size < 4) return err(FailureKind.INVALID_ADDRESS)
        val rev = segs[3]
        if (!REVISION.matches(rev) || rev.contains("..")) return err(FailureKind.INVALID_ADDRESS)
        val rest = segs.drop(4)
        if (rest.isEmpty()) return ok(HubAddress(repo, rev))
        if (kind == "tree") return ok(HubAddress(repo, rev)) // a folder: list the whole repo
        val path = safeRepoPath(rest.joinToString("/")) ?: return err(FailureKind.INVALID_ADDRESS)
        return ok(HubAddress(repo, rev, path))
    }

    fun repoId(owner: String, name: String): HubRepoId? {
        if (!NAME.matches(owner) || !NAME.matches(name)) return null
        if (owner.contains("..") || name.contains("..") || owner.contains("--") || name.contains("--")) return null
        return HubRepoId(owner, name)
    }

    /** The public model-info endpoint (file list with sizes and LFS SHA-256). */
    fun infoUrl(address: HubAddress): SafeUrl {
        val rev = address.revision?.let { "/revision/${encode(it)}" } ?: ""
        return SafeUrl.parse("https://$HOST/api/models/${address.repo.owner}/${address.repo.name}$rev?blobs=true").getOrNull()
            ?: error("built URL invalid")
    }

    /** Download URL pinned to a commit. [path] must come from [safeRepoPath]. */
    fun fileUrl(repo: HubRepoId, commit: String, path: String): SafeUrl {
        require(COMMIT.matches(commit)) { "commit" }
        val p = requireNotNull(safeRepoPath(path)) { "path" }
        val enc = p.split('/').joinToString("/") { encode(it) }
        return SafeUrl.parse("https://$HOST/${repo.owner}/${repo.name}/resolve/$commit/$enc").getOrNull()
            ?: error("built URL invalid")
    }

    /**
     * Parses the model-info JSON. Offers only files an engine here can run, with names that are
     * safe to show; sizes and hashes that do not look right are dropped (not trusted).
     */
    fun parseListing(repo: HubRepoId, json: String): LlmResult<HubListing> {
        val root = try {
            Json.parse(json, maxChars = MAX_LISTING_BYTES).asObject()
        } catch (_: JsonException) {
            null
        } ?: return err(FailureKind.SERVER_ERROR)
        val commit = root.str("sha")?.takeIf { COMMIT.matches(it) } ?: return err(FailureKind.SERVER_ERROR)
        val gated = when (val g = root["gated"]) {
            null, false -> false
            else -> g != "false"
        }
        if (root.bool("disabled") == true) return err(FailureKind.ACCESS_DENIED)
        val siblings = root.arr("siblings") ?: emptyList()
        val files = ArrayList<HubFile>()
        val seen = HashSet<String>()
        var ignored = 0
        var chatTemplate = false
        var tokenizerConfig = false
        for (s in siblings) {
            val o = s.asObject()
            val raw = o?.str("rfilename")
            if (raw == CHAT_TEMPLATE_FILE) chatTemplate = true
            if (raw == TOKENIZER_CONFIG_FILE) tokenizerConfig = true
            val path = raw?.let { safeRepoPath(it) }
            val format = path?.let { ModelFormat.fromFileName(it) }
            if (o == null || path == null || format == null || !seen.add(path)) { ignored++; continue }
            val lfs = o.obj("lfs")
            val size = (lfs?.long("size") ?: o.long("size"))?.takeIf { it in 1..MAX_FILE_BYTES }
            val sha = lfs?.str("sha256")?.lowercase()?.takeIf { SHA256.matches(it) }
            files += HubFile(path, size, sha, format, hintFor(path))
        }
        files.sortWith(compareBy<HubFile> { it.hint.ordinal }.thenBy { it.path })
        return ok(HubListing(repo, commit, gated, files, ignored, chatTemplate, tokenizerConfig))
    }

    /**
     * The chat template from a tokenizer_config.json: "chat_template" is either a string or a list
     * of {name, template} (the "default" one is used). Null when absent or not understood.
     */
    fun chatTemplateFromTokenizerConfig(json: String): String? {
        val root = try {
            Json.parse(json, maxChars = MAX_TOKENIZER_CONFIG_BYTES).asObject()
        } catch (_: JsonException) {
            null
        } ?: return null
        return when (val t = root["chat_template"]) {
            is String -> t
            is List<*> -> t.mapNotNull { it.asObject() }.firstOrNull { it.str("name") == "default" }?.str("template")
            else -> null
        }?.takeIf { it.length <= TemplateInspector.MAX_TEMPLATE_CHARS }
    }

    /** Maps a Hub HTTP status (+ X-Error-Code) to a failure; null for 2xx. */
    fun statusFailure(code: Int, errorCode: String?): FailureKind? = when {
        code in 200..299 -> null
        errorCode == "GatedRepo" -> FailureKind.GATED
        errorCode == "RepoNotFound" || errorCode == "EntryNotFound" || errorCode == "RevisionNotFound" -> FailureKind.NOT_FOUND
        // The Hub answers 401 for repositories that do not exist and for private ones alike.
        code == 401 -> FailureKind.NOT_FOUND
        code == 403 -> FailureKind.ACCESS_DENIED
        code == 404 || code == 410 -> FailureKind.NOT_FOUND
        else -> FailureKind.SERVER_ERROR
    }

    /** A relative path inside a repository that is safe to show and to put in a URL, or null. */
    fun safeRepoPath(p: String): String? {
        if (p.isEmpty() || p.length > MAX_PATH_CHARS || p.startsWith("/") || p.endsWith("/")) return null
        if (p.any { it.code < 0x20 || it.code == 0x7f || it == '\\' || isBidiOrInvisible(it) }) return null
        val segs = p.split('/')
        if (segs.size > MAX_SEGMENTS || segs.any { it.isEmpty() || it == "." || it == ".." || it.trim() != it }) return null
        return p
    }

    fun hintFor(path: String): FileHint {
        val n = path.substringAfterLast('/').lowercase()
        val deviceMarkers = listOf("npu", "tensor_g", "qualcomm", "qcs", "_sm8", "mediatek", "mt6", "_intel", "_lnl", "_ptl", "exynos", "_tpu", "_dsp")
        return when {
            deviceMarkers.any { n.contains(it) } -> FileHint.DEVICE_SPECIFIC
            n.contains("-web") || n.contains("_web") || n.contains(".web.") -> FileHint.WEB
            else -> FileHint.GENERAL
        }
    }

    internal fun isBidiOrInvisible(c: Char): Boolean =
        c in '​'..'‏' || c in '‪'..'‮' || c in '⁦'..'⁩' || c == '﻿' || c == '­'

    private fun decodeSegment(s: String): String? {
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%') {
                if (i + 2 >= s.length) return null
                bytes.write(s.substring(i + 1, i + 3).toIntOrNull(16) ?: return null)
                i += 3
            } else {
                bytes.write(c.code)
                i++
            }
        }
        val out = String(bytes.toByteArray(), Charsets.UTF_8)
        if (out.contains('/') || out.contains('\\') || out.contains('\u0000') || out.contains('�')) return null
        return out
    }

    /** RFC 3986 percent-encoding of one path segment (unreserved characters kept). */
    internal fun encode(segment: String): String {
        val sb = StringBuilder()
        for (b in segment.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xff
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~') sb.append(ch)
            else sb.append('%').append("%02X".format(c))
        }
        return sb.toString()
    }
}
