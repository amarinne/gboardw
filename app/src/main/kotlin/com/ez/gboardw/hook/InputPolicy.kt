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
    // InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS / CAP_WORDS / CAP_SENTENCES
    const val CAP_MODE_CHARACTERS = 0x1000
    const val CAP_MODE_WORDS = 0x2000
    const val CAP_MODE_SENTENCES = 0x4000
    private const val CAP_MODE_MASK = CAP_MODE_CHARACTERS or CAP_MODE_WORDS or CAP_MODE_SENTENCES

    /**
     * Pure-JVM equivalent of `TextUtils.getCapsMode(before, before.length, inputType)` respecting
     * document-start bounds (`cursorOffset == before.length`) and Gboard's auto-cap preference.
     */
    fun capsMode(
        before: CharSequence,
        cursorOffset: Int,
        inputType: Int,
        autoCapEnabled: Boolean = true,
    ): Int {
        if (!autoCapEnabled || !supportsField(inputType)) return 0
        val reqModes = inputType and CAP_MODE_MASK
        if (reqModes == 0) return 0
        var mode = 0
        if (reqModes and CAP_MODE_CHARACTERS != 0) {
            mode = mode or CAP_MODE_CHARACTERS
        }
        if (reqModes and (CAP_MODE_WORDS or CAP_MODE_SENTENCES) == 0) {
            return mode
        }
        val atStartOfText = cursorOffset >= 0 && cursorOffset == before.length
        var i = before.length
        while (i > 0) {
            val c = before[i - 1]
            if (c != '"' && c != '\'' && Character.getType(c).toByte() != Character.START_PUNCTUATION) {
                break
            }
            i--
        }
        var j = i
        while (j > 0 && (before[j - 1] == ' ' || before[j - 1] == '\t')) {
            j--
        }
        if ((j == 0 && atStartOfText) || (j > 0 && before[j - 1] == '\n')) {
            return mode or reqModes
        }
        if (reqModes and CAP_MODE_SENTENCES == 0) {
            if (i != j) mode = mode or CAP_MODE_WORDS
            return mode
        }
        if (i == j) {
            return mode
        }
        if (reqModes and CAP_MODE_WORDS != 0) {
            mode = mode or CAP_MODE_WORDS
        }
        while (j > 0) {
            val c = before[j - 1]
            if (c != '"' && c != '\'' && Character.getType(c).toByte() != Character.END_PUNCTUATION) {
                break
            }
            j--
        }
        if (j > 0) {
            val c = before[j - 1]
            if (c == '.' || c == '?' || c == '!') {
                if (c == '.') {
                    var k = j - 2
                    while (k >= 0) {
                        val prev = before[k]
                        if (prev == '.') return mode
                        if (Character.isWhitespace(prev)) break
                        k--
                    }
                }
                return mode or CAP_MODE_SENTENCES
            }
        }
        return mode
    }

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

    internal enum class SessionPolicyAction { KEEP, END, RECREATE }

    /**
     * Decides how an active ComposerSession must react when `onStartInput` delivers updated
     * EditorInfo flags (e.g. `restartInput` toggling password, NO_SUGGESTIONS, or incognito).
     */
    internal fun sessionPolicyAction(
        inputType: Int,
        imeOptions: Int,
        currentSuggestionsAllowed: Boolean,
        currentLearningAllowed: Boolean,
    ): SessionPolicyAction {
        if (!supportsField(inputType)) return SessionPolicyAction.END
        val nextSuggestions = supportsSuggestions(inputType)
        val nextLearning = supportsLearning(inputType, imeOptions)
        return if (nextSuggestions != currentSuggestionsAllowed || nextLearning != currentLearningAllowed) {
            SessionPolicyAction.RECREATE
        } else {
            SessionPolicyAction.KEEP
        }
    }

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
