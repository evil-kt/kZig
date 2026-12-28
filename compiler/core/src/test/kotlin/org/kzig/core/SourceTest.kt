package org.kzig.core

import kotlin.test.*

class SourceTest {
    @Test fun utf16OffsetsAndNewlines() {
        val source = SourceInput("目录 with spaces/🐈.kt", "\uFEFF猫🐈\r\nB\r\n")
        assertEquals("🐈.kt", source.name)
        assertEquals("猫🐈\nB\n", source.text)
        assertEquals(Position(1, 4), source.position(3))
        assertEquals(Position(2, 1), source.position(4))
        assertEquals(Position(3, 1), source.position(6))
        assertEquals("目录 with spaces/🐈.kt:2:1", source.span(4, 5).toString())
        assertFailsWith<IllegalArgumentException> { source.position(7) }
        assertFailsWith<IllegalArgumentException> { source.span(4, 2) }
    }

    @Test fun emptyAndWindowsPaths() {
        val source = SourceInput("C:\\src\\Source.kt", "")
        assertEquals("Source.kt", source.name)
        assertEquals(Position(1, 1), source.position(0))
        assertEquals(source.span(0).start, source.span(0).end)
    }
}
