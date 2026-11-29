package app.tapir.agent.llm.core

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Range-resume logic against a faked connection layer, and checksum verification. */
class RangeDownloadTest {
    private val dir: File = tempDir("llm-dl")
    private val part = File(dir, "m.part")
    private val src = url("https://cdn.example.net/m.litertlm")

    @AfterTest fun cleanup() { dir.deleteRecursively() }

    private fun downloader(server: RangeServer, free: Long = Long.MAX_VALUE / 2, reserve: Long = 0) =
        RangeDownloader(SafeHttp(FakeTransport { _, h -> server.respond(h) }, FakeResolver()), freeSpace = { free }, sleeper = {}, reserveBytes = reserve)

    private fun request(size: Long?, validator: String? = null, format: ModelFormat? = ModelFormat.LITERTLM, hub: Boolean = false) =
        RangeDownloader.Request(src, part, size, 1L shl 40, format, validator, hub)

    private fun failure(r: RangeDownloader.Either) = (r as RangeDownloader.Either.Bad).failed

    @Test
    fun freshDownload() {
        val data = fakeModelBytes(1_000_000)
        var validator: String? = null
        var lastProgress: RangeDownloader.Progress? = null
        val r = downloader(RangeServer(data)).download(request(data.size.toLong()), { false }, object : RangeDownloader.Listener {
            override fun onValidator(validator: String?) { validatorSeen(validator) }
            override fun onProgress(p: RangeDownloader.Progress) { lastProgress = p }
        }.also { validator = null })
        assertTrue(r is RangeDownloader.Either.Good)
        assertContentEquals(data, part.readBytes())
        assertEquals("\"v1\"", seen)
        assertEquals(RangeDownloader.Progress(data.size.toLong(), data.size.toLong()), lastProgress)
        assertNull(validator)
    }

    private var seen: String? = null
    private fun validatorSeen(v: String?) { seen = v }

    @Test
    fun resumesWithRangeAndIfRange() {
        val data = fakeModelBytes(600_000)
        part.writeBytes(data.copyOfRange(0, 250_000))
        val s = RangeServer(data)
        val t = FakeTransport { _, h -> s.respond(h) }
        val d = RangeDownloader(SafeHttp(t, FakeResolver()), freeSpace = { Long.MAX_VALUE / 2 }, sleeper = {}, reserveBytes = 0)
        val r = d.download(request(data.size.toLong(), validator = "\"v1\""), { false })
        assertTrue(r is RangeDownloader.Either.Good)
        assertContentEquals(data, part.readBytes())
        assertEquals("bytes=250000-", t.requests.single().second["Range"])
        assertEquals("\"v1\"", t.requests.single().second["If-Range"])
    }

    @Test
    fun changedResourceRestartsFromZero() {
        // The server's ETag changed: it answers 200 with the whole (new) file.
        val data = fakeModelBytes(300_000, seed = 2)
        part.writeBytes(fakeModelBytes(300_000, seed = 9).copyOfRange(0, 100_000))
        val s = RangeServer(data, etag = "\"v2\"")
        assertTrue(downloader(s).download(request(data.size.toLong(), validator = "\"v1\""), { false }) is RangeDownloader.Either.Good)
        assertContentEquals(data, part.readBytes())
    }

    @Test
    fun serverWithoutRangeSupportRestarts() {
        val data = fakeModelBytes(200_000)
        part.writeBytes(data.copyOfRange(0, 50_000))
        val s = RangeServer(data, supportsRange = false)
        assertTrue(downloader(s).download(request(null), { false }) is RangeDownloader.Either.Good)
        assertContentEquals(data, part.readBytes())
    }

    @Test
    fun droppedConnectionResumesWithinTheSameAction() {
        val data = fakeModelBytes(900_000)
        val s = RangeServer(data, cutAfter = 300_000)
        val t = FakeTransport { _, h -> s.respond(h) }
        val d = RangeDownloader(SafeHttp(t, FakeResolver()), freeSpace = { Long.MAX_VALUE / 2 }, sleeper = {}, reserveBytes = 0)
        assertTrue(d.download(request(data.size.toLong()), { false }) is RangeDownloader.Either.Good)
        assertContentEquals(data, part.readBytes())
        assertEquals(2, t.requests.size)
        assertTrue(t.requests[1].second["Range"]!!.startsWith("bytes="))
    }

    @Test
    fun alreadyCompletePartialNeedsNoNetwork() {
        val data = fakeModelBytes(1000)
        part.writeBytes(data)
        val s = RangeServer(data)
        assertTrue(downloader(s).download(request(data.size.toLong()), { false }) is RangeDownloader.Either.Good)
        assertEquals(0, s.hits)
    }

    @Test
    fun rangePastTheEndMeansComplete() {
        // Size unknown (direct URL): the partial is the whole file, the server answers 416.
        val data = fakeModelBytes(5000)
        part.writeBytes(data)
        assertTrue(downloader(RangeServer(data)).download(request(null), { false }) is RangeDownloader.Either.Good)
        assertContentEquals(data, part.readBytes())
    }

    @Test
    fun oversizedPartialIsDiscarded() {
        val data = fakeModelBytes(1000)
        part.writeBytes(fakeModelBytes(5000))
        assertTrue(downloader(RangeServer(data)).download(request(1000), { false }) is RangeDownloader.Either.Good)
        assertContentEquals(data, part.readBytes())
    }

    @Test
    fun wrongFormatAbortsEarly() {
        val html = "<html>login page</html>".toByteArray() + ByteArray(100_000)
        val f = failure(downloader(RangeServer(html)).download(request(null), { false }))
        assertEquals(FailureKind.UNSUPPORTED_FORMAT, f.failure.kind)
        assertFalse(f.partialKept)
    }

    @Test
    fun sizeMismatchAndCaps() {
        val data = fakeModelBytes(2000)
        assertEquals(FailureKind.SIZE_MISMATCH, failure(downloader(RangeServer(data)).download(request(1000), { false })).failure.kind)
        val capped = RangeDownloader.Request(src, part, null, 1000, ModelFormat.LITERTLM, null, false)
        assertEquals(FailureKind.TOO_LARGE, failure(downloader(RangeServer(data)).download(capped, { false })).failure.kind)
    }

    @Test
    fun freeSpaceIsCheckedBeforeStreaming() {
        val data = fakeModelBytes(10_000)
        val f = failure(downloader(RangeServer(data), free = 5_000, reserve = 1_000).download(request(data.size.toLong()), { false }))
        assertEquals(FailureKind.NO_SPACE, f.failure.kind)
        assertEquals(11_000L, f.failure.neededBytes)
        assertEquals(5_000L, f.failure.freeBytes)
        assertFalse(part.exists())
    }

    @Test
    fun cancelStopsPromptly() {
        val data = fakeModelBytes(5_000_000)
        var calls = 0
        val f = failure(downloader(RangeServer(data)).download(request(data.size.toLong()), { ++calls > 3 }))
        assertEquals(FailureKind.CANCELLED, f.failure.kind)
        assertTrue(part.length() < data.size)
    }

    @Test
    fun statusMapping() {
        fun kind(code: Int, xerr: String? = null, hub: Boolean = false) =
            failure(downloader(RangeServer(ByteArray(0), status = code, errorCode = xerr)).download(request(null, hub = hub), { false })).failure.kind
        assertEquals(FailureKind.NOT_FOUND, kind(404))
        assertEquals(FailureKind.ACCESS_DENIED, kind(401))
        assertEquals(FailureKind.ACCESS_DENIED, kind(403))
        assertEquals(FailureKind.NOT_FOUND, kind(401, hub = true))
        assertEquals(FailureKind.GATED, kind(401, "GatedRepo", hub = true))
        assertEquals(FailureKind.NOT_FOUND, kind(404, "EntryNotFound", hub = true))
        assertEquals(FailureKind.SERVER_ERROR, kind(503)) // retried, then reported
    }

    @Test
    fun contentRangeParsing() {
        assertEquals(ContentRange(5, 9, 10), ContentRange.parse("bytes 5-9/10"))
        assertEquals(ContentRange(0, 0, null), ContentRange.parse("bytes 0-0/*"))
        assertNull(ContentRange.parse("bytes 9-5/10"))
        assertNull(ContentRange.parse("bytes 5-10/10"))
        assertNull(ContentRange.parse("bytes -5-9/10"))
        assertNull(ContentRange.parse("items 0-1/2"))
        assertNull(ContentRange.parse("bytes 0-1/99999999999999999999"))
        assertEquals(10L, ContentRange.parseUnsatisfied("bytes */10"))
    }

    @Test
    fun checksums() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", Checksums.sha256(ByteArray(0)))
        val f = File(dir, "x")
        f.writeBytes("abc".toByteArray())
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Checksums.sha256(f))
        assertNull(Checksums.sha256(f, isCancelled = { true }))
        assertTrue(Checksums.isSha256Hex("a".repeat(64)))
        assertFalse(Checksums.isSha256Hex("A".repeat(64)))
        assertFalse(Checksums.isSha256Hex("a".repeat(63)))
    }
}
