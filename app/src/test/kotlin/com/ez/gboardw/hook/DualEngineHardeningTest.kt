package com.ez.gboardw.hook

import com.ez.gboardw.engine.CallbackHost
import com.ez.gboardw.engine.GuardedHost
import com.ez.gboardw.engine.NativeEngine
import com.ez.gboardw.engine.RenderedWord
import com.ez.gboardw.engine.WordComposer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Locale

/**
 * Comprehensive verification of dual-engine correctness, safety, concurrency,
 * transactional switching, and ranking hardening invariants.
 */
class DualEngineHardeningTest {
    @get:Rule val temp = TemporaryFolder()

    private class SimpleEditor(initial: String = "", pos: Int = initial.length) : GuardedHost.Editor {
        var text = initial
        var cursor = pos
        var end = pos
        val conn = Any()
        var lastBeforeHint = -1
        var writes = 0

        override fun read(): GuardedHost.Snapshot = read(GuardedHost.BEFORE_LENGTH)

        override fun read(beforeHint: Int): GuardedHost.Snapshot {
            lastBeforeHint = beforeHint
            val left = minOf(cursor, end)
            val right = maxOf(cursor, end)
            return GuardedHost.Snapshot(
                conn, left, right,
                text.substring(maxOf(0, left - beforeHint), left),
                text.substring(right, minOf(text.length, right + GuardedHost.CONTEXT_LENGTH)),
            )
        }

        override fun begin() {}

        override fun replace(before: Int, value: String) {
            writes++
            val start = cursor - before
            text = text.substring(0, start) + value + text.substring(cursor)
            cursor = start + value.length
            end = cursor
        }
    }

    // ---- Stale next-word tap safety ----

    @Test fun staleNextWordTapNeverDestroysUnrelatedWordAtSameCaret() {
        val e = SimpleEditor()
        val host = GuardedHost(e)
        val c = WordComposer(host)
        "chaof ".forEach { assertTrue(c.type(it)) }
        assertEquals("chào ", e.text)
        val conn = host.lastReadConnection()
        val caret = host.lastReadCaret()
        val beforeSnap = host.lastBefore()
        val afterSnap = host.lastAfter()

        // Text replaced externally with unrelated word "hello" at the exact same caret (5).
        e.text = "hello"
        e.cursor = 5; e.end = 5
        assertFalse(c.acceptSuggestion("", conn, caret, beforeSnap, afterSnap, "bạn", true))
        assertEquals("hello", e.text)

        // Even with 5-arg overload (no beforeSnap) and empty owned, next-word MUST NOT adopt "hello".
        assertFalse(c.acceptSuggestion("", conn, caret, "bạn", true))
        assertEquals("hello", e.text)
    }

    @Test fun staleNextWordTapRejectsChangedPrecedingWordAtSameBoundaryCaret() {
        val e = SimpleEditor()
        val host = GuardedHost(e)
        val c = WordComposer(host)
        "chaof ".forEach { assertTrue(c.type(it)) }
        val conn = host.lastReadConnection()
        val caret = host.lastReadCaret()
        val beforeSnap = host.lastBefore()
        val afterSnap = host.lastAfter()

        // Same caret (5), still ends with space, but preceding word changed externally!
        e.text = "khác "
        e.cursor = 5; e.end = 5
        assertFalse(c.acceptSuggestion("", conn, caret, beforeSnap, afterSnap, "bạn", true))
        assertEquals("khác ", e.text)
    }

    // ---- Complete split-grapheme & widened-delete safety ----

    @Test fun splitGraphemeGuardsSurrogateZwjFlagAndVariationSelectorBeforeLiteralCheck() {
        val cases = listOf(
            // Combining mark after literal token
            "foo.a\u0301" to 5,
            // UTF-16 surrogate split inside emoji
            "foo_\uD83D\uDE42" to 5,
            // ZWJ before caret (👩‍|💻) and after caret (👩|‍💻)
            "foo_\uD83D\uDC69\u200D\uD83D\uDCBB" to 6,
            "foo_\uD83D\uDC69\u200D\uD83D\uDCBB" to 7,
            // Regional indicator pair split (🇻|🇳)
            "foo_\uD83C\uDDFB\uD83C\uDDF3" to 6,
            // Variation selector split (❤|\uFE0F)
            "foo_\u2764\uFE0F" to 5,
        )
        for ((text, caret) in cases) {
            val e = SimpleEditor(text, caret)
            val c = WordComposer(GuardedHost(e))
            val writesBefore = e.writes
            assertFalse("Split grapheme at $caret in $text must pass to stock", c.type('a'))
            assertEquals("No writes allowed on split grapheme", writesBefore, e.writes)
            assertEquals(text, e.text)
        }

        // Complete flag pair boundary (🇻🇳|🇺🇸) is NOT split.
        val flags = "\uD83C\uDDFB\uD83C\uDDF3\uD83C\uDDFA\uD83C\uDDF8"
        val host = GuardedHost(SimpleEditor(flags, 4))
        assertFalse(host.splitGrapheme())
    }

    @Test fun androidEditorDeleteWidensToFullGraphemeBoundary() {
        val graphemePrefixes = listOf(
            "\uD83D\uDC69\u200D\uD83D\uDCBB", // 👩‍💻
            "\uD83C\uDDFB\uD83C\uDDF3",       // 🇻🇳
            "e\u0301",                         // e + combining acute
            "\u2764\uFE0F",                    // ❤️
        )
        for (prefix in graphemePrefixes) {
            assertEquals(0, RenderedWord.previousGraphemeStart(prefix, prefix.length))
            val ime = BridgeIme(BridgeBackend())
            val callback = BridgeCallback(ime.editor)
            val access = Access(
                mapOf(
                    "surroundingText" to BridgeBackend::class.java.getMethod("read", Integer.TYPE, Integer.TYPE, Integer.TYPE),
                    "replaceText" to BridgeBackend::class.java.getMethod(
                        "patch", Integer.TYPE, Integer.TYPE, CharSequence::class.java,
                        java.lang.Boolean.TYPE, java.lang.Boolean.TYPE,
                    ),
                    "snapshotBefore" to BridgeSnapshot::class.java.getMethod("left"),
                    "snapshotSelected" to BridgeSnapshot::class.java.getMethod("selection"),
                    "snapshotAfter" to BridgeSnapshot::class.java.getMethod("right"),
                ),
                mapOf(
                    "editor" to BridgeIme::class.java.getField("editor"),
                    "snapshotOffset" to BridgeSnapshot::class.java.getField("offset"),
                ),
            )
            val editor = AndroidEditor(ime, CallbackHost(callback, BridgeCallback::class.java.getMethod("begin")), access)
            ime.editor.snapshot = BridgeSnapshot(0, "${prefix}a", "", "")
            val composer = WordComposer(GuardedHost(editor))
            assertTrue(composer.type('\b'))
            assertEquals(prefix, ime.editor.snapshot.before)
            assertEquals(listOf(prefix.length + 1, 0, prefix, false, false), ime.editor.arguments)
        }
    }

    // ---- SwitchAccelerator flush restores localesField before invokeOriginal ----

    @Suppress("unused")
    private class FakeFacilitator(initial: List<Locale>) {
        @Volatile var activeLocales: List<Locale> = initial
        var nativeLoads = 0

        fun resetDecoder(locales: List<Locale>, shouldFail: Boolean = false): Boolean {
            // Mirrors real Delight5Facilitator fast-path: skip native load when locales == activeLocales!
            if (locales == activeLocales) return true
            if (shouldFail) return false
            nativeLoads++
            activeLocales = locales
            return true
        }
    }

    @Test fun switchAcceleratorFlushRestoresLocalesBeforeCallingOriginalAndChecksReturnValue() {
        val scheduler = object : SwitchScheduler {
            override fun isMainThread() = true
            override fun uptimeMillis() = 1000L
            override fun postDelayed(delayMs: Long, task: Runnable) {}
            override fun removeCallbacks(task: Runnable) {}
        }
        val accel = SwitchAccelerator(scheduler)
        val enList = listOf(Locale.US)
        val viList = listOf(Locale.forLanguageTag("vi"))
        val fac = FakeFacilitator(enList)

        assertTrue(accel.maybeDeferViDecoderReset(
            enabled = true,
            lastLanguage = "en",
            locales = viList,
            facilitator = fac,
            invokeOriginal = { fac.resetDecoder(viList) },
        ))
        // Immediately mirrors [vi] for spacebar label.
        assertEquals(viList, fac.activeLocales)
        assertEquals(0, fac.nativeLoads)

        // Flush MUST restore [en_US] before invoking resetDecoder([vi]) so list.equals(this.s) does NOT skip loading!
        assertTrue(accel.flushPendingViDecoderReset(fac))
        assertEquals(1, fac.nativeLoads)
        assertEquals(viList, fac.activeLocales)
        assertEquals(1, accel.viDecoderFlushes)

        // Failed resetDecoder returns false, does not increment flushes, and restores previousLocales.
        val fac2 = FakeFacilitator(enList)
        assertTrue(accel.maybeDeferViDecoderReset(
            enabled = true,
            lastLanguage = "en",
            locales = viList,
            facilitator = fac2,
            invokeOriginal = { fac2.resetDecoder(viList, shouldFail = true) },
        ))
        assertFalse(accel.flushPendingViDecoderReset(fac2))
        assertEquals(enList, fac2.activeLocales)
        assertEquals(1, accel.viDecoderFlushes)
    }

    // ---- Transactional FastPairSwitcher & multi-variant EN/VI ----

    @Test fun transactionalFastPairSwitcherRollsBackFailedSwitchAndSupportsMultiVariantEn() {
        val enUs = LanguageOption("entry-en-us", "EN", "US", "en", isActive = true)
        val enGb = LanguageOption("entry-en-gb", "EN", "GB", "en", isActive = false)
        val vi = LanguageOption("entry-vi", "VI", "Việt", "vi", isActive = false)
        val ja = LanguageOption("entry-ja", "JA", "日本", "ja", isActive = false)
        val options = listOf(enUs, enGb, vi, ja)

        val switcher = FastPairSwitcher()
        switcher.onHostActivated("en", enUs.entry)
        assertEquals(PairAction.InstantToggle(toVi = true), switcher.onGlobeShortTap(true, "en", options))
        assertTrue(switcher.virtualViMode)
        assertTrue(switcher.lastPairWasVi)

        // Failed host switch to JA must roll back virtualViMode / lastPairWasVi cleanly.
        val failed = switcher.executePopupSelect(true, "en", ja, options, enUs.entry) { false }
        assertNull(failed)
        assertTrue(switcher.virtualViMode)
        assertTrue(switcher.lastPairWasVi)

        // Multi-variant EN popup selection: choosing en-GB while on en-US must issue SwitchHost(en-GB), not NoOp.
        switcher.onGlobeShortTap(true, "en", options) // back to EN
        assertFalse(switcher.virtualViMode)
        assertEquals(
            PairAction.NoOp,
            switcher.onPopupSelect(true, "en", enUs, options, currentEntry = enUs.entry),
        )
        assertEquals(
            PairAction.SwitchHost(enGb),
            switcher.onPopupSelect(true, "en", enGb, options, currentEntry = enUs.entry),
        )

        // resetForDisabled clears BOTH virtualViMode AND lastPairWasVi.
        switcher.onHostActivated("en", enUs.entry)
        switcher.onGlobeShortTap(true, "en", options)
        assertTrue(switcher.lastPairWasVi)
        switcher.resetForDisabled()
        assertFalse(switcher.virtualViMode)
        assertFalse(switcher.lastPairWasVi)
    }

    @Test fun languageSwitcherHighlightsOnlyActiveEnVariantWhenMultipleEnEnabled() {
        data class Entry(val id: String, val locale: Locale)
        val enUs = Entry("us", Locale.forLanguageTag("en-US"))
        val enGb = Entry("gb", Locale.forLanguageTag("en-GB"))
        val vi = Entry("vi", Locale.forLanguageTag("vi-VN"))
        var current: Any? = enUs

        val ls = LanguageSwitcher(
            setCurrentEntry = { _, e, _ -> current = e },
            fetchEnabledEntries = { listOf(enUs, enGb, vi) },
            fetchManager = { Any() },
            fetchCurrentEntry = { current },
            fetchLocale = { (it as Entry).locale },
            switchReason = "LANGUAGE_PICKER",
        )
        val enOpts = ls.listOptions(fallbackActiveLang = "en", activeLangOverride = "en")
        assertTrue(enOpts[0].isActive)
        assertFalse(enOpts[1].isActive)
        assertFalse(enOpts[2].isActive)

        // In Virtual VI on en-US host, ONLY vi is highlighted.
        val viOpts = ls.listOptions(fallbackActiveLang = "vi", activeLangOverride = "vi")
        assertFalse(viOpts[0].isActive)
        assertFalse(viOpts[1].isActive)
        assertTrue(viOpts[2].isActive)
    }

    // ---- Paste-pill identity, ring retention, and proactiveSuggestions check ----

    @Suppress("unused")
    private enum class TestPriority { DEFAULT, PREEMPTIVE, PREEMPTIVE_WITH_SUPPRESSION }
    @Suppress("unused")
    private enum class TestCategory { UNKNOWN, CLIPBOARD }
    @Suppress("unused")
    private class TestProactive(
        @JvmField val category: TestCategory = TestCategory.CLIPBOARD,
        @JvmField val views: List<Any> = listOf("v"),
    )
    @Suppress("unused")
    private class TestClipContent(
        @JvmField val text: String,
        @JvmField val htmlText: String = "",
        @JvmField val itemType: Int = 0,
        @JvmField val entityType: Int = 0,
        @JvmField val uri: String = "",
        @JvmField val viewType: Int = 0,
    ) {
        override fun toString() = "c[text=$text, htmlText=$htmlText, itemType=$itemType, entityType=$entityType, uri=$uri, viewType=$viewType]"
    }
    @Suppress("unused")
    private class TestClipItem(@JvmField val content: TestClipContent)
    @Suppress("unused")
    private class TestPasteHelper {
        @JvmField var priority: TestPriority? = TestPriority.PREEMPTIVE
        @JvmField var clips: List<TestClipItem>? = listOf(TestClipItem(TestClipContent("clip-A")))
        @JvmField var suggestions: TestProactive? = TestProactive()
        @JvmField val views: MutableMap<Any, Any> = HashMap()
        private fun showWithPriority(p: TestPriority, suppress: Boolean) { priority = p }
        private fun dismiss(code: Int) { clips = null; suggestions = null }
    }

    @Test fun autoPasteControllerVerifiesIdentityAndProactiveSuggestionsInTriggerPaste() {
        val dismiss = TestPasteHelper::class.java.getDeclaredMethod("dismiss", Int::class.javaPrimitiveType)
        val controller = AutoPasteController.from(TestPasteHelper::class.java, dismiss)!!
        val helper = TestPasteHelper()
        controller.trackHelper(helper)

        val clipA = controller.activeClipInfo()!!
        assertEquals("clip-A", clipA.fullText)
        assertEquals(clipA, controller.cachedClipInfo())

        // Clipboard changes to clip B before tap on clip A -> identity mismatch MUST return NONE!
        helper.clips = listOf(TestClipItem(TestClipContent("clip-B")))
        assertEquals(PasteOutcome.NONE, controller.triggerPaste(null, expectedClip = clipA))

        // Proactive suggestions dismissed -> triggerPaste MUST return NONE even if clips list lingers.
        val clipB = controller.activeClipInfo()!!
        helper.suggestions = null
        assertEquals(PasteOutcome.NONE, controller.triggerPaste(null, expectedClip = clipB))
    }

    // ---- Core Telex, privacy, short literals, mid-word, boundary ----

    @Test fun importedWordSpaceRetainsLastBeforeAndAvoidsExtraBegin() {
        val e = SimpleEditor("việt")
        val host = GuardedHost(e)
        val c = WordComposer(host)
        assertTrue(c.type('\b'))
        assertEquals("việ", e.text)
        assertTrue(c.type('t'))
        assertEquals("việt", e.text)
        assertTrue(c.type(' '))
        assertEquals("việt ", e.text)
        // Must NOT wipe lastBefore or force a second begin() on the next word!
        assertEquals("việt", ComposerSession.extractPreviousWord(host.lastBefore(), ""))
        assertEquals(1, host.begins())
        "nam ".forEach { assertTrue(c.type(it)) }
        assertEquals("việt nam ", e.text)
        assertEquals(1, host.begins())
    }

    @Test fun inputPolicySupportsLearningGatesOnNoSuggestionsAndNoPersonalizedLearning() {
        assertTrue(InputPolicy.supportsLearning(0x00001, 0))
        assertFalse(InputPolicy.supportsLearning(0x80001, 0))           // NO_SUGGESTIONS
        assertFalse(InputPolicy.supportsLearning(0x00001, 0x1000000))   // IME_FLAG_NO_PERSONALIZED_LEARNING
        assertFalse(InputPolicy.supportsLearning(0x00081, 0))           // password
    }

    @Test fun shortLiteralIdentifiersStayLiteral() {
        for (token in listOf("x_aa ", "a@aa ", "foo.bar ", "https://aa ", "100W ")) {
            val e = SimpleEditor()
            val c = WordComposer(GuardedHost(e))
            for (ch in token) {
                if (!c.type(ch)) e.replace(0, ch.toString())
            }
            assertEquals("Token $token must stay literal", token, e.text)
        }
    }

    @Test fun midWordToneDoesNotMisplaceOnHoAngPlusS() {
        val e = SimpleEditor("hoang", 2) // ho|ang
        val c = WordComposer(GuardedHost(e))
        assertTrue(c.type('s'))
        assertNotEquals("hóang", e.text)
        assertEquals("hosang", e.text)
        assertEquals(3, e.cursor)
    }

    @Test fun extractCursorAndPreviousWordRespectLiteralAndDigitBoundaries() {
        assertEquals("", ComposerSession.extractCursorWord("foo.bar"))
        assertEquals("", ComposerSession.extractCursorWord("x_aa"))
        assertEquals("", ComposerSession.extractCursorWord("a@aa"))
        assertEquals("", ComposerSession.extractCursorWord("https://viet"))
        assertEquals("", ComposerSession.extractCursorWord("100W"))
        assertEquals("", ComposerSession.extractPreviousWord("foo.bar ", ""))
        assertEquals("", ComposerSession.extractPreviousWord("x_aa ", ""))
        assertEquals("", ComposerSession.extractPreviousWord("100W ", ""))
        assertEquals("việt", ComposerSession.extractCursorWord("tiếng việt"))
        assertEquals("tiếng", ComposerSession.extractPreviousWord("tiếng việt", "việt"))
    }

    // ---- Clean Vietnamese index, tone-aware ranking, and broken-Telex recovery ----

    @Test fun vnIndexFiltersIllegalFormsAndRanksToneBearingPlainVowelsFirst() {
        val banned = setOf("bietf", "chuyèn", "muón", "đuọc", "đươc", "viêt", "tiêp", "nươc", "đ")
        for (query in listOf("biet", "chuyen", "muon", "duoc", "viet", "tiep", "nuoc", "d")) {
            val res = NativeEngine.suggest(query, 16).toList()
            for (bad in banned) {
                assertFalse("Illegal form '$bad' leaked in suggest('$query')=$res", bad in res)
            }
        }

        // Tone-bearing plain vowels rank the true Vietnamese target #1.
        assertEquals("việt", NativeEngine.suggest("viẹt", 6).firstOrNull())
        assertEquals("tiếng", NativeEngine.suggest("tiéng", 6).firstOrNull())
        assertEquals("được", NativeEngine.suggest("duọc", 6).firstOrNull())
        assertEquals("người", NativeEngine.suggest("nguòi", 6).firstOrNull())
        assertEquals("chuyến", NativeEngine.suggest("chuyén", 6).firstOrNull())

        // Miss-only broken-Telex & transposition recovery.
        assertEquals("việt", NativeEngine.suggest("vietj", 6).firstOrNull())
        assertEquals("người", NativeEngine.suggest("nguoif", 6).firstOrNull())
        assertEquals("việt", NativeEngine.suggest("viêjt", 6).firstOrNull())
        assertEquals("không", NativeEngine.suggest("khnog", 6).firstOrNull())
        assertEquals("không", NativeEngine.suggest("khongg", 6).firstOrNull())
        assertEquals("được", NativeEngine.suggest("dduowcj", 6).firstOrNull())
    }

    // ---- VietnamesePredictor integrity ----

    @Test fun predictorAntiPoisonProperNounsAllCapsAndLruEviction() {
        val file = temp.newFile("bigrams_s0.tsv")
        val predictor = VietnamesePredictor(file)

        // Single typo (count == 1) MUST NOT override curated slot #1.
        predictor.recordPair("việt", "typonam")
        assertEquals("Nam", predictor.suggest("", "việt", 3).first().text)

        // Proper-noun casing.
        assertEquals("Nội", predictor.suggest("", "hà", 6).first().text)
        assertTrue(predictor.suggest("", "hà", 6).map { it.text }.containsAll(listOf("Nội", "Tĩnh", "Nam", "Giang")))
        assertTrue(predictor.suggest("", "đà", 6).map { it.text }.containsAll(listOf("Nẵng", "Lạt")))
        assertEquals("Trang", predictor.suggest("", "Nha", 6).first().text)
        assertTrue(predictor.suggest("", "tiếng", 6).map { it.text }.containsAll(listOf("Việt", "Anh")))

        // ALL-CAPS preservation.
        assertEquals("NAM", predictor.suggest("", "VIỆT", 3).first().text)
        assertEquals("ƠN", predictor.suggest("", "CẢM", 3).first().text)

        // Merged "luôn" entry keeps both conversational and compound next words.
        val luon = predictor.suggest("", "luôn", 8).map { it.text }
        assertTrue("luon=$luon", luon.contains("luôn") && luon.contains("nhé"))

        // LRU eviction keeps recently-used key while evicting untouched older key.
        val lruPredictor = VietnamesePredictor(null)
        repeat(4) { lruPredictor.recordPair("hotword", "target") }
        repeat(4) { lruPredictor.recordPair("coldword", "stale") }
        for (i in 1..405) {
            if (i % 50 == 0) {
                // Touch hotword so it stays MRU.
                lruPredictor.suggest("", "hotword", 1)
            }
            lruPredictor.recordPair("filler$i", "next$i")
        }
        assertEquals(listOf("target"), lruPredictor.suggest("", "hotword", 2).map { it.text })
        assertTrue(lruPredictor.suggest("", "coldword", 2).isEmpty())
    }

    // ---- ComposerSession finishForLanguageSwitch, first-word commit, mid-word caret ----

    @Test fun sessionFinishForLanguageSwitchRestoresFreshSafeWhileGenericFinishPreservesIt() {
        val f1 = UxAuditTest.Fixture()
        f1.keys("safe")
        assertEquals("saè", f1.backend.text)
        f1.session.finish()
        assertEquals("saè", f1.backend.text)

        val f2 = UxAuditTest.Fixture()
        f2.keys("safe")
        assertEquals("saè", f2.backend.text)
        f2.session.finishForLanguageSwitch()
        assertEquals("safe", f2.backend.text)

        // Imported/re-entered word stays untouched even on finishForLanguageSwitch.
        val f3 = UxAuditTest.Fixture()
        f3.backend.replaceAll("saè")
        f3.keys("\be")
        val visible = f3.backend.text
        f3.session.finishForLanguageSwitch()
        assertEquals(visible, f3.backend.text)
    }

    @Test fun sessionCommitsFirstWordResetsOnPunctuationAndSkipsMidWordCursorWord() {
        val committed = ArrayList<Pair<String, String>>()
        var boundaryResets = 0
        val base = UxAuditTest.Fixture()
        val session = ComposerSession(
            ime = base.ime,
            manager = base.manager,
            access = base.access,
            onWordCommitted = { p, w -> committed.add(p to w) },
            onBoundaryReset = { boundaryResets++ },
        ) { GuardedHost(AndroidEditor(base.ime, it, base.access)) }
        base.session = session

        base.keys("Vieetj ")
        assertEquals(listOf("" to "Việt"), committed)
        base.keys("Nam.")
        assertTrue(boundaryResets >= 1)

        // Mid-word caret: cursorWord() must return "" when after starts with a letter.
        val fMid = UxAuditTest.Fixture()
        fMid.backend.text = "hoang"; fMid.backend.cursor = 3; fMid.backend.end = 3
        fMid.session.refreshBeforeFromEditor()
        assertTrue(fMid.session.isCaretMidWord)
        assertEquals("", fMid.session.cursorWord())
    }

    // ---- NativeCandidateBridge paste ring & publishWord(emptyList()) ----

    @Suppress("unused")
    private enum class BType { RECOMMENDATION, PREDICTION }
    @Suppress("unused")
    private class BCand(b: Builder) {
        @JvmField val text: CharSequence? = b.text
        @JvmField val contentDescription: String? = b.contentDescription
        @JvmField val type: BType = b.type
        @JvmField val rank: Int = b.rank
        @JvmField val position: Int = b.position
        @JvmField val uiData: Any? = b.uiData
        @JvmField val renderStyle: Int = b.renderStyle
        override fun toString(): String {
            val styleName = when (renderStyle) { 1 -> "DEFAULT"; 9 -> "CHIP"; 10 -> "ICON_HOLDER"; else -> "OTHER" }
            return "Candidate : text = '$text' : rank = $rank : position = $position : type = $type : renderStyle = $styleName : contentDescription = $contentDescription"
        }
        class Builder {
            @JvmField var text: CharSequence? = null
            @JvmField var contentDescription: String? = null
            @JvmField var type: BType = BType.RECOMMENDATION
            @JvmField var rank: Int = 0
            @JvmField var position: Int = 0
            @JvmField var uiData: Any? = null
            @JvmField var renderStyle: Int = 1
            fun build(): BCand {
                if (renderStyle == 10 && uiData !is Int) throw IllegalStateException("bad icon")
                return BCand(this)
            }
        }
    }
    @Suppress("unused")
    private class BEditor {
        val updates = ArrayList<Boolean>()
        fun textCandidatesUpdated(has: Boolean) { updates.add(has) }
        fun appendTextCandidates(list: List<*>, hl: BCand?, more: Boolean) {}
    }
    @Suppress("unused")
    private class BIme(@JvmField val editor: BEditor) {
        fun requestCandidates(max: Int, reset: Boolean) {}
        fun selectCandidate(c: BCand, commit: Boolean) {}
    }

    @Test fun nativeBridgeRetainsPasteRingAcrossRefreshesAndClearsStaleClaimedStripOnEmptyPublish() {
        val ef = BIme::class.java.getDeclaredField("editor").apply { isAccessible = true }
        val upd = BEditor::class.java.getDeclaredMethod("textCandidatesUpdated", Boolean::class.javaPrimitiveType)
        val app = BEditor::class.java.getDeclaredMethod("appendTextCandidates", List::class.java, BCand::class.java, Boolean::class.javaPrimitiveType)
        val req = BIme::class.java.getDeclaredMethod("requestCandidates", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
        val sel = BIme::class.java.getDeclaredMethod("selectCandidate", BCand::class.java, Boolean::class.javaPrimitiveType)
        val ctor = BCand.Builder::class.java.getDeclaredConstructor()
        val build = BCand.Builder::class.java.getDeclaredMethod("build")
        val probe = NativeCandidateBridge.probeBuilderFields(BCand::class.java, BCand.Builder::class.java, ctor, build)!!
        val bridge = NativeCandidateBridge(
            editorField = ef, textCandidatesUpdated = upd, appendTextCandidates = app,
            requestCandidatesMethod = req, selectCandidateMethods = listOf(sel),
            resetInputContextMethod = null, emptyExternalEdits = null, asyncFetchSuggestionsMethod = null,
            builderCtor = ctor, builderBuild = build, textField = probe.textField,
            rankField = probe.rankField, positionField = probe.positionField, typeField = probe.typeField,
            recommendationType = probe.recommendationType, predictionType = probe.predictionType,
            renderStyleField = probe.renderStyleField, uiDataField = probe.uiDataField,
            contentDescField = probe.contentDescField, candidatePositionField = probe.candidatePositionField,
            candidateRankField = probe.candidateRankField, candidateTextField = probe.candidateTextField,
            candidateRenderStyleField = probe.candidateRenderStyleField,
        )

        // Claiming strip then publishing empty list MUST call textCandidatesUpdated(false) even when stripShown == false.
        val editor = BEditor()
        val ime = BIme(editor)
        bridge.claimStripForWord(ime)
        bridge.publishWord(ime, emptyList())
        assertEquals(listOf(false), editor.updates)

        // Paste ring retains earlier synthetic paste Candidate across subsequent inject batches.
        val clip1 = ActiveClipInfo("secret1", "", true, "${AutoPasteController.CLIP_ICON} •••••", "Paste clipboard", 101)
        val clip2 = ActiveClipInfo("secret2", "", true, "${AutoPasteController.CLIP_ICON} •••••", "Paste clipboard", 102)
        val c0 = BCand.Builder().apply { text = "word"; position = 0 }.build()
        val batch1 = bridge.injectPasteCandidate(listOf(c0), null, clip1, 3)!!
        val paste1 = batch1[1]
        val batch2 = bridge.injectPasteCandidate(listOf(c0), null, clip2, 3)!!
        val paste2 = batch2[1]
        assertEquals(clip1, bridge.lookupPasteSelection(paste1))
        assertEquals(clip2, bridge.lookupPasteSelection(paste2))

        // Even after clearPasteCandidates(), fallback barrier still recognizes synthetic paste chips!
        bridge.clearPasteCandidates()
        assertNull(bridge.lookupPasteSelection(paste1))
        assertTrue(bridge.isSyntheticPasteCandidate(paste1))
        assertTrue(bridge.isSyntheticPasteCandidate(paste2))
        assertFalse(bridge.isSyntheticPasteCandidate(c0))
    }
}
