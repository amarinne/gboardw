package com.ez.gboardw.hook

internal data class ClipboardChip(
    val text: String,
    val preview: String,
    val sensitive: Boolean,
    val timestampMs: Long,
)

/**
 * Fcitx5-style clipboard suggestion state machine:
 * - Tracks the newest copied text clip with a generous timeout (120s default).
 * - Deduplicates repeated notifications and never resurrects a pasted or dismissed clip.
 * - Masks sensitive clips (Android EXTRA_IS_SENSITIVE) while remaining one-tap pasteable.
 */
internal class ClipboardTracker(private val timeoutMs: Long = DEFAULT_TIMEOUT_MS) {
    private var active: ClipboardChip? = null
    private var lastObservedKey: String = ""
    private var lastConsumedKey: String = ""

    @Synchronized
    fun onClipObserved(text: String?, sensitive: Boolean, clipTimestampMs: Long, nowMs: Long): Boolean {
        if (text.isNullOrBlank()) return false
        val effectiveTs = if (clipTimestampMs > 0L) clipTimestampMs else nowMs
        if (timeoutMs > 0L && nowMs - effectiveTs >= timeoutMs) return false
        val key = clipKey(text, effectiveTs)
        if (key == lastObservedKey || key == lastConsumedKey) return false
        lastObservedKey = key
        active = ClipboardChip(
            text = text,
            preview = formatPreview(text, sensitive),
            sensitive = sensitive,
            timestampMs = effectiveTs,
        )
        return true
    }

    @Synchronized
    fun current(nowMs: Long): ClipboardChip? {
        val chip = active ?: return null
        if (timeoutMs > 0L && nowMs - chip.timestampMs >= timeoutMs) {
            active = null
            return null
        }
        return chip
    }

    @Synchronized
    fun remainingMs(nowMs: Long): Long {
        val chip = active ?: return 0L
        if (timeoutMs <= 0L) return -1L
        val rem = timeoutMs - (nowMs - chip.timestampMs)
        if (rem <= 0L) {
            active = null
            return 0L
        }
        return rem
    }

    @Synchronized
    fun consume(): String? {
        val chip = active ?: return null
        lastConsumedKey = clipKey(chip.text, chip.timestampMs)
        active = null
        return chip.text
    }

    @Synchronized
    fun dismiss(): Boolean {
        val chip = active ?: return false
        lastConsumedKey = clipKey(chip.text, chip.timestampMs)
        active = null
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
