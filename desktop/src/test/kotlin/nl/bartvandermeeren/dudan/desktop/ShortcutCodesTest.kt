package nl.bartvandermeeren.dudan.desktop

import org.junit.Assert.assertEquals
import org.junit.Test

/** The codes the quick question's keys are registered with. Literal numbers: a wrong one takes another key from every app. */
class ShortcutCodesTest {
    /** Label to (Win32 VK_*, Apple's kVK_* from HIToolbox's Events.h). */
    private val codes = mapOf(
        "A" to (0x41 to 0x00), "B" to (0x42 to 0x0B), "C" to (0x43 to 0x08), "D" to (0x44 to 0x02), "E" to (0x45 to 0x0E),
        "F" to (0x46 to 0x03), "G" to (0x47 to 0x05), "H" to (0x48 to 0x04), "I" to (0x49 to 0x22), "J" to (0x4A to 0x26),
        "K" to (0x4B to 0x28), "L" to (0x4C to 0x25), "M" to (0x4D to 0x2E), "N" to (0x4E to 0x2D), "O" to (0x4F to 0x1F),
        "P" to (0x50 to 0x23), "Q" to (0x51 to 0x0C), "R" to (0x52 to 0x0F), "S" to (0x53 to 0x01), "T" to (0x54 to 0x11),
        "U" to (0x55 to 0x20), "V" to (0x56 to 0x09), "W" to (0x57 to 0x0D), "X" to (0x58 to 0x07), "Y" to (0x59 to 0x10), "Z" to (0x5A to 0x06),
        "0" to (0x30 to 0x1D), "1" to (0x31 to 0x12), "2" to (0x32 to 0x13), "3" to (0x33 to 0x14), "4" to (0x34 to 0x15),
        "5" to (0x35 to 0x17), "6" to (0x36 to 0x16), "7" to (0x37 to 0x1A), "8" to (0x38 to 0x1C), "9" to (0x39 to 0x19),
        "F1" to (0x70 to 0x7A), "F2" to (0x71 to 0x78), "F3" to (0x72 to 0x63), "F4" to (0x73 to 0x76), "F5" to (0x74 to 0x60), "F6" to (0x75 to 0x61),
        "F7" to (0x76 to 0x62), "F8" to (0x77 to 0x64), "F9" to (0x78 to 0x65), "F10" to (0x79 to 0x6D), "F11" to (0x7A to 0x67), "F12" to (0x7B to 0x6F),
        "Space" to (0x20 to 0x31), "Enter" to (0x0D to 0x24), "Tab" to (0x09 to 0x30), "Backspace" to (0x08 to 0x33), "Delete" to (0x2E to 0x75),
        // kVK_Help, which is what macOS makes of a PC keyboard's Insert.
        "Insert" to (0x2D to 0x72),
        "Up" to (0x26 to 0x7E), "Down" to (0x28 to 0x7D), "Left" to (0x25 to 0x7B), "Right" to (0x27 to 0x7C),
        "Home" to (0x24 to 0x73), "End" to (0x23 to 0x77), "PageUp" to (0x21 to 0x74), "PageDown" to (0x22 to 0x79),
        "," to (0xBC to 0x2B), "." to (0xBE to 0x2F), "-" to (0xBD to 0x1B), "=" to (0xBB to 0x18), "/" to (0xBF to 0x2C), "\\" to (0xDC to 0x2A),
        ";" to (0xBA to 0x29), "'" to (0xDE to 0x27), "[" to (0xDB to 0x21), "]" to (0xDD to 0x1E), "`" to (0xC0 to 0x32),
        "Num +" to (0x6B to 0x45), "Num -" to (0x6D to 0x4E),
    )

    @Test
    fun everyKeyHasItsCodeOnBothSystems() {
        assertEquals(codes, ShortcutKey.entries.associate { it.label to (it.win to it.mac) })
        assertEquals("two keys share a Mac code", ShortcutKey.entries.size, ShortcutKey.entries.map { it.mac }.toSet().size)
    }

    @Test
    fun windowsModifiersAreTheSameNumbersAsBefore() {
        fun of(ctrl: Boolean = false, alt: Boolean = false, shift: Boolean = false) = KeyCombo(ShortcutKey.Space, ctrl, alt, shift).winModifiers
        assertEquals(0, of())
        assertEquals(1, of(alt = true))
        assertEquals(2, of(ctrl = true))
        assertEquals(3, of(ctrl = true, alt = true))
        assertEquals(4, of(shift = true))
        assertEquals(5, of(alt = true, shift = true))
        assertEquals(6, of(ctrl = true, shift = true))
        assertEquals(7, of(ctrl = true, alt = true, shift = true))
    }

    @Test
    fun macModifiersAreCarbons() {
        fun of(ctrl: Boolean = false, alt: Boolean = false, shift: Boolean = false, meta: Boolean = false) = KeyCombo(ShortcutKey.Space, ctrl, alt, shift, meta).macModifiers
        assertEquals(0, of())
        assertEquals(0x100, of(meta = true))
        assertEquals(0x200, of(shift = true))
        assertEquals(0x800, of(alt = true))
        assertEquals(0x1000, of(ctrl = true))
        assertEquals(0x1B00, of(ctrl = true, alt = true, shift = true, meta = true))
    }
}
