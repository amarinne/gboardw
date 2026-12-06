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

    @Test fun backspaceAfterSuggestionTapSwapsBackToOriginalWordAndResumesEditing() {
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

        val editor = SimpleEditor()
        val host = GuardedHost(editor)
        val composer = WordComposer(host)

        // Type "viêt", tap suggestion "việt" -> "việt ", then immediately Backspace -> swaps back to "viêt"!
        "vieet".forEach { composer.type(it) }
        assertEquals("viêt", editor.text)
        assertTrue(composer.acceptSuggestion("việt", true))
        assertEquals("việt ", editor.text)

        assertTrue(composer.undoSuggestion("việt ", "viêt"))
        assertEquals("viêt", editor.text)
        assertEquals("viêt", composer.activeWord())

        // Live Telex editing resumes immediately on the restored word ("viêt" + 's' -> "viết").
        assertTrue(composer.type('s'))
        assertEquals("viết", editor.text)

        // Next-word suggestion undo ("viết " + tap "Nam" -> "viết Nam ", Backspace -> "viết ").
        assertTrue(composer.type(' '))
        assertTrue(composer.acceptSuggestion("Nam", true))
        assertEquals("viết Nam ", editor.text)
        assertTrue(composer.undoSuggestion("Nam ", ""))
        assertEquals("viết ", editor.text)
        assertEquals("", composer.activeWord())

        // Backspacing a trailing space after an undone next-word hands space-delete to stock,
        // and the next backspace adopts the word touching the caret for immediate candidate output.
        assertFalse(composer.type('\b'))
        editor.replace(1, "") // stock deletes trailing space -> "viết"
        assertEquals("viết", editor.text)
        assertTrue(composer.type('\b'))
        assertEquals("viế", editor.text)
        assertEquals("viế", composer.activeWord())
        assertEquals("viế", ComposerSession.extractCursorWord(host.lastBefore()))
    }

    @Test fun nativeAutoPasteDismissPolicyPreservesChipOnPasteAndTimeout() {
        assertTrue(NativeAutoPastePolicy.shouldSuppressDismiss(0))  // text paste click
        assertTrue(NativeAutoPastePolicy.shouldSuppressDismiss(1))  // image paste click
        assertTrue(NativeAutoPastePolicy.shouldSuppressDismiss(9))  // 2-minute timeout
        assertFalse(NativeAutoPastePolicy.shouldSuppressDismiss(7)) // matched/removed
        assertFalse(NativeAutoPastePolicy.shouldSuppressDismiss(10)) // clipboard item deleted/replaced
    }

    @Test fun languageSwitcherCachesEntriesAndRefreshesOnlyOnAddOrRemove() {
        data class FakeEntry(val id: String, val locale: Locale)
        val en = FakeEntry("en", Locale.forLanguageTag("en-US"))
        val vi = FakeEntry("vi", Locale.forLanguageTag("vi-VN"))
        val ja = FakeEntry("ja", Locale.forLanguageTag("ja-JP"))

        var enabledList = listOf(en, vi)
        var currentEntry: Any? = null
        var localeReads = 0
        var switchedTo: Any? = null

        val switcher = LanguageSwitcher(
            setCurrentEntry = { _, entry, _ -> switchedTo = entry },
            fetchEnabledEntries = { enabledList },
            fetchManager = { Any() },
            fetchCurrentEntry = { currentEntry },
            fetchLocale = { e -> localeReads++; (e as FakeEntry).locale },
            switchReason = "LANGUAGE_PICKER",
        )

        // Initial load builds cache once.
        assertEquals(2, switcher.count())
        assertEquals(1, switcher.rebuildCount)
        assertEquals(2, localeReads)

        // Repeated reads with unchanged list hit cache with 0 extra locale reflections.
        val opts1 = switcher.listOptions(fallbackActiveLang = "vi")
        val opts2 = switcher.listOptions(fallbackActiveLang = "vi")
        assertEquals(1, switcher.rebuildCount)
        assertEquals(2, localeReads)
        assertFalse(opts1[0].isActive)
        assertTrue(opts1[1].isActive)
        assertEquals(opts1, opts2)

        // Direct currentEntry match takes precedence over fallback language.
        currentEntry = en
        val opts3 = switcher.listOptions(fallbackActiveLang = "vi")
        assertTrue(opts3[0].isActive)
        assertFalse(opts3[1].isActive)
        assertEquals(1, switcher.rebuildCount)

        // Adding a language invalidates cache and refreshes once.
        enabledList = listOf(en, vi, ja)
        val opts4 = switcher.listOptions()
        assertEquals(3, opts4.size)
        assertEquals(2, switcher.rebuildCount)
        assertEquals("JA", opts4[2].code)
        assertEquals("日本", opts4[2].sublabel)

        // Switching invokes target entry directly.
        assertTrue(switcher.switchTo(ja))
        assertEquals(ja, switchedTo)

        // Removing a language refreshes cache cleanly.
        enabledList = listOf(en, ja)
        assertEquals(2, switcher.count())
        assertEquals(3, switcher.rebuildCount)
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

    @Test fun peekBeforeSwapsCursorWordAfterStockSpaceDelete() {
        var text = "việt "
        val conn = Any()
        val host = GuardedHost(object : GuardedHost.Editor {
            override fun read(): GuardedHost.Snapshot = GuardedHost.Snapshot(conn, text.length, text.length, text, "")
            override fun begin() {}
            override fun replace(before: Int, value: String) {
                text = text.dropLast(before) + value
            }
        })
        assertEquals("việt ", host.peekBefore())
        assertEquals("", ComposerSession.extractCursorWord(host.lastBefore()))
        assertEquals("việt", ComposerSession.extractPreviousWord(host.lastBefore(), ""))

        // Stock Gboard deletes the trailing space; peeking refreshes cursorWord to "việt".
        text = "việt"
        assertEquals("việt", host.peekBefore())
        assertEquals("việt", ComposerSession.extractCursorWord(host.lastBefore()))
        assertEquals("", ComposerSession.extractPreviousWord(host.lastBefore(), "việt"))
    }

    @Suppress("unused")
    private class FakeExternalEdits(val action: Int) {
        companion object {
            @JvmField val RESET = FakeExternalEdits(5)
            @JvmField val NO_ACTION = FakeExternalEdits(1)
        }
    }

    @Test fun findDefaultExternalEditsPicksActionOneConstant() {
        val picked = NativeCandidateBridge.findDefaultExternalEdits(FakeExternalEdits::class.java)
        assertSame(FakeExternalEdits.NO_ACTION, picked)
    }

    @Test fun staleCandidateRejectedAfterExternalCaretMoveToEarlierWord() {
        var text = "chào "
        var caret = text.length
        val conn = Any()
        val host = GuardedHost(object : GuardedHost.Editor {
            override fun read(): GuardedHost.Snapshot = GuardedHost.Snapshot(
                conn,
                caret,
                caret,
                text.substring(0, caret),
                text.substring(caret),
            )
            override fun begin() {}
            override fun replace(before: Int, value: String) {
                text = text.substring(0, caret - before) + value + text.substring(caret)
                caret = caret - before + value.length
            }
        })
        val composer = WordComposer(host)
        for (c in "vieet") assertTrue(composer.type(c))
        assertEquals("chào viêt", text)
        val publishedWord = composer.activeWord()
        val publishedConn = host.lastReadConnection()
        val publishedCaret = host.lastReadCaret()
        assertEquals("viêt", publishedWord)
        assertSame(conn, publishedConn)
        assertEquals(9, publishedCaret)

        // User taps externally to move caret to end of earlier word "chào".
        caret = 4
        composer.externalContextChanged()
        assertEquals("", host.lastBefore())
        assertEquals(-1, host.lastReadCaret())

        // Even if a stale candidate tap raced, context mismatch rejects it without touching "chào".
        assertFalse(composer.acceptSuggestion(publishedWord, publishedConn, publishedCaret, "việt", true))
        assertEquals("chào viêt", text)
        assertEquals(4, caret)
    }

    @Test fun inputPolicyDisablesSuggestionsOnNoSuggestionsFlagWhileKeepingTelex() {
        assertTrue(InputPolicy.supportsField(0x00001))
        assertTrue(InputPolicy.supportsSuggestions(0x00001))
        // TYPE_CLASS_TEXT | TYPE_TEXT_FLAG_NO_SUGGESTIONS = 0x80001
        assertTrue(InputPolicy.supportsField(0x80001))
        assertFalse(InputPolicy.supportsSuggestions(0x80001))
    }

    @Suppress("unused")
    private class FakeCandidate(val text: CharSequence) {
        class Builder {
            @JvmField var text: CharSequence = ""
            fun build(): FakeCandidate = FakeCandidate(text)
        }
    }

    @Suppress("unused")
    private class FakeEditor {
        var throwOnUpdate = false
        var updateCalls = 0
        var appendCalls = 0
        var onUpdateHook: (() -> Unit)? = null
        fun textCandidatesUpdated(hasCandidates: Boolean) {
            updateCalls++
            onUpdateHook?.invoke()
            if (throwOnUpdate) throw IllegalStateException("simulated host failure")
        }
        fun appendTextCandidates(list: List<*>, highlighted: FakeCandidate?, hasMore: Boolean) {
            appendCalls++
        }
    }

    @Suppress("unused")
    private class FakeIme(@JvmField val editor: FakeEditor) {
        fun requestCandidates(max: Int, reset: Boolean) {}
        fun selectCandidate(c: FakeCandidate, commit: Boolean) {}
    }

    private fun fakeBridge(): NativeCandidateBridge {
        val editorField = FakeIme::class.java.getDeclaredField("editor").apply { isAccessible = true }
        val updated = FakeEditor::class.java.getDeclaredMethod("textCandidatesUpdated", Boolean::class.javaPrimitiveType)
        val append = FakeEditor::class.java.getDeclaredMethod(
            "appendTextCandidates", List::class.java, FakeCandidate::class.java, Boolean::class.javaPrimitiveType
        )
        val req = FakeIme::class.java.getDeclaredMethod("requestCandidates", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
        val sel = FakeIme::class.java.getDeclaredMethod("selectCandidate", FakeCandidate::class.java, Boolean::class.javaPrimitiveType)
        val bCtor = FakeCandidate.Builder::class.java.getDeclaredConstructor()
        val bBuild = FakeCandidate.Builder::class.java.getDeclaredMethod("build")
        val textField = FakeCandidate.Builder::class.java.getDeclaredField("text")
        return NativeCandidateBridge(
            editorField = editorField,
            textCandidatesUpdated = updated,
            appendTextCandidates = append,
            requestCandidatesMethod = req,
            selectCandidateMethods = listOf(sel),
            resetInputContextMethod = null,
            emptyExternalEdits = null,
            asyncFetchSuggestionsMethod = null,
            builderCtor = bCtor,
            builderBuild = bBuild,
            textField = textField,
            rankField = null,
            positionField = null,
            typeField = null,
            recommendationType = null,
            predictionType = null,
        )
    }

    @Test fun failedPublishReleasesOwnershipAndAllowsRetryAndBridgeDepthIsThreadLocal() {
        val editor = FakeEditor()
        val ime = FakeIme(editor)
        val bridge = fakeBridge()
        val items = listOf(SuggestionItem("việt", isNextWord = false))

        // Failure inside textCandidatesUpdated(true) must release ownership and allow retry.
        editor.throwOnUpdate = true
        bridge.publishWord(ime, items, sourceWord = "viêt", connection = null, caretOffset = 4)
        assertFalse(bridge.isOwningStrip)
        assertEquals(0, bridge.publishedCount)
        assertFalse(bridge.isInsideBridgeCall)

        // Retry with the same items must run and succeed; nested handleRequestCandidates must keep
        // isInsideBridgeCall true on this thread while another thread sees false.
        editor.throwOnUpdate = false
        var otherThreadSawInside = true
        var stillInsideAfterNested = false
        editor.onUpdateHook = {
            assertTrue(bridge.isInsideBridgeCall)
            val t = Thread { otherThreadSawInside = bridge.isInsideBridgeCall }
            t.start()
            t.join()
            assertTrue(bridge.handleRequestCandidates(ime, 6))
            stillInsideAfterNested = bridge.isInsideBridgeCall
        }
        bridge.publishWord(ime, items, sourceWord = "viêt", connection = null, caretOffset = 4)
        assertTrue(bridge.isOwningStrip)
        assertEquals(1, bridge.publishedCount)
        assertEquals(2, editor.updateCalls)
        assertEquals(1, editor.appendCalls)
        assertFalse(otherThreadSawInside)
        assertTrue(stillInsideAfterNested)
        assertFalse(bridge.isInsideBridgeCall)
    }

    private class FakeOtherConfig {
        @JvmField var ratio: Float = 1.0f
        companion object {
            @JvmField val DEFAULT = FakeOtherConfig()
        }
    }

    private class FakeDecoderConfig {
        @JvmField var threshold: Float = 0.8f
        @JvmField var globeIgnoreMs: Float = 500.0f
        @JvmField var scale: Float = 1.0f
        companion object {
            @JvmField val DEFAULT = FakeDecoderConfig()
        }
    }

    private class FakeLatinIme {
        companion object {
            @JvmStatic fun otherConfig(): FakeOtherConfig = FakeOtherConfig()
            @JvmStatic fun decoderConfig(): FakeDecoderConfig = FakeDecoderConfig().apply { globeIgnoreMs = 300.0f }
        }
    }

    @Test fun globeThrottlePolicyFindsUnique500fDecoderConfigField() {
        val target = GlobeThrottlePolicy.findLatinThrottleConfig(FakeLatinIme::class.java)
        assertNotNull(target)
        val (method, field) = target!!
        assertEquals("decoderConfig", method.name)
        assertEquals("globeIgnoreMs", field.name)
        val cfg = method.invoke(null)!!
        assertEquals(300.0f, field.getFloat(cfg))
        field.setFloat(cfg, 0.0f)
        assertEquals(0.0f, field.getFloat(cfg))
    }

    @Test fun nativeCandidateBridgeClaimStripForWordPreservesSameImeItemsAndResetsOnNewIme() {
        val editor1 = FakeEditor()
        val ime1 = FakeIme(editor1)
        val ime2 = FakeIme(FakeEditor())
        val bridge = fakeBridge()
        val items = listOf(SuggestionItem("việt", isNextWord = false))

        bridge.publishWord(ime1, items, sourceWord = "viet", connection = null, caretOffset = 4)
        assertEquals(1, editor1.updateCalls)
        assertEquals(1, bridge.publishedCount)

        // Re-claiming for the same IME must not fire textCandidatesUpdated or drop pending items.
        bridge.claimStripForWord(ime1)
        assertTrue(bridge.isOwningStrip)
        assertEquals(1, editor1.updateCalls)
        assertEquals(1, bridge.publishedCount)

        // Claiming for a different IME must reset stale items from ime1 while claiming ownership.
        bridge.claimStripForWord(ime2)
        assertTrue(bridge.isOwningStrip)
        assertEquals(0, bridge.publishedCount)
    }
}
