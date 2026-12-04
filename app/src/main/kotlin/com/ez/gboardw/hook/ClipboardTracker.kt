package com.ez.gboardw.hook

internal data class ClipboardChip(
    val text: String,
    val preview: String,
    val sensitive: Boolean,
    val timestampMs: Long,
)

/**
 * Fcitx5-style clipboard state machine supporting two surfaces:
 * - Persistent 4th option inside the active VN suggestion strip (no timeout, survives repeat
 *   quick-pastes, cleared only by explicit dismiss or a newer clipboard item).
 * - Fresh idle pill (120s default window when no suggestions are active; hides on paste/dismiss
 *   so Gboard's toolbar remains unobstructed when idle).
 */
internal class ClipboardTracker(private val timeoutMs: Long = DEFAULT_TIMEOUT_MS) {
    private var latest: ClipboardChip? = null
    private var freshActive: ClipboardChip? = null
    private var lastObservedKey: String = ""
    private var lastFreshConsumedKey: String = ""
    private var lastDismissedKey: String = ""

    @Synchronized
    fun onClipObserved(text: String?, sensitive: Boolean, clipTimestampMs: Long, nowMs: Long): Boolean {
        if (text.isNullOrBlank()) return false
        val effectiveTs = if (clipTimestampMs > 0L) clipTimestampMs else nowMs
        val key = clipKey(text, effectiveTs)
        if (key == lastObservedKey || key == lastDismissedKey) return false
        lastObservedKey = key
        val chip = ClipboardChip(
            text = text,
            preview = formatPreview(text, sensitive),
            sensitive = sensitive,
            timestampMs = effectiveTs,
        )
        latest = chip
        val fresh = (timeoutMs <= 0L || nowMs - effectiveTs < timeoutMs) && key != lastFreshConsumedKey
        freshActive = if (fresh) chip else null
        return true
    }

    /** Persistent latest clip for the clipped 4th option in the VN suggestion strip. */
    @Synchronized
    fun persistent(): ClipboardChip? = latest

    /** Fresh clip for the idle Fcitx5 banner when no VN suggestions are shown. */
    @Synchronized
    fun current(nowMs: Long): ClipboardChip? {
        val chip = freshActive ?: return null
        if (timeoutMs > 0L && nowMs - chip.timestampMs >= timeoutMs) {
            freshActive = null
            return null
        }
        return chip
    }

    @Synchronized
    fun remainingMs(nowMs: Long): Long {
        val chip = freshActive ?: return 0L
        if (timeoutMs <= 0L) return -1L
        val rem = timeoutMs - (nowMs - chip.timestampMs)
        if (rem <= 0L) {
            freshActive = null
            return 0L
        }
        return rem
    }

    @Synchronized
    fun consume(keepPersistent: Boolean = false): String? {
        val chip = if (keepPersistent) (latest ?: freshActive) else (freshActive ?: latest)
        if (chip == null) return null
        val key = clipKey(chip.text, chip.timestampMs)
        lastFreshConsumedKey = key
        freshActive = null
        return chip.text
    }

    @Synchronized
    fun dismiss(): Boolean {
        val chip = freshActive ?: latest ?: return false
        lastDismissedKey = clipKey(chip.text, chip.timestampMs)
        lastFreshConsumedKey = lastDismissedKey
        freshActive = null
        latest = null
        return true
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 120_000L
        private const val MAX_PREVIEW_CHARS = 30

        private fun clipKey(text: String, timestampMs: Long): String =
            "$timestampMs:${text.length}:${text.hashCode()}"

        internal fun formatPreview(text: String, sensitive: Boolean): String {
            if (sensitive) {
                val dots = minOf(10, maxOf(4, text.trim().length))
                return "\u2022".repeat(dots)
            }
            val singleLine = buildString(minOf(text.length, MAX_PREVIEW_CHARS + 2)) {
                var prevSpace = true
                for (ch in text) {
                    if (ch.isWhitespace()) {
                        if (!prevSpace) {
                            append(' ')
                            prevSpace = true
                        }
                    } else {
                        append(ch)
                        prevSpace = false
                    }
                    if (length > MAX_PREVIEW_CHARS) break
                }
            }.trim()
            return if (singleLine.length > MAX_PREVIEW_CHARS) {
                singleLine.substring(0, MAX_PREVIEW_CHARS).trimEnd() + "\u2026"
            } else {
                singleLine
            }
        }
    }
}
