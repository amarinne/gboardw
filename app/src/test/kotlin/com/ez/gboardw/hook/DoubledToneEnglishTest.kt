package com.ez.gboardw.hook

import org.junit.Assert.assertEquals
import org.junit.Test

/** R4-1: doubled tone keys inside English words must not eat a letter, and the
 *  keyboard must stay in the home language after the released word ends. */
class DoubledToneEnglishTest {
    private fun typed(keys: String): String {
        val f = UxAuditTest.Fixture()
        f.keys(keys)
        return f.backend.text
    }

    @Test fun englishWordsKeepTheEscapedToneKeyAtTheBoundary() {
        assertEquals("coffee ", typed("coffee "))
        assertEquals("assess ", typed("assess "))
        assertEquals("mississippi ", typed("mississippi "))
        assertEquals("offer ", typed("offer "))
    }

    @Test fun allCapsAcronymKeepsTheDoubledKey() {
        assertEquals("ASUS ", typed("ASUS "))
    }

    @Test fun controlsKeepTheirCurrentBehaviour() {
        assertEquals("boss ", typed("boss "))
        assertEquals("pass ", typed("pass "))
        assertEquals("class ", typed("class "))
        assertEquals("ăs ", typed("awss "))
        assertEquals("ấ ", typed("aas "))
    }

    @Test fun releasedEnglishWordReturnsToTheHomeLanguage() {
        assertEquals("coffee cà ", typed("coffee caf "))
        assertEquals("coffee chào ", typed("coffee chaof "))
    }
}
