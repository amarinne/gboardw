package com.ez.gboardw.hook

import com.ez.gboardw.engine.GuardedHost
import org.junit.Assert.*
import org.junit.Test

/**
 * End-to-end model of Gboard's InputBundle auto-cap controller (`pdt`) and Shift handler (`pex`)
 * when `LatinIme.v() == true` (so `onUpdateSelection` skips `pdt.e()` and relies solely on
 * `editor.updateAutoCapState(int)`).
 */
class AutoCapTest {
    private class CapEditor {
        val delegate = UxAuditTest.Backend()
        val text get() = delegate.text
        val cursor get() = delegate.cursor
        var autoCapCalls = mutableListOf<Int>()
        var onAutoCap: ((Int) -> Unit)? = null
        fun snapshot(before: Int, after: Int, flags: Int): BridgeSnapshot = delegate.snapshot(before, after, flags)
        fun patch(before: Int, after: Int, value: CharSequence, a: Boolean, b: Boolean) = delegate.patch(before, after, value, a, b)
        fun finish() = delegate.finish()
        fun stock(value: String) = delegate.stock(value)
        fun backspace() = delegate.backspace()
        @Suppress("unused")
        fun updateAutoCapState(mode: Int) {
            autoCapCalls += mode
            onAutoCap?.invoke(mode)
        }
    }

    private class CapIme(@JvmField var editor: CapEditor)

    private class GboardAutoCapHarness(
        val inputType: Int = 1 or InputPolicy.CAP_MODE_SENTENCES,
        var autoCapEnabled: Boolean = true,
        val enableAutoCapSync: Boolean = true,
    ) {
        val backend = CapEditor()
        val ime = CapIme(backend)
        val callback = UxAuditTest.Callback(backend.delegate)
        val manager = UxAuditTest.Manager(callback)
        val access: Access
        val autoCapBridge: AutoCapBridge
        val session: ComposerSession

        // Faithful model of Gboard's `pdt` + `pex`:
        // - `pdtAutoCapMode` (`pdt.b`): last value pushed via `editor.updateAutoCapState(int)`.
        // - `autoShift`: auto-shift state (`2199023255552L`).
        // - `manualShift`: single manual Shift tap (`65L`).
        // - `capsLock`: double-tap Shift lock (`3L`).
        var pdtAutoCapMode: Int = 0
        var autoShift: Boolean = false
        var manualShift: Boolean = false
        var capsLock: Boolean = false
        var virtualVi: Boolean = true

        val isShifted: Boolean get() = autoShift || manualShift || capsLock

        init {
            val methods = mutableMapOf<String, java.lang.reflect.Method>()
            val fields = mutableMapOf<String, java.lang.reflect.Field>()
            fun m(role: String, c: Class<*>, name: String, vararg args: Class<*>) {
                methods[role] = c.getMethod(name, *args)
            }
            fun f(role: String, c: Class<*>, name: String) {
                fields[role] = c.getField(name)
            }
            val e = FakeEvent::class.java
            val c = FakeComposer::class.java
            val cb = UxAuditTest.Callback::class.java
            val man = UxAuditTest.Manager::class.java
            m("composerAccept", c, "accepts", e)
            m("composerDispatch", c, "event", e)
            m("composerReset", c, "reset")
            m("composerContext", c, "context", FakeReason::class.java)
            m("composerPending", c, "pending")
            m("composerOverride", c, "overrides", e)
            m("ownChange", FakeReasons::class.java, "own", FakeReason::class.java)
            m("physical", e, "physical")
            m("select", man, "select", c)
            m("retire", man, "retire", c)
            m("begin", cb, "begin")
            m("compose", cb, "compose", String::class.java)
            m("commit", cb, "commit", String::class.java)
            m("clearSuggestions", cb, "clear")
            m("surroundingText", CapEditor::class.java, "snapshot", Integer.TYPE, Integer.TYPE, Integer.TYPE)
            m("replaceText", CapEditor::class.java, "patch", Integer.TYPE, Integer.TYPE, CharSequence::class.java,
                java.lang.Boolean.TYPE, java.lang.Boolean.TYPE)
            m("snapshotBefore", BridgeSnapshot::class.java, "left")
            m("snapshotSelected", BridgeSnapshot::class.java, "selection")
            m("snapshotAfter", BridgeSnapshot::class.java, "right")
            f("snapshotOffset", BridgeSnapshot::class.java, "offset")
            f("editor", CapIme::class.java, "editor")
            f("active", man, "active")
            f("callback", man, "callback")
            f("eventKind", e, "kind")
            f("press", FakeKind::class.java, "PRESS")
            f("actions", e, "actions")
            f("modifiers", e, "modifiers")
            f("code", FakeAction::class.java, "code")
            f("payload", FakeAction::class.java, "payload")
            access = Access(methods, fields)
            autoCapBridge = requireNotNull(AutoCapBridge.from(access))
            callback.onBegin = { manager.reset() }
            backend.onAutoCap = { mode -> applyPdzUpdate(mode) }
            session = ComposerSession(
                ime = ime,
                manager = manager,
                access = access,
                onExternalContextChanged = { autoCapBridge.reset() },
                onAutoCapSync = if (enableAutoCapSync) {
                    { before, caret ->
                        val mode = InputPolicy.capsMode(before, caret, inputType, autoCapEnabled)
                        autoCapBridge.update(ime, mode)
                    }
                } else null,
            ) { GuardedHost(AndroidEditor(ime, it, access)) }
            // Initial field activation runs `pdt.e()` + `pdt.b()`.
            hostRecomputeCapsFromBuffer()
        }

        /** Mirrors `pdz.G(int)` -> `pdt.b = mode; pex.a(mode != 0)`. */
        private fun applyPdzUpdate(mode: Int) {
            pdtAutoCapMode = mode
            applyPexShiftState(mode != 0)
        }

        /** Mirrors `pex.l(j, z)`: preserves Caps Lock (`3L`), clears/sets auto-shift otherwise. */
        private fun applyPexShiftState(wantAutoShift: Boolean) {
            if (capsLock) return
            if (!wantAutoShift) {
                autoShift = false
                manualShift = false
            } else if (!manualShift) {
                autoShift = true
            }
        }

        /** Mirrors `gco.h()` when Delight5 handles an event (e.g. field activate or Enter). */
        private fun hostRecomputeCapsFromBuffer() {
            val mode = InputPolicy.capsMode(backend.text.substring(0, backend.cursor), backend.cursor, inputType, autoCapEnabled)
            deliverExternalAutoCap(mode)
        }

        /** Mirrors `EngineHook`'s `pai.G(int)` hook for external (Delight5 / LatinIme.fR) calls. */
        fun deliverExternalAutoCap(mode: Int) {
            if (!autoCapBridge.isInsideBridgeCall && session.historyRetained &&
                autoCapBridge.shouldSuppressExternal(mode)) {
                return
            }
            autoCapBridge.onExternalUpdate(mode)
            applyPdzUpdate(mode)
        }

        fun tapShift() {
            if (capsLock) {
                capsLock = false
                manualShift = false
                autoShift = false
                deliverExternalAutoCap(0)
            } else if (autoShift || manualShift) {
                autoShift = false
                manualShift = false
                // Mirrors `LatinIme.fR` turning off caps when user manually unshifts.
                deliverExternalAutoCap(0)
            } else {
                manualShift = true
                // Mirrors `LatinIme.fR` calling `gco.h()` with 8192 after manual shift on.
                deliverExternalAutoCap(InputPolicy.CAP_MODE_WORDS)
            }
        }

        fun doubleTapShiftCapsLock() {
            autoShift = false
            manualShift = false
            capsLock = true
            deliverExternalAutoCap(InputPolicy.CAP_MODE_CHARACTERS)
        }

        /** Simulates soft-key tap using the keyboard's CURRENT Shift state (`isShifted`). */
        fun tapKey(baseChar: Char) {
            val delivered = if (baseChar in 'a'..'z' && isShifted) baseChar.uppercaseChar() else baseChar
            val code = when (delivered) {
                '\b' -> 67
                '\n' -> 66
                ' ' -> 62
                else -> 29
            }
            val payload: Any? = when (delivered) {
                '\b', '\n' -> null
                else -> delivered.toString()
            }
            val event = FakeEvent(FakeKind.PRESS, arrayOf(FakeAction(code, payload)))
            val shiftBefore = Triple(autoShift, manualShift, capsLock)

            // Same order as EngineHook's `LatinIme.handle` hook.
            var handled = session.beforeHostHandle(event)
            if (!handled && virtualVi) {
                handled = session.commitSeparatorAfterHostWord(event)
                if (!handled && session.isEnterAfterHostWord(event)) {
                    backend.finish()
                    backend.stock("\n")
                    // Mirrors `scheduleDeferredStripSync(refreshBefore = true, syncAutoCap = true)`.
                    if (enableAutoCapSync) {
                        session.refreshBeforeFromEditor()
                        val mode = InputPolicy.capsMode(session.lastBefore(), session.lastReadCaret, inputType, autoCapEnabled)
                        autoCapBridge.update(ime, mode)
                    }
                    return
                }
            }
            if (!handled) {
                val decided = session.overrideAccept(event)
                if (decided == true) {
                    handled = session.beforeDispatch(event) ?: (manager.active?.let {
                        val ok = it.event(event)
                        if (!ok) manager.retire(it)
                        ok
                    } ?: false)
                }
            }
            if (!handled) {
                // Handled by stock LatinIme (e.g. Enter or unowned Backspace).
                when (delivered) {
                    '\b' -> backend.backspace()
                    '\n' -> backend.stock("\n")
                    else -> backend.stock(delivered.toString())
                }
                hostRecomputeCapsFromBuffer()
            }

            // Mirrors `pex.h(event)` at the end of `pkl.dQ`: if Shift wasn't changed during the
            // event, re-apply `pdtAutoCapMode != 0`! THIS is what kept Shift latched in the bug.
            val shiftAfter = Triple(autoShift, manualShift, capsLock)
            if (shiftBefore == shiftAfter) {
                applyPexShiftState(pdtAutoCapMode != 0)
            }
        }

        fun tapKeys(seq: String) = seq.forEach(::tapKey)

        fun typeHostWord(word: String) {
            backend.stock(word)
            hostRecomputeCapsFromBuffer()
        }
    }

    @Test fun firstWordOnEmptyFieldAndNewLineDoesNotStayAllCaps() {
        val h = GboardAutoCapHarness()
        assertTrue("Auto-cap should start ON on empty field", h.isShifted)
        h.tapKeys("xin chaof\nxin chaof")
        assertEquals("Xin chào\nXin chào", h.backend.text)
        assertFalse("Shift must be OFF after lowercase letters", h.isShifted)
    }

    @Test fun reproducesStickyAllCapsBugWhenAutoCapSyncIsDisabled() {
        val broken = GboardAutoCapHarness(enableAutoCapSync = false)
        broken.tapKeys("xin chaof\nxin")
        assertEquals("XIN CHÀO\nXIN", broken.backend.text)
        assertTrue("Without auto-cap sync, Shift stays latched ON", broken.isShifted)
    }

    @Test fun sentencePunctuationAndSpaceTurnAutoCapBackOnThenOffAfterFirstLetter() {
        val h = GboardAutoCapHarness()
        h.tapKeys("xin chaof. tooi laf")
        assertEquals("Xin chào. Tôi là", h.backend.text)
        assertFalse(h.isShifted)

        h.tapKeys("! tieeps?")
        assertEquals("Xin chào. Tôi là! Tiếp?", h.backend.text)
        assertFalse(h.isShifted)
        h.tapKeys(" dduwocj")
        assertEquals("Xin chào. Tôi là! Tiếp? Được", h.backend.text)
        assertFalse(h.isShifted)
    }

    @Test fun backspaceToEmptyLineRestoresAutoCapAndBackspaceFromSpaceAfterPeriodClearsIt() {
        val h = GboardAutoCapHarness()
        h.tapKeys("xin\b\b\b")
        assertEquals("", h.backend.text)
        assertTrue("Deleting back to empty field must re-enable auto-cap", h.isShifted)
        h.tapKeys("chaof")
        assertEquals("Chào", h.backend.text)
        assertFalse(h.isShifted)

        h.tapKeys(". ")
        assertTrue("Space after period must enable auto-cap", h.isShifted)
        h.tapKey('\b')
        assertEquals("Chào.", h.backend.text)
        assertFalse("Deleting space after period must turn auto-cap back off", h.isShifted)
    }

    @Test fun manualShiftMidSentenceCapitalizesOneLetterAndCapsLockStaysLocked() {
        val h = GboardAutoCapHarness()
        h.tapKeys("xin ")
        assertFalse(h.isShifted)

        h.tapShift()
        assertTrue(h.isShifted)
        h.tapKeys("vieetj ")
        assertEquals("Xin Việt ", h.backend.text)
        assertFalse("Manual single Shift must clear after first letter", h.isShifted)

        h.doubleTapShiftCapsLock()
        h.tapKeys("vieetj nam")
        assertEquals("Xin Việt VIỆT NAM", h.backend.text)
        assertTrue("Caps Lock must remain active across words", h.capsLock)

        h.tapShift()
        assertFalse(h.isShifted)
        h.tapKeys(" nha")
        assertEquals("Xin Việt VIỆT NAM nha", h.backend.text)
    }

    @Test fun manualShiftOffAfterSentenceBoundaryStaysLowercase() {
        val h = GboardAutoCapHarness()
        h.tapKeys("xin. ")
        assertTrue(h.isShifted)
        h.tapShift()
        assertFalse(h.isShifted)
        h.tapKeys("nhes")
        assertEquals("Xin. nhé", h.backend.text)
    }

    @Test fun staleDelight5ExternalAutoCapCallbackDoesNotFlipShiftBackOnMidWord() {
        val h = GboardAutoCapHarness()
        h.tapKey('x')
        assertEquals("X", h.backend.text)
        assertFalse(h.isShifted)
        // Simulate stale off-thread Delight5 `gco.h()` firing from the pre-'X' buffer.
        h.deliverExternalAutoCap(InputPolicy.CAP_MODE_WORDS)
        assertFalse("Stale Delight5 auto-cap must be suppressed while composer owns word", h.isShifted)
        h.tapKeys("in")
        assertEquals("Xin", h.backend.text)
    }

    @Test fun hostWordFollowedByEnterOrPeriodSeparatorUpdatesAutoCapCleanly() {
        val h = GboardAutoCapHarness()
        h.typeHostWord("wrold")
        assertFalse(h.isShifted)
        h.tapKey('\n')
        assertTrue("Enter after host word must enable auto-cap on new line", h.isShifted)
        h.tapKeys("xin")
        assertEquals("wrold\nXin", h.backend.text)
        assertFalse(h.isShifted)

        val h2 = GboardAutoCapHarness()
        h2.typeHostWord("wrold")
        h2.tapKeys(". xin")
        assertEquals("wrold. Xin", h2.backend.text)
        assertFalse(h2.isShifted)
    }

    @Test fun capWordsCapCharactersAndDisabledAutoCapPreferenceAreRespected() {
        val words = GboardAutoCapHarness(inputType = 1 or InputPolicy.CAP_MODE_WORDS)
        words.tapKeys("xin chaof banj")
        assertEquals("Xin Chào Bạn", words.backend.text)

        val allCaps = GboardAutoCapHarness(inputType = 1 or InputPolicy.CAP_MODE_CHARACTERS)
        allCaps.tapKeys("xin chaof")
        assertEquals("XIN CHÀO", allCaps.backend.text)
        assertTrue(allCaps.isShifted)

        val disabled = GboardAutoCapHarness(autoCapEnabled = false)
        assertFalse(disabled.isShifted)
        disabled.tapKeys("xin chaof. tooi")
        assertEquals("xin chào. tôi", disabled.backend.text)
        assertFalse(disabled.isShifted)
    }

    @Test fun acceptingSuggestionSyncsAutoCapState() {
        val h = GboardAutoCapHarness()
        h.tapKey('x')
        assertEquals("X", h.backend.text)
        assertTrue(h.session.acceptSuggestion("Xin", appendSpace = true))
        assertEquals("Xin ", h.backend.text)
        assertFalse(h.isShifted)

        val words = GboardAutoCapHarness(inputType = 1 or InputPolicy.CAP_MODE_WORDS)
        words.tapKey('x')
        assertTrue(words.session.acceptSuggestion("Xin", appendSpace = true))
        assertEquals("Xin ", words.backend.text)
        assertTrue("CAP_WORDS should turn Shift ON after suggestion + trailing space", words.isShifted)
    }

    @Test fun failedAutoCapBridgeUpdateDoesNotPoisonLastSyncedMode() {
        val h = GboardAutoCapHarness()
        assertTrue(h.autoCapBridge.update(h.ime, InputPolicy.CAP_MODE_SENTENCES))
        assertEquals(InputPolicy.CAP_MODE_SENTENCES, h.autoCapBridge.lastSyncedCapsMode)

        // Simulate reflected updateAutoCapState throwing while trying to clear caps to 0.
        h.backend.onAutoCap = { throw IllegalStateException("host editor rejected") }
        assertFalse(h.autoCapBridge.update(h.ime, 0))
        assertEquals(InputPolicy.CAP_MODE_SENTENCES, h.autoCapBridge.lastSyncedCapsMode)
        assertFalse(h.autoCapBridge.shouldSuppressExternal(InputPolicy.CAP_MODE_WORDS))
    }
}
