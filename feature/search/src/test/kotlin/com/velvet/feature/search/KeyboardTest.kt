package com.velvet.feature.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class KeyboardTest {
    @Test
    fun typingAppendsAndBackspaceRemovesOneCharacter() {
        var q = ""
        "tide".forEach { q = applyKey(q, KeyboardKey.Character(it)) }
        assertEquals("tide", q)
        assertEquals("tid", applyKey(q, KeyboardKey.Backspace))
        assertEquals("", applyKey("", KeyboardKey.Backspace))
    }

    @Test
    fun spaceNeverLeadsOrDoubles() {
        assertEquals("", applyKey("", KeyboardKey.Space))
        assertEquals("low ", applyKey("low", KeyboardKey.Space))
        assertEquals("low ", applyKey("low ", KeyboardKey.Space))
    }

    @Test
    fun theLineIsMicThenKeysThenThreeActions() {
        val line = keyboardLine(KeyMode.Letters, micAvailable = true)
        assertEquals(1 + 26 + 3, line.size)
        assertEquals(KeyboardKey.Mic, line.first())
        assertEquals(KeyboardKey.Character('a'), line[1])
        assertEquals(listOf(KeyboardKey.SwitchMode, KeyboardKey.Space, KeyboardKey.Backspace), line.takeLast(3))
    }

    @Test
    fun withoutVoiceInputTheMicIsNotOnTheLine() {
        val line = keyboardLine(KeyMode.Symbols, micAvailable = false)
        assertFalse(KeyboardKey.Mic in line)
        assertEquals(KeyboardKey.Character('1'), line.first())
        assertEquals(16 + 3, line.size)
    }
}
