package com.ez.gboardw.hook

import com.ez.gboardw.engine.GuardedHost
import com.ez.gboardw.engine.NativeEngine
import com.ez.gboardw.engine.WordComposer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Locale

class StripAndClipboardTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun nativeSuggestionsCoverDiacriticsCompletionsAndAccentedPrefixes() {
        val viet = NativeEngine.suggest("viet", 6).toList()
        assertTrue("viet=$viet", viet.contains("việt") && viet.contains("viết"))

        val tieng = NativeEngine.suggest("tieng", 6).toList()
        assertTrue("tieng=$tieng", tieng.contains("tiếng"))

        val duoc = NativeEngine.suggest("duoc", 6).toList()
        assertTrue("duoc=$duoc", duoc.contains("được"))

        val ch = NativeEngine.suggest("ch", 6).toList()
        assertTrue("ch=$ch", ch.isNotEmpty() && ch.any { it == "cho" || it == "chỉ" || it == "chưa" })

        val duAccented = NativeEngine.suggest("đư", 6).toList()
        assertTrue("đư=$duAccented", duAccented.contains("được"))

        val ban = NativeEngine.suggest("bàn", 6).toList()
        assertTrue("bàn=$ban", ban.contains("bàn") && ban.any { it == "bạn" || it == "bán" || it == "bản" })
    }

    @Test fun predictorBoostsContextBigramsPreservesCaseAndLearnsUserPairs() {
        val file = temp.newFile("user_bigrams.tsv")
        val predictor = VietnamesePredictor(file)

        // Context boost: "tiếng" + "viet" puts "việt" first.
        val ctx = predictor.suggest("viet", "tiếng", 6)
        assertTrue(ctx.isNotEmpty())
        assertEquals("việt", ctx[0].text)
        assertFalse(ctx[0].isNextWord)

        // Case matching: TitleCase and UPPERCASE.
        val title = predictor.suggest("Viet", "tiếng", 6)
        assertEquals("Việt", title[0].text)
        val upper = predictor.suggest("VIET", "tiếng", 6)
        assertEquals("VIỆT", upper[0].text)

        // Curated next-word predictions after Space.
        val afterViet = predictor.suggest("", "việt", 6)
        assertTrue(afterViet.isNotEmpty() && afterViet[0].isNextWord)
        assertEquals("Nam", afterViet[0].text)

        val afterCam = predictor.suggest("", "cảm", 6)
        assertEquals("ơn", afterCam[0].text)

        val afterXin = predictor.suggest("", "xin", 6)
        assertTrue(afterXin.map { it.text }.containsAll(listOf("chào", "lỗi")))

        // On-device learning persists across reloads.
        repeat(3) { predictor.recordPair("gboardw", "mượt") }
        predictor.flush()
        val reloaded = VietnamesePredictor(file)
        val learned = reloaded.suggest("", "gboardw", 4)
        assertEquals(listOf("mượt"), learned.map { it.text })
    }

    @Test fun tapSuggestionReplacesWordAndChainsNextWordWhileSpaceStaysZeroAutocorrect() {
        class SimpleEditor : GuardedHost.Editor {
            var text = ""
            var cursor = 0
            val conn = Any()
            override fun read() = GuardedHost.Snapshot(
                conn, cursor, cursor,
                text.substring(maxOf(0, cursor - GuardedHost.BEFORE_LENGTH), cursor),
                text.substring(cursor, minOf(text.length, cursor + GuardedHost.CONTEXT_LENGTH))
            )
            override fun begin() {}
            override fun replace(before: Int, value: String) {
                val start = cursor - before
                text = text.substring(0, start) + value + text.substring(cursor)
                cursor = start + value.length
            }
        }

        // Space NEVER auto-applies suggestions (zero-autocorrect preserved).
        val eSpace = SimpleEditor()
        val cSpace = WordComposer(GuardedHost(eSpace))
        "viet ".forEach { cSpace.type(it) }
        assertEquals("viet ", eSpace.text)

        // Tapping a mid-word suggestion replaces the word + appends space, then next-word chains cleanly.
        val eTap = SimpleEditor()
        val host = GuardedHost(eTap)
        val cTap = WordComposer(host)
        "tieengs ".forEach { cTap.type(it) }
        assertEquals("tiếng ", eTap.text)
        "viet".forEach { cTap.type(it) }
        assertEquals("viet", cTap.activeWord())
        assertEquals("tiếng", ComposerSession.extractPreviousWord(host.lastBefore(), cTap.activeWord()))

        assertTrue(cTap.acceptSuggestion("việt", true))
        assertEquals("tiếng việt ", eTap.text)
        assertEquals("", cTap.activeWord())
        assertEquals("việt", ComposerSession.extractPreviousWord(host.lastBefore(), cTap.activeWord()))

        // Chain-tap next-word prediction "Nam".
        assertTrue(cTap.acceptSuggestion("Nam", true))
        assertEquals("tiếng việt Nam ", eTap.text)

        // Sentence punctuation stops previous-word prediction.
        assertEquals("", ComposerSession.extractPreviousWord("xin chào. ", ""))
    }

    @Test fun clipboardTrackerMatchesFcitx5TimeoutDeduplicationMaskingAndConsume() {
        val tracker = ClipboardTracker(timeoutMs = 120_000L)
        val t0 = 1_000_000L

        assertTrue(tracker.onClipObserved("  https://example.com/a\nb  ", false, t0, t0))
        val chip = tracker.current(t0 + 5_000L)!!
        assertEquals("https://example.com/a b", chip.preview)
        assertEquals("  https://example.com/a\nb  ", chip.text)

        // Duplicate poll of same clip does not re-trigger.
        assertFalse(tracker.onClipObserved("  https://example.com/a\nb  ", false, t0, t0 + 10_000L))

        // Still alive at 119s, expires at 120s.
        assertNotNull(tracker.current(t0 + 119_999L))
        assertNull(tracker.current(t0 + 120_000L))

        // Sensitive clips are masked with bullets and stay pasteable.
        val t1 = t0 + 200_000L
        assertTrue(tracker.onClipObserved("MySecretPass123", true, t1, t1))
        val secretChip = tracker.current(t1 + 1_000L)!!
        assertTrue(secretChip.sensitive)
        assertTrue(secretChip.preview.all { it == '\u2022' })
        assertEquals("MySecretPass123", tracker.consume())
        assertNull(tracker.current(t1 + 2_000L))

        // Consumed clip never resurrects on subsequent onStartInputView polls.
        assertFalse(tracker.onClipObserved("MySecretPass123", true, t1, t1 + 3_000L))

        // Dismissing hides clip permanently until a newer clip arrives.
        val t2 = t1 + 10_000L
        assertTrue(tracker.onClipObserved("hello", false, t2, t2))
        assertTrue(tracker.dismiss())
        assertNull(tracker.current(t2 + 100L))
        assertNull(tracker.persistent())
        assertFalse(tracker.onClipObserved("hello", false, t2, t2 + 200L))
        assertTrue(tracker.onClipObserved("world", false, t2 + 500L, t2 + 500L))
    }

    @Test fun persistentClipboardSlotSurvivesTimeoutAndRepeatQuickPastes() {
        val tracker = ClipboardTracker(timeoutMs = 120_000L)
        val t0 = 5_000_000L

        // Even an older pre-existing clip (copied 10 minutes ago) populates the persistent 4th slot.
        assertTrue(tracker.onClipObserved("quick paste me", false, t0 - 600_000L, t0))
        assertNull(tracker.current(t0)) // Idle banner stays hidden for old clips.
        assertEquals("quick paste me", tracker.persistent()?.text)

        // Repeat quick-pastes from the persistent 4th slot keep it available.
        assertEquals("quick paste me", tracker.consume(keepPersistent = true))
        assertEquals("quick paste me", tracker.persistent()?.text)
        assertEquals("quick paste me", tracker.consume(keepPersistent = true))

        // Explicit dismiss removes it from both surfaces until a new clip arrives.
        assertTrue(tracker.dismiss())
        assertNull(tracker.persistent())
        assertFalse(tracker.onClipObserved("quick paste me", false, t0 - 600_000L, t0 + 1_000L))
        assertTrue(tracker.onClipObserved("newer clip", false, t0 + 2_000L, t0 + 2_000L))
        assertEquals("newer clip", tracker.persistent()?.text)
    }

    @Test fun languagePopupLabelsAndGridColumnsFormatSixLanguagesCleanly() {
        assertEquals("EN" to "US", LanguageSwitcher.formatLabel(Locale.forLanguageTag("en-US"), false))
        assertEquals("EN" to "GB", LanguageSwitcher.formatLabel(Locale.forLanguageTag("en-GB"), true))
        assertEquals("VI" to "Việt", LanguageSwitcher.formatLabel(Locale.forLanguageTag("vi-VN"), false))
        assertEquals("JA" to "日本", LanguageSwitcher.formatLabel(Locale.forLanguageTag("ja-JP"), false))
        assertEquals("RU" to "Рус", LanguageSwitcher.formatLabel(Locale.forLanguageTag("ru-RU"), false))
        assertEquals("KO" to "한국", LanguageSwitcher.formatLabel(Locale.forLanguageTag("ko-KR"), false))
        assertEquals("ZH" to "中文", LanguageSwitcher.formatLabel(Locale.forLanguageTag("zh-CN"), false))

        assertEquals(2, LanguagePopupMenu.gridColumns(2))
        assertEquals(3, LanguagePopupMenu.gridColumns(3))
        assertEquals(2, LanguagePopupMenu.gridColumns(4))
        assertEquals(3, LanguagePopupMenu.gridColumns(5))
        assertEquals(3, LanguagePopupMenu.gridColumns(6))
    }
}
