package com.ez.gboardw.hook

import java.util.Locale

/**
 * Previous and next locale of the InputMethodEntryManager.setCurrentEntry call in progress. The host
 * can call setCurrentEntry again from inside its own listeners, so each call restores its caller's state.
 */
internal class HostSwitchScope {
    @Volatile var previous: Locale? = null; private set
    @Volatile var next: Locale? = null; private set
    private var calls = 0L

    /** Runs [proceed]; [onSettled] runs only if no nested switch replaced this call's target. */
    fun <T> run(from: Locale?, to: Locale?, proceed: () -> T, onSettled: () -> Unit): T {
        val outerPrevious = previous
        val outerNext = next
        val call = if (to != null) ++calls else calls
        previous = from
        if (to != null) next = to
        val result = try {
            proceed()
        } catch (error: Throwable) {
            // A failed switch leaves the caller's target in place.
            if (to != null && call == calls) {
                calls--
                next = outerNext
            }
            throw error
        } finally {
            previous = outerPrevious
        }
        if (call == calls) onSettled()
        return result
    }

    fun clearNext() { next = null }
}
