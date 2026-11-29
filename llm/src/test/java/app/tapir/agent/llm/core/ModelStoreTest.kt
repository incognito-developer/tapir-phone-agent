package app.tapir.agent.llm.core

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The store's state machine: add, partial, verify, activate, delete, storage accounting, repair. */
class ModelStoreTest {
    private val root: File = tempDir("llm-store")
    private var free = Long.MAX_VALUE / 4
    private var ids = 0L

    @AfterTest fun cleanup() { root.deleteRecursively() }

    private fun store() = ModelStore(StorageLayout(root), clock = { 1000 }, freeSpace = { free }, random = { ++ids }, reserveBytes = 0).also { it.open() }

    private fun downloader(server: RangeServer) =
        RangeDownloader(SafeHttp(FakeTransport { _, h -> server.respond(h) }, FakeResolver()), freeSpace = { free }, sleeper = {}, reserveBytes = 0)

    private fun <T> ok(r: LlmResult<T>): T = assertIs<LlmResult.Ok<T>>(r).value
    private fun kind(r: LlmResult<*>) = (r as? LlmResult.Err)?.failure?.kind

    private fun listing(data: ByteArray, sha: String? = Checksums.sha256(data), path: String = "m.litertlm") = HubListing(
        HubRepoId("o", "n"), "a".repeat(40), false,
        listOf(HubFile(path, data.size.toLong(), sha, ModelFormat.LITERTLM, FileHint.GENERAL)), 0,
    )

    @Test
    fun builtInsAreAddedOnceWithTheirPins() {
        val s = store()
        val e = ok(s.addBuiltIn("gemma-4-e2b"))
        assertEquals(InstallState.NOT_DOWNLOADED, e.state)
        assertEquals(BuiltInModels.E2B.sha256, e.expectedSha256)
        assertTrue(e.checksumPinned)
        assertEquals("https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/6e5c4f1e395deb959c494953478fa5cec4b8008f/gemma-4-E2B-it.litertlm", e.source.url)
        assertEquals(FailureKind.ALREADY_PRESENT, kind(s.addBuiltIn("gemma-4-e2b")))
        assertEquals(FailureKind.UNKNOWN_MODEL, kind(s.addBuiltIn("nope")))
        assertEquals(ReasoningSupport.SWITCHABLE, e.reasoning.support)
    }

    @Test
    fun hubDownloadVerifiesAgainstTheHubChecksum() {
        val data = fakeModelBytes(400_000)
        val s = store()
        val e = ok(s.addHubFile(listing(data), listing(data).files[0], null))
        assertTrue(e.id.startsWith("hf-n-"))
        assertEquals(InstallState.NOT_DOWNLOADED, e.state)
        val installed = ok(s.runDownload(e.id, downloader(RangeServer(data))) { null })
        assertEquals(InstallState.INSTALLED, installed.state)
        assertEquals(Verification.HUB_CHECKSUM_MATCHED, installed.verification) // integrity, not trust
        assertTrue(installed.userSupplied)
        assertEquals(Checksums.sha256(data), installed.actualSha256)
        assertTrue(StorageLayout(root).modelFile(e.id, ModelFormat.LITERTLM).isFile)
        assertFalse(StorageLayout(root).partFile(e.id).exists())
        assertNull(s.job.value)
        // Not a real container: the file's template could not be read -> no reasoning options.
        assertEquals(ReasoningSupport.NONE, installed.reasoning.support)
    }

    @Test
    fun checksumMismatchDeletesTheFile() {
        val data = fakeModelBytes(100_000)
        val s = store()
        val l = listing(data, sha = "f".repeat(64))
        val e = ok(s.addHubFile(l, l.files[0], null))
        assertEquals(FailureKind.CHECKSUM_MISMATCH, kind(s.runDownload(e.id, downloader(RangeServer(data))) { null }))
        val after = s.snapshot.value.entry(e.id)!!
        assertEquals(InstallState.FAILED, after.state)
        assertEquals(FailureKind.CHECKSUM_MISMATCH, after.lastFailure)
        assertFalse(StorageLayout(root).partFile(e.id).exists())
        assertFalse(StorageLayout(root).modelFile(e.id, ModelFormat.LITERTLM).exists())
    }

    @Test
    fun networkLossKeepsAResumablePartialThatResumesLater() {
        val data = fakeModelBytes(2_000_000)
        val s = store()
        val e = ok(s.addHubFile(listing(data), listing(data).files[0], null))
        // The network gate reports a loss half-way.
        val server = RangeServer(data)
        var reads = 0
        val r = s.runDownload(e.id, downloader(server)) { if (++reads > 4) FailureKind.NETWORK_LOST else null }
        assertEquals(FailureKind.NETWORK_LOST, kind(r))
        val partial = s.snapshot.value.entry(e.id)!!
        assertEquals(InstallState.PARTIAL, partial.state)
        assertTrue(partial.downloadedBytes in 1 until data.size)
        assertEquals("\"v1\"", partial.resumeValidator)
        // Resume: only the rest is requested.
        val t = FakeTransport { _, h -> server.respond(h) }
        val d = RangeDownloader(SafeHttp(t, FakeResolver()), freeSpace = { free }, sleeper = {}, reserveBytes = 0)
        assertEquals(InstallState.INSTALLED, ok(s.runDownload(e.id, d) { null }).state)
        assertEquals("bytes=${partial.downloadedBytes}-", t.requests.single().second["Range"])
        assertEquals("\"v1\"", t.requests.single().second["If-Range"])
    }

    @Test
    fun cancelDiscardsThePartial() {
        val data = fakeModelBytes(2_000_000)
        val s = store()
        val e = ok(s.addUrl("https://cdn.example.net/models/tiny.litertlm"))
        var reads = 0
        assertEquals(FailureKind.CANCELLED, kind(s.runDownload(e.id, downloader(RangeServer(data))) { if (++reads > 3) FailureKind.CANCELLED else null }))
        val after = s.snapshot.value.entry(e.id)!!
        assertEquals(InstallState.NOT_DOWNLOADED, after.state)
        assertFalse(StorageLayout(root).partFile(e.id).exists())
    }

    @Test
    fun directUrlsAreNeverVerified() {
        val data = fakeModelBytes(50_000)
        val s = store()
        val e = ok(s.addUrl("https://cdn.example.net/x/My%20Model.litertlm?token=secret"))
        assertEquals("My Model", e.name)
        assertEquals("cdn.example.net", e.source.displayLocation)
        assertFalse(e.toString().contains("secret"))
        assertFalse(e.source.toString().contains("secret"))
        val installed = ok(s.runDownload(e.id, downloader(RangeServer(data))) { null })
        assertEquals(Verification.NOT_VERIFIED, installed.verification)
        assertEquals(data.size.toLong(), installed.sizeBytes)
        assertEquals(FailureKind.UNSUPPORTED_FORMAT, kind(s.addUrl("https://cdn.example.net/m.gguf")))
        assertEquals(FailureKind.INSECURE_URL, kind(s.addUrl("http://cdn.example.net/m.litertlm")))
        assertEquals(FailureKind.PRIVATE_ADDRESS, kind(s.addUrl("https://192.168.0.2/m.litertlm")))
        assertEquals(FailureKind.ALREADY_PRESENT, kind(s.addUrl("https://cdn.example.net/x/My%20Model.litertlm?token=secret")))
    }

    @Test
    fun wrongContentFailsAndLeavesNothing() {
        val s = store()
        val e = ok(s.addUrl("https://cdn.example.net/m.litertlm"))
        assertEquals(FailureKind.UNSUPPORTED_FORMAT, kind(s.runDownload(e.id, downloader(RangeServer("<html>".toByteArray() + ByteArray(5000)))) { null }))
        assertEquals(InstallState.FAILED, s.snapshot.value.entry(e.id)!!.state)
        assertFalse(StorageLayout(root).partFile(e.id).exists())
        // Not found / gated are terminal too.
        val g = ok(s.addBuiltIn("gemma-4-e4b"))
        assertEquals(FailureKind.GATED, kind(s.runDownload(g.id, downloader(RangeServer(ByteArray(0), status = 401, errorCode = "GatedRepo"))) { null }))
        assertEquals(InstallState.FAILED, s.snapshot.value.entry(g.id)!!.state)
    }

    @Test
    fun noSpaceBeforeStarting() {
        val data = fakeModelBytes(100_000)
        val s = store()
        val l = listing(data)
        val e = ok(s.addHubFile(l, l.files[0], null))
        free = 10
        val f = (s.runDownload(e.id, downloader(RangeServer(data))) { null } as LlmResult.Err).failure
        assertEquals(FailureKind.NO_SPACE, f.kind)
        assertEquals(10L, f.freeBytes)
        assertEquals(InstallState.FAILED, s.snapshot.value.entry(e.id)!!.state) // nothing to resume
    }

    @Test
    fun oneJobAtATimeAndStateGuards() {
        val data = fakeModelBytes(10_000)
        val s = store()
        val a = ok(s.addUrl("https://cdn.example.net/a.litertlm"))
        val b = ok(s.addUrl("https://cdn.example.net/b.litertlm"))
        var inner: LlmResult<ModelEntry>? = null
        var deleteDuring: LlmResult<Unit>? = null
        s.runDownload(a.id, downloader(RangeServer(data))) {
            if (inner == null) {
                inner = s.runDownload(b.id, downloader(RangeServer(data))) { null }
                deleteDuring = s.delete(a.id)
            }
            null
        }
        assertEquals(FailureKind.BUSY_WITH_ANOTHER_JOB, kind(inner!!))
        assertEquals(FailureKind.BUSY_WITH_ANOTHER_JOB, kind(deleteDuring!!))
        assertEquals(FailureKind.INVALID_STATE, kind(s.runDownload(a.id, downloader(RangeServer(data))) { null })) // already installed
        assertEquals(FailureKind.INVALID_STATE, kind(s.setActive(b.id))) // not installed
        assertEquals(FailureKind.MODEL_NOT_INSTALLED, kind(s.modelFile(b.id)))
    }

    @Test
    fun activateDeleteAndStorageAccounting() {
        val data = fakeModelBytes(300_000)
        val s = store()
        val e = ok(s.addUrl("https://cdn.example.net/a.litertlm"))
        ok(s.runDownload(e.id, downloader(RangeServer(data))) { null })
        ok(s.setActive(e.id))
        assertEquals(e.id, s.snapshot.value.activeId)
        val mf = ok(s.modelFile(e.id))
        assertEquals(StorageLayout(root).modelFile(e.id, ModelFormat.LITERTLM).path, mf.path)
        // An engine cache and a partial of another entry count too.
        val cache = StorageLayout(root).cacheDir(e.id).also { it.mkdirs() }
        File(cache, "kernels.bin").writeBytes(ByteArray(1234))
        val p = ok(s.addUrl("https://cdn.example.net/b.litertlm"))
        var n = 0
        s.runDownload(p.id, downloader(RangeServer(fakeModelBytes(2_000_000)))) { if (++n > 3) FailureKind.NETWORK_LOST else null }
        val partBytes = StorageLayout(root).partFile(p.id).length()
        assertTrue(partBytes > 0)
        val st = s.storage()
        assertEquals(data.size.toLong(), st.modelBytes)
        assertEquals(partBytes, st.partialBytes)
        assertEquals(1234L, st.cacheBytes)
        assertEquals(data.size + partBytes + 1234, st.usedBytes)
        // Delete removes file, cache, entry and the active mark; deleting the partial cleans it too.
        ok(s.delete(e.id))
        ok(s.delete(p.id))
        assertNull(s.snapshot.value.activeId)
        assertEquals(StorageInfo(0, 0, 0, free), s.storage())
        assertTrue(s.snapshot.value.entries.isEmpty())
        assertEquals(FailureKind.UNKNOWN_MODEL, kind(s.delete(e.id)))
    }

    @Test
    fun catalogPersistsAndIsRepairedAfterProcessDeath() {
        val data = fakeModelBytes(1_000_000)
        val s1 = store()
        val inst = ok(s1.addUrl("https://cdn.example.net/a.litertlm"))
        ok(s1.runDownload(inst.id, downloader(RangeServer(data))) { null })
        ok(s1.setActive(inst.id))
        val part = ok(s1.addUrl("https://cdn.example.net/b.litertlm"))
        val gone = ok(s1.addUrl("https://cdn.example.net/c.litertlm"))
        ok(s1.runDownload(gone.id, downloader(RangeServer(data))) { null })
        // Simulate death mid-download: a partial on disk and the catalog saying DOWNLOADING.
        val layout = StorageLayout(root)
        layout.partFile(part.id).writeBytes(data.copyOfRange(0, 1000))
        val text = layout.catalog.readText().replace(
            Regex("(\"id\":\"${part.id}\".*?\"state\":\")NOT_DOWNLOADED"), "$1DOWNLOADING",
        )
        layout.catalog.writeText(text)
        layout.modelFile(gone.id, ModelFormat.LITERTLM).delete() // file vanished
        File(layout.models, "stray.part").writeText("x")         // orphan
        File(layout.caches, "unknown-id").mkdirs()                // orphan cache
        File(root, "catalog.json.tmp").writeText("half")         // interrupted write

        val s2 = store()
        val snap = s2.snapshot.value
        assertEquals(inst.id, snap.activeId)
        assertEquals(InstallState.INSTALLED, snap.entry(inst.id)!!.state)
        assertEquals(InstallState.PARTIAL, snap.entry(part.id)!!.state)
        assertEquals(1000L, snap.entry(part.id)!!.downloadedBytes)
        assertEquals(FailureKind.INTERRUPTED, snap.entry(part.id)!!.lastFailure)
        assertEquals(InstallState.NOT_DOWNLOADED, snap.entry(gone.id)!!.state)
        assertEquals(FailureKind.MODEL_FILE_MISSING, snap.entry(gone.id)!!.lastFailure)
        assertFalse(File(layout.models, "stray.part").exists())
        assertFalse(File(layout.caches, "unknown-id").exists())
        assertFalse(File(root, "catalog.json.tmp").exists())
    }

    @Test
    fun unreadableCatalogIsSetAsideAndFilesAreKept() {
        val s1 = store()
        val e = ok(s1.addUrl("https://cdn.example.net/a.litertlm"))
        ok(s1.runDownload(e.id, downloader(RangeServer(fakeModelBytes(1000)))) { null })
        val layout = StorageLayout(root)
        layout.catalog.writeText("{ broken")
        val s2 = store()
        assertTrue(s2.catalogWasCorrupt)
        assertTrue(s2.snapshot.value.entries.isEmpty())
        // The model file is not deleted as an "orphan" when the catalog could not be read.
        assertTrue(layout.modelFile(e.id, ModelFormat.LITERTLM).isFile)
        assertTrue(root.listFiles()!!.any { it.name.startsWith("catalog.unreadable-") })
    }

    @Test
    fun aChangedFileLosesItsVerificationAndIsReinspected() {
        val data = fakeModelBytes(5000)
        val s = store()
        val l = listing(data)
        val e = ok(s.addHubFile(l, l.files[0], null))
        assertEquals(Verification.HUB_CHECKSUM_MATCHED, ok(s.runDownload(e.id, downloader(RangeServer(data))) { null }).verification)
        val f = StorageLayout(root).modelFile(e.id, ModelFormat.LITERTLM)
        f.writeBytes(data + ByteArray(10))
        f.setLastModified(f.lastModified() + 5000)
        ok(s.modelFile(e.id))
        val after = s.snapshot.value.entry(e.id)!!
        assertEquals(Verification.NOT_VERIFIED, after.verification)
        assertNull(after.actualSha256)
    }

    @Test
    fun importCopiesChecksAndCleansUp() {
        val data = fakeModelBytes(300_000)
        val s = store()
        val e = ok(s.importFile("../../evil/My Model.litertlm", data.size.toLong(), { ByteArrayInputStream(data) }) { false })
        assertEquals("My Model", e.name)
        assertTrue(e.id.startsWith("file-my-model-"))
        assertEquals(InstallState.INSTALLED, e.state)
        assertEquals(Verification.NOT_VERIFIED, e.verification)
        assertEquals(SourceKind.LOCAL_FILE, e.source.kind)
        assertTrue(StorageLayout(root).modelFile(e.id, ModelFormat.LITERTLM).isFile)
        // Not a model: refused, nothing kept.
        assertEquals(FailureKind.UNSUPPORTED_FORMAT, kind(s.importFile("x.litertlm", null, { ByteArrayInputStream("PK\u0003\u0004zip".toByteArray() + ByteArray(100)) }) { false }))
        assertEquals(FailureKind.UNSUPPORTED_FORMAT, kind(s.importFile("x.gguf", null, { ByteArrayInputStream(data) }) { false }))
        // Unreadable stream, mid-way failure, cancel, no space: entry and partial removed.
        assertEquals(FailureKind.IMPORT_UNREADABLE, kind(s.importFile("a.litertlm", null, { throw SecurityException() }) { false }))
        val failing = object : InputStream() {
            var n = 0
            override fun read(): Int = if (n++ < 20) 'L'.code else throw IOException("gone")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (n == 0) { "LITERTLM".toByteArray().copyInto(b, off); n = 8; return 8 }
                throw IOException("gone")
            }
        }
        assertEquals(FailureKind.IMPORT_UNREADABLE, kind(s.importFile("b.litertlm", null, { failing }) { false }))
        var polls = 0
        assertEquals(FailureKind.CANCELLED, kind(s.importFile("c.litertlm", null, { ByteArrayInputStream(fakeModelBytes(3_000_000)) }) { ++polls > 2 }))
        free = 100
        assertEquals(FailureKind.NO_SPACE, kind(s.importFile("d.litertlm", 1_000_000, { ByteArrayInputStream(data) }) { false }))
        assertEquals(listOf(e.id), s.snapshot.value.entries.map { it.id })
        assertEquals(listOf(StorageLayout(root).modelFile(e.id, ModelFormat.LITERTLM).name), StorageLayout(root).models.list()!!.toList())
    }

    @Test
    fun memoryAdviceForTheTestPhone() {
        val s = store()
        val e2b = ok(s.addBuiltIn("gemma-4-e2b"))
        val e4b = ok(s.addBuiltIn("gemma-4-e4b"))
        val s22 = 7_400_000_000L // Galaxy S22 (8 GB) as Android reports it
        val a2 = s.advice(e2b, s22)
        assertEquals(MemoryFit.COMFORTABLE, a2.fit)
        assertFalse(a2.belowPublisherMinimum)
        val a4 = s.advice(e4b, s22)
        assertEquals(MemoryFit.TIGHT, a4.fit)
        assertTrue(a4.belowPublisherMinimum) // Gallery asks for 12 GB
        assertEquals(MemoryFit.UNKNOWN, s.advice(e2b, null).fit)
        assertEquals(MemoryFit.NOT_ADVISED, s.advice(e4b, 6_000_000_000L).fit)
    }

    @Test
    fun catalogCodecRejectsTamperedEntries() {
        assertNull(CatalogCodec.decode("""{"version":2,"models":[]}"""))
        assertNull(CatalogCodec.decode("""{"version":1,"models":[{"id":"../x","source":{"kind":"URL"},"format":"LITERTLM","state":"INSTALLED"}]}"""))
        val ok = CatalogCodec.decode("""{"version":1,"active":"zz","models":[{"id":"a","name":"x‮y","source":{"kind":"URL","url":"http://insecure/x"},"format":"LITERTLM","state":"INSTALLED","sha256":"nothex"}]}""")!!
        val e = ok.first.single()
        assertEquals("xy", e.name)
        assertNull(e.source.url) // insecure URL dropped
        assertNull(e.expectedSha256)
        assertNull(ok.second) // active must name an entry
    }
}
