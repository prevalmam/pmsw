package com.prevalmam.pmsw.rdp

/** Android hardware scan codes use Linux evdev; RDP uses PC set 1 + an extended flag. */
internal fun directKeyScanCode(scan: Int): Int = when (scan) {
    in 1..83, in 87..88 -> scan
    86 -> 0x56 // ISO 102nd key
    85 -> 0x29 // JIS Zenkaku/Hankaku
    89 -> 0x73 // JIS Ro
    92 -> 0x79 // Henkan
    93 -> 0x70 // Katakana/Hiragana
    94 -> 0x7b // Muhenkan
    96 -> 0x11c // keypad Enter
    97 -> 0x11d // right Ctrl
    98 -> 0x135 // keypad slash
    99 -> 0x137 // Print Screen / SysRq
    100 -> 0x138 // right Alt
    102 -> 0x147 // Home
    103 -> 0x148 // Up
    104 -> 0x149 // PgUp
    105 -> 0x14b // Left
    106 -> 0x14d // Right
    107 -> 0x14f // End
    108 -> 0x150 // Down
    109 -> 0x151 // PgDn
    110 -> 0x152 // Insert
    111 -> 0x153 // Delete
    119 -> 0x146 // Pause: native dedicated RDP sequence
    124 -> 0x7d // JIS Yen
    125 -> 0x15b // left Windows (Android may require Action key remapping)
    126 -> 0x15c // right Windows
    127 -> 0x15d // Context menu
    else -> 0
}