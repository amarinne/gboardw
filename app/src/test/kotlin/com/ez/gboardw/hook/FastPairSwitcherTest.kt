package com.ez.gboardw.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FastPairSwitcherTest {
    private val en = LanguageOption(entry = "entry-en", code = "EN", sublabel = "US", langTag = "en", isActive = false)
    private val vi = LanguageOption(entry = "entry-vi", code = "VI", sublabel = "Việt", langTag = "vi", isActive = false)
    private val ja = LanguageOption(entry = "entry-ja", code = "JA", sublabel = "日本", langTag = "ja", isActive = false)
    private val ru = LanguageOption(entry = "entry-ru", code = "RU", sublabel = "Рус", langTag = "ru", isActive = false)
    private val ko = LanguageOption(entry = "entry-ko", code = "KO", sublabel = "한국", langTag = "ko", isActive = false)
    private val zh = LanguageOption(entry = "entry-zh", code = "ZH", sublabel = "中文", langTag = "zh", isActive = false)

    private val sixLanguages = listOf(en, vi, ja, ru, ko, zh)

    @Test
    fun globeShortTapLocksToEnViPairEvenWithSixLanguagesEnabled() {
        val switcher = FastPairSwitcher()
        switcher.onHostActivated("en")
        assertEquals("en", switcher.effectiveLanguage("en"))
        assertFalse(switcher.virtualViMode)

        // Repeated short-taps alternate EN <-> VI instantly and never load JA/RU/KO/ZH.
        repeat(6) { idx ->
            val expectedVi = idx % 2 == 0
            val action = switcher.onGlobeShortTap(enabled = true, hostLang = "en", options = sixLanguages)
            assertEquals(PairAction.InstantToggle(toVi = expectedVi), action)
            assertEquals(expectedVi, switcher.virtualViMode)
            assertEquals(if (expectedVi) "vi" else "en", switcher.effectiveLanguage("en"))
            assertEquals(
                expectedVi,
                switcher.isEffectivelyVi(
                    enabled = true,
                    hostLang = "en",
                    hostImeId = "ime_english",
                    configuredIme = "ime_vietnamese",
                ),
            )
        }
        assertEquals(6, switcher.instantToggles)
    }

    @Test
    fun globeShortTapFromNativeViMovesOnceToEnHostThenTogglesInstantly() {
        val switcher = FastPairSwitcher()
        switcher.onHostActivated("vi")
        assertTrue(
            switcher.isEffectivelyVi(
                enabled = true,
                hostLang = "vi",
                hostImeId = "ime_vietnamese",
                configuredIme = "ime_vietnamese",
            ),
        )

        val first = switcher.onGlobeShortTap(enabled = true, hostLang = "vi", options = sixLanguages)
        assertEquals(PairAction.SwitchHost(en), first)

        switcher.onHostActivated("en")
        assertFalse(switcher.virtualViMode)
        assertEquals("en", switcher.effectiveLanguage("en"))

        val second = switcher.onGlobeShortTap(enabled = true, hostLang = "en", options = sixLanguages)
        assertEquals(PairAction.InstantToggle(toVi = true), second)
        assertTrue(switcher.virtualViMode)
    }

    @Test
    fun longHoldLoadsOtherLanguagesAndShortTapReturnsDirectlyToEnViPair() {
        val switcher = FastPairSwitcher()
        switcher.onHostActivated("en")

        // Enter Virtual VI via short-tap.
        assertEquals(
            PairAction.InstantToggle(toVi = true),
            switcher.onGlobeShortTap(enabled = true, hostLang = "en", options = sixLanguages),
        )

        // Long-hold popup selects Japanese.
        val toJa = switcher.onPopupSelect(enabled = true, hostLang = "en", chosen = ja, options = sixLanguages)
        assertEquals(PairAction.SwitchHost(ja), toJa)
        switcher.onHostActivated("ja")
        assertFalse(switcher.virtualViMode)
        assertEquals("ja", switcher.effectiveLanguage("ja"))

        // Short-tap Globe from Japanese jumps straight back to EN host restoring Virtual VI
        // (never cycles to RU, KO, or ZH).
        val backFromJa = switcher.onGlobeShortTap(enabled = true, hostLang = "ja", options = sixLanguages)
        assertEquals(PairAction.SwitchHost(en), backFromJa)
        switcher.onHostActivated("en")
        assertTrue(switcher.virtualViMode)
        assertEquals("vi", switcher.effectiveLanguage("en"))

        // Switch to EN, then long-hold to Russian, then short-tap Globe -> returns to EN (not VI).
        assertEquals(
            PairAction.InstantToggle(toVi = false),
            switcher.onGlobeShortTap(enabled = true, hostLang = "en", options = sixLanguages),
        )
        assertEquals(
            PairAction.SwitchHost(ru),
            switcher.onPopupSelect(enabled = true, hostLang = "en", chosen = ru, options = sixLanguages),
        )
        switcher.onHostActivated("ru")
        assertEquals(
            PairAction.SwitchHost(en),
            switcher.onGlobeShortTap(enabled = true, hostLang = "ru", options = sixLanguages),
        )
        switcher.onHostActivated("en")
        assertFalse(switcher.virtualViMode)
        assertEquals("en", switcher.effectiveLanguage("en"))
    }

    @Test
    fun popupSelectingViFromNonPairLoadsEnHostInVirtualViMode() {
        val switcher = FastPairSwitcher()
        switcher.onHostActivated("ko")

        val action = switcher.onPopupSelect(enabled = true, hostLang = "ko", chosen = vi, options = sixLanguages)
        assertEquals(PairAction.SwitchHost(en), action)

        switcher.onHostActivated("en")
        assertTrue(switcher.virtualViMode)
        assertEquals("vi", switcher.effectiveLanguage("en"))
    }

    @Test
    fun popupOnEnHostTogglesInstantlyAndNoOpsWhenAlreadyActive() {
        val switcher = FastPairSwitcher()
        switcher.onHostActivated("en")

        assertEquals(
            PairAction.NoOp,
            switcher.onPopupSelect(enabled = true, hostLang = "en", chosen = en.copy(isActive = true), options = sixLanguages),
        )
        assertEquals(
            PairAction.InstantToggle(toVi = true),
            switcher.onPopupSelect(enabled = true, hostLang = "en", chosen = vi, options = sixLanguages),
        )
        assertEquals(
            PairAction.NoOp,
            switcher.onPopupSelect(enabled = true, hostLang = "en", chosen = vi.copy(isActive = true), options = sixLanguages),
        )
        assertEquals(
            PairAction.InstantToggle(toVi = false),
            switcher.onPopupSelect(enabled = true, hostLang = "en", chosen = en, options = sixLanguages),
        )
    }

    @Test
    fun passthroughWhenDisabledOrMissingEnViPair() {
        val switcher = FastPairSwitcher()
        switcher.onHostActivated("en")

        assertEquals(
            PairAction.Passthrough,
            switcher.onGlobeShortTap(enabled = false, hostLang = "en", options = sixLanguages),
        )
        assertEquals(
            PairAction.Passthrough,
            switcher.onGlobeShortTap(enabled = true, hostLang = "en", options = listOf(en, ja)),
        )
        assertEquals(
            PairAction.SwitchHost(ja),
            switcher.onPopupSelect(enabled = false, hostLang = "en", chosen = ja, options = sixLanguages),
        )
    }

    @Test
    fun resetForDisabledClearsVirtualViAndPendingState() {
        val switcher = FastPairSwitcher()
        switcher.onHostActivated("en")
        switcher.onGlobeShortTap(enabled = true, hostLang = "en", options = sixLanguages)
        assertTrue(switcher.virtualViMode)

        switcher.resetForDisabled()
        assertFalse(switcher.virtualViMode)
        assertEquals("en", switcher.effectiveLanguage("en"))
    }
}
