package com.ez.gboardw.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FastPairSwitcherTest {
    @get:Rule val temp = TemporaryFolder()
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

    @Test
    fun pendingVirtualViOnEnHostIsConsistentBeforeActivateAndClearsOnToggleOrPopupEn() {
        val switcher = FastPairSwitcher()
        switcher.onHostActivated("ko")

        // User selects VI from KO -> queues SwitchHost(en) with pendingVirtualViOnEnActivate = true.
        assertEquals(
            PairAction.SwitchHost(en),
            switcher.onPopupSelect(enabled = true, hostLang = "ko", chosen = vi, options = sixLanguages),
        )
        assertEquals(true, switcher.pendingVirtualViOnEnActivate)
        // Before LatinIme(en).activate() fires, switcher already reports effective "vi" on host "en".
        assertEquals("vi", switcher.effectiveLanguage("en"))

        // If user taps EN in popup before activate(), it toggles to EN and clears pending VI (never NoOp).
        assertEquals(
            PairAction.InstantToggle(toVi = false),
            switcher.onPopupSelect(enabled = true, hostLang = "en", chosen = en, options = sixLanguages, currentEntry = en.entry),
        )
        assertNull(switcher.pendingVirtualViOnEnActivate)
        assertFalse(switcher.virtualViMode)

        // Same scenario with Globe short-tap before activate(): toggles from pending VI to EN.
        switcher.onHostActivated("ko")
        switcher.onPopupSelect(enabled = true, hostLang = "ko", chosen = vi, options = sixLanguages)
        assertEquals(
            PairAction.InstantToggle(toVi = false),
            switcher.onGlobeShortTap(enabled = true, hostLang = "en", options = sixLanguages),
        )
        assertNull(switcher.pendingVirtualViOnEnActivate)
        assertFalse(switcher.virtualViMode)

        // Tapping VI again in popup while pendingVirtualViOnEnActivate==true is NoOp (not redundant toggle).
        switcher.onHostActivated("ko")
        switcher.onPopupSelect(enabled = true, hostLang = "ko", chosen = vi, options = sixLanguages)
        assertTrue(switcher.isViOnEnHost())
        val togglesBefore = switcher.instantToggles
        assertEquals(
            PairAction.NoOp,
            switcher.onPopupSelect(enabled = true, hostLang = "en", chosen = vi, options = sixLanguages, currentEntry = en.entry),
        )
        assertEquals(togglesBefore, switcher.instantToggles)

        // Switching to JA while pendingVirtualViOnEnActivate==true preserves lastPairWasVi=true.
        assertEquals(
            PairAction.SwitchHost(ja),
            switcher.onPopupSelect(enabled = true, hostLang = "en", chosen = ja, options = sixLanguages, currentEntry = en.entry),
        )
        assertTrue(switcher.lastPairWasVi)
    }

    @Test
    fun processDeathPersistenceAndRemovedViGuard() {
        val stateFile = temp.newFile("pair_state.properties")
        val beforeDeath = FastPairSwitcher()
        beforeDeath.onHostActivated("en")
        beforeDeath.onGlobeShortTap(enabled = true, hostLang = "en", options = sixLanguages)
        assertTrue(beforeDeath.virtualViMode)
        assertTrue(beforeDeath.lastPairWasVi)
        beforeDeath.saveToFile(stateFile)

        // Fresh instance after process restart restores Virtual VI cleanly on EN host.
        val afterRestart = FastPairSwitcher()
        afterRestart.loadFromFile(stateFile)
        assertTrue(afterRestart.virtualViMode)
        assertTrue(afterRestart.lastPairWasVi)
        afterRestart.onHostActivated("en", en.entry, hasViEnabled = true)
        assertTrue(afterRestart.virtualViMode)
        assertEquals("vi", afterRestart.effectiveLanguage("en"))

        // If Vietnamese was removed from Gboard settings, activating EN exits Virtual VI cleanly.
        afterRestart.onHostActivated("en", en.entry, hasViEnabled = false)
        assertFalse(afterRestart.virtualViMode)
        assertFalse(afterRestart.lastPairWasVi)
        assertEquals("en", afterRestart.effectiveLanguage("en"))
    }

    @Test
    fun stockSwitchToAnotherLanguageReportsThatVirtualViMustBeSavedAsOff() {
        val stateFile = temp.newFile("stock_switch.properties")
        val live = FastPairSwitcher()
        live.onHostActivated("en")
        live.onGlobeShortTap(enabled = true, hostLang = "en", options = sixLanguages)
        live.saveToFile(stateFile)

        // Stock Gboard (not our popup) switches to Japanese: the saved mode must follow.
        assertTrue(live.onHostActivated("ja", "entry-ja"))
        live.saveToFile(stateFile)
        val afterRestart = FastPairSwitcher().apply { loadFromFile(stateFile) }
        assertFalse(afterRestart.virtualViMode)
        assertTrue(afterRestart.lastPairWasVi)

        // Nothing changed, so nothing needs saving.
        assertFalse(live.onHostActivated("ja", "entry-ja"))
        assertFalse(live.onHostActivated("ko", "entry-ko"))
    }

    @Test
    fun multiVariantViAllowsSelectingSecondaryViLayoutFromVirtualVi() {
        val viTelex = LanguageOption(entry = "entry-vi-telex", code = "VI", sublabel = "Việt", langTag = "vi", isActive = false)
        val viVni = LanguageOption(entry = "entry-vi-vni", code = "VI", sublabel = "VNI", langTag = "vi", isActive = false)
        val options = listOf(en, viTelex, viVni, ja)

        val switcher = FastPairSwitcher()
        switcher.onHostActivated("en", en.entry)

        // User explicitly selects secondary VI (VNI) from popup.
        assertEquals(
            PairAction.SwitchHost(viVni),
            switcher.onPopupSelect(enabled = true, hostLang = "en", chosen = viVni, options = options, currentEntry = en.entry),
        )
        switcher.onHostActivated("vi", viVni.entry)

        // Short-tap Globe returns to EN, then another short-tap enters Virtual VI (Telex).
        assertEquals(
            PairAction.SwitchHost(en),
            switcher.executeGlobeShortTap(enabled = true, hostLang = "vi", options = options, currentEntry = viVni.entry) { true },
        )
        switcher.onHostActivated("en", en.entry)
        assertEquals(
            PairAction.InstantToggle(toVi = true),
            switcher.executeGlobeShortTap(enabled = true, hostLang = "en", options = options, currentEntry = en.entry) { true },
        )
        assertTrue(switcher.virtualViMode)

        // From Virtual VI, tapping primary VI (Telex) is NoOp, while explicitly picking VNI MUST SwitchHost(viVni).
        assertEquals(
            PairAction.NoOp,
            switcher.onPopupSelect(enabled = true, hostLang = "en", chosen = viTelex, options = options, currentEntry = en.entry),
        )
        assertEquals(
            PairAction.SwitchHost(viVni),
            switcher.onPopupSelect(enabled = true, hostLang = "en", chosen = viVni, options = options, currentEntry = en.entry),
        )
    }

    @Test
    fun languageSwitchLoaderGateSuppressesLoaderWhenHostSwitchSettlesSynchronously() {
        val gate = LanguageSwitchLoaderGate()
        var loaderCalls = 0

        // Synchronous switchTo() settles inside switchCall (e.g. non-Latin onSettled or sync LatinIme.activate).
        assertTrue(gate.runSwitch(
            switchCall = { gate.markSettled(); true },
            onStillPending = { loaderCalls++ },
        ))
        assertEquals("Synchronously settled switch must never schedule a stale 1.8s loader", 0, loaderCalls)

        // Asynchronous switchTo() stays pending until markSettled() arrives.
        var capturedToken = -1L
        assertTrue(gate.runSwitch(
            switchCall = { true },
            onStillPending = { token -> capturedToken = token; loaderCalls++ },
        ))
        assertEquals(1, loaderCalls)
        assertTrue(gate.isPending(capturedToken))
        gate.markSettled()
        assertFalse(gate.isPending(capturedToken))

        // Failed switchTo() never schedules loader.
        assertFalse(gate.runSwitch(
            switchCall = { false },
            onStillPending = { loaderCalls++ },
        ))
        assertEquals(1, loaderCalls)
    }

    @Test
    fun instantToggleGuardProtectsBurstEnglishTypingAndShiftAfterToggle() {
        val guard = InstantToggleGuard()

        // VI -> EN followed immediately by English letter 't': must NOT resetInputContext or clearForce.
        val g1 = guard.begin(toVi = false)
        assertFalse(guard.onUserKeyPress(isNonInsertingControl = false))
        val p1 = guard.consume(g1, hadStrip = true, supportsSuggestions = true)!!
        assertTrue(p1.syncSpacebarDecorator)
        assertFalse("Must not handOffToHostNextWord over live EN typing", p1.handOffHostNextWord)
        assertFalse("Must not clearForce over live EN typing", p1.clearStripForce)

        // VI -> EN followed by manual Shift tap: preserve manual Shift (no resetInputContext), clear stale VI strip.
        val g2 = guard.begin(toVi = false)
        assertFalse(guard.onUserKeyPress(isNonInsertingControl = true))
        val p2 = guard.consume(g2, hadStrip = true, supportsSuggestions = true)!!
        assertTrue(p2.syncSpacebarDecorator)
        assertFalse("Must not resetInputContext and clear user's manual Shift", p2.handOffHostNextWord)
        assertTrue("Should clear stale VI strip via clearForce without resetting Shift", p2.clearStripForce)

        // VI -> EN with no burst keystroke: normal handoff to Delight5 EN next-word.
        val g3 = guard.begin(toVi = false)
        val p3 = guard.consume(g3, hadStrip = true, supportsSuggestions = true)!!
        assertTrue(p3.syncSpacebarDecorator)
        assertTrue(p3.handOffHostNextWord)
        assertFalse(p3.clearStripForce)

        // EN -> VI followed by Shift tap: must NOT cancel finishComposing/strip refresh, but skip resetHostContext.
        val g4 = guard.begin(toVi = true)
        assertFalse("Shift must not cancel EN->VI deferred cleanup", guard.onUserKeyPress(isNonInsertingControl = true))
        val p4 = guard.consume(g4, hadStrip = false, supportsSuggestions = true)!!
        assertTrue(p4.finishComposing)
        assertTrue(p4.refreshBeforeAndStrip)
        assertFalse("Must preserve manual Shift after EN->VI toggle", p4.resetHostContext)

        // EN -> VI followed by real letter press: cancels deferred cleanup immediately.
        val g5 = guard.begin(toVi = true)
        assertTrue(guard.onUserKeyPress(isNonInsertingControl = false))
        assertNull(guard.consume(g5, hadStrip = false, supportsSuggestions = true))
    }

    @Suppress("unused")
    private class DummySpacebarDecorator {
        @JvmField var keyView: Any? = null
        fun update() {}
    }

    @Test
    fun spacebarLabelControllerDoesNotPoisonSavedEnglishLabelFromNonEnglishHost() {
        val controller = SpacebarLabelController(
            updateMethod = DummySpacebarDecorator::class.java.getDeclaredMethod("update"),
            spacebarField = DummySpacebarDecorator::class.java.getDeclaredField("keyView"),
        )
        // Normal English label captured when hostLang == "en".
        assertNull(controller.updateLabelText("English (US)", isVirtualVi = false, hostLang = "en"))
        assertEquals("English (US)", controller.savedEnglishLabel)

        // Transitioning from JA -> pending Virtual VI while hostLang is still "ja" must NEVER
        // overwrite savedEnglishLabel with "日本語".
        assertEquals(
            SpacebarLabelController.VI_LABEL,
            controller.updateLabelText("日本語", isVirtualVi = true, hostLang = "ja"),
        )
        assertEquals("English (US)", controller.savedEnglishLabel)

        // Full EN -> JA -> pending Virtual VI -> EN transition sequence where lastLanguage lags
        // behind the synchronous host switch:
        // 1) EN -> JA with lastLanguage="en", targetSwitchLang="ja": outgoing/incoming JA label must NOT poison savedEnLabel.
        val enToJaHost = SpacebarLabelController.resolveHostLanguage(
            lastLanguage = "en",
            targetSwitchLang = "ja",
            liveEntryLang = "ja",
        )
        assertEquals("ja", enToJaHost)
        assertNull(controller.updateLabelText("日本語", isVirtualVi = false, hostLang = enToJaHost))
        assertEquals("English (US)", controller.savedEnglishLabel)

        // 2) JA -> pending Virtual VI before host entry flips (liveEntryLang still "ja"): outgoing JA decorator ignored.
        val jaOutgoing = SpacebarLabelController.resolveHostLanguage(
            lastLanguage = "ja",
            targetSwitchLang = "en",
            liveEntryLang = "ja",
        )
        assertEquals("ja", jaOutgoing)
        assertEquals(
            SpacebarLabelController.VI_LABEL,
            controller.updateLabelText("日本語", isVirtualVi = true, hostLang = jaOutgoing),
        )
        assertEquals("English (US)", controller.savedEnglishLabel)

        // 3) JA -> pending Virtual VI after host entry flips to "en" (lastLanguage still "ja"):
        //    incoming English decorator IS captured (even recovering a fresh controller) and replaced with VI_LABEL.
        val fresh = SpacebarLabelController(
            updateMethod = DummySpacebarDecorator::class.java.getDeclaredMethod("update"),
            spacebarField = DummySpacebarDecorator::class.java.getDeclaredField("keyView"),
        )
        val jaToVirtualViEn = SpacebarLabelController.resolveHostLanguage(
            lastLanguage = "ja",
            targetSwitchLang = "en",
            liveEntryLang = "en",
        )
        assertEquals("en", jaToVirtualViEn)
        assertEquals(
            SpacebarLabelController.VI_LABEL,
            fresh.updateLabelText("English (US)", isVirtualVi = true, hostLang = jaToVirtualViEn),
        )
        assertEquals("English (US)", fresh.savedEnglishLabel)
    }
}
