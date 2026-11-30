package com.ez.gboardw.hook

internal object InputPolicy {
    // KeyEvent.META_CTRL_MASK | META_ALT_MASK | META_META_MASK = 0x7000 | 0x32 | 0x70000
    private const val SHORTCUT_META_MASK = 28672 or 50 or 458752
    private const val SHIFT_META_MASK = 1 or 64 or 128
    private const val CAPS_LOCK_META_MASK = 1048576

    fun isNonInsertingControl(code: Int): Boolean = code in setOf(59, 60, 115)

    fun supportsField(inputType: Int): Boolean {
        if (inputType and 15 != 1) return false
        return inputType and 0xff0 !in setOf(0x10, 0x20, 0x80, 0x90, 0xd0, 0xe0)
    }

    fun key(physical: Boolean, modifiers: Int, actions: List<Pair<Int, Any?>>): Char? {
        if (actions.size != 1) return null
        val (code, payload) = actions.single()
        if (physical) {
            if (modifiers and SHORTCUT_META_MASK != 0) return null
            if (code == 67) return '\b'
            if (code == 66 || code == 61) return null
            val shifted = (modifiers and SHIFT_META_MASK) != 0
            val caps = (modifiers and CAPS_LOCK_META_MASK) != 0
            val value = payload as? String
            if (value != null && value.length == 1) {
                val c = value[0]
                if (c in ' '..'~' || c == '\b') return c
            }
            return mapPhysicalKeyCode(code, shifted, caps)
        }
        if (modifiers and 28672 != 0) return null
        if (code == 67) return '\b'
        if (code == 66 || code == 61) return null
        if (code <= 0 && code !in setOf(-10043, -60001, -10009, -10027)) return null
        val value = payload as? String ?: return null
        if (value.length != 1) return null
        val c = value[0]
        return c.takeIf { it in ' '..'~' || it == '\b' }
    }

    private fun mapPhysicalKeyCode(code: Int, shifted: Boolean, caps: Boolean): Char? {
        if (code in 29..54) {
            val base = ('a'.code + (code - 29)).toChar()
            return if (shifted xor caps) base.uppercaseChar() else base
        }
        if (code in 7..16) {
            val idx = code - 7
            val shiftedDigits = ")!@#$%^&*("
            return if (shifted) shiftedDigits[idx] else ('0'.code + idx).toChar()
        }
        return when (code) {
            62 -> ' '
            55 -> if (shifted) '<' else ','
            56 -> if (shifted) '>' else '.'
            68 -> if (shifted) '~' else '`'
            69 -> if (shifted) '_' else '-'
            70 -> if (shifted) '+' else '='
            71 -> if (shifted) '{' else '['
            72 -> if (shifted) '}' else ']'
            73 -> if (shifted) '|' else '\\'
            74 -> if (shifted) ':' else ';'
            75 -> if (shifted) '"' else '\''
            76 -> if (shifted) '?' else '/'
            else -> null
        }
    }
}
