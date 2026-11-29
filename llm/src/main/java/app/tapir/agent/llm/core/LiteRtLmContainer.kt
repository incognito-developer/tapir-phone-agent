package app.tapir.agent.llm.core

import java.io.File
import java.io.RandomAccessFile

/**
 * Reads the model metadata that a .litertlm file carries in its header, without the engine.
 * LiteRT-LM's Kotlin API does not expose the chat template (ModelInfo has no accessor), so the
 * app reads it here to decide which reasoning controls to offer.
 *
 * Layout (LiteRT-LM schema/core/litertlm_header_schema.fbs, runtime/proto/llm_metadata.proto):
 *  - bytes 0..7 "LITERTLM", then u32 LE major, minor, patch, 4 bytes padding,
 *  - u64 LE at 24: end of the header,
 *  - bytes 32..end: a FlatBuffer LiteRTLMMetaData { system_metadata, section_metadata
 *    { objects: [SectionObject { items, begin_offset: ulong, end_offset: ulong, data_type: ubyte }] } },
 *  - the section with data_type LlmMetadataProto (5) is a protobuf LlmMetadata:
 *    7 jinja_prompt_template, 8 channels { 1 channel_name, 2 start, 3 end, 4 is_reasoning_channel },
 *    3 prompt_templates (legacy), 11 supports_thinking.
 *
 * Everything in the file is untrusted: every offset is bounds-checked, sizes are capped, and a
 * malformed file yields [LiteRtLmContainer.Result.Malformed], never an exception.
 */
object LiteRtLmContainer {
    const val MAGIC = "LITERTLM"
    const val MAX_HEADER_BYTES = 1 shl 20
    const val MAX_METADATA_BYTES = 4 shl 20
    const val MAX_TEMPLATE_CHARS = 512 * 1024
    const val MAX_CHANNELS = 16
    private const val SECTION_LLM_METADATA = 5
    private const val MAX_SECTIONS = 4096

    data class Channel(val name: String, val start: String, val end: String, val reasoning: Boolean?)

    /**
     * How the file's image preprocessor cuts an image (LlmMetadata.llm_model_type, see
     * runtime/proto/llm_model_type.proto): images that would give more than [maxPatches]
     * patches are scaled down to fit; [poolingKernel]² patches make one image token.
     */
    data class VisionPatching(
        /** "gemma4" (the only family whose per-turn budget LiteRT-LM honours today). */
        val family: String,
        val patchWidth: Int?,
        val patchHeight: Int?,
        val maxPatches: Int,
        /** As stored; LiteRT-LM uses 3 for Gemma 4 when the file leaves it unset. */
        val poolingKernel: Int,
    ) {
        /** Image tokens per image at the file's default (max patches / pooling²). */
        val defaultTokens: Int get() = maxPatches / (poolingKernel * poolingKernel)
    }

    data class Metadata(
        val version: String,
        /** The Jinja chat template the engine renders, if the file has one. */
        val chatTemplate: String?,
        val channels: List<Channel>,
        /** The file has only the older fixed prompt affixes (no Jinja template). */
        val legacyPromptTemplates: Boolean,
        /** The file's own "supports thinking" flag; null when not set (Gemma 4 does not set it). */
        val supportsThinking: Boolean?,
        /** Image patching of a model family LiteRT-LM knows (Gemma 4), or null. */
        val vision: VisionPatching? = null,
    ) {
        override fun toString() = "Metadata($version, template=${chatTemplate?.length}, channels=${channels.size})"
    }

    sealed interface Result {
        data class Ok(val metadata: Metadata) : Result
        /** Not a .litertlm file. */
        data object NotContainer : Result
        /** A container without an LLM metadata section. */
        data class NoMetadata(val version: String) : Result
        data class Malformed(val what: String) : Result
    }

    /** Random access to the file's bytes. */
    fun interface Source {
        /** Reads up to [len] bytes at [offset]; fewer only at the end of the data. */
        fun read(offset: Long, len: Int): ByteArray
    }

    fun read(file: File): Result = try {
        RandomAccessFile(file, "r").use { raf ->
            val size = raf.length()
            read(size) { offset, len ->
                if (offset < 0 || offset >= size) ByteArray(0)
                else {
                    val n = minOf(len.toLong(), size - offset).toInt()
                    val b = ByteArray(n)
                    raf.seek(offset)
                    raf.readFully(b)
                    b
                }
            }
        }
    } catch (e: java.io.IOException) {
        Result.Malformed("io")
    }

    fun read(bytes: ByteArray): Result = read(bytes.size.toLong()) { offset, len ->
        if (offset < 0 || offset >= bytes.size) ByteArray(0)
        else bytes.copyOfRange(offset.toInt(), minOf(bytes.size.toLong(), offset + len).toInt())
    }

    fun read(totalSize: Long, src: Source): Result {
        val head = src.read(0, 32)
        if (head.size < 32 || String(head, 0, 8, Charsets.ISO_8859_1) != MAGIC) return Result.NotContainer
        val major = u32(head, 8)
        val minor = u32(head, 12)
        val patch = u32(head, 16)
        val version = "$major.$minor.$patch"
        val headerEnd = u64(head, 24)
        if (headerEnd < 32 || headerEnd > MAX_HEADER_BYTES || headerEnd > totalSize) return Result.Malformed("header")
        val fb = src.read(32, (headerEnd - 32).toInt())
        if (fb.size.toLong() != headerEnd - 32) return Result.Malformed("header")
        val section = try {
            findSection(fb, SECTION_LLM_METADATA)
        } catch (e: FormatError) {
            return Result.Malformed(e.message ?: "flatbuffer")
        } ?: return Result.NoMetadata(version)
        val (begin, end) = section
        if (begin < headerEnd || end <= begin || end > totalSize || end - begin > MAX_METADATA_BYTES) return Result.Malformed("section")
        val proto = src.read(begin, (end - begin).toInt())
        if (proto.size.toLong() != end - begin) return Result.Malformed("section")
        return try {
            Result.Ok(parseLlmMetadata(proto, version))
        } catch (e: FormatError) {
            Result.Malformed(e.message ?: "proto")
        }
    }

    private class FormatError(what: String) : Exception(what)

    // ------------------------------------------------------------------------------ flatbuffer

    /** Returns [begin, end) of the first section of [type], or null. */
    private fun findSection(buf: ByteArray, type: Int): Pair<Long, Long>? {
        val root = uoffsetTarget(buf, 0)
        val sectionMeta = tableField(buf, root, 1)?.let { uoffsetTarget(buf, it) } ?: return null
        val objectsField = tableField(buf, sectionMeta, 0) ?: return null
        val vec = uoffsetTarget(buf, objectsField)
        val n = u32Checked(buf, vec)
        if (n < 0 || n > MAX_SECTIONS) throw FormatError("sections")
        for (i in 0 until n.toInt()) {
            val elemPos = vec + 4 + i * 4
            val obj = uoffsetTarget(buf, elemPos)
            val dt = tableField(buf, obj, 3)?.let { u8(buf, it) } ?: 0
            if (dt != type) continue
            val b = tableField(buf, obj, 1)?.let { u64Checked(buf, it) } ?: 0L
            val e = tableField(buf, obj, 2)?.let { u64Checked(buf, it) } ?: 0L
            return b to e
        }
        return null
    }

    /** Absolute position of field [index] of the table at [table], or null if absent. */
    private fun tableField(buf: ByteArray, table: Int, index: Int): Int? {
        val soff = i32(buf, table)
        val vt = table.toLong() - soff
        if (vt < 0 || vt + 4 > buf.size) throw FormatError("vtable")
        val vtSize = u16(buf, vt.toInt())
        val entry = 4 + index * 2
        if (vtSize < 4 || vt + vtSize > buf.size) throw FormatError("vtable")
        if (entry + 2 > vtSize) return null
        val off = u16(buf, vt.toInt() + entry)
        if (off == 0) return null
        val pos = table + off
        if (pos >= buf.size) throw FormatError("field")
        return pos
    }

    private fun uoffsetTarget(buf: ByteArray, pos: Int): Int {
        val off = u32Checked(buf, pos)
        val target = pos + off
        if (off <= 0 || target + 4 > buf.size) throw FormatError("offset")
        return target.toInt()
    }

    private fun u8(buf: ByteArray, pos: Int): Int {
        if (pos !in buf.indices) throw FormatError("bounds")
        return buf[pos].toInt() and 0xff
    }

    private fun u16(buf: ByteArray, pos: Int): Int {
        if (pos < 0 || pos + 2 > buf.size) throw FormatError("bounds")
        return (buf[pos].toInt() and 0xff) or ((buf[pos + 1].toInt() and 0xff) shl 8)
    }

    private fun i32(buf: ByteArray, pos: Int): Int {
        if (pos < 0 || pos + 4 > buf.size) throw FormatError("bounds")
        return (buf[pos].toInt() and 0xff) or ((buf[pos + 1].toInt() and 0xff) shl 8) or
            ((buf[pos + 2].toInt() and 0xff) shl 16) or (buf[pos + 3].toInt() shl 24)
    }

    private fun u32Checked(buf: ByteArray, pos: Int): Long = i32(buf, pos).toLong() and 0xffffffffL

    private fun u64Checked(buf: ByteArray, pos: Int): Long {
        if (pos < 0 || pos + 8 > buf.size) throw FormatError("bounds")
        val v = u64(buf, pos)
        if (v < 0) throw FormatError("offset")
        return v
    }

    private fun u32(b: ByteArray, p: Int): Long = u32Checked(b, p)

    private fun u64(b: ByteArray, p: Int): Long {
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or (b[p + i].toLong() and 0xff)
        return v
    }

    // ---------------------------------------------------------------------------------- proto

    private fun parseLlmMetadata(b: ByteArray, version: String): Metadata {
        var template: String? = null
        var legacy = false
        var thinking: Boolean? = null
        val channels = ArrayList<Channel>()
        var vision: VisionPatching? = null
        Proto(b, 0, b.size).forEachField { field, wire, r ->
            when {
                field == 6 && wire == 2 -> vision = parseModelType(r.message())
                field == 7 && wire == 2 -> template = r.string(MAX_TEMPLATE_CHARS)
                field == 8 && wire == 2 -> {
                    if (channels.size >= MAX_CHANNELS) throw FormatError("channels")
                    channels += parseChannel(r.message())
                }
                field == 3 && wire == 2 -> { r.skip(wire); legacy = true }
                field == 11 && wire == 0 -> thinking = r.varint() != 0L
                else -> r.skip(wire)
            }
        }
        return Metadata(version, template, channels, legacy && template == null, thinking, vision)
    }

    /** LlmModelType: only the gemma4 member (field 8) is read. */
    private fun parseModelType(p: Proto): VisionPatching? {
        var out: VisionPatching? = null
        p.forEachField { field, wire, r ->
            if (field == 8 && wire == 2) out = parseGemma4(r.message()) else r.skip(wire)
        }
        return out
    }

    /** Gemma4: patch_width 15, patch_height 16, max_num_patches 17, pooling_kernel_size 18. */
    private fun parseGemma4(p: Proto): VisionPatching? {
        var w: Int? = null
        var h: Int? = null
        var max = 0
        var pool = 0
        p.forEachField { field, wire, r ->
            when {
                wire == 0 && field in 15..18 -> {
                    val v = r.varint()
                    if (v < 0 || v > 1_000_000) throw FormatError("gemma4")
                    when (field) {
                        15 -> w = v.toInt()
                        16 -> h = v.toInt()
                        17 -> max = v.toInt()
                        18 -> pool = v.toInt()
                    }
                }
                else -> r.skip(wire)
            }
        }
        if (max <= 0) return null
        return VisionPatching("gemma4", w, h, max, if (pool > 0) pool else 3)
    }

    private fun parseChannel(p: Proto): Channel {
        var name = ""
        var start = ""
        var end = ""
        var reasoning: Boolean? = null
        p.forEachField { field, wire, r ->
            when {
                field == 1 && wire == 2 -> name = r.string(256)
                field == 2 && wire == 2 -> start = r.string(256)
                field == 3 && wire == 2 -> end = r.string(256)
                field == 4 && wire == 0 -> reasoning = r.varint() != 0L
                else -> r.skip(wire)
            }
        }
        return Channel(name, start, end, reasoning)
    }

    /** A minimal protobuf wire-format reader over [b] in [start, end). */
    private class Proto(val b: ByteArray, start: Int, val end: Int) {
        var pos = start

        fun forEachField(block: (field: Int, wire: Int, r: Proto) -> Unit) {
            while (pos < end) {
                val key = varint()
                val field = (key ushr 3).toInt()
                val wire = (key and 7).toInt()
                if (field <= 0) throw FormatError("proto")
                block(field, wire, this)
            }
            if (pos != end) throw FormatError("proto")
        }

        fun varint(): Long {
            var shift = 0
            var v = 0L
            while (true) {
                if (pos >= end || shift > 63) throw FormatError("varint")
                val c = b[pos++].toInt() and 0xff
                v = v or ((c and 0x7f).toLong() shl shift)
                if (c and 0x80 == 0) return v
                shift += 7
            }
        }

        private fun lengthDelimited(): IntRange {
            val len = varint()
            if (len < 0 || len > end - pos) throw FormatError("length")
            val s = pos
            pos += len.toInt()
            return s until pos
        }

        fun string(maxChars: Int): String {
            val r = lengthDelimited()
            if (r.last - r.first + 1 > maxChars * 4L) throw FormatError("string")
            val s = Utf8.decodeStrict(b, r.first, r.last + 1) ?: throw FormatError("utf8")
            if (s.length > maxChars) throw FormatError("string")
            return s
        }

        fun message(): Proto {
            val r = lengthDelimited()
            return Proto(b, r.first, r.last + 1)
        }

        fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> advance(8)
                2 -> lengthDelimited()
                5 -> advance(4)
                else -> throw FormatError("wire")
            }
        }

        private fun advance(n: Int) {
            if (end - pos < n) throw FormatError("bounds")
            pos += n
        }
    }
}

/** Strict UTF-8 decoding: malformed input gives null instead of replacement characters. */
internal object Utf8 {
    fun decodeStrict(b: ByteArray, from: Int, to: Int): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(b, from, to - from))
            .toString()
    } catch (e: java.nio.charset.CharacterCodingException) {
        null
    }
}
