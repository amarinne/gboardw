package com.ez.gboardw.hook

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.Locale

internal interface SwitchScheduler {
    fun isMainThread(): Boolean
    fun uptimeMillis(): Long
    fun postDelayed(delayMs: Long, task: Runnable)
    fun removeCallbacks(task: Runnable)
}

internal class MainLooperSwitchScheduler(
    private val handler: Handler = Handler(Looper.getMainLooper()),
) : SwitchScheduler {
    override fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()
    override fun uptimeMillis(): Long = SystemClock.uptimeMillis()
    override fun postDelayed(delayMs: Long, task: Runnable) {
        handler.postDelayed(task, delayMs)
    }
    override fun removeCallbacks(task: Runnable) {
        handler.removeCallbacks(task)
    }
}

/**
 * Eliminates main-thread stalls during host language switches:
 * 1. Defers SubtypeOperator.switchSubtype() Binder IPC past the first painted frame (coalesced).
 * 2. Preserves SoftKeyboardViewManager's inflated view pool across same-direction, same-config
 *    entry switches (clearHolders == false) while still detaching old helpers and clearing on
 *    theme/orientation/fold/direction changes (clearHolders == true or LTR <-> RTL).
 * 3. Defers Delight5Facilitator.resetDecoder([vi]) off the EN -> VI switch frame because GboardW
 *    drives Vietnamese Telex locally via libvikey.so; flushes cleanly on idle or before Delight5
 *    next-word handoff, and cancels completely if the user switches away from Vietnamese first.
 */
internal class SwitchAccelerator(
    private val scheduler: SwitchScheduler = MainLooperSwitchScheduler(),
    private val isView: (Any) -> Boolean = { it is View },
) {
    private data class PendingDecoderReset(
        val facilitator: Any?,
        val localesField: Field?,
        val previousLocales: Any?,
        val invokeOriginal: () -> Boolean,
        val onAfterReset: () -> Unit,
        val deferredAtMs: Long,
        val gen: Long,
    )

    private val subtypeLock = Any()
    private val decoderLock = Any()
    private val inDeferredSubtype = ThreadLocal<Int>()
    private var subtypeGen = 0L
    private var pendingSubtypeTask: Runnable? = null

    private val inDeferredDecoderReset = ThreadLocal<Int>()
    private var decoderGen = 0L
    @Volatile private var pendingDecoderReset: PendingDecoderReset? = null
    private var pendingDecoderTask: Runnable? = null

    @Volatile private var cachedViewPool: Pair<Class<*>, Field>? = null
    @Volatile private var cachedFacilitator: Pair<Class<*>, Field>? = null

    @Volatile var subtypeDefers: Int = 0; private set
    @Volatile var viewPoolPreserves: Int = 0; private set
    @Volatile var viDecoderDefers: Int = 0; private set
    @Volatile var viDecoderFlushes: Int = 0; private set
    @Volatile var viDecoderCancels: Int = 0; private set

    val isViDecoderResetPending: Boolean
        get() = pendingDecoderReset != null

    fun deferSubtypeSwitch(invokeOriginal: () -> Unit): Boolean {
        if ((inDeferredSubtype.get() ?: 0) > 0) return false
        if (!scheduler.isMainThread()) {
            // A synchronous off-main subtype switch is about to run: cancel any stale queued
            // main-thread switch so it cannot fire later and revert the newer subtype.
            synchronized(subtypeLock) {
                subtypeGen++
                pendingSubtypeTask?.let { scheduler.removeCallbacks(it) }
                pendingSubtypeTask = null
            }
            return false
        }
        val task: Runnable
        synchronized(subtypeLock) {
            pendingSubtypeTask?.let { scheduler.removeCallbacks(it) }
            val gen = ++subtypeGen
            task = Runnable {
                synchronized(subtypeLock) {
                    if (gen != subtypeGen) return@Runnable
                    pendingSubtypeTask = null
                }
                val prev = inDeferredSubtype.get() ?: 0
                inDeferredSubtype.set(prev + 1)
                try {
                    invokeOriginal()
                } finally {
                    if (prev <= 0) inDeferredSubtype.remove() else inDeferredSubtype.set(prev)
                }
            }
            pendingSubtypeTask = task
            subtypeDefers++
            scheduler.postDelayed(SUBTYPE_DEFER_MS, task)
        }
        return true
    }

    fun preserveViewPool(
        clearHolders: Boolean,
        prevLocale: Locale?,
        nextLocale: Locale?,
        manager: Any,
        invokeClear: () -> Unit,
    ) {
        if (!canPreserveViewPool(clearHolders, prevLocale, nextLocale)) {
            invokeClear()
            return
        }
        val cacheMap = findViewCacheMap(manager)
        if (cacheMap == null || cacheMap.isEmpty()) {
            invokeClear()
            return
        }
        val snapshot = HashMap<Any?, Any?>(cacheMap.size)
        for ((k, v) in cacheMap) {
            if (v != null && isView(v)) {
                snapshot[k] = v
            }
        }
        invokeClear()
        if (snapshot.isNotEmpty()) {
            val liveMap = cachedViewPool?.takeIf { it.first === manager.javaClass }
                ?.let { runCatching { it.second.get(manager) as? Map<*, *> }.getOrNull() }
                ?: cacheMap
            @Suppress("UNCHECKED_CAST")
            val mutable = liveMap as? MutableMap<Any?, Any?>
            if (mutable != null) {
                mutable.putAll(snapshot)
                viewPoolPreserves++
            }
        }
    }

    fun maybeDeferViDecoderReset(
        enabled: Boolean,
        lastLanguage: String,
        locales: List<*>?,
        facilitator: Any? = null,
        invokeOriginal: () -> Boolean,
        onAfterReset: () -> Unit = {},
    ): Boolean {
        if ((inDeferredDecoderReset.get() ?: 0) > 0) return false
        return synchronized(decoderLock) {
            val existingPending = pendingDecoderReset
            if (existingPending != null && existingPending.facilitator != null &&
                facilitator != null && existingPending.facilitator !== facilitator) {
                // Prior facilitator is being replaced: restore its locales under lock before proceeding.
                detachAndRestorePendingLocked()
                viDecoderCancels++
            }
            if (!isSingleViLocale(locales)) {
                // Switching away from VI: cancel any deferred VI reset so EN/other LM stays untouched.
                if (detachAndRestorePendingLocked() != null) {
                    viDecoderCancels++
                }
                false
            } else if (!enabled || !scheduler.isMainThread()) {
                // Real resetDecoder([vi]) is about to run synchronously or off-main: cancel any
                // pending deferred reset and restore previousLocales under lock so list.equals(this.s)
                // never skips loading and concurrent callers never observe stale spoofed locales.
                if (detachAndRestorePendingLocked() != null) {
                    viDecoderCancels++
                }
                false
            } else {
                val retainedPending = pendingDecoderReset
                val coalescedPending = retainedPending?.takeIf {
                    it.facilitator === facilitator || facilitator == null
                }
                if (coalescedPending == null && (lastLanguage.isEmpty() || lastLanguage == "vi")) {
                    false
                } else {
                    pendingDecoderTask?.let { scheduler.removeCallbacks(it) }
                    pendingDecoderTask = null
                    // Keep Delight5Facilitator's active locales field in sync with [vi] while the heavy
                    // native decoder reset is deferred so LatinIme sends UPDATE_CURRENT_IME_LOCALES(-10065)
                    // with [vi] and updates the spacebar label to "Tiếng Việt" immediately.
                    val localesField = if (facilitator != null && locales != null) {
                        findFacilitatorLocalesField(facilitator, locales)
                    } else null
                    val previousLocales = if (coalescedPending != null) {
                        coalescedPending.previousLocales
                    } else {
                        localesField?.let { runCatching { it.get(facilitator) }.getOrNull() }
                    }
                    if (localesField != null && facilitator != null && locales != null) {
                        runCatching { localesField.set(facilitator, locales) }
                    }
                    val gen = ++decoderGen
                    pendingDecoderReset = PendingDecoderReset(
                        facilitator = facilitator,
                        localesField = localesField,
                        previousLocales = previousLocales,
                        invokeOriginal = invokeOriginal,
                        onAfterReset = onAfterReset,
                        deferredAtMs = scheduler.uptimeMillis(),
                        gen = gen,
                    )
                    viDecoderDefers++
                    scheduleDecoderFlushLocked(DECODER_DEFER_INITIAL_MS, gen)
                    true
                }
            }
        }
    }

    /**
     * Verifies the VI decoder is loaded and ready for Delight5 handoff:
     * returns true immediately if no reset is pending; otherwise flushes and verifies both
     * facilitator identity and original reset success before permitting handoff.
     */
    fun ensureViDecoderReady(expectedFacilitator: Any? = null): Boolean {
        if (pendingDecoderReset == null) return true
        return flushPendingViDecoderReset(expectedFacilitator)
    }

    fun onViKeystroke() {
        if (pendingDecoderReset == null) return
        if (!scheduler.isMainThread()) return
        synchronized(decoderLock) {
            val pending = pendingDecoderReset ?: return
            val elapsed = scheduler.uptimeMillis() - pending.deferredAtMs
            val remaining = DECODER_DEFER_MAX_MS - elapsed
            if (remaining <= 0L) return
            pendingDecoderTask?.let { scheduler.removeCallbacks(it) }
            scheduleDecoderFlushLocked(minOf(DECODER_DEFER_KEYSTROKE_PUSH_MS, remaining), pending.gen)
        }
    }

    fun flushPendingViDecoderReset(expectedFacilitator: Any? = null, expectedGen: Long = 0L): Boolean {
        val pending = synchronized(decoderLock) {
            val current = pendingDecoderReset ?: return false
            if (expectedGen != 0L && current.gen != expectedGen) return false
            // Always restore the actual loaded decoder locales under lock BEFORE calling original
            // resetDecoder([vi]) so Delight5Facilitator's list.equals(this.s) never skips loading
            // and no concurrent caller can observe stale spoofed locales.
            detachAndRestorePendingLocked()
        } ?: return false
        if (expectedFacilitator != null && pending.facilitator !== expectedFacilitator) {
            return false
        }
        var succeeded = false
        val prev = inDeferredDecoderReset.get() ?: 0
        inDeferredDecoderReset.set(prev + 1)
        try {
            succeeded = runCatching { pending.invokeOriginal() }.getOrDefault(false)
        } finally {
            if (prev <= 0) inDeferredDecoderReset.remove() else inDeferredDecoderReset.set(prev)
        }
        if (!succeeded) {
            // Re-restore only if no newer deferred reset replaced this generation while invokeOriginal ran.
            synchronized(decoderLock) {
                if (pendingDecoderReset == null && decoderGen == pending.gen) {
                    restoreFacilitatorLocales(pending)
                }
            }
            return false
        }
        synchronized(decoderLock) { viDecoderFlushes++ }
        pending.onAfterReset()
        return true
    }

    fun cancelPendingViDecoderReset(): Boolean = synchronized(decoderLock) {
        if (detachAndRestorePendingLocked() == null) return false
        viDecoderCancels++
        true
    }

    private fun detachAndRestorePendingLocked(): PendingDecoderReset? {
        val pending = pendingDecoderReset ?: return null
        pendingDecoderReset = null
        pendingDecoderTask?.let { scheduler.removeCallbacks(it) }
        pendingDecoderTask = null
        // Restore the actual loaded decoder locales (e.g., [en_US]) before releasing decoderLock
        // so concurrent callers never observe stale spoofed [vi] locales.
        restoreFacilitatorLocales(pending)
        return pending
    }

    private fun restoreFacilitatorLocales(pending: PendingDecoderReset) {
        val field = pending.localesField ?: return
        val fac = pending.facilitator ?: return
        val prev = pending.previousLocales ?: return
        if (!field.declaringClass.isInstance(fac)) return
        runCatching { field.set(fac, prev) }
    }

    private fun scheduleDecoderFlushLocked(delayMs: Long, gen: Long) {
        val task = Runnable {
            flushPendingViDecoderReset(expectedGen = gen)
        }
        pendingDecoderTask = task
        scheduler.postDelayed(delayMs, task)
    }

    private fun findFacilitatorLocalesField(facilitator: Any, locales: List<*>): Field? {
        val cls = facilitator.javaClass
        val cached = cachedFacilitator
        if (cached != null && cached.first === cls) return cached.second
        val matches = cls.declaredFields.filter { f ->
            !Modifier.isStatic(f.modifiers) &&
                !Modifier.isFinal(f.modifiers) &&
                List::class.java.isAssignableFrom(f.type) &&
                f.type.isInstance(locales)
        }
        val chosen = matches.singleOrNull()
            ?: matches.singleOrNull { Modifier.isVolatile(it.modifiers) }
            ?: matches.singleOrNull { f ->
                f.isAccessible = true
                val cur = runCatching { f.get(facilitator) as? List<*> }.getOrNull()
                cur != null && cur.isNotEmpty() && cur.all { it is Locale }
            }
            ?: return null
        chosen.isAccessible = true
        cachedFacilitator = cls to chosen
        return chosen
    }

    private fun findViewCacheMap(manager: Any): Map<*, *>? {
        val cls = manager.javaClass
        val cached = cachedViewPool
        if (cached != null && cached.first === cls) {
            return runCatching { cached.second.get(manager) as? Map<*, *> }.getOrNull()
        }
        val mapFields = cls.declaredFields.filter {
            !Modifier.isStatic(it.modifiers) && Map::class.java.isAssignableFrom(it.type)
        }
        for (field in mapFields) {
            field.isAccessible = true
            val map = runCatching { field.get(manager) as? Map<*, *> }.getOrNull() ?: continue
            if (map.isEmpty()) continue
            val sample = map.entries.firstOrNull() ?: continue
            // SoftKeyboardViewManager has two maps:
            //   viewCacheMap: Map<Key(layoutId, themeId), SoftKeyboardView> (values are Views)
            //   ownershipMap: Map<SoftKeyboardView, KeyboardViewHelper>     (keys are Views)
            val value = sample.value ?: continue
            val key = sample.key ?: continue
            if (isView(value) && !isView(key)) {
                cachedViewPool = cls to field
                return map
            }
        }
        return null
    }

    companion object {
        internal const val SUBTYPE_DEFER_MS = 40L
        internal const val DECODER_DEFER_INITIAL_MS = 180L
        internal const val DECODER_DEFER_KEYSTROKE_PUSH_MS = 220L
        internal const val DECODER_DEFER_MAX_MS = 800L

        private val RTL_LANGUAGES = setOf(
            "ar", "arc", "dv", "fa", "ha", "he", "iw", "khw", "ks", "ku", "ps", "sd", "ug", "ur", "yi",
        )

        internal fun isRtlLocale(locale: Locale): Boolean {
            val lang = locale.language.lowercase(Locale.ROOT)
            if (lang in RTL_LANGUAGES) return true
            val script = locale.script
            if (script.equals("Arab", ignoreCase = true) || script.equals("Hebr", ignoreCase = true)) {
                return true
            }
            return false
        }

        internal fun canPreserveViewPool(
            clearHolders: Boolean,
            prevLocale: Locale?,
            nextLocale: Locale?,
        ): Boolean {
            if (clearHolders) return false
            if (prevLocale == null || nextLocale == null) return false
            if (prevLocale.language.isEmpty() || nextLocale.language.isEmpty()) return false
            return isRtlLocale(prevLocale) == isRtlLocale(nextLocale)
        }

        internal fun isSingleViLocale(locales: List<*>?): Boolean {
            if (locales == null || locales.size != 1) return false
            val first = locales[0] as? Locale ?: return false
            return first.language.equals("vi", ignoreCase = true)
        }
    }
}
