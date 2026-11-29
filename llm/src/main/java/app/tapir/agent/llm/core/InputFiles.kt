package app.tapir.agent.llm.core

import java.io.File

/**
 * Picks input files (e.g. test images) out of one directory by plain file name: no paths, no
 * traversal, no hidden files, no links leaving the directory. Names are untrusted input.
 */
object InputFiles {
    const val MAX_NAME_CHARS = 128
    private val NAME = Regex("^[A-Za-z0-9_][A-Za-z0-9._-]*$")

    fun isPlainName(name: String): Boolean =
        name.length in 1..MAX_NAME_CHARS && NAME.matches(name) && name != "." && name != ".." && !name.contains("..")

    /**
     * The regular file [name] directly inside [dir], or null. Resolves links: a link pointing
     * outside [dir] (or to a directory) is refused.
     */
    fun resolveInside(dir: File, name: String): File? {
        if (!isPlainName(name)) return null
        val base = runCatching { dir.canonicalFile }.getOrNull() ?: return null
        val f = runCatching { File(base, name).canonicalFile }.getOrNull() ?: return null
        if (f.parentFile != base || !f.isFile) return null
        return f
    }

    /** Plain-named regular files in [dir], sorted (for listing what can be attached). */
    fun list(dir: File, max: Int = 200): List<File> =
        (dir.listFiles() ?: emptyArray()).filter { isPlainName(it.name) && resolveInside(dir, it.name) != null }
            .sortedBy { it.name }.take(max)

    /** Size for an image whose longer edge is capped at [maxLongEdge] (aspect kept; never enlarged). */
    fun fitLongEdge(width: Int, height: Int, maxLongEdge: Int): Pair<Int, Int> {
        require(width > 0 && height > 0 && maxLongEdge > 0)
        val long = maxOf(width, height)
        if (long <= maxLongEdge) return width to height
        val scale = maxLongEdge.toDouble() / long
        return maxOf(1, Math.round(width * scale).toInt()) to maxOf(1, Math.round(height * scale).toInt())
    }
}
