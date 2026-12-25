package com.ez.gboardw.hook

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class HostSwitchScopeTest {
    private val en = Locale.ENGLISH
    private val ja = Locale.JAPANESE
    private val ko = Locale.KOREAN

    @Test fun nestedSwitchKeepsTheOuterLocalesAndOnlyTheLastSwitchSettles() {
        val scope = HostSwitchScope()
        val settled = ArrayList<String>()
        scope.run(en, ja, proceed = {
            scope.run(ja, ko, proceed = { assertEquals(ja, scope.previous) }) { settled += "ko"; scope.clearNext() }
            // LatinIme clears its view pool after the nested call returned.
            assertEquals(en, scope.previous)
        }) { settled += "ja" }
        assertEquals("The host ended on Korean", listOf("ko"), settled)
        assertNull(scope.previous)
    }

    @Test fun failedNestedSwitchLeavesTheOuterSwitchInCharge() {
        val scope = HostSwitchScope()
        val settled = ArrayList<String>()
        scope.run(en, ja, proceed = {
            runCatching { scope.run(ja, ko, proceed = { error("host rejected") }) { settled += "ko" } }
            assertEquals(en, scope.previous)
            assertEquals(ja, scope.next)
        }) { settled += "ja" }
        assertEquals(listOf("ja"), settled)

        runCatching { scope.run(ja, ko, proceed = { error("host rejected") }) { settled += "ko" } }
        assertEquals(listOf("ja"), settled)
        assertEquals(ja, scope.next)
    }
}
