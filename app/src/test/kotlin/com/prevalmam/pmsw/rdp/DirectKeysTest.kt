package com.prevalmam.pmsw.rdp

import org.junit.Assert.*
import org.junit.Test

class DirectKeysTest {
    @Test fun ordinaryAndSpecialKeys() {
        mapOf(1 to 1, 30 to 30, 85 to 0x29, 86 to 0x56, 89 to 0x73,
            92 to 0x79, 93 to 0x70, 94 to 0x7b, 96 to 0x11c, 97 to 0x11d,
            98 to 0x135, 99 to 0x137, 100 to 0x138, 102 to 0x147, 119 to 0x146,
            124 to 0x7d, 125 to 0x15b, 126 to 0x15c, 127 to 0x15d
        ).forEach { (evdev, expected) -> assertEquals("evdev $evdev", expected, directKeyScanCode(evdev)) }
    }
    @Test fun unknownKeysAreIgnored() {
        listOf(-1, 0, 84, 128, 500).forEach { assertEquals(0,directKeyScanCode(it)) }
    }
}
