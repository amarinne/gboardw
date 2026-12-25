package com.ez.gboardw.hook

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Executors

class ResolutionCacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val generation = "a".repeat(64)
    private val symbols = mapOf("handle" to "LA;->b()Z")
    private fun cache() = ResolutionCache(temporary.newFolder().resolve("cache"))
    private fun positive() = Record(generation, Status.resolved, descriptors = symbols)

    @Test fun coldThenRestartedWarmNeverScansAgain() {
        val file = temporary.newFolder().resolve("cache")
        var scans = 0; var preflights = 0
        ResolutionCache(file).resolve(generation, 0, { scans++; positive() }, { preflights++; true })
        val result = ResolutionCache(file).resolve(generation, 1, { error("Warm scan") }, { preflights++; it == symbols })
        assertEquals(Status.resolved, result.status); assertEquals(1, scans); assertEquals(2, preflights)
    }
    @Test fun negativeAndAmbiguousResultsSurviveWithoutScanning() {
        for (status in listOf(Status.no_match, Status.ambiguous)) {
            val cache = cache()
            cache.resolve(generation, 0, { Record(generation,status) }, { false })
            assertEquals(status, cache.resolve(generation, 999999, { error("Rescan") }, { false }).status)
        }
    }
    @Test fun queryErrorsHavePersistedBackoffAndTwoAttemptLimit() {
        val cache = cache(); var scans = 0
        val query = { scans++; throw IllegalStateException() }
        cache.resolve(generation, 0, query, { false })
        cache.resolve(generation, 1, query, { false }); assertEquals(1, scans)
        cache.resolve(generation, 300001, query, { false })
        val last = cache.resolve(generation, 600002, query, { false })
        assertEquals(2, scans); assertEquals(2, last.attempts)
    }
    @Test fun everyGenerationChangeStartsFreshForPositiveAndNegativeRecords() {
        for (status in listOf(Status.resolved, Status.no_match, Status.ambiguous, Status.query_error)) {
            val cache = cache()
            cache.resolve(generation, 0, { positive().copy(status=status) }, { true })
            val changed = "b".repeat(64)
            val result = cache.resolve(changed, 1, { positive() }, { true })
            assertEquals(changed, result.generation); assertEquals(Status.resolved,result.status); assertEquals(1,result.attempts)
        }
    }
    @Test fun rejectedCachedMembersAreRemovedBeforeRecovery() {
        val cache = cache()
        cache.resolve(generation,0,{ positive() },{ true })
        val result = cache.resolve(generation,1,{ Record(generation,Status.no_match) },{ false })
        assertEquals(Status.no_match,result.status); assertTrue(cache.read()!!.descriptors.isEmpty())
    }
    @Test fun corruptOrOversizedDataIsAMiss() {
        for (text in listOf("bad data", "a".repeat(33000))) {
            val file = temporary.newFile().apply { writeText(text) }
            assertEquals(Status.resolved,ResolutionCache(file).resolve(generation,0,{positive()},{true}).status)
        }
    }
    @Test fun concurrentRequestsHaveOneScanOwner() {
        val cache = cache(); var scans = 0
        val pool = Executors.newFixedThreadPool(2)
        try {
            val jobs = (1..2).map { pool.submit<Record> { cache.resolve(generation,0,{ scans++; positive() },{true}) } }
            jobs.forEach { assertEquals(Status.resolved,it.get().status) }
            assertEquals(1,scans)
        } finally { pool.shutdownNow() }
    }
    @Test fun descriptorCorruptionFailsPreflightAndCannotActivate() {
        val cache = cache()
        val result = cache.resolve(generation,0,{positive().copy(descriptors=mapOf("bad" to "invalid"))},{it == symbols})
        assertEquals(Status.preflight_rejected,result.status); assertTrue(result.descriptors.isEmpty())
    }
    @Test fun diagnosticReasonAndCandidateCountSurviveRestart() {
        val cache = cache()
        cache.resolve(generation,0,{Record(generation,Status.ambiguous,reason="anchor_candidates",candidates=2)},{false})
        assertEquals("anchor_candidates",cache.read()!!.reason)
        assertEquals(2,cache.read()!!.candidates)
    }
    @Test fun atomicPropertiesCreatesParentsAndLeavesNoTempFile() {
        val dir = temporary.newFolder()
        val nested = dir.resolve("sub/dir/config.properties")
        val props = java.util.Properties().apply { setProperty("enabled", "true") }
        atomicProperties(nested, props)
        assertTrue(nested.isFile)
        assertFalse(nested.parentFile!!.resolve(nested.name + ".new").exists())
        val loaded = java.util.Properties().apply { nested.inputStream().use { load(it) } }
        assertEquals("true", loaded.getProperty("enabled"))
    }
}
