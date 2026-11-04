package com.ez.gboardw

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Replays the installed Gboard rules without bundling its private resources. */
class GboardCompositionTest {
    private fun patterns(patched: Boolean): List<Pair<Regex, String>> {
        val path = System.getenv("GBOARD_VI_RULES")
        assumeTrue("Set GBOARD_VI_RULES to the extracted regex/replacement TSV", path != null)
        val stock = File(path!!).readLines().filter { it.isNotEmpty() }.map {
            val parts = it.split('\t', limit = 2)
            require(parts.size == 2)
            parts[0] to parts[1]
        }
        return WRules.testPatterns(
            if (patched) WRules.undoRules + stock + WRules.forwardRules else stock
        )
    }

    private fun compose(keys: String, patterns: List<Pair<Regex, String>>): String =
        keys.fold("") { buffer, key ->
            val next = buffer + key
            val rule = patterns.firstOrNull { (regex, _) -> regex.containsMatchIn(next) }
            if (rule == null) next else rule.first.replace(next, rule.second)
        }

    @Test fun stockReproducesReportedFailure() {
        val stock = patterns(patched = false)
        assertEquals("bưosng", compose("buwosng", stock))
        assertEquals("bướng", compose("buowsng", stock))
    }

    @Test fun wAndUwComposeLikeUow() {
        val patched = patterns(patched = true)
        for (keys in listOf("bwosng", "buwosng", "buowsng", "bwongs", "buwongs", "bwowsng")) {
            assertEquals(keys, "bướng", compose(keys, patched))
        }
        assertEquals("ướ", compose("wos", patched))
        assertEquals("ướ", compose("uwos", patched))
    }

    @Test fun toneOrderAndCaseKeepCorrectOrthography() {
        val patched = patterns(patched = true)
        for (core in listOf("wo", "uwo", "uow")) {
            for ((key, vowel) in listOf("f" to "ờ", "s" to "ớ", "r" to "ở", "x" to "ỡ", "j" to "ợ")) {
                val input = "b$core${key}ng"
                assertEquals(input, "bư${vowel}ng", compose(input, patched))
                assertEquals(input.uppercase(), "BƯ${vowel.uppercase()}NG", compose(input.uppercase(), patched))
            }
        }
        for (keys in listOf("bwsong", "buwsong", "buwosng", "buwongs")) {
            assertEquals(keys, "bướng", compose(keys, patched))
        }
        assertEquals("bươs", compose("bwoss", patched))
        assertEquals("bườ", compose("bwosf", patched))
        assertEquals("bướng bướng", compose("bwosng bwosng", patched))
    }

    @Test fun stockModifiersAndEscapesStayIntact() {
        val stock = patterns(patched = false)
        val patched = patterns(patched = true)
        for (keys in listOf("aw", "ow", "uw", "uow", "uoww", "buowsng", "thuowr", "huow", "uwis", "uwus")) {
            assertEquals(keys, compose(keys, stock), compose(keys, patched))
        }
        assertEquals("w", compose("ww", patched))
        assertEquals("cw", compose("cww", patched))
    }
}
