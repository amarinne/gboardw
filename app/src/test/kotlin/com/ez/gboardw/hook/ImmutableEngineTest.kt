package com.ez.gboardw.hook

import com.ez.gboardw.engine.GuardedHost
import com.ez.gboardw.engine.NativeEngine
import com.ez.gboardw.engine.RenderedWord
import com.ez.gboardw.engine.WordComposer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Immutable Vietnamese table and dual-engine lifecycle verification:
 * - Zero-lock interleaved suggest/nextWords vs typing parity
 * - Build-time immutable Vietnamese bigram coverage beyond CURATED_NEXT
 * - Strict 5-tier exact-word, prefix, canonical Telex alias, and 1-edit ranking
 * - Strict next-word boundary & right-context checks on both overloads
 * - Ambiguous delete returning FAILED on already-begun editor
 * - Single-use wantsKey snapshot cache & 134-char precomposed fast-path
 * - Transactional switching, distinct VI variants, Backspace classification,
 *   SwitchAccelerator facilitator verification, NativeCandidateBridge publishGen race,
 *   and field-bound paste pre-validation.
 */
class ImmutableEngineTest {
    @get:Rule val temp = TemporaryFolder()

    private class SimpleEditor(initial: String = "", pos: Int = initial.length) : GuardedHost.Editor {
        var text = initial
        var cursor = pos
        var end = pos
        var conn: Any = Any()
        var failDelete = false
        var writes = 0

        override fun read(): GuardedHost.Snapshot = read(GuardedHost.BEFORE_LENGTH)

        override fun read(beforeHint: Int): GuardedHost.Snapshot {
            val left = minOf(cursor, end)
            val right = maxOf(cursor, end)
            return GuardedHost.Snapshot(
                conn, left, right,
                text.substring(maxOf(0, left - beforeHint), left),
                text.substring(right, minOf(text.length, right + GuardedHost.CONTEXT_LENGTH)),
            )
        }

        override fun begin() {}

        override fun delete(expected: GuardedHost.Snapshot, before: Int): Boolean {
            if (failDelete) return false
            replace(before, "")
            return true
        }

        override fun replace(before: Int, value: String) {
            writes++
            val start = cursor - before
            text = text.substring(0, start) + value + text.substring(cursor)
            cursor = start + value.length
            end = cursor
        }
    }

    // ---- Interleaved suggest/nextWords vs typing parity ----

    @Test fun interleavedSuggestAndNextWordsNeverMutateLiveTypingState() {
        val sequences = listOf(
            "xin mirror ",
            "xin issues ",
            "xin sessions ",
            "xin possession ",
            "abc 100W",
            "vieetjz ",
            "bwosng dduowcj ",
        )
        val probeQueries = listOf("bwosng", "dduowcj", "tieengs", "phuwowng", "chuyeenr", "vieetj", "mirror", "issues")
        for (seq in sequences) {
            // Control run: zero suggest() / nextWords() calls.
            val controlEditor = SimpleEditor()
            val controlComposer = WordComposer(GuardedHost(controlEditor))
            for (ch in seq) {
                if (!controlComposer.type(ch)) controlEditor.replace(0, ch.toString())
            }

            // Interleaved run: call suggest() & nextWords() after EVERY keystroke.
            val liveEditor = SimpleEditor()
            val liveComposer = WordComposer(GuardedHost(liveEditor))
            for ((idx, ch) in seq.withIndex()) {
                if (!liveComposer.type(ch)) liveEditor.replace(0, ch.toString())
                val active = liveComposer.activeWord()
                if (active.isNotEmpty()) {
                    NativeEngine.suggest(active, 6)
                }
                NativeEngine.suggest(probeQueries[idx % probeQueries.size], 6)
                NativeEngine.nextWords("bún", 3)
                NativeEngine.nextWords("thước", 3)
            }
            assertEquals("Interleaved suggest mutated sequence '$seq'", controlEditor.text, liveEditor.text)
        }
    }

    // ---- Build-Time Bigrams & Layered VietnamesePredictor ----

    @Test fun buildTimeImmutableBigramsPredictBeyondCuratedNextAndLayerCleanly() {
        assertEquals(607, VietnamesePredictor.CURATED_NEXT.size)

        // Direct native build-time bigram lookup covers everyday & tail Vietnamese words.
        for (word in listOf("bún", "phở", "thuốc", "giày", "nhạc")) {
            val next = NativeEngine.nextWords(word, 3).toList()
            assertTrue("Expected native bigrams for '$word', got $next", next.isNotEmpty())
        }

        // Words strictly OUTSIDE CURATED_NEXT still get real corpus bigrams from build-time table!
        val tailExpectations = mapOf(
            "bùn" to "cát",
            "thước" to "đo",
            "khống" to "chế",
            "nhắc" to "đến",
            "bủn" to "rủn",
            "giãy" to "nảy",
            "thói" to "hư",
            "phò" to "mã",
        )
        val predictor = VietnamesePredictor(null)
        for ((prev, expected) in tailExpectations) {
            assertFalse("'$prev' should be outside CURATED_NEXT to prove native table coverage",
                VietnamesePredictor.CURATED_NEXT.containsKey(prev))
            val nativeTop = NativeEngine.nextWords(prev, 3).toList()
            assertTrue("Native bigrams for '$prev'=$nativeTop missing '$expected'", expected in nativeTop)
            val predTop = predictor.suggest("", prev, 3).map { it.text }
            assertEquals("Predictor post-Space for tail word '$prev'", expected, predTop.firstOrNull())
        }

        // Anti-poisoning on native tail word: single typo count == 1 must not displace native #1.
        predictor.recordPair("thước", "typoword")
        assertEquals("đo", predictor.suggest("", "thước", 3).first().text)

        // Mid-word proper-noun casing vs lowercase conversational context.
        assertEquals("Nam", predictor.suggest("nam", "việt", 3).first().text)
        assertEquals("Nội", predictor.suggest("noi", "hà", 3).first().text)
        assertEquals("việt", predictor.suggest("viet", "tiếng", 3).first().text)
        assertEquals("Việt", predictor.suggest("viet", "Tiếng", 3).first().text)
    }

    @Test fun predictorOrderedAsyncWorkerMergesWithoutWritingIncompletePreLoadSnapshot() {
        val file = temp.newFile("ordered_bigrams.tsv")
        file.writeText("xin\tchào\t5\n")
        val predictor = VietnamesePredictor(file)
        // Immediately record new pairs (without blocking suggest on Future.get) and flush.
        repeat(8) { predictor.recordPair("gboardw", "nhanh") }
        predictor.flush()

        // Reload and verify BOTH original disk entries AND newly recorded pairs survived intact.
        val reloaded = VietnamesePredictor(file)
        reloaded.awaitLoaded()
        assertEquals("nhanh", reloaded.suggest("", "gboardw", 3).first().text)
        val lines = file.readLines()
        assertTrue("Original disk entry must not be overwritten by pre-load snapshot: $lines",
            lines.any { it.startsWith("xin\tchào\t5") })
        assertTrue("New entry must be persisted: $lines",
            lines.any { it.startsWith("gboardw\tnhanh\t8") })
    }

    // ---- Strict 5-Tier Ranking Policy ----

    @Test fun strictFiveTierRankingPreservesExactWordsPrefixesAliasesAndTypos() {
        // Tier 1: Credible exact accented words NEVER displaced.
        val exactWords = listOf("bạn", "đúng", "bản", "có", "đà", "cảm", "học", "công", "nhân", "thời", "bình")
        val predictor = VietnamesePredictor(null)
        for (w in exactWords) {
            assertEquals("Tier 1 exact word '$w' displaced in NativeEngine", w, NativeEngine.suggest(w, 6).firstOrNull())
            assertEquals("Tier 1 exact word '$w' displaced with prevWord context",
                w, predictor.suggest(w, "rất", 6).firstOrNull()?.text)
        }

        // Tier 2: Tone-bearing plain vowels & explicit-shape exact-base forms rank target #1.
        val tier2 = mapOf(
            "viẹt" to "việt",
            "tiéng" to "tiếng",
            "duọc" to "được",
            "nguòi" to "người",
            "khòng" to "không",
            "chuyén" to "chuyến",
            "muón" to "muốn",
            "biẹt" to "biệt",
            "đươc" to "được",
            "nươc" to "nước",
            "tiêp" to "tiếp",
            "truòng" to "trường",
            "thùc" to "thực",
        )
        for ((q, expected) in tier2) {
            assertEquals("Tier 2 query '$q'", expected, NativeEngine.suggest(q, 6).firstOrNull())
        }

        // Tier 3: Ordinary folded-prefix completions NEVER strip ordinary non-repeated vowels.
        assertEquals("muốn", NativeEngine.suggest("muo", 6).firstOrNull())
        assertEquals("trước", NativeEngine.suggest("truo", 6).firstOrNull())
        assertEquals("nhiều", NativeEngine.suggest("nhie", 6).firstOrNull())
        val chieTop = NativeEngine.suggest("chie", 6).firstOrNull()
        assertTrue("chie should complete forward (chiến/chiều), got '$chieTop'",
            chieTop == "chiến" || chieTop == "chiều")
        assertNotEquals("mù", NativeEngine.suggest("muo", 6).firstOrNull())
        assertNotEquals("trừ", NativeEngine.suggest("truo", 6).firstOrNull())
        assertNotEquals("nhỉ", NativeEngine.suggest("nhie", 6).firstOrNull())
        assertNotEquals("chỉ", chieTop)

        // Tier 4: Canonical Telex aliases & stray Telex tone strip.
        val tier4 = mapOf(
            "bwosng" to "bướng",
            "dduowcj" to "được",
            "tieengs" to "tiếng",
            "phuwowng" to "phương",
            "chuyeenr" to "chuyển",
            "vieetj" to "việt",
            "viejt" to "việt",
            "vietj" to "việt",
            "tiengs" to "tiếng",
            "duocj" to "được",
            "nguoif" to "người",
            "khongf" to "không",
        )
        for ((q, expected) in tier4) {
            assertEquals("Tier 4 Telex query '$q'", expected, NativeEngine.suggest(q, 6).firstOrNull())
        }

        // Tier 5: General 1-edit transposition / deletion ONLY on miss.
        assertEquals("không", NativeEngine.suggest("khôgn", 6).firstOrNull())
        assertEquals("tiếng", NativeEngine.suggest("tiêgn", 6).firstOrNull())
        assertEquals("thương", NativeEngine.suggest("thuoeng", 6).firstOrNull())
    }

    // ---- Strict Next-Word Boundary & Ambiguous Delete ----

    @Test fun strictNextWordBoundaryRejectsChangedLeftAndInsertedRightOnBothOverloads() {
        // Case A: "chào " -> "khác " at identical caret offset (both 7-arg and 5-arg overloads).
        run {
            val e = SimpleEditor("chào ", 5)
            val host = GuardedHost(e)
            val c = WordComposer(host)
            host.peekBefore()
            val conn = host.lastReadConnection()
            val caret = host.lastReadCaret()
            val beforeSnap = host.lastBefore()
            val afterSnap = host.lastAfter()

            e.text = "khác "; e.cursor = 5; e.end = 5
            assertFalse(c.acceptSuggestion("", conn, caret, beforeSnap, afterSnap, "bạn", true))
            assertFalse(c.acceptSuggestion("", conn, caret, "bạn", true))
            assertEquals("khác ", e.text)
        }

        // Case B: newly inserted right-side text "xin |" -> "xin |xyz" (both 7-arg and 5-arg overloads).
        run {
            val e = SimpleEditor("xin ", 4)
            val host = GuardedHost(e)
            val c = WordComposer(host)
            host.peekBefore()
            val conn = host.lastReadConnection()
            val caret = host.lastReadCaret()
            val beforeSnap = host.lastBefore()
            val afterSnap = host.lastAfter()

            e.text = "xin xyz"; e.cursor = 4; e.end = 4
            assertFalse(c.acceptSuggestion("", conn, caret, beforeSnap, afterSnap, "chào", true))
            assertFalse(c.acceptSuggestion("", conn, caret, "chào", true))
            assertEquals("xin xyz", e.text)
        }
    }

    @Test fun ambiguousDeleteReturningFalseOnAlreadyBegunEditorReturnsFailedAndRetires() {
        val e = SimpleEditor()
        val host = GuardedHost(e)
        val c = WordComposer(host)
        "ab".forEach { assertTrue(c.type(it)) }
        assertEquals("ab", e.text)
        assertEquals(1, host.begins())

        // Editor is already begun; delete() returns false (ambiguous mutation) -> MUST return FAILED,
        // consume the Backspace event (true), and retire the composer!
        e.failDelete = true
        assertTrue(c.type('\b'))
        assertEquals("delete_failed", host.status())

        e.failDelete = false
        val writesBefore = e.writes
        assertFalse("Retired composer must not handle subsequent keys", c.type('c'))
        assertEquals(writesBefore, e.writes)
    }

    // ---- Single-Use wantsKey Cache & Complete 134-Char Precomposed Fast-Path ----

    @Test fun abandonedWantsKeyCacheNeverLeaksIntoSubsequentEventOrPeekBefore() {
        val e = SimpleEditor("việt", 4)
        val host = GuardedHost(e)
        val ev1 = Any()
        val ev2 = Any()

        // wantsKey('\b') for ev1 reads and preserves snapshot.
        host.beginEvent(ev1)
        assertNotNull(host.offerSurroundingWord())
        host.endEvent(true)
        assertEquals(1, host.reads())

        // Editor changes externally while ev1 is abandoned!
        e.text = "khác"; e.cursor = 4; e.end = 4

        // Subsequent no-arg beginEvent() MUST NOT reuse abandoned ev1 snapshot!
        host.beginEvent()
        assertEquals("khác", host.offerSurroundingWord()?.text())
        host.endEvent()
        assertEquals(2, host.reads())

        // Preserve again for ev1, mutate editor, then peekBefore() MUST read fresh text and clear token!
        host.beginEvent(ev1)
        host.offerSurroundingWord()
        host.endEvent(true)
        e.text = "mới"; e.cursor = 3; e.end = 3
        assertEquals("mới", host.peekBefore())

        // And even a matching beginEvent(ev1) after peekBefore() or ev2 MUST NOT see stale cache!
        host.beginEvent(ev2)
        assertEquals("mới", host.offerSurroundingWord()?.text())
        host.endEvent(false)
    }

    @Test fun all134PrecomposedVietnameseCharactersHitFastPath() {
        val latin1 = "ÀÁÂÃÈÉÊÌÍÒÓÔÕÙÚÝàáâãèéêìíòóôõùúý"
        val extAB = "ĂăĐđĨĩŨũƠơƯư"
        val extAdditional = buildString {
            for (cp in 0x1EA0..0x1EF9) append(cp.toChar())
        }
        val all134 = latin1 + extAB + extAdditional
        assertEquals(134, all134.length)
        for (ch in all134) {
            assertTrue("Missing precomposed char U+${Integer.toHexString(ch.code)}",
                RenderedWord.isVietnamesePrecomposed(ch))
        }
        // Non-Vietnamese accented chars must not be misclassified.
        assertFalse(RenderedWord.isVietnamesePrecomposed('ñ'))
        assertFalse(RenderedWord.isVietnamesePrecomposed('ü'))
        assertFalse(RenderedWord.isVietnamesePrecomposed('ç'))
    }

    // ---- Switching, Backspace Classification, SwitchAccelerator, Bridge Gen, Paste Pre-Validation ----

    @Test fun fastPairSwitcherSupportsDistinctViVariantsAndSwitchAcceleratorVerifiesReset() {
        val enUs = LanguageOption("en-us", "EN", "US", "en", isActive = true)
        val viTelex = LanguageOption("vi-telex", "VI", "Telex", "vi", isActive = false)
        val viVni = LanguageOption("vi-vni", "VI", "VNI", "vi", isActive = false)
        val options = listOf(enUs, viTelex, viVni)

        val switcher = FastPairSwitcher()
        switcher.onHostActivated("en", enUs.entry)
        assertEquals(PairAction.InstantToggle(toVi = true),
            switcher.onPopupSelect(true, "en", viTelex, options, currentEntry = enUs.entry))
        assertTrue(switcher.virtualViMode)

        // Selecting a distinct second VI variant (vi-vni) while in Virtual VI MUST switch host, not NoOp!
        assertEquals(PairAction.SwitchHost(viVni),
            switcher.onPopupSelect(true, "en", viVni, options, currentEntry = enUs.entry))
        assertFalse(switcher.virtualViMode)

        // SwitchAccelerator facilitator replacement restores old facilitator even when new reset isn't deferred.
        @Suppress("unused")
        class Fac(initial: List<Locale>) {
            @Volatile var activeLocales: List<Locale> = initial
            fun reset(locales: List<Locale>): Boolean { activeLocales = locales; return true }
        }
        val scheduler = object : SwitchScheduler {
            override fun isMainThread() = true
            override fun uptimeMillis() = 1000L
            override fun postDelayed(delayMs: Long, task: Runnable) {}
            override fun removeCallbacks(task: Runnable) {}
        }
        val accel = SwitchAccelerator(scheduler)
        val enList = listOf(Locale.US)
        val viList = listOf(Locale.forLanguageTag("vi"))
        val fac1 = Fac(enList)
        val fac2 = Fac(enList)

        assertTrue(accel.maybeDeferViDecoderReset(true, "en", viList, fac1, { fac1.reset(viList) }))
        assertEquals(viList, fac1.activeLocales)

        // Mismatched facilitator in ensureViDecoderReady MUST fail and restore fac1!
        assertFalse(accel.ensureViDecoderReady(fac2))
        assertEquals(enList, fac1.activeLocales)

        // Re-defer on fac1, then replace with fac2 while lastLanguage == "vi" (not deferred):
        // fac1 MUST STILL be restored cleanly!
        assertTrue(accel.maybeDeferViDecoderReset(true, "en", viList, fac1, { fac1.reset(viList) }))
        assertEquals(viList, fac1.activeLocales)
        assertFalse(accel.maybeDeferViDecoderReset(true, "vi", viList, fac2, { fac2.reset(viList) }))
        assertEquals(enList, fac1.activeLocales)
    }

    @Test fun composerSessionTracksActualBackspaceDispatchConsumption() {
        val f = UxAuditTest.Fixture()
        f.keys("vi")
        assertEquals("vi", f.backend.text)

        // Backspace consumed inside ComposerSession.dispatch(): wasEventConsumed MUST be true!
        val bsEvent = FakeEvent(FakeKind.PRESS, arrayOf(FakeAction(67, "\b")))
        assertFalse(f.session.beforeHostHandle(bsEvent))
        val dispatchResult = f.session.beforeDispatch(bsEvent) ?: f.session.proxy.let {
            f.access.method("composerDispatch").invoke(it, bsEvent) as Boolean
        }
        assertTrue(dispatchResult)
        assertTrue("Composer consumed Backspace; must NOT be misclassified as stock-handled",
            f.session.wasEventConsumed(bsEvent))

        // Delete remaining char, then Backspace on empty editor -> NOT consumed by composer!
        f.keys("\b")
        assertEquals("", f.backend.text)
        val emptyBs = FakeEvent(FakeKind.PRESS, arrayOf(FakeAction(67, "\b")))
        assertFalse(f.session.beforeHostHandle(emptyBs))
        assertFalse(f.session.wasEventConsumed(emptyBs))
    }

    @Suppress("unused")
    private enum class GType { RECOMMENDATION, PREDICTION }
    @Suppress("unused")
    private class GCand(b: Builder) {
        @JvmField val text: CharSequence? = b.text
        @JvmField val contentDescription: String? = b.contentDescription
        @JvmField val type: GType = b.type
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
            @JvmField var type: GType = GType.RECOMMENDATION
            @JvmField var rank: Int = 0
            @JvmField var position: Int = 0
            @JvmField var uiData: Any? = null
            @JvmField var renderStyle: Int = 1
            fun build(): GCand {
                if (renderStyle == 10 && uiData !is Int) throw IllegalStateException("bad icon")
                return GCand(this)
            }
        }
    }
    @Suppress("unused")
    private class GEditor {
        val appended = ArrayList<List<String>>()
        fun textCandidatesUpdated(has: Boolean) {}
        fun appendTextCandidates(list: List<*>, hl: GCand?, more: Boolean) {
            appended.add(list.map { (it as GCand).text.toString() })
        }
    }
    @Suppress("unused")
    private class GIme(@JvmField val editor: GEditor) {
        fun requestCandidates(max: Int, reset: Boolean) {}
        fun selectCandidate(c: GCand, commit: Boolean) {}
    }

    @Test fun nativeCandidateBridgeMonotonicPublishGenBlocksStaleOverwrites() {
        val ef = GIme::class.java.getDeclaredField("editor").apply { isAccessible = true }
        val upd = GEditor::class.java.getDeclaredMethod("textCandidatesUpdated", Boolean::class.javaPrimitiveType)
        val app = GEditor::class.java.getDeclaredMethod("appendTextCandidates", List::class.java, GCand::class.java, Boolean::class.javaPrimitiveType)
        val req = GIme::class.java.getDeclaredMethod("requestCandidates", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
        val sel = GIme::class.java.getDeclaredMethod("selectCandidate", GCand::class.java, Boolean::class.javaPrimitiveType)
        val ctor = GCand.Builder::class.java.getDeclaredConstructor()
        val build = GCand.Builder::class.java.getDeclaredMethod("build")
        val probe = NativeCandidateBridge.probeBuilderFields(GCand::class.java, GCand.Builder::class.java, ctor, build)!!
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

        val editor = GEditor()
        val ime = GIme(editor)
        val gen0 = bridge.currentPublishGen
        bridge.publishWord(ime, listOf(SuggestionItem("việt", false)), sourceWord = "viet")
        val gen1 = bridge.currentPublishGen
        assertTrue(gen1 > gen0)
        assertTrue(bridge.handleRequestCandidates(ime, 6))
        assertEquals(listOf(listOf("việt")), editor.appended)

        // Newer publish advances publishGen and clears old bindings.
        bridge.publishWord(ime, listOf(SuggestionItem("tiếng", false)), sourceWord = "tieng")
        val gen2 = bridge.currentPublishGen
        assertTrue(gen2 > gen1)
        assertTrue(bridge.handleRequestCandidates(ime, 6))
        assertEquals(listOf(listOf("việt"), listOf("tiếng")), editor.appended)
    }

    @Suppress("unused")
    private enum class PPriority { DEFAULT, PREEMPTIVE, PREEMPTIVE_WITH_SUPPRESSION }
    @Suppress("unused")
    private enum class PCategory { UNKNOWN, CLIPBOARD }
    @Suppress("unused")
    private class PProactive(
        @JvmField val category: PCategory = PCategory.CLIPBOARD,
        @JvmField val views: List<Any> = listOf("v"),
    )
    @Suppress("unused")
    private class PClipContent(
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
    private class PClipItem(@JvmField val content: PClipContent)
    @Suppress("unused")
    private class PPasteHelper {
        @JvmField var priority: PPriority? = PPriority.PREEMPTIVE
        @JvmField var clips: List<PClipItem>? = listOf(PClipItem(PClipContent("clip-1")))
        @JvmField var suggestions: PProactive? = PProactive()
        @JvmField val views: MutableMap<Any, Any> = HashMap()
        private fun showWithPriority(p: PPriority, suppress: Boolean) { priority = p }
        private fun dismiss(code: Int) { clips = null; suggestions = null }
    }

    @Test fun pasteChipPreValidationRejectsFieldMismatchBeforeTeardown() {
        val dismiss = PPasteHelper::class.java.getDeclaredMethod("dismiss", Int::class.javaPrimitiveType)
        val controller = AutoPasteController.from(PPasteHelper::class.java, dismiss)!!
        val helper = PPasteHelper()
        controller.trackHelper(helper)

        val field1 = Any()
        val field2 = Any()
        val clipInField1 = controller.activeClipInfo(fieldToken = field1)!!
        assertTrue(controller.canTriggerPaste(clipInField1, currentFieldToken = field1))
        assertFalse("Field change MUST fail pre-validation BEFORE beforeExternalPaste()",
            controller.canTriggerPaste(clipInField1, currentFieldToken = field2))
        assertEquals(PasteOutcome.NONE,
            controller.triggerPaste(null, expectedClip = clipInField1, currentFieldToken = field2))
    }

    @Test fun explicitShapePrefixesPreferLongerCompletionsOverWrongToneForms() {
        val du = NativeEngine.suggest("đư", 4).toList()
        assertEquals("được", du.firstOrNull())

        val kho = NativeEngine.suggest("khô", 3).toList()
        assertTrue("khô=$kho should include không in top 2", kho.take(2).contains("không"))

        val dus = NativeEngine.suggest("đứ", 4).toList()
        assertTrue("đứ=$dus should rank completion before wrong-tone đừ/đư",
            dus.firstOrNull() in setOf("đứa", "đức", "đứng"))
    }
}
