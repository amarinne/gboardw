package com.ez.gboardw.hook

internal object InputPolicy {
    // KeyEvent.META_CTRL_MASK | META_ALT_MASK | META_META_MASK = 0x7000 | 0x32 | 0x70000
    private const val SHORTCUT_META_MASK = 28672 or 50 or 458752
    private const val SHIFT_META_MASK = 1 or 64 or 128
    private const val CAPS_LOCK_META_MASK = 1048576
    // InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS = 0x80000
    private const val FLAG_NO_SUGGESTIONS = 0x80000
    // EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING = 0x1000000
    private const val FLAG_NO_PERSONALIZED_LEARNING = 0x1000000

    fun isNonInsertingControl(code: Int): Boolean = code == 59 || code == 60 || code == 115

    /** Soft-key codes whose payload is text to insert (Unicode key codes plus Gboard's text actions). */
    private fun isTextCode(code: Int): Boolean =
        code > 0 || code == -10043 || code == -60001 || code == -10009 || code == -10027

    fun isShortcut(modifiers: Int): Boolean = modifiers and SHORTCUT_META_MASK != 0

    /** The space, punctuation, or symbol text a key action inserts, or null for words, emoji, and controls. */
    fun separatorText(modifiers: Int, code: Int, payload: Any?): String? {
        if (isShortcut(modifiers) || !isTextCode(code) || code == 66 || code == 61 || code == 67) return null
        val text = (payload as? CharSequence)?.toString() ?: return null
        return text.takeIf { it.isNotEmpty() && it.all { c -> c != '_' && Character.getType(c).toByte() in SEPARATOR_TYPES } }
    }

    private val SEPARATOR_TYPES = setOf(
        Character.SPACE_SEPARATOR, Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION,
        Character.START_PUNCTUATION, Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION,
        Character.FINAL_QUOTE_PUNCTUATION, Character.OTHER_PUNCTUATION, Character.MATH_SYMBOL,
        Character.CURRENCY_SYMBOL, Character.MODIFIER_SYMBOL,
    )

    fun isPasswordField(inputType: Int): Boolean {
        val cls = inputType and 15
        val variation = inputType and 0xff0
        return when (cls) {
            1 -> variation == 0x80 || variation == 0x90 || variation == 0xe0
            2 -> variation == 0x10
            else -> false
        }
    }

    /** True when clipboard history and auto-paste may capture from this field (never passwords or incognito). */
    fun allowsClipboardCapture(inputType: Int, imeOptions: Int = 0): Boolean =
        !isPasswordField(inputType) && (imeOptions and FLAG_NO_PERSONALIZED_LEARNING) == 0

    fun supportsField(inputType: Int): Boolean {
        if (inputType and 15 != 1) return false
        return when (inputType and 0xff0) {
            0x10, 0x20, 0x80, 0x90, 0xd0, 0xe0 -> false
            else -> true
        }
    }

    /** True when the field allows both Telex composition and candidate/next-word suggestions. */
    fun supportsSuggestions(inputType: Int): Boolean =
        supportsField(inputType) && (inputType and FLAG_NO_SUGGESTIONS) == 0

    /** True when the field allows on-device personalized bigram learning. */
    fun supportsLearning(inputType: Int, imeOptions: Int = 0): Boolean =
        supportsSuggestions(inputType) && (imeOptions and FLAG_NO_PERSONALIZED_LEARNING) == 0

    fun key(physical: Boolean, modifiers: Int, actions: List<Pair<Int, Any?>>): Char? {
        if (actions.size != 1) return null
        val (code, payload) = actions[0]
        return key(physical, modifiers, code, payload)
    }

    fun key(physical: Boolean, modifiers: Int, code: Int, payload: Any?): Char? {
        if (physical) {
            if (modifiers and SHORTCUT_META_MASK != 0) return null
            if (code == 67) return '\b'
            if (code == 66 || code == 61) return null
            val value = payload as? String
            if (value != null && value.isNotEmpty()) {
                if (value.length != 1) return null
                val c = value[0]
                return if (c in ' '..'~' || c == '\b') c else null
            }
            val shifted = (modifiers and SHIFT_META_MASK) != 0
            val caps = (modifiers and CAPS_LOCK_META_MASK) != 0
            return mapPhysicalKeyCode(code, shifted, caps)
        }
        if (modifiers and 28672 != 0) return null
        if (code == 67) return '\b'
        if (code == 66 || code == 61) return null
        if (!isTextCode(code)) return null
        val value = payload as? String ?: return null
        if (value.length != 1) return null
        val c = value[0]
        return if (c in ' '..'~' || c == '\b') c else null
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
