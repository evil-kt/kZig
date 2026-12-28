package org.kzig.core

/** A virtual name and text, independent of any temporary file used by K2. */
data class SourceInput(
    val path: String,
    val content: String,
    val module: String = "main",
    /** Optional portable path for IDE snapshot validation. Not a compiler file identity. */
    val projectPath: String? = null,
) {
    init {
        if (projectPath != null) {
            require(projectPath.endsWith(".kt") && projectPath.split('/').none { it in listOf("", ".", "..") } &&
                projectPath.none { it == '\\' || it == ':' || it.isISOControl() }) { "expected a project-relative Kotlin path" }
        }
    }
    val name: String get() = path.substringAfterLast('/').substringAfterLast('\\')
    val text: String = content.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')

    private val lineStarts by lazy {
        buildList {
            add(0)
            text.forEachIndexed { i, char -> if (char == '\n') add(i + 1) }
        }.toIntArray()
    }

    /** K2 offsets and columns count UTF-16 code units. Offsets refer to normalized text. */
    fun position(offset: Int): Position {
        require(offset in 0..text.length)
        val i = lineStarts.binarySearch(offset)
        val line = if (i < 0) -i - 2 else i
        return Position(line + 1, offset - lineStarts[line] + 1)
    }

    fun span(start: Int, end: Int = start): SourceSpan {
        require(end >= start)
        return SourceSpan(path, position(start), position(end), module)
    }
}

data class Position(val line: Int, val column: Int) {
    init {
        require(line > 0 && column > 0)
    }
}

/** Half-open, with one-based line/column pairs. */
data class SourceSpan(
    val path: String,
    val start: Position,
    val end: Position = start,
    val module: String = "main",
) {
    override fun toString(): String = "$path:${start.line}:${start.column}"
}
