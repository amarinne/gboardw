package com.ez.gboardw.hook

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties

internal enum class Status { resolved, no_match, ambiguous, query_error, preflight_rejected }
internal data class Record(
    val generation: String, val status: Status, val attempts: Int = 0,
    val retryAfter: Long = 0, val descriptors: Map<String, String> = emptyMap(),
    val reason: String = "", val candidates: Int = 0,
)

/** Single host process; one synchronized owner covers read, scan, and atomic replacement. */
internal class ResolutionCache(private val file: File) {
    @Synchronized
    fun resolve(generation: String, now: Long, discover: () -> Record,
                preflight: (Map<String, String>) -> Boolean): Record {
        var old = read()?.takeIf { it.generation == generation }
        if (old?.status == Status.resolved) {
            if (preflight(old.descriptors)) return old
            old = old.copy(status = Status.preflight_rejected, descriptors = emptyMap(), retryAfter = 0, reason = "cached_preflight_failed")
            write(old)
        }
        if (old?.status == Status.no_match || old?.status == Status.ambiguous) return old
        if (old != null && (old.attempts >= 2 || now < old.retryAfter)) return old
        val attempts = (old?.attempts ?: 0) + 1
        val running = Record(generation, Status.query_error, attempts, now + 300_000, reason = "attempt_in_progress")
        write(running) // A crash consumes one bounded attempt across restarts.
        val found = try { discover() } catch (_: Throwable) { running.copy(reason = "query_failed") }
        var result = found.copy(generation = generation, attempts = attempts)
        if (result.status == Status.resolved && !preflight(result.descriptors)) {
            result = result.copy(status = Status.preflight_rejected, descriptors = emptyMap(), reason = "live_preflight_failed")
        }
        if (result.status != Status.resolved) result = result.copy(descriptors = emptyMap())
        if (result.status == Status.query_error || result.status == Status.preflight_rejected) {
            result = result.copy(retryAfter = now + 300_000)
        }
        write(result)
        return result
    }

    @Synchronized fun read(): Record? = runCatching {
        if (!file.isFile || file.length() > 32_768) return null
        val p = Properties().apply { file.inputStream().use { load(it) } }
        require(p.getProperty("format") == "2")
        val generation = p.getProperty("generation")
        require(generation.matches(Regex("[a-f0-9]{64}")))
        val attempts = p.getProperty("attempts").toInt().also { require(it in 0..2) }
        val retry = p.getProperty("retry").toLong().also { require(it >= 0) }
        val status = Status.valueOf(p.getProperty("status"))
        val values = p.stringPropertyNames().filter { it.startsWith("symbol.") }
            .associate { it.removePrefix("symbol.") to p.getProperty(it) }
        require(values.size <= 64 && values.all { (k,v) -> k.matches(Regex("[A-Za-z]+")) && v.length <= 512 })
        require(status == Status.resolved || values.isEmpty())
        val reason = p.getProperty("reason", "").also { require(it.matches(Regex("[a-z_]{0,64}"))) }
        val candidates = p.getProperty("candidates", "0").toInt().also { require(it in 0..100000) }
        Record(generation, status, attempts, retry, values, reason, candidates)
    }.getOrNull()

    private fun write(record: Record) {
        val p = Properties()
        p["format"] = "2"; p["generation"] = record.generation; p["status"] = record.status.name
        p["attempts"] = record.attempts.toString(); p["retry"] = record.retryAfter.toString()
        p["reason"] = record.reason; p["candidates"] = record.candidates.toString()
        record.descriptors.forEach { (key,value) -> p["symbol.$key"] = value }
        atomicProperties(file, p)
    }
}

internal fun atomicProperties(file: File, properties: Properties) {
    file.parentFile!!.mkdirs()
    val temp = File(file.parentFile, file.name + ".new")
    FileOutputStream(temp).use { properties.store(it, null); it.fd.sync() }
    Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}
