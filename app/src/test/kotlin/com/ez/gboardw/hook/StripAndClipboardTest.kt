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
        reloaded.awaitLoaded()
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

        // Backspacing a trailing space after an undone next-word deletes the space cleanly
        // inside the retained boundary, and the next backspace deletes into "viế".
        assertTrue(composer.type('\b'))
        assertEquals("viết", editor.text)
        assertTrue(composer.type('\b'))
        assertEquals("viế", editor.text)
        assertEquals("viế", composer.activeWord())
        assertEquals("viế", ComposerSession.extractCursorWord(host.lastBefore()))
    }

    @Test fun nativeAutoPastePolicyMatchesCoexistPriorityAndDismissRules() {
        // Paste clicks (0, 1, 11) and explicit delete/clear (10) dismiss the chip.
        assertFalse(NativeAutoPastePolicy.shouldSuppressDismiss(0))
        assertFalse(NativeAutoPastePolicy.shouldSuppressDismiss(1))
        assertFalse(NativeAutoPastePolicy.shouldSuppressDismiss(11))
        assertFalse(NativeAutoPastePolicy.shouldSuppressDismiss(10))
        // Spurious text-match auto-dismiss (7) and 2-minute timeout (9) are suppressed for normal clips,
        // while sensitive clips (password managers) must still expire on the 2-minute timeout (9).
        assertTrue(NativeAutoPastePolicy.shouldSuppressDismiss(7))
        assertTrue(NativeAutoPastePolicy.shouldSuppressDismiss(9))
        assertTrue(NativeAutoPastePolicy.shouldSuppressDismiss(7, isSensitive = true))
        assertFalse(NativeAutoPastePolicy.shouldSuppressDismiss(9, isSensitive = true))

        // PREEMPTIVE_WITH_SUPPRESSION is demoted to PREEMPTIVE so auto-suggestions stay visible
        // while idle empty fields still show Gboard's native paste chip.
        assertTrue(NativeAutoPastePolicy.shouldDemoteToCoexist("PREEMPTIVE_WITH_SUPPRESSION"))
        assertFalse(NativeAutoPastePolicy.shouldDemoteToCoexist("PREEMPTIVE"))
        assertFalse(NativeAutoPastePolicy.shouldDemoteToCoexist("DEFAULT"))
        assertFalse(NativeAutoPastePolicy.shouldDemoteToCoexist(null))
    }

    @Test fun autoPasteStripLabelFormattingCoversShortLongMultilineSensitiveAndImage() {
        val icon = AutoPasteController.CLIP_ICON
        assertEquals("$icon hello", AutoPasteController.formatStripLabel("hello", "", sensitive = false))
        assertEquals("$icon 0912345678", AutoPasteController.formatStripLabel("0912345678", "", sensitive = false))
        assertEquals("$icon Xin chào thế giới", AutoPasteController.formatStripLabel("  Xin\n\tchào   thế giới  ", "", sensitive = false))
        assertEquals(
            "$icon 123456789012345678901234",
            AutoPasteController.formatStripLabel("123456789012345678901234567890", "", sensitive = false),
        )
        assertEquals("$icon •••••", AutoPasteController.formatStripLabel("secret123", "", sensitive = true))
        assertEquals("$icon Image", AutoPasteController.formatStripLabel("   ", "content://media/shot.png", sensitive = false))
        assertNull(AutoPasteController.formatStripLabel("   ", "", sensitive = false))
        assertTrue(AutoPasteController.isMaskedText("•••••"))
        assertFalse(AutoPasteController.isMaskedText("hello"))
    }

    @Suppress("unused")
    private enum class FakePriority { DEFAULT, PREEMPTIVE, PREEMPTIVE_WITH_SUPPRESSION }

    @Suppress("unused")
    private enum class FakeProactiveCategory { UNKNOWN, CLIPBOARD }

    @Suppress("unused")
    private class FakeProactiveSuggestions(
        @JvmField val category: FakeProactiveCategory = FakeProactiveCategory.CLIPBOARD,
        @JvmField val views: List<Any> = listOf("chip"),
    )

    @Suppress("unused")
    private class FakeAutoPasteHelper {
        @JvmField var priority: FakePriority? = FakePriority.PREEMPTIVE
        @JvmField var clips: List<FakeClipItem>? = listOf(FakeClipItem(FakeClipContent("Xin chào thế giới", "", 0, 0, "", 0)))
        @JvmField var suggestions: FakeProactiveSuggestions? = FakeProactiveSuggestions()
        @JvmField val chipViews: MutableMap<Any, Any> = HashMap()
        @JvmField val plainTextViews: MutableSet<Any> = HashSet()
        var dismissedCode: Int? = null

        private fun showWithPriority(p: FakePriority, suppressFloating: Boolean) {
            priority = p
        }

        private fun dismiss(code: Int) {
            dismissedCode = code
            clips = null
            suggestions = null
        }
    }

    @Test fun autoPasteControllerExtractsActiveClipMetadataAndHandlesSensitiveAndImage() {
        val dismissMethod = FakeAutoPasteHelper::class.java.getDeclaredMethod("dismiss", Int::class.javaPrimitiveType)
        val controller = AutoPasteController.from(FakeAutoPasteHelper::class.java, dismissMethod)
        assertNotNull(controller)
        assertEquals(FakePriority.PREEMPTIVE, controller!!.preemptive)

        val helper = FakeAutoPasteHelper()
        controller.trackHelper(helper)
        assertTrue(controller.hasActiveClip())

        val textClip = controller.activeClipInfo()
        assertNotNull(textClip)
        assertEquals("Xin chào thế giới", textClip!!.fullText)
        assertFalse(textClip.sensitive)
        assertEquals("${AutoPasteController.CLIP_ICON} Xin chào thế giới", textClip.chipLabel)

        // Sensitive clip (isSensitive=true) masks preview.
        helper.clips = listOf(FakeClipItem(FakeClipContent("top-secret", "", 0, 0, "", 0, isSensitive = true)))
        val secretClip = controller.activeClipInfo()
        assertNotNull(secretClip)
        assertTrue(secretClip!!.sensitive)
        assertEquals("${AutoPasteController.CLIP_ICON} •••••", secretClip.chipLabel)

        // Image clip with empty text and non-empty URI shows Image label.
        helper.clips = listOf(FakeClipItem(FakeClipContent("", "", 2, 0, "content://media/1", 0)))
        val imageClip = controller.activeClipInfo()
        assertNotNull(imageClip)
        assertEquals("${AutoPasteController.CLIP_ICON} Image", imageClip!!.chipLabel)

        // Once clip is dismissed/cleared, activeClipInfo becomes null.
        helper.clips = null
        assertFalse(controller.hasActiveClip())
        assertNull(controller.activeClipInfo())
    }

    @Test fun clipboardHistoryPolicyKeepsBeyondFiveItemsDeduplicatesAndPreservesSections() {
        assertTrue(ClipboardHistoryPolicy.RETENTION_MS >= 10L * 365 * 24 * 60 * 60 * 1000L)

        // 12 unpinned items including duplicates: keeps 10 unique newest-first (well past Gboard's 5-item cap).
        val unpinned = listOf("a", "b", "a", "c", "d", "e", "f", "g", "b", "h", "i", "j")
        val pinned = listOf("pin1", "pin2")
        val other = listOf("shot1")

        val withHeaders = ClipboardHistoryPolicy.mergeAndDeduplicate(
            unpinned = unpinned,
            pinned = pinned,
            other = other,
            includeHeaders = true,
            headerRecent = "<RECENT>",
            headerPinned = "<PINNED>",
            headerOther = "<OTHER>",
            dedupKey = { it },
        )
        assertEquals(
            listOf("<RECENT>", "a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "<PINNED>", "pin1", "pin2", "<OTHER>", "shot1"),
            withHeaders,
        )

        val capped = ClipboardHistoryPolicy.mergeAndDeduplicate(
            unpinned = (1..70).map { "item-$it" },
            pinned = listOf("pin1"),
            other = emptyList(),
            includeHeaders = false,
            headerRecent = "<RECENT>",
            headerPinned = "<PINNED>",
            headerOther = "<OTHER>",
            dedupKey = { it },
        )
        assertEquals(ClipboardHistoryPolicy.MAX_UNPINNED_ITEMS + 1, capped.size)
        assertEquals("item-1", capped.first())
        assertEquals("pin1", capped.last())
    }

    @Suppress("unused")
    private class FakeImmutableList<T>(private val backing: List<T>) : AbstractList<T>() {
        override val size: Int get() = backing.size
        override fun get(index: Int): T = backing[index]
        companion object {
            @JvmStatic fun <T> copyOf(c: Collection<T>): FakeImmutableList<T> = FakeImmutableList(ArrayList(c))
        }
    }

    @Suppress("unused")
    private class FakeClipContent(
        @JvmField val text: String,
        @JvmField val htmlText: String,
        @JvmField val itemType: Int,
        @JvmField val entityType: Int,
        @JvmField val uri: String,
        @JvmField val viewType: Int,
        @JvmField val isSensitive: Boolean = false,
    ) {
        override fun toString(): String =
            "frd[text=$text, htmlText=$htmlText, itemType=$itemType, entityType=$entityType, uri=$uri, viewType=$viewType, isSensitive=$isSensitive]"
    }

    @Suppress("unused")
    private class FakeClipItem(@JvmField var content: FakeClipContent) {
        fun setText(text: String) {
            content = FakeClipContent(
                text = text,
                htmlText = content.htmlText,
                itemType = content.itemType,
                entityType = content.entityType,
                uri = content.uri,
                viewType = content.viewType,
                isSensitive = content.isSensitive,
            )
        }
        override fun toString(): String = "ClipItem{ clipItemContent = $content }"
        companion object {
            @JvmField val RECENT = FakeClipItem(FakeClipContent("", "", 0, 0, "", 1))
            @JvmField val PINNED = FakeClipItem(FakeClipContent("", "", 0, 0, "", 2))
            @JvmField val OTHER = FakeClipItem(FakeClipContent("", "", 0, 0, "", 3))
        }
    }

    @Suppress("unused")
    private class FakeClipboardUtils {
        companion object {
            var unpinnedRows: List<FakeClipItem> = emptyList()
            var pinnedRows: List<FakeClipItem> = emptyList()
            var otherRows: List<FakeClipItem> = emptyList()

            @JvmStatic fun toValues(item: FakeClipItem): android.content.ContentValues? = null
            @JvmStatic fun loadItems(ctx: android.content.Context, headers: Boolean): FakeImmutableList<FakeClipItem> =
                FakeImmutableList.copyOf(emptyList())
            @JvmStatic fun queryItems(
                ctx: android.content.Context?,
                selection: String,
                args: Array<String>?,
                orderBy: String,
            ): FakeImmutableList<FakeClipItem> = when {
                selection.contains("(item_type & 1) != 0") -> FakeImmutableList.copyOf(pinnedRows)
                selection.contains("(item_type & 2) != 0") -> FakeImmutableList.copyOf(otherRows)
                else -> FakeImmutableList.copyOf(unpinnedRows)
            }
        }
    }

    @Test fun clipboardHistoryBridgeDiscoversHeadersDeduplicatesAndReturnsMoreThanFiveItems() {
        val bridge = ClipboardHistoryBridge.from(FakeClipboardUtils::class.java)
        assertNotNull(bridge)
        val item1 = FakeClipItem(FakeClipContent("one", "", 0, 0, "", 0))
        val item2 = FakeClipItem(FakeClipContent("two", "", 0, 0, "", 0))
        val dup1 = FakeClipItem(FakeClipContent("one", "", 0, 0, "", 0))
        val item3 = FakeClipItem(FakeClipContent("three", "", 0, 0, "", 0))
        val item4 = FakeClipItem(FakeClipContent("four", "", 0, 0, "", 0))
        val item5 = FakeClipItem(FakeClipContent("five", "", 0, 0, "", 0))
        val item6 = FakeClipItem(FakeClipContent("six", "", 0, 0, "", 0))
        val item7 = FakeClipItem(FakeClipContent("seven", "", 0, 0, "", 0))
        val secret = FakeClipItem(FakeClipContent("s3cr3t-password", "", 0, 0, "", 0, isSensitive = true))
        val pin1 = FakeClipItem(FakeClipContent("pinned", "", 1, 0, "", 0))
        FakeClipboardUtils.unpinnedRows = listOf(item1, secret, item2, dup1, item3, item4, item5, item6, item7)
        FakeClipboardUtils.pinnedRows = listOf(pin1)
        FakeClipboardUtils.otherRows = emptyList()

        val result = bridge!!.loadPersistentHistory(null, includeHeaders = true) as? List<*>
        assertNotNull(result)
        assertFalse("Sensitive unpinned clip must never appear in persistent history", result!!.contains(secret))
        assertEquals(
            listOf(
                FakeClipItem.RECENT,
                item1, item2, item3, item4, item5, item6, item7,
                FakeClipItem.PINNED,
                pin1,
                FakeClipItem.OTHER,
            ),
            result,
        )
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
    private enum class FakeCandidateType { RECOMMENDATION, PREDICTION }

    @Suppress("unused")
    private class FakeCandidate(b: Builder) {
        @JvmField val text: CharSequence? = b.text
        @JvmField val contentDescription: String? = b.contentDescription
        @JvmField val type: FakeCandidateType = b.type
        @JvmField val rank: Int = b.rank
        @JvmField val position: Int = b.position
        @JvmField val data: Any? = b.data
        @JvmField val uiData: Any? = b.uiData
        @JvmField val renderStyle: Int = b.renderStyle

        override fun toString(): String {
            val styleName = when (renderStyle) {
                1 -> "DEFAULT"
                9 -> "CHIP"
                10 -> "ICON_HOLDER"
                else -> "OTHER"
            }
            return "Candidate : text = '$text' : rank = $rank : position = $position : autoCorrection = false : type = $type : renderStyle = $styleName : contentDescription = $contentDescription : revertAutoCorrection = false"
        }

        class Builder {
            @JvmField var text: CharSequence? = null
            @JvmField var contentDescription: String? = null
            @JvmField var type: FakeCandidateType = FakeCandidateType.RECOMMENDATION
            @JvmField var rank: Int = 0
            @JvmField var position: Int = 0
            @JvmField var data: Any? = null
            @JvmField var uiData: Any? = null
            @JvmField var renderStyle: Int = 1

            fun build(): FakeCandidate {
                if (renderStyle == 10 && uiData !is Int) {
                    throw IllegalStateException("Image model $uiData is not supported")
                }
                return FakeCandidate(this)
            }
        }
    }

    @Suppress("unused")
    private class FakeEditor {
        var throwOnUpdate = false
        var updateCalls = 0
        var appendCalls = 0
        var lastAppended: List<FakeCandidate> = emptyList()
        var onUpdateHook: (() -> Unit)? = null
        var onUpdateShown: ((Boolean) -> Unit)? = null
        fun textCandidatesUpdated(hasCandidates: Boolean) {
            updateCalls++
            onUpdateShown?.invoke(hasCandidates)
            onUpdateHook?.invoke()
            if (throwOnUpdate) throw IllegalStateException("simulated host failure")
        }
        @Suppress("UNCHECKED_CAST")
        fun appendTextCandidates(list: List<*>, highlighted: FakeCandidate?, hasMore: Boolean) {
            appendCalls++
            lastAppended = list.filterIsInstance<FakeCandidate>()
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
        val probe = NativeCandidateBridge.probeBuilderFields(
            FakeCandidate::class.java, FakeCandidate.Builder::class.java, bCtor, bBuild
        )!!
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
            textField = probe.textField,
            rankField = probe.rankField,
            positionField = probe.positionField,
            typeField = probe.typeField,
            recommendationType = probe.recommendationType,
            predictionType = probe.predictionType,
            renderStyleField = probe.renderStyleField,
            uiDataField = probe.uiDataField,
            contentDescField = probe.contentDescField,
            candidatePositionField = probe.candidatePositionField,
            candidateRankField = probe.candidateRankField,
        )
    }

    @Test fun nativeCandidateBridgeProbesChipStyleAndInjectsPasteOptionIntoSuggestionStrip() {
        val bridge = fakeBridge()
        assertTrue(bridge.pasteChipStyleHooked)

        val clip = ActiveClipInfo(
            fullText = "hello clipboard",
            uri = "",
            sensitive = false,
            chipLabel = "${AutoPasteController.CLIP_ICON} hello cl…",
            contentDesc = "Paste hello cl…",
        )

        fun cand(text: String, pos: Int, rank: Int = pos): FakeCandidate =
            FakeCandidate.Builder().apply {
                this.text = text
                this.position = pos
                this.rank = rank
            }.build()

        // 1 suggestion on 3-slot strip -> appends paste chip at position 1 without dropping suggestion.
        val one = bridge.injectPasteCandidate(listOf(cand("chào", 0)), null, clip, visibleSlots = 3)!!
        assertEquals(2, one.size)
        val onePaste = one[1] as FakeCandidate
        assertEquals(clip.chipLabel, onePaste.text)
        assertEquals(clip.chipLabel, onePaste.uiData)
        assertEquals(NativeCandidateBridge.RENDER_STYLE_CHIP, onePaste.renderStyle)
        assertEquals(1, onePaste.position)
        assertEquals(clip, bridge.lookupPasteSelection(onePaste))
        assertNull(bridge.lookupPasteSelection(one[0]))

        // 2 suggestions on 3-slot strip -> appends paste chip at position 2 keeping both suggestions.
        val two = bridge.injectPasteCandidate(listOf(cand("chào", 0), cand("cảm", 1)), null, clip, visibleSlots = 3)!!
        assertEquals(3, two.size)
        assertEquals("chào", (two[0] as FakeCandidate).text)
        assertEquals("cảm", (two[1] as FakeCandidate).text)
        assertEquals(2, (two[2] as FakeCandidate).position)
        assertEquals(clip, bridge.lookupPasteSelection(two[2]))

        // 3 suggestions with center highlighted -> replaces rightmost position 2, keeping highlighted center.
        val c0 = cand("chào", 0)
        val c1 = cand("cảm", 1)
        val c2 = cand("lỗi", 2)
        val three = bridge.injectPasteCandidate(listOf(c0, c1, c2), highlighted = c1, clip = clip, visibleSlots = 3)!!
        assertEquals(3, three.size)
        assertSame(c0, three[0])
        assertSame(c1, three[1])
        val threePaste = three[2] as FakeCandidate
        assertEquals(2, threePaste.position)
        assertEquals(NativeCandidateBridge.RENDER_STYLE_CHIP, threePaste.renderStyle)
        assertEquals(clip, bridge.lookupPasteSelection(threePaste))

        // 5 suggestions on 3-slot phone -> replaces visible rightmost slot (pos 2), NOT invisible pos 4.
        val five = (0..4).map { cand("w$it", it) }
        val fiveOn3 = bridge.injectPasteCandidate(five, highlighted = five[1], clip = clip, visibleSlots = 3)!!
        assertSame(five[0], fiveOn3[0])
        assertSame(five[1], fiveOn3[1])
        assertEquals(clip, bridge.lookupPasteSelection(fiveOn3[2]))
        assertSame(five[3], fiveOn3[3])
        assertSame(five[4], fiveOn3[4])

        // 5 suggestions on 5-slot unfolded screen -> replaces rightmost slot (pos 4).
        val fiveOn5 = bridge.injectPasteCandidate(five, highlighted = five[2], clip = clip, visibleSlots = 5)!!
        assertSame(five[0], fiveOn5[0])
        assertSame(five[1], fiveOn5[1])
        assertSame(five[2], fiveOn5[2])
        assertSame(five[3], fiveOn5[3])
        assertEquals(clip, bridge.lookupPasteSelection(fiveOn5[4]))

        // Overflow batch (minPos > 0) is left untouched (returns null).
        assertNull(bridge.injectPasteCandidate(listOf(cand("x", 3), cand("y", 4)), null, clip, visibleSlots = 3))

        // Vietnamese mid-word handleRequestCandidates keeps top suggestions + rightmost paste chip.
        val editor = FakeEditor()
        val ime = FakeIme(editor)
        val viItems = listOf("việt", "viết", "viện", "viên").map { SuggestionItem(it, isNextWord = false) }
        bridge.publishWord(ime, viItems, sourceWord = "viet", activeClipLabel = clip.chipLabel)
        assertTrue(bridge.handleRequestCandidates(ime, maxCount = 6, activeClip = clip, visibleSlots = 3))
        assertEquals(listOf("việt", "viết", clip.chipLabel), editor.lastAppended.map { it.text })
        assertEquals(NativeCandidateBridge.RENDER_STYLE_CHIP, editor.lastAppended[2].renderStyle)
        assertEquals(clip.chipLabel, editor.lastAppended[2].uiData)
        assertEquals(clip, bridge.lookupPasteSelection(editor.lastAppended[2]))
        assertEquals("việt", bridge.lookupSelection(editor.lastAppended[0])?.item?.text)
    }

    @Test fun unknownWordKeepsTheActivePastePillUntilTheClipGoesAway() {
        val clip = ActiveClipInfo("hello clip", "", sensitive = false, "📋 hello clip", "hello clip")
        val bridge = fakeBridge()
        val editor = FakeEditor()
        val ime = FakeIme(editor)
        val shown = ArrayList<Boolean>()
        editor.onUpdateShown = { shown += it }

        // "xyzq" has no suggestions: the strip stays up with only the paste pill.
        bridge.publishWord(ime, emptyList(), sourceWord = "xyzq", caretOffset = 4, activeClipLabel = clip.chipLabel)
        assertEquals(listOf(true), shown)
        assertTrue(bridge.handleRequestCandidates(ime, maxCount = 6, activeClip = clip, visibleSlots = 3))
        assertEquals(listOf(clip.chipLabel), editor.lastAppended.map { it.text })
        assertEquals(clip, bridge.lookupPasteSelection(editor.lastAppended.single()))

        // An identical refresh does not redraw the strip.
        bridge.publishWord(ime, emptyList(), sourceWord = "xyzq", caretOffset = 4, activeClipLabel = clip.chipLabel)
        assertEquals(listOf(true), shown)

        // The clip expired: the strip is cleared, and a late request gets nothing.
        val pill = editor.lastAppended.single()
        bridge.publishWord(ime, emptyList(), sourceWord = "xyzq", caretOffset = 4)
        assertEquals(listOf(true, false), shown)
        assertNull(bridge.lookupPasteSelection(pill))
        assertTrue(bridge.handleRequestCandidates(ime, maxCount = 6, visibleSlots = 3))
        assertTrue(editor.lastAppended.isEmpty())

        // The clip can also change between the publish and the host's request.
        bridge.publishWord(ime, emptyList(), sourceWord = "xyzq", caretOffset = 4, activeClipLabel = clip.chipLabel)
        assertTrue(bridge.handleRequestCandidates(ime, maxCount = 6, activeClip = null, visibleSlots = 3))
        assertTrue(editor.lastAppended.isEmpty())
        bridge.publishWord(ime, emptyList(), sourceWord = "xyzq", caretOffset = 4)
        assertTrue(bridge.handleRequestCandidates(ime, maxCount = 6, activeClip = clip, visibleSlots = 3))
        assertEquals(listOf(clip.chipLabel), editor.lastAppended.map { it.text })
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

    @Test fun clearIfOwnedByIgnoresNonOwnerImeAndPreservesActiveStripAndBindings() {
        val editorA = FakeEditor()
        val editorB = FakeEditor()
        val imeA = FakeIme(editorA)
        val imeB = FakeIme(editorB)
        val bridge = fakeBridge()
        val clip = ActiveClipInfo("clip-text", "", false, "${AutoPasteController.CLIP_ICON} clip-text", "Paste clip-text")
        val items = listOf(SuggestionItem("việt", isNextWord = false))

        bridge.publishWord(imeA, items, sourceWord = "viet", caretOffset = 4, activeClipLabel = clip.chipLabel)
        assertTrue(bridge.handleRequestCandidates(imeA, maxCount = 6, activeClip = clip, visibleSlots = 3))
        val boundCand = editorA.lastAppended[0]
        val pasteCand = editorA.lastAppended[1]
        assertEquals("việt", bridge.lookupSelection(boundCand)?.item?.text)
        assertEquals(clip, bridge.lookupPasteSelection(pasteCand))

        // Deactivation of non-owner imeB MUST NOT disturb imeA's ownership, bindings, or paste chip.
        assertFalse(bridge.clearIfOwnedBy(imeB))
        assertTrue(bridge.isOwningStrip)
        assertEquals(1, bridge.publishedCount)
        assertEquals("việt", bridge.lookupSelection(boundCand)?.item?.text)
        assertEquals(clip, bridge.lookupPasteSelection(pasteCand))
        assertEquals(0, editorB.updateCalls)
        assertEquals(1, editorA.updateCalls)

        // Deactivation of owner imeA clears ownership, bindings, paste ring, and notifies editorA.
        assertTrue(bridge.clearIfOwnedBy(imeA))
        assertFalse(bridge.isOwningStrip)
        assertEquals(0, bridge.publishedCount)
        assertNull(bridge.lookupSelection(boundCand))
        assertNull(bridge.lookupPasteSelection(pasteCand))
        assertEquals(2, editorA.updateCalls)
    }

    @Test fun clipboardTextSafetyPreservesSurrogatesCrlfAndLongTextsWithoutTruncation() {
        // Surrogate pair across boundary 20,000 must not be split into a lone high surrogate.
        val sur = "A".repeat(19_999) + "🎉" + "TAIL"
        assertEquals(19_999, ClipboardTextSafety.safeBoundary(sur, 20_000))
        // Storage slice keeps full 50k text intact (far above Gboard's 20k cap).
        val long50k = "Tiếng Việt !@#\$%^&*()_+-=[]{}|;:'\",.<>/?~`\\ \u200B 🎉\r\n".repeat(1_000)
        assertTrue(long50k.length > 45_000)
        assertEquals(long50k, ClipboardTextSafety.safeStorageSlice(long50k))

        // UTF-8 byte budget caps cleanly without splitting 4-byte emoji or CRLF.
        val emojiStream = "🎉".repeat(20) // 40 UTF-16 chars, 80 UTF-8 bytes
        val cappedEmoji = ClipboardTextSafety.safeStorageSlice(emojiStream, maxChars = 100, maxUtf8Bytes = 10)
        assertEquals("🎉🎉", cappedEmoji) // 8 bytes, no half-surrogate
        assertFalse(Character.isHighSurrogate(cappedEmoji.last()))

        val crlfText = "12345\r\n67890"
        assertEquals(5, ClipboardTextSafety.safeBoundary(crlfText, 6))

        // Chunk splitting preserves every single character, zero-width char, emoji, and CRLF.
        val chunks = ClipboardTextSafety.splitForCommit(sur, maxChunkChars = 20_000)
        assertEquals(2, chunks.size)
        assertEquals(19_999, chunks[0].length)
        assertEquals("🎉TAIL", chunks[1].toString())
        assertEquals(sur, chunks.joinToString(""))

        val smallChunks = ClipboardTextSafety.splitForCommit(crlfText, maxChunkChars = 6)
        assertEquals(listOf("12345", "\r\n6789", "0"), smallChunks.map { it.toString() })
        assertEquals(crlfText, smallChunks.joinToString(""))
    }

    @Test fun longClipCacheResolvesUltraLongPayloadAndBoundsCapacity() {
        val cache = LongClipCache(maxEntries = 2, maxTotalChars = 1_000)
        val db1 = "A".repeat(100)
        val full1 = db1 + "TAIL1_!@#\$%"
        cache.remember(db1, full1)
        assertEquals(full1, cache.resolve(db1))
        assertEquals("other", cache.resolve("other"))
        assertEquals("A".repeat(99) + "B", cache.resolve("A".repeat(99) + "B"))

        val db2 = "B".repeat(100)
        val full2 = db2 + "TAIL2"
        val db3 = "C".repeat(100)
        val full3 = db3 + "TAIL3"
        cache.remember(db2, full2)
        cache.remember(db3, full3)
        // Oldest entry (db1) evicted by maxEntries=2.
        assertEquals(db1, cache.resolve(db1))
        assertEquals(full2, cache.resolve(db2))
        assertEquals(full3, cache.resolve(db3))
    }

    @Suppress("unused")
    private class FakeClipboardHandler {
        @JvmField var editor: android.view.inputmethod.EditorInfo? = null
    }

    @Test fun clipboardCaptureControllerBlocksSensitiveLongClipsAndProbesHandlerEditorField() {
        val cache = LongClipCache(maxEntries = 2, maxTotalChars = 2_000_000)
        val controller = ClipboardCaptureController.from(
            FakeClipItem::class.java,
            cache,
            FakeClipboardHandler::class.java,
        )!!
        assertTrue(controller.hasHandlerEditorField)

        val shortItem = FakeClipItem(FakeClipContent("hello", "", 0, 0, "", 0))
        val longItem = FakeClipItem(FakeClipContent("X".repeat(ClipboardTextSafety.MAX_ENTITY_EXTRACT_CHARS + 1), "", 0, 0, "", 0))
        assertFalse(controller.shouldSkipEntityExtraction(shortItem))
        assertTrue(controller.shouldSkipEntityExtraction(longItem))

        // Sensitive item or EXTRA_IS_SENSITIVE description MUST NOT be restored or stored in LongClipCache.
        val truncatedSecret = "S".repeat(20_000)
        val fullSecret = "S".repeat(ClipboardTextSafety.MAX_DB_CHARS + 100)
        val sensitiveItem = FakeClipItem(FakeClipContent(truncatedSecret, "", 0, 0, "", 0, isSensitive = true))
        assertFalse(controller.restoreFullTextRaw(sensitiveItem, fullSecret, sensitiveDescription = false))
        assertEquals(truncatedSecret, sensitiveItem.content.text)
        assertEquals(truncatedSecret, cache.resolve(truncatedSecret))

        val normalButSensitiveDesc = FakeClipItem(FakeClipContent(truncatedSecret, "", 0, 0, "", 0, isSensitive = false))
        assertFalse(controller.restoreFullTextRaw(normalButSensitiveDesc, fullSecret, sensitiveDescription = true))
        assertEquals(truncatedSecret, normalButSensitiveDesc.content.text)
        assertEquals(truncatedSecret, cache.resolve(truncatedSecret))

        // Normal long clip restores beyond 20,000 chars and populates LongClipCache past DB cap.
        val normalLong = FakeClipItem(FakeClipContent("N".repeat(20_000), "", 0, 0, "", 0, isSensitive = false))
        val fullNormal = "N".repeat(ClipboardTextSafety.MAX_DB_CHARS + 100)
        assertTrue(controller.restoreFullTextRaw(normalLong, fullNormal, sensitiveDescription = false))
        assertEquals(ClipboardTextSafety.MAX_DB_CHARS, normalLong.content.text.length)
        assertEquals(fullNormal, cache.resolve(normalLong.content.text))
    }

    @Test fun autoPasteControllerDetectsSensitiveClipsForTimeoutExpiry() {
        val dismissMethod = FakeAutoPasteHelper::class.java.getDeclaredMethod("dismiss", Int::class.javaPrimitiveType)
        val controller = AutoPasteController.from(FakeAutoPasteHelper::class.java, dismissMethod)!!
        val helper = FakeAutoPasteHelper()
        controller.trackHelper(helper)

        val normalItem = FakeClipItem(FakeClipContent("hello", "", 0, 0, "", 0, isSensitive = false))
        val secretItem = FakeClipItem(FakeClipContent("pw123", "", 0, 0, "", 0, isSensitive = true))
        assertFalse(controller.containsSensitiveClip(listOf(normalItem)))
        assertTrue(controller.containsSensitiveClip(listOf(secretItem)))

        helper.clips = listOf(secretItem)
        assertTrue(controller.isActiveClipSensitive())
        helper.clips = listOf(normalItem)
        controller.clearCachedClip()
        assertFalse(controller.isActiveClipSensitive())
    }

    @Test fun chunkedPasteAbortsWhenInputConnectionClosesOrFieldChanges() {
        fun proxyIc(): android.view.inputmethod.InputConnection = java.lang.reflect.Proxy.newProxyInstance(
            android.view.inputmethod.InputConnection::class.java.classLoader,
            arrayOf(android.view.inputmethod.InputConnection::class.java),
        ) { _, _, _ -> false } as android.view.inputmethod.InputConnection

        val ic1 = proxyIc()
        val ic2 = proxyIc()
        val field1 = Any()
        val field2 = Any()

        // Same IC + same field stays active.
        assertTrue(ClipboardTextSafety.isConnectionStillActive(true, ic1, ic1, field1, field1))
        // App switch / field close sets liveIc = null -> MUST abort (never return true!).
        assertFalse(ClipboardTextSafety.isConnectionStillActive(true, null, ic1, field1, field1))
        // Different IC -> MUST abort.
        assertFalse(ClipboardTextSafety.isConnectionStillActive(true, ic2, ic1, field1, field1))
        // Same IC but EditorInfo switched (e.g. username -> password field in same app) -> MUST abort.
        assertFalse(ClipboardTextSafety.isConnectionStillActive(true, ic1, ic1, field1, field2))
        assertFalse(ClipboardTextSafety.isConnectionStillActive(true, ic1, ic1, field1, null))
        // Without IMS reference, still verifies field token if captured.
        assertTrue(ClipboardTextSafety.isConnectionStillActive(false, null, ic1, field1, field1))
        assertFalse(ClipboardTextSafety.isConnectionStillActive(false, null, ic1, field1, field2))
    }

    @Suppress("unused")
    private enum class FakeIntention { DECODE, COMMIT }

    @Suppress("unused")
    private enum class FakeReplaceReason { REPLACE_UNKNOWN, REPLACE_CLIPBOARD_PASTE }

    @Suppress("unused")
    private class FakeReplaceTextInfo(
        @JvmField val beforeLength: Int,
        @JvmField val afterLength: Int,
        @JvmField val newText: CharSequence,
        @JvmField val forwardToDecoder: Boolean,
        @JvmField val reason: FakeReplaceReason,
        @JvmField val enableAutoSpace: Boolean,
        @JvmField val needScriptConversion: Boolean,
    ) {
        override fun toString(): String =
            "ReplaceTextInfo(beforeLength=$beforeLength, afterLength=$afterLength, newText=$newText, " +
                "forwardToDecoder=$forwardToDecoder, reason=$reason, enableAutoSpace=$enableAutoSpace, " +
                "needScriptConversion=$needScriptConversion)"
    }

    @Suppress("unused")
    private class FakeKeyAction(
        @JvmField val code: Int,
        @JvmField val intention: FakeIntention?,
        @JvmField val payload: Any?,
        @JvmField val hash: Int,
    )

    @Suppress("unused")
    private class FakeKeyEvent(@JvmField val actions: Array<FakeKeyAction>)

    @Test fun clipboardPasteRewriterForcesForwardToDecoderFalseAndSubstitutesResolvedText() {
        val rewriter = ClipboardPasteRewriter(
            actionsField = FakeKeyEvent::class.java.getDeclaredField("actions").apply { isAccessible = true },
            codeField = FakeKeyAction::class.java.getDeclaredField("code").apply { isAccessible = true },
            payloadField = FakeKeyAction::class.java.getDeclaredField("payload").apply { isAccessible = true },
            intentionField = FakeKeyAction::class.java.getDeclaredField("intention").apply { isAccessible = true },
            actionCtor = FakeKeyAction::class.java.declaredConstructors.single().apply { isAccessible = true },
        )

        // Short symbol paste (<= 500 chars) had forwardToDecoder=true -> must be rewritten to false.
        val symText = "a\u200Bb !@#\$%^&*() 🎉"
        val pasteInfo = FakeReplaceTextInfo(0, 0, symText, true, FakeReplaceReason.REPLACE_CLIPBOARD_PASTE, false, false)
        val pasteEvent = FakeKeyEvent(arrayOf(FakeKeyAction(-10141, FakeIntention.COMMIT, pasteInfo, Int.MAX_VALUE)))
        val received = ArrayList<FakeKeyEvent>()
        var rewriteCount = 0
        val wrapped = rewriter.wrapConsumer({ e -> received.add(e as FakeKeyEvent) }, symText) { rewriteCount++ }
        wrapped.accept(pasteEvent)

        assertEquals(1, rewriteCount)
        assertEquals(1, received.size)
        val rewritten = received[0].actions[0].payload as FakeReplaceTextInfo
        assertFalse(rewritten.forwardToDecoder)
        assertEquals(symText, rewritten.newText)
        assertEquals(FakeReplaceReason.REPLACE_CLIPBOARD_PASTE, rewritten.reason)
        assertEquals(FakeIntention.COMMIT, received[0].actions[0].intention)

        // Non-paste event (-10090) passes through untouched.
        val batchEvent = FakeKeyEvent(arrayOf(FakeKeyAction(-10090, null, 0, Int.MAX_VALUE)))
        wrapped.accept(batchEvent)
        assertEquals(1, rewriteCount)
        assertEquals(0, batchEvent.actions[0].payload)

        // Ultra-long resolvedText replaces truncated DB payload even when forwardToDecoder was already false.
        val truncated = "X".repeat(600)
        val full = truncated + "_FULL_TAIL"
        val longInfo = FakeReplaceTextInfo(0, 0, truncated, false, FakeReplaceReason.REPLACE_CLIPBOARD_PASTE, false, false)
        val longEvent = FakeKeyEvent(arrayOf(FakeKeyAction(-10141, FakeIntention.COMMIT, longInfo, Int.MAX_VALUE)))
        assertTrue(rewriter.rewriteEvent(longEvent, full))
        val rewrittenLong = longEvent.actions[0].payload as FakeReplaceTextInfo
        assertFalse(rewrittenLong.forwardToDecoder)
        assertEquals(full, rewrittenLong.newText)
    }

    @Suppress("unused")
    private class FakeIcWrapper {
        val committed = ArrayList<CharSequence>()
        fun commitText(text: CharSequence, pos: Int) {
            assertEquals(1, pos)
            committed.add(text)
        }
    }

    @Test fun chunkedInputConnectionBridgeHandsFirstChunkToReplaceAndRemainderToCommitWithVerifiedDrain() {
        val wrapper = FakeIcWrapper()
        val bridge = ChunkedInputConnectionBridge(
            commitMethod = FakeIcWrapper::class.java.getDeclaredMethod("commitText", CharSequence::class.java, Int::class.javaPrimitiveType),
        )

        // Medium-long transcript (~52K chars <= SYNC_BARRIER_CHARS): single atomic batch, 0 barriers, no async hop.
        val medium = "SYM_!@#\$%\u200B🎉\r\n".repeat(4_000)
        val mediumOut = StringBuilder()
        var firstLen = 0
        val stillComposing = bridge.replaceTextChunked(wrapper, medium) { first ->
            firstLen = first.length
            mediumOut.append(first)
        }
        assertFalse(stillComposing)
        assertTrue(firstLen <= ClipboardTextSafety.PASTE_CHUNK_CHARS)
        assertEquals(1, wrapper.committed.size)

        val mediumOps = ArrayList<String>()
        var asyncTasks = 0
        val inlineAsync = java.util.concurrent.Executor { r -> asyncTasks++; r.run() }
        fun makeIc(
            ops: MutableList<String>,
            out: StringBuilder,
            onSync: () -> Unit = {},
        ): android.view.inputmethod.InputConnection = java.lang.reflect.Proxy.newProxyInstance(
            android.view.inputmethod.InputConnection::class.java.classLoader,
            arrayOf(android.view.inputmethod.InputConnection::class.java),
        ) { _, method, args ->
            when (method.name) {
                "beginBatchEdit" -> { ops.add("begin"); true }
                "endBatchEdit" -> { ops.add("end"); true }
                "getCursorCapsMode" -> { ops.add("sync"); onSync(); 0 }
                "commitText" -> {
                    val s = args!![0] as CharSequence
                    assertTrue(s.length <= ClipboardTextSafety.PASTE_CHUNK_CHARS)
                    ops.add("commit:${s.length}")
                    out.append(s)
                    true
                }
                else -> false
            }
        } as android.view.inputmethod.InputConnection

        assertTrue(ClipboardTextSafety.commitTextChunked(makeIc(mediumOps, mediumOut), wrapper.committed[0], asyncExecutor = inlineAsync))
        assertEquals(medium, mediumOut.toString())
        assertEquals(0, asyncTasks)
        assertEquals("begin", mediumOps.first())
        assertEquals("end", mediumOps.last())
        assertFalse("medium paste should finish in one batch without barriers", mediumOps.contains("sync"))

        // Ultra-long transcript (~220K chars > SYNC_BARRIER_CHARS): runs on asyncExecutor and retries
        // a simulated 2000ms RemoteInputConnection timeout until a fast reply proves the queue drained.
        val huge = "YT_01:23:45 Tiếng Việt !@#\$%\u200B🎉\r\n".repeat(7_000) // ~224K chars
        val hugeOut = StringBuilder()
        val hugeOps = ArrayList<String>()
        var fakeClockNs = 0L
        var syncCalls = 0
        val hugeIc = makeIc(hugeOps, hugeOut) {
            syncCalls++
            // First barrier attempt simulates a 2000ms timeout; retry returns in 50ms.
            fakeClockNs += if (syncCalls == 1) 2_000_000_000L else 50_000_000L
        }
        assertTrue(
            ClipboardTextSafety.commitTextChunked(
                ic = hugeIc,
                text = huge,
                asyncExecutor = inlineAsync,
                clockNanos = { fakeClockNs },
            ),
        )
        assertEquals(1, asyncTasks)
        assertEquals(huge, hugeOut.toString())
        assertEquals("begin", hugeOps.first())
        assertEquals("end", hugeOps.last())
        // First window timed out once then succeeded on retry -> at least 2 consecutive "sync" calls.
        val firstSync = hugeOps.indexOf("sync")
        assertTrue(firstSync > 0)
        assertEquals("end", hugeOps[firstSync - 1])
        assertEquals("sync", hugeOps[firstSync + 1])
        assertEquals("begin", hugeOps[firstSync + 2])

        // Field switch mid-paste aborts cleanly without leaking trailing chunks.
        var active = true
        val abortOut = StringBuilder()
        val abortOps = ArrayList<String>()
        var commitCount = 0
        val abortIc = java.lang.reflect.Proxy.newProxyInstance(
            android.view.inputmethod.InputConnection::class.java.classLoader,
            arrayOf(android.view.inputmethod.InputConnection::class.java),
        ) { _, method, args ->
            when (method.name) {
                "beginBatchEdit" -> { abortOps.add("begin"); true }
                "endBatchEdit" -> { abortOps.add("end"); true }
                "commitText" -> {
                    commitCount++
                    abortOut.append(args!![0] as CharSequence)
                    if (commitCount == 2) active = false
                    true
                }
                else -> false
            }
        } as android.view.inputmethod.InputConnection
        assertFalse(ClipboardTextSafety.commitTextChunked(abortIc, huge, isStillActive = { active }))
        assertEquals(2, commitCount)
        assertEquals("end", abortOps.last())
    }

    @Suppress("unused")
    private class FakeMultiBoolClipContent(
        @JvmField val text: String,
        @JvmField val htmlText: String,
        @JvmField val itemType: Int,
        @JvmField val uri: String,
        @JvmField val isPinned: Boolean,
        @JvmField val isSensitive: Boolean,
        @JvmField val isAutoCopied: Boolean,
    ) {
        override fun toString(): String =
            "mb[text=$text, htmlText=$htmlText, itemType=$itemType, uri=$uri, isPinned=$isPinned, isSensitive=$isSensitive, isAutoCopied=$isAutoCopied]"
    }

    @Suppress("unused")
    private class FakeMultiBoolClipItem(@JvmField val content: FakeMultiBoolClipContent)

    @Test fun clipContentAccessorDetectsIsSensitiveEvenWithMultipleBooleanFields() {
        val accessor = ClipContentAccessor.probe(FakeMultiBoolClipItem::class.java)
        val secret = FakeMultiBoolClipItem(
            FakeMultiBoolClipContent("otp-999999", "", 0, "", isPinned = false, isSensitive = true, isAutoCopied = false)
        )
        val pinned = FakeMultiBoolClipItem(
            FakeMultiBoolClipContent("note", "", 1, "", isPinned = true, isSensitive = false, isAutoCopied = true)
        )
        val readSecret = accessor.read(secret)
        assertEquals("otp-999999", readSecret.text)
        assertTrue("Must detect isSensitive=true even with multiple boolean fields", readSecret.isSensitive)

        val readPinned = accessor.read(pinned)
        assertEquals("note", readPinned.text)
        assertFalse("Other true boolean fields must not be mistaken for isSensitive", readPinned.isSensitive)
    }

    @Test fun chunkedPasteHandlesRemoteExceptionsAndAbortsOnThrowingBarrier() {
        fun makeThrowingIc(
            ops: MutableList<String>,
            failOnCommit: Boolean = false,
            failOnBarrier: Boolean = false,
        ): android.view.inputmethod.InputConnection = java.lang.reflect.Proxy.newProxyInstance(
            android.view.inputmethod.InputConnection::class.java.classLoader,
            arrayOf(android.view.inputmethod.InputConnection::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "beginBatchEdit" -> { ops.add("begin"); true }
                "endBatchEdit" -> { ops.add("end"); true }
                "commitText" -> {
                    ops.add("commit")
                    if (failOnCommit) throw IllegalStateException("remote binder dead")
                    true
                }
                "getCursorCapsMode" -> {
                    ops.add("sync")
                    if (failOnBarrier) throw IllegalStateException("remote binder dead")
                    0
                }
                else -> false
            }
        } as android.view.inputmethod.InputConnection

        val huge = "A".repeat(ClipboardTextSafety.SYNC_BARRIER_CHARS + ClipboardTextSafety.PASTE_CHUNK_CHARS)

        // Throwing commitText must return false, close open batch edit, and never crash async worker.
        val commitOps = ArrayList<String>()
        var uncaught: Throwable? = null
        val safeExec = java.util.concurrent.Executor { r ->
            try { r.run() } catch (t: Throwable) { uncaught = t }
        }
        assertTrue(ClipboardTextSafety.commitTextChunked(
            makeThrowingIc(commitOps, failOnCommit = true),
            huge,
            asyncExecutor = safeExec,
        ))
        assertNull("Background paste worker must never propagate uncaught exception", uncaught)
        assertEquals("end", commitOps.last())

        // Throwing getCursorCapsMode barrier must abort instead of treating 0ms throw as drained.
        val barrierOps = ArrayList<String>()
        assertFalse(ClipboardTextSafety.commitTextChunked(
            makeThrowingIc(barrierOps, failOnBarrier = true),
            huge,
            clockNanos = { 0L },
        ))
        assertEquals("sync", barrierOps.last())
        assertTrue("Must stop after first window when barrier throws", barrierOps.count { it == "begin" } == 1)
    }

    @Test fun clipboardPasteRewriterDoesNotOverwriteEmptyOrUnrelatedEventsWithResolvedText() {
        val rewriter = ClipboardPasteRewriter(
            actionsField = FakeKeyEvent::class.java.getDeclaredField("actions").apply { isAccessible = true },
            codeField = FakeKeyAction::class.java.getDeclaredField("code").apply { isAccessible = true },
            payloadField = FakeKeyAction::class.java.getDeclaredField("payload").apply { isAccessible = true },
            intentionField = FakeKeyAction::class.java.getDeclaredField("intention").apply { isAccessible = true },
            actionCtor = FakeKeyAction::class.java.declaredConstructors.single().apply { isAccessible = true },
        )
        val full = "X".repeat(600) + "_TAIL"

        // Empty replace event (already forwardToDecoder=false) must NOT be replaced with full long clip.
        val emptyInfo = FakeReplaceTextInfo(1, 0, "", false, FakeReplaceReason.REPLACE_CLIPBOARD_PASTE, false, false)
        val emptyEvent = FakeKeyEvent(arrayOf(FakeKeyAction(-10141, FakeIntention.COMMIT, emptyInfo, Int.MAX_VALUE)))
        assertFalse(rewriter.rewriteEvent(emptyEvent, full))
        assertEquals("", (emptyEvent.actions[0].payload as FakeReplaceTextInfo).newText)

        // Unrelated shorter text with forwardToDecoder=true clears forwardToDecoder but preserves its own text.
        val otherInfo = FakeReplaceTextInfo(0, 0, "other", true, FakeReplaceReason.REPLACE_CLIPBOARD_PASTE, false, false)
        val otherEvent = FakeKeyEvent(arrayOf(FakeKeyAction(-10141, FakeIntention.COMMIT, otherInfo, Int.MAX_VALUE)))
        assertTrue(rewriter.rewriteEvent(otherEvent, full))
        val rewrittenOther = otherEvent.actions[0].payload as FakeReplaceTextInfo
        assertFalse(rewrittenOther.forwardToDecoder)
        assertEquals("other", rewrittenOther.newText)
    }

    @Test fun autoPasteRejectsFieldBoundChipAfterFieldCloses() {
        val dismissMethod = FakeAutoPasteHelper::class.java.getDeclaredMethod("dismiss", Int::class.javaPrimitiveType)
        val controller = AutoPasteController.from(FakeAutoPasteHelper::class.java, dismissMethod)!!
        val helper = FakeAutoPasteHelper()
        controller.trackHelper(helper)

        val field1 = Any()
        val clip = controller.activeClipInfo(fieldToken = field1)!!
        assertTrue(controller.canTriggerPaste(clip, currentFieldToken = field1))
        assertFalse("Closed field (null token) must reject field-bound clip", controller.canTriggerPaste(clip, currentFieldToken = null))
        assertEquals(PasteOutcome.NONE, controller.triggerPaste(null, expectedClip = clip, currentFieldToken = null))
    }

    @Test fun predictorRejectsControlCharsSaturatesOverflowAndPersistsAtomically() {
        val file = temp.newFile("hardened_bigrams.tsv")
        file.writeText(
            "gboardw\tsafe\t${Int.MAX_VALUE}\n" +
                "gboardw\tsafe\t50\n" +
                "bad\t12345\t9\n" +
                "\tempty\t5\n",
        )
        val predictor = VietnamesePredictor(file)
        predictor.awaitLoaded()

        // Malformed rows ignored; valid row saturated cleanly without Int overflow.
        assertEquals(listOf("safe"), predictor.suggest("", "gboardw", 4).map { it.text })

        // Control chars in recordPair must be ignored so TSV never corrupts.
        repeat(5) {
            predictor.recordPair("bad\tkey", "val")
            predictor.recordPair("okkey", "bad\nval")
            predictor.recordPair("okkey", "good")
        }
        predictor.flush()
        assertFalse(file.parentFile!!.resolve(file.name + ".new").exists())

        val reloaded = VietnamesePredictor(file)
        reloaded.awaitLoaded()
        assertEquals(listOf("good"), reloaded.suggest("", "okkey", 4).map { it.text })
        assertTrue(file.readLines().all { it.split('\t').size == 3 })
    }

    @Suppress("unused")
    private class FakeDefaultTrueBoolClipContent(
        @JvmField val text: String,
        @JvmField val htmlText: String,
        @JvmField val itemType: Int,
        @JvmField val uri: String,
        @JvmField val isSensitive: Boolean,
    ) {
        // Derived boolean that defaults to true whenever text is non-empty.
        @JvmField val hasText: Boolean = text.isNotEmpty()
        // Shorter legacy constructor lacking isSensitive (probe must pick the canonical 5-arg ctor).
        constructor(text: String, htmlText: String, itemType: Int, uri: String) : this(text, htmlText, itemType, uri, false)
        override fun toString(): String =
            "dt[text=$text, htmlText=$htmlText, itemType=$itemType, uri=$uri, hasText=$hasText, isSensitive=$isSensitive]"
    }

    @Suppress("unused")
    private class FakeDefaultTrueBoolClipItem(@JvmField val content: FakeDefaultTrueBoolClipContent)

    @Test fun clipContentAccessorFindsIsSensitiveDespiteDefaultTrueFieldAndMultipleCtors() {
        val accessor = ClipContentAccessor.probe(FakeDefaultTrueBoolClipItem::class.java)
        val secret = FakeDefaultTrueBoolClipItem(FakeDefaultTrueBoolClipContent("otp-1234", "", 0, "", true))
        val normal = FakeDefaultTrueBoolClipItem(FakeDefaultTrueBoolClipContent("hello", "", 0, "", false))
        assertTrue(accessor.read(secret).isSensitive)
        assertFalse(accessor.read(normal).isSensitive)
    }

    @Test fun clipboardHistoryBridgeExcludesSensitiveItemsFromOtherSectionToo() {
        val bridge = ClipboardHistoryBridge.from(FakeClipboardUtils::class.java)!!
        val normalOther = FakeClipItem(FakeClipContent("", "", 2, 0, "content://shot/1", 0, isSensitive = false))
        val secretOther = FakeClipItem(FakeClipContent("otp-secret", "", 2, 0, "", 0, isSensitive = true))
        FakeClipboardUtils.unpinnedRows = emptyList()
        FakeClipboardUtils.pinnedRows = emptyList()
        FakeClipboardUtils.otherRows = listOf(normalOther, secretOther)
        val result = bridge.loadPersistentHistory(null, includeHeaders = false) as List<*>
        assertEquals(listOf(normalOther), result)
    }

    @Test fun asyncChunkedPasteSnapshotsMutableCharSequenceBeforeReturning() {
        val sb = StringBuilder("A".repeat(ClipboardTextSafety.SYNC_BARRIER_CHARS + 500))
        val expected = sb.toString()
        val deferred = ArrayList<Runnable>()
        val committed = StringBuilder()
        val ic = java.lang.reflect.Proxy.newProxyInstance(
            android.view.inputmethod.InputConnection::class.java.classLoader,
            arrayOf(android.view.inputmethod.InputConnection::class.java),
        ) { _, method, args ->
            when (method.name) {
                "beginBatchEdit", "endBatchEdit" -> true
                "getCursorCapsMode" -> 0
                "commitText" -> { committed.append(args!![0] as CharSequence); true }
                else -> false
            }
        } as android.view.inputmethod.InputConnection

        assertTrue(ClipboardTextSafety.commitTextChunked(ic, sb, asyncExecutor = { deferred.add(it) }, clockNanos = { 0L }))
        // Mutate the original StringBuilder after commitTextChunked returned and before async task runs.
        sb.replace(0, sb.length, "MUTATED")
        assertEquals(1, deferred.size)
        deferred[0].run()
        assertEquals(expected, committed.toString())
    }

    @Test fun longClipCacheGuardsEmptyDbTextAndZeroCapacity() {
        val zeroCap = LongClipCache(maxEntries = 0, maxTotalChars = 1_000)
        zeroCap.remember("abc", "abcdef")
        assertEquals("abc", zeroCap.resolve("abc"))

        val normal = LongClipCache(maxEntries = 2, maxTotalChars = 1_000)
        normal.remember("", "abcdef")
        assertEquals("", normal.resolve(""))
    }

    @Test fun languageSwitcherCachesEmptyListAndHandlesConcurrentReaders() {
        var fetches = 0
        val emptyList = emptyList<Any>()
        val switcher = LanguageSwitcher(
            setCurrentEntry = { _, _, _ -> },
            fetchEnabledEntries = { fetches++; emptyList },
            fetchManager = { Any() },
            fetchCurrentEntry = { null },
            fetchLocale = { Locale.US },
            switchReason = "LANGUAGE_PICKER",
        )
        assertEquals(0, switcher.count())
        assertEquals(0, switcher.count())
        assertEquals(0, switcher.rebuildCount)

        data class Entry(val id: String, val locale: Locale)
        val entries = listOf(Entry("en", Locale.US), Entry("vi", Locale.forLanguageTag("vi-VN")))
        val concurrentSwitcher = LanguageSwitcher(
            setCurrentEntry = { _, _, _ -> },
            fetchEnabledEntries = { entries },
            fetchManager = { Any() },
            fetchCurrentEntry = { entries[0] },
            fetchLocale = { (it as Entry).locale },
            switchReason = "LANGUAGE_PICKER",
        )
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val jobs = (0 until 20).map { pool.submit<Int> { concurrentSwitcher.listOptions().size } }
            jobs.forEach { assertEquals(2, it.get()) }
            assertEquals(1, concurrentSwitcher.rebuildCount)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun predictorPreservesEarlyInMemoryPairsWhenFullDiskFileLoads() {
        val file = temp.newFile("full_400_bigrams.tsv")
        val sb = StringBuilder()
        for (i in 1..VietnamesePredictor.MAX_USER_KEYS) {
            sb.append("disk").append(i).append('\t').append("val").append(i).append("\t5\n")
        }
        file.writeText(sb.toString())

        val predictor = VietnamesePredictor(file)
        // Record a fresh pair while (or right as) initial disk load is queued/running.
        repeat(4) { predictor.recordPair("freshlive", "target") }
        predictor.awaitLoaded()
        assertEquals(listOf("target"), predictor.suggest("", "freshlive", 2).map { it.text })
    }

    @Test fun idleClearAndReleaseDoNotWipeLiveInjectedPastePillOnHostOwnedStrip() {
        val bridge = fakeBridge()
        val editor = FakeEditor()
        val ime = FakeIme(editor)
        val clip = ActiveClipInfo(
            fullText = "hello english clip",
            uri = "",
            sensitive = false,
            chipLabel = "${AutoPasteController.CLIP_ICON} hello english clip",
            contentDesc = "Paste hello english clip",
            clipId = 42,
        )
        val hostWord = FakeCandidate.Builder().apply { text = "hello"; position = 0 }.build()
        // Host (e.g. English mode or Native VI Delight5 next-word) owns strip; bridge is idle.
        assertFalse(bridge.isOwningStrip)
        val augmented = bridge.injectPasteCandidate(listOf(hostWord), null, clip, visibleSlots = 3)!!
        val pasteCand = augmented[1]
        assertEquals(clip, bridge.lookupPasteSelection(pasteCand))

        val genBefore = bridge.currentPublishGen
        // Routine lifecycle refresh (onWindowShown / onStartInputView) calls clear() while idle.
        bridge.clear(ime)
        assertFalse(bridge.releaseOwnershipWithoutHostCall())
        assertEquals("Idle clear must not churn publishGen", genBefore, bridge.currentPublishGen)
        assertEquals("Idle clear must not kill a live host-strip paste pill", clip, bridge.lookupPasteSelection(pasteCand))
        assertEquals(0, editor.updateCalls)

        // When GboardW actually owns the strip, clear() hides the strip and clears paste bindings.
        bridge.publishWord(ime, listOf(SuggestionItem("việt", false)), sourceWord = "viet", activeClipLabel = clip.chipLabel)
        assertTrue(bridge.isOwningStrip)
        bridge.clear(ime)
        assertFalse(bridge.isOwningStrip)
        assertNull(bridge.lookupPasteSelection(pasteCand))
    }

    @Test fun publishWordRepublishesWhenNewClipSharesIdenticalLabel() {
        val bridge = fakeBridge()
        val editor = FakeEditor()
        val ime = FakeIme(editor)
        val items = listOf(SuggestionItem("việt", isNextWord = false))
        val secret1 = ActiveClipInfo("pass-one", "", sensitive = true, "${AutoPasteController.CLIP_ICON} •••••", "Paste clipboard", clipId = 101)
        val secret2 = ActiveClipInfo("pass-two", "", sensitive = true, "${AutoPasteController.CLIP_ICON} •••••", "Paste clipboard", clipId = 202)

        bridge.publishWord(ime, items, sourceWord = "viet", caretOffset = 4, activeClipLabel = secret1.chipLabel, activeClip = secret1)
        assertEquals(1, editor.updateCalls)
        assertTrue(bridge.handleRequestCandidates(ime, maxCount = 6, activeClip = secret1, visibleSlots = 3))
        assertEquals(secret1, bridge.lookupPasteSelection(editor.lastAppended.last()))

        // Identical clip must still deduplicate (no redundant redraw).
        bridge.publishWord(ime, items, sourceWord = "viet", caretOffset = 4, activeClipLabel = secret1.chipLabel, activeClip = secret1)
        assertEquals(1, editor.updateCalls)

        // New sensitive clip with the exact same "📋 •••••" label MUST republish so the pill binds to secret2.
        bridge.publishWord(ime, items, sourceWord = "viet", caretOffset = 4, activeClipLabel = secret2.chipLabel, activeClip = secret2)
        assertEquals(2, editor.updateCalls)
        assertTrue(bridge.handleRequestCandidates(ime, maxCount = 6, activeClip = secret2, visibleSlots = 3))
        assertEquals(secret2, bridge.lookupPasteSelection(editor.lastAppended.last()))
    }

    @Test fun autoPasteControllerDetectsViewMaskedSensitiveClipEvenAfterCacheClear() {
        val dismissMethod = FakeAutoPasteHelper::class.java.getDeclaredMethod("dismiss", Int::class.javaPrimitiveType)
        val fakeChipView = Any()
        val controller = AutoPasteController.from(
            helperClass = FakeAutoPasteHelper::class.java,
            dismissMethod = dismissMethod,
            customViewTextReader = { view -> if (view === fakeChipView) "•••••" else null },
        )!!
        val helper = FakeAutoPasteHelper()
        // ClipItemContent has isSensitive=false, but Gboard's chip view masks it as "•••••".
        val clip = FakeClipItem(FakeClipContent("my-secret-pass", "", 0, 0, "", 0, isSensitive = false))
        helper.clips = listOf(clip)
        helper.chipViews[fakeChipView] = clip
        controller.trackHelper(helper)

        val info = controller.activeClipInfo()!!
        assertTrue(info.sensitive)

        // Simulate onFinishInput / onFinishInputView clearing cachedClip before the 2-minute timeout fires.
        controller.clearCachedClip()
        assertNull(controller.cachedClipInfo())
        assertTrue("View-masked clip must remain sensitive after cache clear", controller.isActiveClipSensitive())
        assertTrue("containsSensitiveClip must also detect view-masked clips", controller.containsSensitiveClip(helper.clips))
        assertFalse(NativeAutoPastePolicy.shouldSuppressDismiss(9, isSensitive = controller.isActiveClipSensitive()))
    }

    @Test fun pasteChipSwipeStatePreservesTapAndDismissesOnHorizontalOrVerticalDragAndFlick() {
        val state = PasteChipSwipeState()
        // 3x density phone: view 540x132 px (180x44 dp), touchSlop 24 px (8 dp).
        // horizontalDismiss = 540 * 0.35 = 189 px (63 dp); verticalDismiss = 132 * 0.55 = 72.6 px (24.2 dp).
        val geom = SwipeGeometry(viewWidth = 540f, viewHeight = 132f, density = 3f, touchSlop = 24f, allowHorizontal = true)

        // 1. Short tap never locks or intercepts.
        state.onDown(500f, 1000f, pointerId = 0, timeMs = 100L, geometry = geom)
        val (tapMove, tapTransform) = state.onMove(506f, 1004f, timeMs = 130L)
        assertEquals(SwipeMoveOutcome.PENDING, tapMove)
        assertNull(tapTransform)
        assertEquals(SwipeReleaseAction.NONE, state.onUp(506f, 1004f, timeMs = 150L).action)

        // 2. Short horizontal drag past slop but under threshold snaps back.
        state.onDown(500f, 1000f, pointerId = 0, timeMs = 200L, geometry = geom)
        val (lockOut, lockTx) = state.onMove(540f, 1002f, timeMs = 250L)
        assertEquals(SwipeMoveOutcome.LOCKED_DRAG, lockOut)
        assertNotNull(lockTx)
        assertEquals(40f, lockTx!!.translationX, 0.01f)
        assertEquals(0f, lockTx.translationY, 0.01f)
        assertTrue(lockTx.alpha < 1f && lockTx.alpha > 0.15f)
        val (dragOut, _) = state.onMove(600f, 1005f, timeMs = 450L)
        assertEquals(SwipeMoveOutcome.DRAGGING, dragOut)
        val snap = state.onUp(600f, 1005f, timeMs = 550L)
        assertEquals(SwipeReleaseAction.SNAP_BACK, snap.action)
        assertEquals(SwipeAxis.HORIZONTAL, snap.axis)

        // 3. Horizontal swipe left past distance threshold dismisses with negative fly-out.
        state.onDown(500f, 1000f, pointerId = 0, timeMs = 600L, geometry = geom)
        state.onMove(450f, 1000f, timeMs = 650L)
        val (_, farTx) = state.onMove(280f, 1000f, timeMs = 800L)
        assertEquals(0.15f, farTx!!.alpha, 0.01f)
        val leftDismiss = state.onUp(280f, 1000f, timeMs = 850L)
        assertEquals(SwipeReleaseAction.DISMISS, leftDismiss.action)
        assertEquals(SwipeAxis.HORIZONTAL, leftDismiss.axis)
        assertEquals(-1, leftDismiss.direction)
        assertTrue(leftDismiss.flyOutPx <= -540f)

        // 4. Vertical swipe up past distance threshold dismisses with negative fly-out.
        state.onDown(500f, 1000f, pointerId = 0, timeMs = 900L, geometry = geom)
        val (vLock, vTx) = state.onMove(502f, 960f, timeMs = 930L)
        assertEquals(SwipeMoveOutcome.LOCKED_DRAG, vLock)
        assertEquals(0f, vTx!!.translationX, 0.01f)
        assertEquals(-40f, vTx.translationY, 0.01f)
        val upDismiss = state.onUp(502f, 910f, timeMs = 980L)
        assertEquals(SwipeReleaseAction.DISMISS, upDismiss.action)
        assertEquals(SwipeAxis.VERTICAL, upDismiss.axis)
        assertEquals(-1, upDismiss.direction)
        assertTrue(upDismiss.flyOutPx <= -132f)

        // 5. Quick flick right (shorter than 189px distance, >= 48px minFling, fast >= 1200 px/s) dismisses.
        state.onDown(500f, 1000f, pointerId = 0, timeMs = 1000L, geometry = geom)
        state.onMove(535f, 1000f, timeMs = 1015L)
        val flick = state.onUp(590f, 1000f, timeMs = 1030L)
        assertEquals(SwipeReleaseAction.DISMISS, flick.action)
        assertEquals(SwipeAxis.HORIZONTAL, flick.axis)
        assertEquals(1, flick.direction)

        // 6. Drag right then flick sharply back left cancels instead of false-dismissing.
        state.onDown(500f, 1000f, pointerId = 0, timeMs = 1100L, geometry = geom)
        state.onMove(640f, 1000f, timeMs = 1140L)
        val reversed = state.onUp(570f, 1000f, timeMs = 1160L)
        assertEquals(SwipeReleaseAction.SNAP_BACK, reversed.action)

        // 7. Overflowing multi-chip bar defers horizontal drags to HorizontalScrollView, while vertical still dismisses.
        val scrollGeom = geom.copy(allowHorizontal = false)
        state.onDown(500f, 1000f, pointerId = 0, timeMs = 1200L, geometry = scrollGeom)
        assertEquals(SwipeMoveOutcome.DISARM, state.onMove(560f, 1000f, timeMs = 1230L).first)
        assertFalse(state.armed)

        state.onDown(500f, 1000f, pointerId = 0, timeMs = 1300L, geometry = scrollGeom)
        assertEquals(SwipeMoveOutcome.LOCKED_DRAG, state.onMove(500f, 1040f, timeMs = 1330L).first)
        val downDismiss = state.onUp(500f, 1090f, timeMs = 1380L)
        assertEquals(SwipeReleaseAction.DISMISS, downDismiss.action)
        assertEquals(SwipeAxis.VERTICAL, downDismiss.axis)
        assertEquals(1, downDismiss.direction)

        // 8. Multi-touch rollover before drag locks disarms; cancel mid-drag snaps back.
        state.onDown(500f, 1000f, pointerId = 0, timeMs = 1400L, geometry = geom)
        assertTrue(state.onPointerDown())
        assertFalse(state.armed)

        state.onDown(500f, 1000f, pointerId = 0, timeMs = 1500L, geometry = geom)
        state.onMove(550f, 1000f, timeMs = 1530L)
        assertEquals(SwipeReleaseAction.SNAP_BACK, state.onCancel().action)
    }

    @Test fun autoPasteControllerUserDismissHidesImmediatelyAndGuardsAgainstNewClipRace() {
        val dismissMethod = FakeAutoPasteHelper::class.java.getDeclaredMethod("dismiss", Int::class.javaPrimitiveType)
        val controller = AutoPasteController.from(FakeAutoPasteHelper::class.java, dismissMethod)!!
        val helper = FakeAutoPasteHelper()
        val clipA = FakeClipItem(FakeClipContent("not clean....", "", 0, 0, "", 0))
        helper.clips = listOf(clipA)
        controller.trackHelper(helper)

        val infoA = controller.activeClipInfo()!!
        assertEquals(System.identityHashCode(clipA), infoA.clipId)
        assertTrue(controller.hasActiveClip())
        assertTrue(controller.canTriggerPaste(infoA))

        // Begin user swipe dismiss: immediately hides clip A during fly-out animation.
        assertTrue(controller.beginUserDismiss(infoA.clipId))
        assertFalse(controller.hasActiveClip())
        assertNull(controller.cachedClipInfo())
        assertNull(controller.activeClipInfo())
        assertFalse(controller.canTriggerPaste(infoA))
        assertNull("dismiss() waits until fly-out completes", helper.dismissedCode)

        // Complete user swipe dismiss: calls Gboard AutoPasteSuggestionHelper.dismiss(10).
        assertTrue(controller.completeUserDismiss(infoA.clipId))
        assertEquals(AutoPasteController.USER_DISMISS_REASON, helper.dismissedCode)
        assertFalse(NativeAutoPastePolicy.shouldSuppressDismiss(AutoPasteController.USER_DISMISS_REASON))
        assertNull(helper.clips)

        // Race guard: if a brand-new clip B arrives mid-fly-out, clip A's completion MUST NOT dismiss clip B.
        val clipB = FakeClipItem(FakeClipContent("fresh clip B", "", 0, 0, "", 0))
        val clipC = FakeClipItem(FakeClipContent("fresh clip C", "", 0, 0, "", 0))
        helper.dismissedCode = null
        helper.clips = listOf(clipB)
        helper.suggestions = FakeProactiveSuggestions()
        val infoB = controller.activeClipInfo()!!
        assertTrue(controller.beginUserDismiss(infoB.clipId))
        // Clip C arrives before clip B's 120ms fly-out completes.
        helper.clips = listOf(clipC)
        assertTrue("New clip C must immediately supersede dismissing clip B", controller.hasActiveClip())
        assertEquals("fresh clip C", controller.activeClipInfo()!!.fullText)
        assertFalse("Old clip B completion must not dismiss new clip C", controller.completeUserDismiss(infoB.clipId))
        assertNull(helper.dismissedCode)
        assertNotNull(helper.clips)
    }
}
