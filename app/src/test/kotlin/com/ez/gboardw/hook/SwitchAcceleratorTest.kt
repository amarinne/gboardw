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

    @Test fun offMainSubtypeSwitchCancelsStaleDeferredMainThreadSubtypeSwitch() {
        val scheduler = FakeScheduler()
        val accel = SwitchAccelerator(scheduler)
        val reported = ArrayList<String>()

        // Main thread defers switching to vi-VN.
        assertTrue(accel.deferSubtypeSwitch { reported.add("vi-VN") })
        assertTrue(reported.isEmpty())

        // 10ms later an off-main subtype switch bypasses deferral and runs en-US synchronously.
        scheduler.advanceBy(10L)
        scheduler.mainThread = false
        assertFalse(accel.deferSubtypeSwitch { reported.add("en-US") })
        reported.add("en-US")

        // Advancing past SUBTYPE_DEFER_MS must NOT let the stale deferred vi-VN overwrite en-US.
        scheduler.mainThread = true
        scheduler.advanceBy(SwitchAccelerator.SUBTYPE_DEFER_MS + 100L)
        assertEquals(listOf("en-US"), reported)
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

    @Test fun viDecoderPendingResetRestoresLocalesWhenBypassedAndCoalescesOnSameFacilitator() {
        val scheduler = FakeScheduler()
        val accel = SwitchAccelerator(scheduler)
        val enList = listOf(Locale.US)
        val viList = listOf(Locale.forLanguageTag("vi"))
        val fac = FakeDelightFacilitator(enList)
        var resetCalls = 0

        assertTrue(accel.maybeDeferViDecoderReset(
            enabled = true,
            lastLanguage = "en",
            locales = viList,
            facilitator = fac,
            invokeOriginal = { resetCalls++; fac.activeLocales = viList; true },
        ))
        assertEquals(viList, fac.activeLocales)

        // Second main-thread VI reset after LatinIme(vi).activate() set lastLanguage="vi"
        // coalesces with existing pending reset and keeps previousLocales=[en_US].
        assertTrue(accel.maybeDeferViDecoderReset(
            enabled = true,
            lastLanguage = "vi",
            locales = viList,
            facilitator = fac,
            invokeOriginal = { resetCalls++; fac.activeLocales = viList; true },
        ))
        assertTrue(accel.isViDecoderResetPending)

        // If module is disabled (or called off-main) while deferred reset is pending, it MUST
        // cancel the pending reset and restore [en_US] so the real resetDecoder([vi]) runs!
        assertFalse(accel.maybeDeferViDecoderReset(
            enabled = false,
            lastLanguage = "vi",
            locales = viList,
            facilitator = fac,
            invokeOriginal = { resetCalls++; true },
        ))
        assertFalse(accel.isViDecoderResetPending)
        assertEquals(enList, fac.activeLocales)
        scheduler.advanceBy(1_000L)
        assertEquals(0, resetCalls)
    }

    @Test fun concurrentFlushAndCancelExecuteOriginalAtMostOnce() {
        val scheduler = FakeScheduler()
        val accel = SwitchAccelerator(scheduler)
        val enList = listOf(Locale.US)
        val viList = listOf(Locale.forLanguageTag("vi"))
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            repeat(50) {
                val fac = FakeDelightFacilitator(enList)
                val calls = java.util.concurrent.atomic.AtomicInteger(0)
                assertTrue(accel.maybeDeferViDecoderReset(
                    enabled = true,
                    lastLanguage = "en",
                    locales = viList,
                    facilitator = fac,
                    invokeOriginal = {
                        calls.incrementAndGet()
                        fac.activeLocales = viList
                        true
                    },
                ))
                val latch = java.util.concurrent.CountDownLatch(1)
                val f1 = pool.submit<Boolean> { latch.await(); accel.flushPendingViDecoderReset(fac) }
                val f2 = pool.submit<Boolean> { latch.await(); accel.cancelPendingViDecoderReset() }
                latch.countDown()
                val flushed = f1.get()
                val cancelled = f2.get()
                assertTrue("Exactly one of flush or cancel should win", flushed xor cancelled)
                assertEquals(if (flushed) 1 else 0, calls.get())
                assertFalse(accel.isViDecoderResetPending)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Suppress("unused")
    private class ReplacingMapViewManager {
        var ownership: MutableMap<FakeView, FakeHelper> = HashMap()
        var cache: MutableMap<FakePoolKey, FakeView> = HashMap()
        fun clear(clearHolders: Boolean) {
            ownership = HashMap()
            cache = HashMap()
        }
    }

    @Test fun preserveViewPoolRestoresIntoReplacedMapReference() {
        val accel = SwitchAccelerator(FakeScheduler(), isView = { it is FakeView })
        val mgr = ReplacingMapViewManager()
        val key = FakePoolKey(1, 1)
        val view = FakeView("body")
        mgr.cache[key] = view
        mgr.ownership[view] = FakeHelper(1)

        accel.preserveViewPool(
            clearHolders = false,
            prevLocale = Locale.US,
            nextLocale = Locale.forLanguageTag("vi-VN"),
            manager = mgr,
        ) { mgr.clear(false) }

        assertSame(view, mgr.cache[key])
        assertEquals(1, accel.viewPoolPreserves)
    }

    @Test fun concurrentCancelBypassAndReDeferNeverPoisonPreviousLocalesOrClobberNewerPending() {
        val scheduler = FakeScheduler()
        val accel = SwitchAccelerator(scheduler)
        val enList = listOf(Locale.US)
        val viList = listOf(Locale.forLanguageTag("vi"))
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            // 1. Concurrent cancel/bypass vs re-defer on the same facilitator must restore [en_US]
            // inside decoderLock so re-defer NEVER captures stale spoofed [vi] as previousLocales.
            repeat(50) {
                val fac = FakeDelightFacilitator(enList)
                assertTrue(accel.maybeDeferViDecoderReset(
                    enabled = true,
                    lastLanguage = "en",
                    locales = viList,
                    facilitator = fac,
                    invokeOriginal = { fac.activeLocales = viList; true },
                ))
                val latch = java.util.concurrent.CountDownLatch(1)
                val bypass = pool.submit {
                    latch.await()
                    accel.maybeDeferViDecoderReset(
                        enabled = false,
                        lastLanguage = "en",
                        locales = viList,
                        facilitator = fac,
                        invokeOriginal = { true },
                    )
                }
                val redefer = pool.submit {
                    latch.await()
                    accel.maybeDeferViDecoderReset(
                        enabled = true,
                        lastLanguage = "en",
                        locales = viList,
                        facilitator = fac,
                        invokeOriginal = { fac.activeLocales = viList; true },
                    )
                }
                latch.countDown()
                bypass.get()
                redefer.get()
                // Regardless of thread order, cancelling any remaining pending reset MUST end at [en_US],
                // proving previousLocales was never poisoned with spoofed [vi].
                accel.cancelPendingViDecoderReset()
                assertEquals(enList, fac.activeLocales)
            }
        } finally {
            pool.shutdownNow()
        }

        // 2. If invokeOriginal() returns false while a newer deferred reset was scheduled during
        // the callback, the failed flush must NOT overwrite the newer pending reset's [vi] locales.
        val fac2 = FakeDelightFacilitator(enList)
        assertTrue(accel.maybeDeferViDecoderReset(
            enabled = true,
            lastLanguage = "en",
            locales = viList,
            facilitator = fac2,
            invokeOriginal = {
                // Simulate another thread scheduling a fresh deferred reset while original fails.
                val t = Thread {
                    accel.maybeDeferViDecoderReset(
                        enabled = true,
                        lastLanguage = "en",
                        locales = viList,
                        facilitator = fac2,
                        invokeOriginal = { fac2.activeLocales = viList; true },
                    )
                }
                t.start()
                t.join()
                false
            },
        ))
        assertFalse(accel.flushPendingViDecoderReset(fac2))
        assertTrue("Newer pending reset must survive failed flush", accel.isViDecoderResetPending)
        assertEquals("Newer pending reset's [vi] locales must not be clobbered", viList, fac2.activeLocales)

        // 3. Stale timer gen passed to flushPendingViDecoderReset(expectedGen) must NOT flush a newer gen.
        assertFalse(accel.flushPendingViDecoderReset(fac2, expectedGen = 1L))
        assertTrue(accel.isViDecoderResetPending)
        assertTrue(accel.cancelPendingViDecoderReset())
        assertEquals(enList, fac2.activeLocales)
    }
}
