package app.tapir.agent.llm.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom

/** Where the store keeps its files. On Android: noBackupFilesDir/tapir-llm (never backed up). */
class StorageLayout(val root: File) {
    val catalog = File(root, "catalog.json")
    val models = File(root, "models")
    val caches = File(root, "cache")
    val markers = File(root, "markers")

    fun modelFile(id: String, format: ModelFormat): File = File(models, checked(id) + format.extension)
    fun partFile(id: String): File = File(models, checked(id) + ".part")
    fun cacheDir(id: String): File = File(caches, checked(id))

    /** Local names come only from validated ids, never from remote or picked file names. */
    private fun checked(id: String): String {
        require(ModelIds.isValid(id)) { "id" }
        return id
    }
}

data class StorageInfo(
    /** Installed model files. */
    val modelBytes: Long,
    /** Partial downloads. */
    val partialBytes: Long,
    /** Engine caches (compiled kernels etc.). */
    val cacheBytes: Long,
    /** Free space on the volume that holds the models. */
    val freeBytes: Long,
) {
    val usedBytes: Long get() = modelBytes + partialBytes + cacheBytes
}

data class StoreSnapshot(val entries: List<ModelEntry>, val activeId: String?) {
    fun entry(id: String): ModelEntry? = entries.firstOrNull { it.id == id }
    val active: ModelEntry? get() = activeId?.let { entry(it) }
}

enum class JobKind { DOWNLOAD, IMPORT }

enum class JobPhase { CONNECTING, TRANSFERRING, VERIFYING }

/** The one running download or import. Sizes and states only. */
data class JobProgress(val modelId: String, val kind: JobKind, val phase: JobPhase, val bytes: Long, val totalBytes: Long?)

/**
 * The model catalog and the files behind it. Blocking and thread-safe (one lock); callers run it
 * off the main thread. Makes no network requests itself: downloads go through [runDownload],
 * which the download service calls for a user's action.
 *
 * State machine per entry:
 *   add → NOT_DOWNLOADED → DOWNLOADING → VERIFYING → INSTALLED
 *   DOWNLOADING → PARTIAL (network lost, time limit, no space: the part is kept and resumes)
 *   DOWNLOADING/VERIFYING → NOT_DOWNLOADED (cancelled: the part is deleted)
 *   DOWNLOADING/VERIFYING → FAILED (not found, gated, checksum or size mismatch, wrong format:
 *     the part is deleted)
 *   import: IMPORTING → VERIFYING → INSTALLED; on any failure the entry and its part are removed.
 *   delete: from any state but a running job; removes file, part and engine cache.
 */
class ModelStore(
    val layout: StorageLayout,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val freeSpace: (File) -> Long = { f -> generateSequence(f) { it.parentFile }.firstOrNull { it.exists() }?.usableSpace ?: 0L },
    private val random: () -> Long = { SecureRandom().nextLong() },
    private val reserveBytes: Long = RangeDownloader.DEFAULT_RESERVE,
) {
    private val lock = Any()
    private val _snapshot = MutableStateFlow(StoreSnapshot(emptyList(), null))
    val snapshot: StateFlow<StoreSnapshot> = _snapshot.asStateFlow()
    private val _job = MutableStateFlow<JobProgress?>(null)
    val job: StateFlow<JobProgress?> = _job.asStateFlow()

    @Volatile private var opened = false
    /** The catalog could not be read and was set aside; orphan files are not deleted then. */
    @Volatile var catalogWasCorrupt = false
        private set

    // ------------------------------------------------------------------------------- startup

    /**
     * Loads the catalog and repairs it after process death: interrupted downloads become PARTIAL,
     * interrupted imports are removed, installed files that disappeared are marked, files with no
     * entry are deleted, and reasoning controls are re-derived for files that changed. Offline.
     */
    fun open(): Unit = synchronized(lock) {
        if (opened) return
        layout.models.mkdirs()
        layout.caches.mkdirs()
        var entries: List<ModelEntry> = emptyList()
        var active: String? = null
        if (layout.catalog.isFile) {
            val text = try { layout.catalog.readText() } catch (e: IOException) { null }
            val decoded = text?.let { CatalogCodec.decode(it) }
            if (decoded == null) {
                catalogWasCorrupt = true
                layout.catalog.renameTo(File(layout.root, "catalog.unreadable-${clock()}.json"))
            } else {
                entries = decoded.first
                active = decoded.second
            }
        }
        val repaired = entries.map { reconcile(it) }
        if (!catalogWasCorrupt) removeOrphans(repaired)
        val act = active?.takeIf { id -> repaired.any { it.id == id && it.installed } }
        _snapshot.value = StoreSnapshot(repaired, act)
        opened = true
        persist()
    }

    private fun reconcile(e0: ModelEntry): ModelEntry {
        val part = layout.partFile(e0.id)
        val file = layout.modelFile(e0.id, e0.format)
        return when (e0.state) {
            InstallState.DOWNLOADING, InstallState.VERIFYING, InstallState.PARTIAL ->
                if (part.isFile && part.length() > 0) e0.copy(state = InstallState.PARTIAL, downloadedBytes = part.length(), lastFailure = if (e0.state == InstallState.PARTIAL) e0.lastFailure else FailureKind.INTERRUPTED)
                else { part.delete(); e0.copy(state = InstallState.NOT_DOWNLOADED, downloadedBytes = 0, resumeValidator = null) }
            InstallState.IMPORTING -> {
                part.delete()
                e0.copy(state = InstallState.FAILED, downloadedBytes = 0, lastFailure = FailureKind.INTERRUPTED)
            }
            InstallState.INSTALLED ->
                if (!file.isFile) e0.copy(state = InstallState.NOT_DOWNLOADED, downloadedBytes = 0, lastFailure = FailureKind.MODEL_FILE_MISSING, verification = Verification.NOT_VERIFIED, actualSha256 = null)
                else refreshFacts(e0, file)
            InstallState.NOT_DOWNLOADED, InstallState.FAILED -> { part.delete(); e0 }
        }
    }

    private fun removeOrphans(entries: List<ModelEntry>) {
        val keep = HashSet<String>()
        for (e in entries) {
            keep += layout.modelFile(e.id, e.format).name
            keep += layout.partFile(e.id).name
        }
        layout.models.listFiles()?.forEach { f -> if (f.name !in keep) f.deleteRecursively() }
        val ids = entries.map { it.id }.toSet()
        layout.caches.listFiles()?.forEach { f -> if (f.name !in ids) f.deleteRecursively() }
        layout.root.listFiles()?.forEach { f -> if (f.name.endsWith(".tmp")) f.delete() }
    }

    /**
     * Re-derives what the file itself says (reasoning controls from its embedded template) when
     * the file is new or changed since the last derivation. A changed file also loses its
     * verification: the checksum was computed over other bytes.
     */
    private fun refreshFacts(e: ModelEntry, file: File): ModelEntry {
        val stamp = stampOf(file)
        if (stamp == e.reasoningStamp) return e
        // A stamp existed and differs: the bytes may not be the ones that were checked.
        val changed = e.reasoningStamp != null
        val derived = FileFacts.reasoning(file)
        val reasoning = when {
            derived != null -> derived
            // Unreadable header: a built-in's pin was derived from this exact (checksummed) file.
            !changed && e.reasoning.source == CapabilitySource.BUILT_IN && e.verification == Verification.PINNED -> e.reasoning
            else -> ReasoningCapability.NONE
        }
        return e.copy(
            reasoning = reasoning,
            reasoningStamp = stamp,
            verification = if (changed) Verification.NOT_VERIFIED else e.verification,
            actualSha256 = if (changed) null else e.actualSha256,
        )
    }

    private fun stampOf(f: File) = "${f.length()}:${f.lastModified()}"

    // ---------------------------------------------------------------------------------- add

    fun addBuiltIn(builtInId: String): LlmResult<ModelEntry> = mutate {
        val b = BuiltInModels.byId(builtInId) ?: return@mutate err(FailureKind.UNKNOWN_MODEL)
        if (entries().any { it.id == b.id }) return@mutate err(FailureKind.ALREADY_PRESENT)
        val e = newEntry(
            id = b.id,
            name = b.name,
            source = ModelSource(SourceKind.BUILT_IN, repo = b.repo, commit = b.commit, path = b.path, url = b.url, builtInId = b.id),
            size = b.sizeBytes,
            sha = b.sha256,
            pinned = true,
        ).copy(
            vision = b.vision,
            maxContextTokens = b.maxContextTokens,
            memoryEstimateBytes = b.memoryEstimateBytes,
            minDeviceRamBytes = b.minDeviceRamBytes,
            reasoning = b.reasoning,
        )
        put(e)
        ok(e)
    }

    /**
     * Adds one file of a Hub listing. [repoReasoning]: the capability derived from the repository's
     * template (provisional until the file is downloaded), or null.
     */
    fun addHubFile(listing: HubListing, file: HubFile, repoReasoning: ReasoningCapability?): LlmResult<ModelEntry> = mutate {
        if (file !in listing.files) return@mutate err(FailureKind.INVALID_ADDRESS)
        val repo = listing.repo.toString()
        if (entries().any { it.source.kind != SourceKind.URL && it.source.repo == repo && it.source.path == file.path && it.source.commit == listing.commit }) {
            return@mutate err(FailureKind.ALREADY_PRESENT)
        }
        // The same bytes as a built-in: offer the built-in (pinned) instead of a duplicate.
        if (file.sha256 != null && BuiltInModels.ALL.any { it.sha256 == file.sha256 }) return@mutate err(FailureKind.ALREADY_PRESENT)
        val url = Hub.fileUrl(listing.repo, listing.commit, file.path).toUrlString()
        val e = newEntry(
            id = newId("hf", listing.repo.name),
            name = DisplayNames.fromFileName(file.path),
            source = ModelSource(SourceKind.HUB, repo = repo, commit = listing.commit, path = file.path, url = url),
            size = file.sizeBytes,
            sha = file.sha256,
            pinned = false,
        ).copy(reasoning = repoReasoning ?: ReasoningCapability.NONE)
        put(e)
        ok(e)
    }

    /** Adds a direct HTTPS URL. Nothing is fetched; the format is checked when bytes arrive. */
    fun addUrl(input: String): LlmResult<ModelEntry> = mutate {
        val url = when (val r = SafeUrl.parse(input.trim())) {
            is LlmResult.Ok -> r.value
            is LlmResult.Err -> return@mutate r
        }
        val last = url.lastPathSegment
        val format = last?.let { ModelFormat.fromFileName(it) }
        if (format == null && last != null && OTHER_MODEL_EXTENSIONS.any { last.lowercase().endsWith(it) }) return@mutate err(FailureKind.UNSUPPORTED_FORMAT)
        val s = url.toUrlString()
        if (entries().any { it.source.kind == SourceKind.URL && it.source.url == s }) return@mutate err(FailureKind.ALREADY_PRESENT)
        val name = last?.let { DisplayNames.fromFileName(it) }?.takeIf { it != "model" } ?: url.host
        val e = newEntry(
            id = newId("url", name),
            name = name,
            source = ModelSource(SourceKind.URL, url = s),
            size = null,
            sha = null,
            pinned = false,
        ).copy(format = format ?: ModelFormat.LITERTLM)
        put(e)
        ok(e)
    }

    // -------------------------------------------------------------------------------- delete

    /** Deletes the entry, its file, any partial download and its engine cache. */
    fun delete(id: String): LlmResult<Unit> = mutate {
        val e = entries().firstOrNull { it.id == id } ?: return@mutate err(FailureKind.UNKNOWN_MODEL)
        if (_job.value?.modelId == id) return@mutate err(FailureKind.BUSY_WITH_ANOTHER_JOB)
        removeFiles(e)
        val rest = entries().filter { it.id != id }
        _snapshot.value = StoreSnapshot(rest, _snapshot.value.activeId?.takeIf { it != id })
        ok(Unit)
    }

    private fun removeFiles(e: ModelEntry) {
        layout.modelFile(e.id, e.format).delete()
        layout.partFile(e.id).delete()
        layout.cacheDir(e.id).deleteRecursively()
    }

    // -------------------------------------------------------------------------------- active

    fun setActive(id: String?): LlmResult<Unit> = mutate {
        if (id != null) {
            val e = entries().firstOrNull { it.id == id } ?: return@mutate err(FailureKind.UNKNOWN_MODEL)
            if (!e.installed) return@mutate err(FailureKind.INVALID_STATE)
        }
        _snapshot.value = _snapshot.value.copy(activeId = id)
        ok(Unit)
    }

    /**
     * What the engine needs to load an installed model. Re-derives the file's facts first if the
     * file changed since they were derived.
     */
    fun modelFile(id: String): LlmResult<ModelFile> = mutate {
        val e0 = entries().firstOrNull { it.id == id } ?: return@mutate err(FailureKind.UNKNOWN_MODEL)
        if (!e0.installed) return@mutate err(FailureKind.MODEL_NOT_INSTALLED)
        val f = layout.modelFile(id, e0.format)
        if (!f.isFile) return@mutate err(FailureKind.MODEL_FILE_MISSING)
        val e = refreshFacts(e0, f)
        if (e != e0) put(e)
        ok(ModelFile(id, f.path, e.format, e.memoryEstimateBytes, e.reasoning))
    }

    fun advice(e: ModelEntry, deviceTotalBytes: Long?): Advice {
        val estimate = e.memoryEstimateBytes ?: e.sizeBytes?.let { MemoryAdvisor.heuristicEstimate(it) }
        var fit = MemoryAdvisor.fit(estimate, deviceTotalBytes)
        // Devices report less than their nominal RAM (an "8 GB" phone shows about 7.4 GB).
        val below = e.minDeviceRamBytes != null && deviceTotalBytes != null && deviceTotalBytes < e.minDeviceRamBytes * 0.85
        if (below && fit == MemoryFit.COMFORTABLE) fit = MemoryFit.TIGHT
        return Advice(fit, estimate, e.memoryEstimateBytes == null, below)
    }

    fun storage(): StorageInfo {
        var models = 0L
        var parts = 0L
        layout.models.listFiles()?.forEach { f -> if (f.name.endsWith(".part")) parts += f.length() else models += f.length() }
        val caches = layout.caches.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        return StorageInfo(models, parts, caches, freeSpace(layout.models))
    }

    // ----------------------------------------------------------------------------- download

    /**
     * Downloads (or resumes) [id]. Blocking; call once per user action from the download service.
     * [stopReason] is polled: null = keep going; CANCELLED = the user cancelled (the partial is
     * deleted); anything else (NETWORK_LOST, METERED_NETWORK, TIME_LIMIT) stops and keeps the
     * partial for a later resume.
     */
    fun runDownload(id: String, downloader: RangeDownloader, stopReason: () -> FailureKind?): LlmResult<ModelEntry> {
        val e = synchronized(lock) {
            val e0 = entries().firstOrNull { it.id == id } ?: return err(FailureKind.UNKNOWN_MODEL)
            if (_job.value != null) return err(FailureKind.BUSY_WITH_ANOTHER_JOB)
            if (e0.state !in setOf(InstallState.NOT_DOWNLOADED, InstallState.PARTIAL, InstallState.FAILED)) return err(FailureKind.INVALID_STATE)
            if (e0.source.url == null) return err(FailureKind.INVALID_STATE)
            val started = e0.copy(state = InstallState.DOWNLOADING, lastFailure = null)
            put(started)
            persist()
            _job.value = JobProgress(id, JobKind.DOWNLOAD, JobPhase.CONNECTING, layout.partFile(id).takeIf { it.isFile }?.length() ?: 0, e0.sizeBytes)
            started
        }
        try {
            val url = SafeUrl.parse(e.source.url!!).getOrNull() ?: return finishFailed(e, LlmFailure(FailureKind.INVALID_ADDRESS), keepPart = false)
            val req = RangeDownloader.Request(
                url = url,
                part = layout.partFile(id),
                expectedSize = e.sizeBytes,
                maxBytes = Hub.MAX_FILE_BYTES,
                format = e.format,
                validator = e.resumeValidator,
                hubSemantics = e.source.kind == SourceKind.HUB || e.source.kind == SourceKind.BUILT_IN,
            )
            val listener = object : RangeDownloader.Listener {
                override fun onProgress(p: RangeDownloader.Progress) {
                    _job.value = JobProgress(id, JobKind.DOWNLOAD, JobPhase.TRANSFERRING, p.bytes, p.total ?: e.sizeBytes)
                }
                override fun onValidator(validator: String?) {
                    synchronized(lock) { entries().firstOrNull { it.id == id }?.let { put(it.copy(resumeValidator = validator)) }; persist() }
                }
            }
            return when (val r = downloader.download(req, { stopReason() != null }, listener)) {
                is RangeDownloader.Either.Good -> {
                    // All bytes are here: losing the network (or it turning metered) no longer matters.
                    val localStop = { stopReason()?.takeUnless { it in NETWORK_STOPS } }
                    val reason = localStop()
                    if (reason != null) finishStopped(e, reason)
                    else verifyAndInstall(e, r.done.bytes, JobKind.DOWNLOAD, localStop)
                }
                is RangeDownloader.Either.Bad -> {
                    val f = r.failed.failure
                    if (f.kind == FailureKind.CANCELLED) finishStopped(e, stopReason() ?: FailureKind.CANCELLED)
                    else finishFailed(e, f, r.failed.partialKept && f.kind in RESUMABLE)
                }
            }
        } catch (t: Throwable) {
            // Never leave an entry in DOWNLOADING with nobody working on it.
            return finishFailed(e, LlmFailure(FailureKind.IO_ERROR), keepPart = true)
        } finally {
            _job.value = null
        }
    }

    private fun finishStopped(e: ModelEntry, reason: FailureKind): LlmResult<ModelEntry> =
        if (reason == FailureKind.CANCELLED) {
            synchronized(lock) {
                layout.partFile(e.id).delete()
                current(e.id)?.let { put(it.copy(state = InstallState.NOT_DOWNLOADED, downloadedBytes = 0, resumeValidator = null, lastFailure = null)) }
                persist()
            }
            err(FailureKind.CANCELLED)
        } else finishFailed(e, LlmFailure(reason), keepPart = true)

    private fun finishFailed(e: ModelEntry, f: LlmFailure, keepPart: Boolean): LlmResult<ModelEntry> = synchronized(lock) {
        val part = layout.partFile(e.id)
        val kept = keepPart && part.isFile && part.length() > 0
        if (!kept) part.delete()
        current(e.id)?.let {
            put(
                it.copy(
                    state = if (kept) InstallState.PARTIAL else InstallState.FAILED,
                    downloadedBytes = if (kept) part.length() else 0,
                    resumeValidator = if (kept) it.resumeValidator else null,
                    lastFailure = f.kind,
                ),
            )
        }
        persist()
        err(f)
    }

    private fun current(id: String) = entries().firstOrNull { it.id == id }

    /**
     * The file is complete in its ".part": check the format, hash it, compare with the expected
     * checksum, then move it into place. Any mismatch deletes it.
     */
    private fun verifyAndInstall(e: ModelEntry, bytes: Long, kind: JobKind, stopReason: () -> FailureKind?): LlmResult<ModelEntry> {
        val part = layout.partFile(e.id)
        synchronized(lock) { current(e.id)?.let { put(it.copy(state = InstallState.VERIFYING, downloadedBytes = bytes)) }; persist() }
        _job.value = JobProgress(e.id, kind, JobPhase.VERIFYING, 0, bytes)
        if (ModelFormat.sniff(part) != e.format) return finishFailed(e, LlmFailure(FailureKind.UNSUPPORTED_FORMAT), keepPart = false)
        if (e.sizeBytes != null && part.length() != e.sizeBytes) return finishFailed(e, LlmFailure(FailureKind.SIZE_MISMATCH), keepPart = false)
        val sha = try {
            Checksums.sha256(part, { stopReason() != null }) { done -> _job.value = JobProgress(e.id, kind, JobPhase.VERIFYING, done, bytes) }
        } catch (ex: IOException) {
            return finishFailed(e, LlmFailure(FailureKind.IO_ERROR), keepPart = false)
        } ?: return when (val reason = stopReason()) {
            // Stopped while hashing: the bytes are all there, a later resume re-verifies.
            null, FailureKind.CANCELLED -> finishStopped(e, FailureKind.CANCELLED)
            else -> finishFailed(e, LlmFailure(reason), keepPart = true)
        }
        if (e.expectedSha256 != null && sha != e.expectedSha256) {
            return finishFailed(e, LlmFailure(FailureKind.CHECKSUM_MISMATCH), keepPart = false)
        }
        return synchronized(lock) {
            val target = layout.modelFile(e.id, e.format)
            target.delete()
            if (!part.renameTo(target)) return finishFailed(e, LlmFailure(FailureKind.IO_ERROR), keepPart = false)
            val verification = when {
                e.expectedSha256 == null -> Verification.NOT_VERIFIED
                e.checksumPinned -> Verification.PINNED
                else -> Verification.HUB_CHECKSUM_MATCHED
            }
            val base = (current(e.id) ?: e).copy(
                state = InstallState.INSTALLED,
                sizeBytes = target.length(),
                downloadedBytes = target.length(),
                verification = verification,
                actualSha256 = sha,
                resumeValidator = null,
                lastFailure = null,
                reasoningStamp = null,
            )
            val installed = refreshFacts(base, target)
            put(installed)
            persist()
            ok(installed)
        }
    }

    // ------------------------------------------------------------------------------- import

    /**
     * Copies a file the user picked into the store. [open] opens the picked content (a
     * content:// stream on Android); the bytes are checked for the format first, then hashed. A
     * picked file cannot be verified: it is recorded as NOT_VERIFIED. On any failure (or cancel)
     * the entry and the partial copy are removed.
     */
    fun importFile(displayName: String, declaredSize: Long?, open: () -> InputStream, cancelled: () -> Boolean): LlmResult<ModelEntry> {
        val name = DisplayNames.fromFileName(displayName)
        val format = ModelFormat.fromFileName(displayName)
        if (format == null && OTHER_MODEL_EXTENSIONS.any { displayName.lowercase().endsWith(it) }) return err(FailureKind.UNSUPPORTED_FORMAT)
        val e = synchronized(lock) {
            if (_job.value != null) return err(FailureKind.BUSY_WITH_ANOTHER_JOB)
            val e0 = newEntry(newId("file", name), name, ModelSource(SourceKind.LOCAL_FILE), declaredSize?.takeIf { it > 0 }, null, false)
                .copy(format = format ?: ModelFormat.LITERTLM, state = InstallState.IMPORTING)
            put(e0)
            persist()
            _job.value = JobProgress(e0.id, JobKind.IMPORT, JobPhase.TRANSFERRING, 0, e0.sizeBytes)
            e0
        }
        try {
            if (declaredSize != null && declaredSize > Hub.MAX_FILE_BYTES) return abortImport(e, FailureKind.TOO_LARGE)
            if (declaredSize != null) {
                val free = freeSpace(layout.models)
                if (free < declaredSize + reserveBytes) return abortImport(e, LlmFailure(FailureKind.NO_SPACE, neededBytes = declaredSize + reserveBytes, freeBytes = free))
            }
            val part = layout.partFile(e.id)
            val copied = copyIn(open, part, e.format, cancelled) { n -> _job.value = JobProgress(e.id, JobKind.IMPORT, JobPhase.TRANSFERRING, n, e.sizeBytes) }
            if (copied is LlmResult.Err) return abortImport(e, copied.failure)
            val bytes = (copied as LlmResult.Ok).value
            synchronized(lock) { current(e.id)?.let { put(it.copy(sizeBytes = bytes)) } }
            val r = verifyAndInstall(e.copy(sizeBytes = bytes), bytes, JobKind.IMPORT) { if (cancelled()) FailureKind.CANCELLED else null }
            if (r is LlmResult.Err) removeEntry(e.id)
            return r
        } catch (t: Throwable) {
            return abortImport(e, FailureKind.IO_ERROR)
        } finally {
            _job.value = null
        }
    }

    private fun copyIn(open: () -> InputStream, part: File, format: ModelFormat, cancelled: () -> Boolean, progress: (Long) -> Unit): LlmResult<Long> {
        val input = try {
            open()
        } catch (e: Exception) {
            return err(FailureKind.IMPORT_UNREADABLE)
        }
        part.parentFile?.mkdirs()
        var total = 0L
        var lastReport = 0L
        input.use { inp ->
            FileOutputStream(part).use { out ->
                val buf = ByteArray(RangeDownloader.BUFFER)
                val head = ByteArray(16)
                var headLen = 0
                while (true) {
                    if (cancelled()) return err(FailureKind.CANCELLED)
                    val n = try {
                        inp.read(buf)
                    } catch (e: IOException) {
                        return err(FailureKind.IMPORT_UNREADABLE)
                    }
                    if (n < 0) break
                    if (n == 0) continue
                    if (headLen < format.magicLength) {
                        val take = minOf(n, head.size - headLen)
                        System.arraycopy(buf, 0, head, headLen, take)
                        headLen += take
                        if (headLen >= format.magicLength && !format.matchesHeader(head, headLen)) return err(FailureKind.UNSUPPORTED_FORMAT)
                    }
                    if (total + n > Hub.MAX_FILE_BYTES) return err(FailureKind.TOO_LARGE)
                    try {
                        out.write(buf, 0, n)
                    } catch (e: IOException) {
                        val free = freeSpace(part)
                        return err(LlmFailure(if (free < reserveBytes) FailureKind.NO_SPACE else FailureKind.IO_ERROR, freeBytes = free))
                    }
                    total += n
                    if (total - lastReport >= RangeDownloader.REPORT_INTERVAL) { lastReport = total; progress(total) }
                    if (total % SPACE_CHECK_INTERVAL < n && freeSpace(part) < reserveBytes) return err(FailureKind.NO_SPACE)
                }
                try {
                    out.flush()
                    out.fd.sync()
                } catch (e: IOException) {
                    return err(FailureKind.IO_ERROR)
                }
            }
        }
        if (total < format.magicLength) return err(FailureKind.UNSUPPORTED_FORMAT)
        progress(total)
        return ok(total)
    }

    private fun abortImport(e: ModelEntry, kind: FailureKind) = abortImport(e, LlmFailure(kind))

    private fun abortImport(e: ModelEntry, f: LlmFailure): LlmResult<ModelEntry> {
        removeEntry(e.id)
        return err(f)
    }

    private fun removeEntry(id: String) = synchronized(lock) {
        current(id)?.let { removeFiles(it) }
        layout.partFile(id).delete()
        _snapshot.value = StoreSnapshot(entries().filter { it.id != id }, _snapshot.value.activeId?.takeIf { it != id })
        persist()
    }

    // ------------------------------------------------------------------------------ helpers

    private fun entries() = _snapshot.value.entries

    private fun put(e: ModelEntry) {
        val list = entries()
        val i = list.indexOfFirst { it.id == e.id }
        _snapshot.value = _snapshot.value.copy(entries = if (i < 0) list + e else list.toMutableList().also { it[i] = e })
    }

    private inline fun <T> mutate(block: () -> LlmResult<T>): LlmResult<T> = synchronized(lock) {
        check(opened) { "open() first" }
        val r = block()
        if (r is LlmResult.Ok) persist()
        r
    }

    private fun newEntry(id: String, name: String, source: ModelSource, size: Long?, sha: String?, pinned: Boolean) = ModelEntry(
        id = id,
        name = DisplayNames.clean(name),
        source = source,
        format = ModelFormat.LITERTLM,
        sizeBytes = size,
        expectedSha256 = sha,
        checksumPinned = pinned,
        vision = null,
        maxContextTokens = null,
        memoryEstimateBytes = null,
        minDeviceRamBytes = null,
        reasoning = ReasoningCapability.NONE,
        reasoningStamp = null,
        state = InstallState.NOT_DOWNLOADED,
        downloadedBytes = 0,
        verification = Verification.NOT_VERIFIED,
        actualSha256 = null,
        resumeValidator = null,
        lastFailure = null,
        addedAtMillis = clock(),
    )

    private fun newId(prefix: String, hint: String): String {
        val slug = hint.lowercase().map { if (it in 'a'..'z' || it in '0'..'9') it else '-' }.joinToString("")
            .split('-').filter { it.isNotEmpty() }.joinToString("-").take(28).trimEnd('-')
        while (true) {
            val suffix = java.lang.Long.toHexString(random()).padStart(16, '0').take(6)
            val id = listOf(prefix, slug, suffix).filter { it.isNotEmpty() }.joinToString("-")
            if (ModelIds.isValid(id) && entries().none { it.id == id }) return id
        }
    }

    /** Atomic write: a temporary file, synced, renamed over the catalog. Caller holds [lock]. */
    private fun persist() {
        val s = _snapshot.value
        val tmp = File(layout.root, "catalog.json.tmp")
        try {
            layout.root.mkdirs()
            FileOutputStream(tmp).use { out ->
                out.write(CatalogCodec.encode(s.entries, s.activeId).toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(layout.catalog)) {
                layout.catalog.delete()
                tmp.renameTo(layout.catalog)
            }
        } catch (e: IOException) {
            tmp.delete()
        }
    }

    companion object {
        /** Failures after which a kept partial is worth resuming. */
        /** Stop reasons that only matter while bytes are still coming over the network. */
        private val NETWORK_STOPS = setOf(FailureKind.NETWORK_LOST, FailureKind.METERED_NETWORK, FailureKind.NO_NETWORK)

        val RESUMABLE = setOf(
            FailureKind.NETWORK_LOST, FailureKind.TIMEOUT, FailureKind.NO_NETWORK, FailureKind.SERVER_ERROR,
            FailureKind.NO_SPACE, FailureKind.TIME_LIMIT, FailureKind.METERED_NETWORK, FailureKind.IO_ERROR,
            FailureKind.BACKGROUND_START_BLOCKED, FailureKind.INTERRUPTED,
        )

        /** Model formats no engine here runs: refused by name before any byte is fetched. */
        val OTHER_MODEL_EXTENSIONS = listOf(".gguf", ".safetensors", ".bin", ".pt", ".pth", ".onnx", ".tflite", ".task", ".mlmodel", ".zip", ".tar", ".gz")

        private const val SPACE_CHECK_INTERVAL = 64L shl 20
    }
}

/** What the store reads from a model file itself. */
object FileFacts {
    /** The file's image patching (Gemma 4 family only), or null. */
    fun visionPatching(file: File): LiteRtLmContainer.VisionPatching? =
        (LiteRtLmContainer.read(file) as? LiteRtLmContainer.Result.Ok)?.metadata?.vision

    /** Reasoning controls from the template embedded in [file]; null if it could not be read. */
    fun reasoning(file: File): ReasoningCapability? = when (val r = LiteRtLmContainer.read(file)) {
        is LiteRtLmContainer.Result.Ok -> TemplateInspector.inspect(
            r.metadata.chatTemplate,
            CapabilitySource.FILE_TEMPLATE,
            r.metadata.channels.map { TemplateInspector.DeclaredChannel(it.name, it.reasoning) },
        ).capability.let { c ->
            // No Jinja template (legacy affixes only): the engine renders fixed text, no controls.
            if (r.metadata.chatTemplate == null) c.copy(source = CapabilitySource.FILE_TEMPLATE) else c
        }
        // A container without LLM metadata: no template, so no controls (still from the file).
        is LiteRtLmContainer.Result.NoMetadata -> ReasoningCapability.NONE.copy(source = CapabilitySource.FILE_TEMPLATE)
        else -> null
    }
}
