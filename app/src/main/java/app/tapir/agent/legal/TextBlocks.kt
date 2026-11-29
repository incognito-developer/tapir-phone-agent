package app.tapir.agent.legal

import java.io.Reader

/**
 * Splits a long plain text (a licence, a notice file of a few MB) into blocks of lines for a lazy
 * list: one block ends at the first blank line after [softLines] lines, or after [hardLines]
 * lines in any case. Reads line by line and hands each block to [emit] as soon as it is
 * complete, so the start can show while the rest is still being read. Pure apart from reading.
 */
object TextBlocks {
    fun read(reader: Reader, softLines: Int = 40, hardLines: Int = 120, emit: (String) -> Unit) {
        val block = ArrayList<String>(hardLines)
        fun flush() {
            // Blank lines at the edges of a block are spacing the list already gives.
            val text = block.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }.joinToString("\n")
            block.clear()
            if (text.isNotEmpty()) emit(text)
        }
        reader.buffered().useLines { lines ->
            for (line in lines) {
                block += line
                if ((block.size >= softLines && line.isBlank()) || block.size >= hardLines) flush()
            }
        }
        flush()
    }
}
