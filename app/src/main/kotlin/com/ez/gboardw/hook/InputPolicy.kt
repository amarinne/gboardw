package com.ez.gboardw.hook

/** Payload policy is independent of Android and obfuscated host members. */
internal object InputPolicy {
    fun supportsField(inputType: Int): Boolean {
        if (inputType and 15 != 1) return false
        return inputType and 0xff0 !in setOf(0x10, 0x20, 0x80, 0x90, 0xd0, 0xe0)
    }

    fun key(physical: Boolean, modifiers: Int, actions: List<Pair<Int, Any?>>): Char? {
        if (physical || modifiers and 28672 != 0 || actions.size != 1) return null
        val (code, payload) = actions.single()
        if (code == 67) return '\b'
        if (code == 66 || code == 61) return null
        if (code <= 0 && code !in setOf(-10043, -60001, -10009, -10027)) return null
        val value = payload as? String ?: return null
        if (value.length != 1) return null
        val c = value[0]
        return c.takeIf { it in ' '..'~' || it == '\b' }
    }
}
