package com.ez.gboardw.hook

import java.io.File
import java.util.Properties

internal enum class Status { resolved, no_match, ambiguous, query_error, preflight_rejected }
internal data class Record(
    val generation: String, val status: Status, val attempts: Int = 0,
    val retryAfter: Long = 0, val descriptors: Map<String, String> = emptyMap(),
    val reason: String = "", val candidates: Int = 0,
)

/** Single host process; one synchronized owner covers read, scan, and atomic replacement. */
internal class ResolutionCache(private val file: File) {
    companion object {
        const val FORMAT = "2"
        private const val MAX_ATTEMPTS = 2
        private const val RETRY_DELAY = 300_000L
        private val GEN_REGEX = Regex("[a-f0-9]{64}")
        private val KEY_REGEX = Regex("[A-Za-z]+")
        private val REASON_REGEX = Regex("[a-z_]{0,64}")

        internal fun sanitizeReason(reason: String): String {
            if (reason.matches(REASON_REGEX)) return reason
            return reason.lowercase().replace(Regex("[^a-z_]"), "_").take(64)
        }
    }

    @Synchronized
    fun resolve(generation: String, now: Long, discover: () -> Record,
                preflight: (Map<String, String>) -> Boolean): Record =
        resolveMapped(generation, now, { discover() to null }, { if (preflight(it)) Unit else null }).first

    @Synchronized
    fun <T> resolveMapped(generation: String, now: Long, discover: () -> Pair<Record, T?>,
                          preflight: (Map<String, String>) -> T?): Pair<Record, T?> {
        var old = read()?.takeIf { it.generation == generation }
        if (old?.status == Status.resolved) {
            val validated = preflight(old.descriptors)
            if (validated != null) return old to validated
            old = old.copy(status = Status.preflight_rejected, descriptors = emptyMap(), retryAfter = 0, reason = "cached_preflight_failed")
            write(old)
        }
        if (old?.status == Status.no_match || old?.status == Status.ambiguous) return old to null
        if (old != null && (old.attempts >= MAX_ATTEMPTS || now < old.retryAfter)) return old to null
        val attempts = (old?.attempts ?: 0) + 1
        val running = Record(generation, Status.query_error, attempts, now + RETRY_DELAY, reason = "attempt_in_progress")
        write(running) // A crash consumes one bounded attempt across restarts.
        val (found, prevalidated) = try { discover() } catch (_: Throwable) { running.copy(reason = "query_failed") to null }
        var result = found.copy(generation = generation, attempts = attempts)
        var resolvedValue: T? = null
        if (result.status == Status.resolved) {
            resolvedValue = prevalidated ?: preflight(result.descriptors)
            if (resolvedValue == null) {
                result = result.copy(status = Status.preflight_rejected, descriptors = emptyMap(), reason = "live_preflight_failed")
            }
        }
        if (result.status != Status.resolved) result = result.copy(descriptors = emptyMap())
        if (result.status == Status.query_error || result.status == Status.preflight_rejected) {
            result = result.copy(retryAfter = now + RETRY_DELAY)
        }
        write(result)
        return result to resolvedValue
    }

    @Synchronized fun read(): Record? = runCatching {
        if (!file.isFile || file.length() > 32_768) return null
        val p = Properties().apply { file.inputStream().use { load(it) } }
        require(p.getProperty("format") == FORMAT)
        val generation = p.getProperty("generation")
        require(generation.matches(GEN_REGEX))
        val attempts = p.getProperty("attempts").toInt().also { require(it in 0..MAX_ATTEMPTS) }
        val retry = p.getProperty("retry").toLong().also { require(it >= 0) }
        val status = Status.valueOf(p.getProperty("status"))
        val values = p.stringPropertyNames().filter { it.startsWith("symbol.") }
            .associate { it.removePrefix("symbol.") to p.getProperty(it) }
        require(values.size <= 64 && values.all { (k,v) -> k.matches(KEY_REGEX) && v.length <= 512 })
        require(status == Status.resolved || values.isEmpty())
        val reason = p.getProperty("reason", "").also { require(it.matches(REASON_REGEX)) }
        val candidates = p.getProperty("candidates", "0").toInt().also { require(it in 0..100000) }
        Record(generation, status, attempts, retry, values, reason, candidates)
    }.getOrNull()

    private fun write(record: Record) {
        val p = Properties()
        p["format"] = FORMAT; p["generation"] = record.generation; p["status"] = record.status.name
        p["attempts"] = record.attempts.toString(); p["retry"] = record.retryAfter.toString()
        p["reason"] = sanitizeReason(record.reason); p["candidates"] = record.candidates.coerceIn(0, 100000).toString()
        record.descriptors.forEach { (key,value) -> p["symbol.$key"] = value }
        atomicProperties(file, p)
    }
}
