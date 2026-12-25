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
}
