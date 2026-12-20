package com.ez.gboardw.hook

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class SwitchAcceleratorTest {
    private class FakeScheduler(
        var mainThread: Boolean = true,
        var nowMs: Long = 1_000L,
    ) : SwitchScheduler {
        data class Scheduled(val runAtMs: Long, val task: Runnable)
        val queue = ArrayList<Scheduled>()

        override fun isMainThread(): Boolean = mainThread
        override fun uptimeMillis(): Long = nowMs
        override fun postDelayed(delayMs: Long, task: Runnable) {
            queue.add(Scheduled(nowMs + delayMs, task))
        }
        override fun removeCallbacks(task: Runnable) {
            queue.removeAll { it.task === task }
        }

        fun advanceBy(deltaMs: Long) {
            nowMs += deltaMs
            while (true) {
                val due = queue.filter { it.runAtMs <= nowMs }.minByOrNull { it.runAtMs } ?: break
                queue.remove(due)
                due.task.run()
            }
        }
    }

    private class FakeView(val name: String)
    private class FakePoolKey(val layoutId: Int, val themeId: Int)
    private class FakeHelper(val id: Int)

    @Suppress("unused")
    private class FakeSoftKeyboardViewManager {
        // Intentionally uses obfuscated-like names and reverse order to prove semantic discovery.
        val ownership: MutableMap<FakeView, FakeHelper> = HashMap()
        val cache: MutableMap<FakePoolKey, FakeView> = HashMap()

        fun clear(clearHolders: Boolean) {
            ownership.clear()
            cache.clear()
        }
    }

    @Test fun subtypeSwitchDefersAndCoalescesRapidSwitches() {
        val scheduler = FakeScheduler()
        val accel = SwitchAccelerator(scheduler)
        val reported = ArrayList<String>()

        assertTrue(accel.deferSubtypeSwitch { reported.add("vi-VN") })
        assertTrue(reported.isEmpty())
        assertEquals(1, accel.subtypeDefers)

        // Rapid second switch within 20ms cancels the first subtype IPC.
        scheduler.advanceBy(20L)
        assertTrue(accel.deferSubtypeSwitch { reported.add("en-US") })
        assertTrue(reported.isEmpty())

        // After SUBTYPE_DEFER_MS from the second call, only the latest subtype runs.
        scheduler.advanceBy(SwitchAccelerator.SUBTYPE_DEFER_MS)
        assertEquals(listOf("en-US"), reported)
        assertEquals(2, accel.subtypeDefers)

        // Re-entrant call inside deferred callback must pass through immediately.
        var reentrantReturned = true
        assertTrue(accel.deferSubtypeSwitch {
            reentrantReturned = accel.deferSubtypeSwitch { reported.add("nested") }
            reported.add("outer")
        })
        scheduler.advanceBy(SwitchAccelerator.SUBTYPE_DEFER_MS)
        assertFalse(reentrantReturned)
        assertEquals(listOf("en-US", "outer"), reported)

        // Off-main-thread call passes through without deferring.
        scheduler.mainThread = false
        assertFalse(accel.deferSubtypeSwitch { reported.add("bg") })
    }

    @Test fun moduleUnloadIsNotRegisteredAsOptionalRole() {
        assertFalse("moduleUnload" in HostProfile.optionalRoles)
    }

    @Test fun viewPoolPreservesSameDirectionEntrySwitchAndClearsOnThemeOrRtlChange() {
        val scheduler = FakeScheduler()
        val accel = SwitchAccelerator(scheduler, isView = { it is FakeView })
        val mgr = FakeSoftKeyboardViewManager()
        val keyBody = FakePoolKey(101, 1)
        val keyHeader = FakePoolKey(102, 1)
        val bodyView = FakeView("body")
        val headerView = FakeView("header")
        mgr.cache[keyBody] = bodyView
        mgr.cache[keyHeader] = headerView
        mgr.ownership[bodyView] = FakeHelper(1)
        mgr.ownership[headerView] = FakeHelper(2)

        // EN -> VI with clearHolders=false: detaches ownership, preserves cached views.
        accel.preserveViewPool(
            clearHolders = false,
            prevLocale = Locale.US,
            nextLocale = Locale.forLanguageTag("vi-VN"),
            manager = mgr,
        ) { mgr.clear(false) }

        assertTrue(mgr.ownership.isEmpty())
        assertEquals(2, mgr.cache.size)
        assertSame(bodyView, mgr.cache[keyBody])
        assertSame(headerView, mgr.cache[keyHeader])
        assertEquals(1, accel.viewPoolPreserves)

        // Theme/orientation/config change (clearHolders=true) MUST wipe the view cache.
        accel.preserveViewPool(
            clearHolders = true,
            prevLocale = Locale.US,
            nextLocale = Locale.forLanguageTag("vi-VN"),
            manager = mgr,
        ) { mgr.clear(true) }
        assertTrue(mgr.cache.isEmpty())
        assertEquals(1, accel.viewPoolPreserves)

        // LTR -> RTL language switch MUST wipe the view cache even when clearHolders=false.
        mgr.cache[keyBody] = bodyView
        accel.preserveViewPool(
            clearHolders = false,
            prevLocale = Locale.US,
            nextLocale = Locale.forLanguageTag("ar-EG"),
            manager = mgr,
        ) { mgr.clear(false) }
        assertTrue(mgr.cache.isEmpty())
        assertEquals(1, accel.viewPoolPreserves)

        // Unknown/startup locale MUST wipe the view cache.
        mgr.cache[keyBody] = bodyView
        accel.preserveViewPool(
            clearHolders = false,
            prevLocale = null,
            nextLocale = Locale.forLanguageTag("vi-VN"),
            manager = mgr,
        ) { mgr.clear(false) }
        assertTrue(mgr.cache.isEmpty())
    }

    @Test fun viDecoderResetDefersOnEnToViPushesOnTypingAndFlushesOnSpaceOrIdle() {
        val scheduler = FakeScheduler()
        val accel = SwitchAccelerator(scheduler)
        var resetCalls = 0
        var afterCalls = 0

        // Disabled module never defers.
        assertFalse(accel.maybeDeferViDecoderReset(
            enabled = false,
            lastLanguage = "en",
            locales = listOf(Locale.forLanguageTag("vi")),
            invokeOriginal = { resetCalls++; true },
        ))

        // Cold startup (empty lastLanguage) never defers.
        assertFalse(accel.maybeDeferViDecoderReset(
            enabled = true,
            lastLanguage = "",
            locales = listOf(Locale.forLanguageTag("vi")),
            invokeOriginal = { resetCalls++; true },
        ))

        // EN -> VI defers cleanly.
        assertTrue(accel.maybeDeferViDecoderReset(
            enabled = true,
            lastLanguage = "en",
            locales = listOf(Locale.forLanguageTag("vi")),
            invokeOriginal = { resetCalls++; true },
            onAfterReset = { afterCalls++ },
        ))
        assertTrue(accel.isViDecoderResetPending)
        assertEquals(0, resetCalls)
        assertEquals(1, accel.viDecoderDefers)

        // Active VI keystrokes push idle flush out without interrupting mid-word typing.
        scheduler.advanceBy(120L)
        accel.onViKeystroke()
        scheduler.advanceBy(120L)
        assertTrue(accel.isViDecoderResetPending)
        assertEquals(0, resetCalls)

        // Explicit flush (e.g. Space -> handOffToHostNextWord) runs immediately once.
        assertTrue(accel.flushPendingViDecoderReset())
        assertFalse(accel.isViDecoderResetPending)
        assertEquals(1, resetCalls)
        assertEquals(1, afterCalls)
        assertEquals(1, accel.viDecoderFlushes)

        // Advancing further does not double-run.
        scheduler.advanceBy(1_000L)
        assertEquals(1, resetCalls)
    }

    @Suppress("unused")
    private class FakeDelightFacilitator(initial: List<Locale>) {
        @Volatile var activeLocales: List<Locale> = initial
        val finalList: List<String> = listOf("flag1", "flag2")
    }

    @Test fun viDecoderResetUpdatesFacilitatorLocalesAndRestoresOnCancel() {
        val scheduler = FakeScheduler()
        val accel = SwitchAccelerator(scheduler)
        val enList = listOf(Locale.US)
        val viList = listOf(Locale.forLanguageTag("vi"))
        val facilitator = FakeDelightFacilitator(enList)
        var resetCalls = 0

        assertTrue(accel.maybeDeferViDecoderReset(
            enabled = true,
            lastLanguage = "en",
            locales = viList,
            facilitator = facilitator,
            invokeOriginal = { resetCalls++; facilitator.activeLocales = viList; true },
        ))
        // Immediately mirrors [vi] so spacebar label (-10065) updates to "Tiếng Việt".
        assertEquals(viList, facilitator.activeLocales)

        // Rapid switch back to EN restores [en_US] so Delight5 skips native decoder reset.
        assertTrue(accel.cancelPendingViDecoderReset())
        assertEquals(enList, facilitator.activeLocales)
        assertEquals(0, resetCalls)
        assertEquals(1, accel.viDecoderCancels)
    }

    @Test fun viDecoderResetCancelsOnQuickSwitchBackToEnglish() {
        val scheduler = FakeScheduler()
        val accel = SwitchAccelerator(scheduler)
        var resetCalls = 0

        assertTrue(accel.maybeDeferViDecoderReset(
            enabled = true,
            lastLanguage = "en",
            locales = listOf(Locale.forLanguageTag("vi")),
            invokeOriginal = { resetCalls++; true },
        ))
        assertTrue(accel.isViDecoderResetPending)

        // User taps Globe right back to EN within 80ms -> cancels deferred VI reset completely.
        scheduler.advanceBy(80L)
        assertFalse(accel.maybeDeferViDecoderReset(
            enabled = true,
            lastLanguage = "vi",
            locales = listOf(Locale.US),
            invokeOriginal = { resetCalls++; true },
        ))
        assertFalse(accel.isViDecoderResetPending)
        assertEquals(1, accel.viDecoderCancels)

        scheduler.advanceBy(1_000L)
        assertEquals(0, resetCalls)
    }

    @Test fun viDecoderResetCapsKeystrokePushAtMaxDelay() {
        val scheduler = FakeScheduler()
        val accel = SwitchAccelerator(scheduler)
        var resetCalls = 0

        assertTrue(accel.maybeDeferViDecoderReset(
            enabled = true,
            lastLanguage = "en",
            locales = listOf(Locale.forLanguageTag("vi")),
            invokeOriginal = { resetCalls++; true },
        ))

        // Continuous typing every 100ms eventually flushes at DECODER_DEFER_MAX_MS.
        repeat(10) {
            scheduler.advanceBy(100L)
            accel.onViKeystroke()
        }
        assertFalse(accel.isViDecoderResetPending)
        assertEquals(1, resetCalls)
    }
}
