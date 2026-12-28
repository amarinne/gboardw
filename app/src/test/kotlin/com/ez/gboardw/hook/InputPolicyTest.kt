package com.ez.gboardw.hook

import org.junit.Assert.*
import org.junit.Test

class InputPolicyTest {
    @Test fun normalAndNoSuggestionTextFieldsAreSupported() {
        for (type in listOf(1,0x20001,0x80001,0xa1,0x41)) assertTrue(InputPolicy.supportsField(type))
    }
    @Test fun passwordsEmailsUrlsAndNumericFieldsPassThrough() {
        for (type in listOf(0x81,0x91,0xe1,0xd1,0x21,0x11,2,3,4,0)) assertFalse(InputPolicy.supportsField(type))
    }
    @Test fun clipboardCaptureBlocksPasswordAndNoPersonalizedLearningFields() {
        // Text password, visible password, web password, and numeric PIN password (with or without extra flags).
        for (type in listOf(0x81, 0x91, 0xe1, 0x20081, 0x800e1, 0x12, 0x1012)) {
            assertTrue("Expected password field: 0x${type.toString(16)}", InputPolicy.isPasswordField(type))
            assertFalse("Must block clipboard capture for password: 0x${type.toString(16)}", InputPolicy.allowsClipboardCapture(type, 0))
        }
        // Incognito / no-personalized-learning blocks capture regardless of inputType.
        val noLearn = 0x1000000
        for (type in listOf(0, 1, 0x20001, 0x80001, 0x11, 0x21, 2)) {
            assertFalse(InputPolicy.isPasswordField(type))
            assertTrue(InputPolicy.allowsClipboardCapture(type, 0))
            assertFalse(InputPolicy.allowsClipboardCapture(type, noLearn))
        }
    }
    @Test fun physicalModifiersGesturesAndAlternatePayloadsPassThrough() {
        val letter = listOf(29 to "a")
        // Plain physical keys compose normally; shortcuts (Ctrl/Alt/Meta), gestures, and non-ASCII pass through.
        assertEquals('a',InputPolicy.key(true,0,letter))
        assertEquals('A',InputPolicy.key(true,1,listOf(29 to null)))
        assertNull(InputPolicy.key(true,4096,letter))
        assertNull(InputPolicy.key(false,4096,letter))
        assertNull(InputPolicy.key(false,0,listOf(-300 to "a")))
        assertNull(InputPolicy.key(false,0,listOf(29 to "ab")))
        assertNull(InputPolicy.key(false,0,letter+letter))
        assertNull(InputPolicy.key(false,0,listOf(29 to "🙂")))
        // Physical events carrying an explicit non-ASCII payload hand back to stock instead of falling back to US keycodes.
        assertNull(InputPolicy.key(true,0,listOf(33 to "é")))
        assertNull(InputPolicy.key(true,0,listOf(29 to "ab")))
    }
    @Test fun onlySupportedSingleKeyPayloadsReachTheEngine() {
        assertEquals('A',InputPolicy.key(false,0,listOf(29 to "A")))
        assertEquals('a',InputPolicy.key(false,0,listOf(-10043 to "a")))
        assertEquals('\b',InputPolicy.key(false,0,listOf(67 to null)))
        assertEquals(' ',InputPolicy.key(false,0,listOf(62 to " ")))
        for (c in ' '..'~') assertEquals(c,InputPolicy.key(false,0,listOf(29 to c.toString())))
        assertNull(InputPolicy.key(false,0,listOf(66 to "\n")))
        assertNull(InputPolicy.key(false,0,listOf(66 to " ")))
        assertNull(InputPolicy.key(false,0,listOf(61 to "\t")))
    }
    @Test fun separatorTextCoversPunctuationInEveryScriptButNotWordsEmojiOrControls() {
        for (text in listOf(" ", ".", "…", "“", "–", "₫", "+", "?!")) assertEquals(text, InputPolicy.separatorText(0, -10027, text))
        for (text in listOf("é", "1", "_", "🙂", "www.", "")) assertNull(text, InputPolicy.separatorText(0, 29, text))
        assertNull(InputPolicy.separatorText(0, -10001, "/"))   // keyboard switch
        assertNull(InputPolicy.separatorText(4096, 55, ","))    // Ctrl+comma
        assertNull(InputPolicy.separatorText(0, 66, " "))
    }
    @Test fun capsModeMatchesAndroidSentenceWordAndCharacterRules() {
        val capSentences = 1 or InputPolicy.CAP_MODE_SENTENCES
        val capWords = 1 or InputPolicy.CAP_MODE_WORDS
        val capChars = 1 or InputPolicy.CAP_MODE_CHARACTERS

        // Start of field and new lines capitalize; any typed letter immediately clears capsMode.
        assertEquals(InputPolicy.CAP_MODE_SENTENCES, InputPolicy.capsMode("", 0, capSentences))
        assertEquals(0, InputPolicy.capsMode("X", 1, capSentences))
        assertEquals(InputPolicy.CAP_MODE_SENTENCES, InputPolicy.capsMode("Xin chào\n", 9, capSentences))
        assertEquals(InputPolicy.CAP_MODE_SENTENCES, InputPolicy.capsMode("Xin chào\n  ", 11, capSentences))
        assertEquals(0, InputPolicy.capsMode("Xin chào\nX", 10, capSentences))
        assertEquals(0, InputPolicy.capsMode("Xin chào ", 9, capSentences))

        // Sentence boundaries (., ?, ! + space, including quotes) capitalize; abbreviations (e.g. ) do not.
        assertEquals(0, InputPolicy.capsMode("Xin.", 4, capSentences))
        assertEquals(InputPolicy.CAP_MODE_SENTENCES, InputPolicy.capsMode("Xin. ", 5, capSentences))
        assertEquals(InputPolicy.CAP_MODE_SENTENCES, InputPolicy.capsMode("Xin? ", 5, capSentences))
        assertEquals(InputPolicy.CAP_MODE_SENTENCES, InputPolicy.capsMode("Xin! ", 5, capSentences))
        assertEquals(InputPolicy.CAP_MODE_SENTENCES, InputPolicy.capsMode("Xin.\" ", 6, capSentences))
        assertEquals(InputPolicy.CAP_MODE_SENTENCES, InputPolicy.capsMode("Xin. \"", 6, capSentences))
        assertEquals(0, InputPolicy.capsMode("e.g. ", 5, capSentences))

        // Truncated snapshots far inside a document do not falsely treat index 0 as document start,
        // while newlines inside the window still trigger sentence capitalization.
        assertEquals(0, InputPolicy.capsMode("", 500, capSentences))
        assertEquals(0, InputPolicy.capsMode("   ", 500, capSentences))
        assertEquals(InputPolicy.CAP_MODE_SENTENCES, InputPolicy.capsMode("...tail\n", 500, capSentences))
        assertEquals(0, InputPolicy.capsMode("...tail\nX", 501, capSentences))

        // CAP_WORDS and CAP_CHARACTERS.
        assertEquals(InputPolicy.CAP_MODE_WORDS, InputPolicy.capsMode("Xin ", 4, capWords))
        assertEquals(0, InputPolicy.capsMode("Xin C", 5, capWords))
        assertEquals(InputPolicy.CAP_MODE_CHARACTERS, InputPolicy.capsMode("AB", 2, capChars))

        // Respects user auto-cap preference and unsupported/no-cap fields.
        assertEquals(0, InputPolicy.capsMode("", 0, capSentences, autoCapEnabled = false))
        assertEquals(0, InputPolicy.capsMode("Xin. ", 5, capSentences, autoCapEnabled = false))
        assertEquals(0, InputPolicy.capsMode("", 0, 1))
        assertEquals(0, InputPolicy.capsMode("", 0, 0x81 or InputPolicy.CAP_MODE_SENTENCES))
        assertEquals(0, InputPolicy.capsMode("", 0, 0x11 or InputPolicy.CAP_MODE_SENTENCES))
    }

    @Test fun sessionPolicyActionDetectsNoSuggestionsIncognitoAndUnsupportedTransitions() {
        val normal = 0x00001
        val noSuggestions = 0x80001
        val password = 0x00081
        val noLearn = 0x1000000

        // Unchanged normal field keeps existing session.
        assertEquals(
            InputPolicy.SessionPolicyAction.KEEP,
            InputPolicy.sessionPolicyAction(normal, 0, currentSuggestionsAllowed = true, currentLearningAllowed = true),
        )
        // Switching to password/email/URL ends session immediately.
        assertEquals(
            InputPolicy.SessionPolicyAction.END,
            InputPolicy.sessionPolicyAction(password, 0, currentSuggestionsAllowed = true, currentLearningAllowed = true),
        )
        // Tightening to NO_SUGGESTIONS or IME_FLAG_NO_PERSONALIZED_LEARNING recreates session with updated flags.
        assertEquals(
            InputPolicy.SessionPolicyAction.RECREATE,
            InputPolicy.sessionPolicyAction(noSuggestions, 0, currentSuggestionsAllowed = true, currentLearningAllowed = true),
        )
        assertEquals(
            InputPolicy.SessionPolicyAction.RECREATE,
            InputPolicy.sessionPolicyAction(normal, noLearn, currentSuggestionsAllowed = true, currentLearningAllowed = true),
        )
        // Once recreated for incognito, subsequent restarts in the same incognito field keep the session.
        assertEquals(
            InputPolicy.SessionPolicyAction.KEEP,
            InputPolicy.sessionPolicyAction(normal, noLearn, currentSuggestionsAllowed = true, currentLearningAllowed = false),
        )
        // Leaving incognito back to normal recreates session so learning resumes.
        assertEquals(
            InputPolicy.SessionPolicyAction.RECREATE,
            InputPolicy.sessionPolicyAction(normal, 0, currentSuggestionsAllowed = true, currentLearningAllowed = false),
        )
    }
}
