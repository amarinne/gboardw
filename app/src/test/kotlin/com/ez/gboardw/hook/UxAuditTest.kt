package com.ez.gboardw.hook

import com.ez.gboardw.engine.CallbackHost
import com.ez.gboardw.engine.GuardedHost
import org.junit.Assert.*
import org.junit.Test

/** Drives the real session, editor adapter, and JNI with host operations between key events. */
class UxAuditTest {
    class Backend {
        var text = ""
        var cursor = 0
        var end = 0
        var composing = -1
        var reads = 0
        var writes = 0
        var onPatch: (() -> Unit)? = null
        var onRegion: (() -> Unit)? = null
        var onFinish: (() -> Unit)? = null
        fun snapshot(before: Int, after: Int, flags: Int): BridgeSnapshot {
            reads++
            val left = minOf(cursor,end); val right=maxOf(cursor,end)
            val from=maxOf(0,left-before)
            return BridgeSnapshot(from,text.substring(from,left),text.substring(left,right),text.substring(right,minOf(text.length,right+after)))
        }
        fun region(before: Int, after: Int, text: CharSequence) { check(after==0);composing=cursor-before;onRegion?.invoke() }
        fun finish() { composing=-1; onFinish?.invoke() }
        fun compose(value: String) { write(if(composing<0) minOf(cursor,end) else composing,maxOf(cursor,end),value); composing=cursor-value.length }
        fun erase(before: Int, after: Int) {
            check(composing<0)
            write(cursor-before,cursor+after,"")
        }
        fun patch(before: Int, after: Int, value: CharSequence, a: Boolean, b: Boolean) {
            check(composing<0)
            write(cursor-before,cursor+after,value.toString());onPatch?.invoke()
        }
        fun write(from: Int, to: Int, value: String) {
            text=text.substring(0,from)+value+text.substring(to)
            cursor=from+value.length;end=cursor;writes++
        }
        fun stock(value: String) { val from=if(composing<0) minOf(cursor,end) else composing;write(from,maxOf(cursor,end),value);composing=-1 }
        fun replaceAll(value: String) { text=value;cursor=value.length;end=cursor;composing=-1 }
        fun backspace() {
            finish()
            if(cursor!=end) stock("")
            else if(cursor>0) write(text.offsetByCodePoints(cursor,-1),cursor,"")
        }
    }
    class Ime(@JvmField var editor: Backend)
    class Callback(val editor: Backend) {
        var onBegin: (() -> Unit)?=null
        fun begin() { editor.finish();onBegin?.invoke() }
        fun compose(value: String) { editor.compose(value) }
        fun commit(value: String) { editor.stock(value) }
        fun clear() {}
    }
    class Manager(@JvmField val callback: Callback) {
        @JvmField var active: FakeComposer?=null
        fun select(c: FakeComposer) { active=c }
        fun retire(c: FakeComposer) { if(active===c) active=null }
        fun reset() { val c=active; c?.reset();if(c!=null) retire(c) }
    }
    internal class Fixture {
        val backend=Backend()
        val ime=Ime(backend)
        val callback=Callback(backend)
        val manager=Manager(callback)
        val access: Access
        var session: ComposerSession
        init {
            val methods=mutableMapOf<String,java.lang.reflect.Method>()
            val fields=mutableMapOf<String,java.lang.reflect.Field>()
            fun m(role:String,c:Class<*>,name:String,vararg args:Class<*>) { methods[role]=c.getMethod(name,*args) }
            fun f(role:String,c:Class<*>,name:String) { fields[role]=c.getField(name) }
            val e=FakeEvent::class.java;val c=FakeComposer::class.java;val cb=Callback::class.java;val man=Manager::class.java
            m("composerAccept",c,"accepts",e);m("composerDispatch",c,"event",e)
            m("composerReset",c,"reset");m("composerContext",c,"context",FakeReason::class.java)
            m("composerPending",c,"pending");m("composerOverride",c,"overrides",e)
            m("ownChange",FakeReasons::class.java,"own",FakeReason::class.java);m("physical",e,"physical")
            m("select",man,"select",c);m("retire",man,"retire",c)
            m("begin",cb,"begin");m("compose",cb,"compose",String::class.java);m("commit",cb,"commit",String::class.java);m("clearSuggestions",cb,"clear")
            m("surroundingText",Backend::class.java,"snapshot",Integer.TYPE,Integer.TYPE,Integer.TYPE)
            m("replaceText",Backend::class.java,"patch",Integer.TYPE,Integer.TYPE,CharSequence::class.java,java.lang.Boolean.TYPE,java.lang.Boolean.TYPE)
            m("snapshotBefore",BridgeSnapshot::class.java,"left");m("snapshotSelected",BridgeSnapshot::class.java,"selection");m("snapshotAfter",BridgeSnapshot::class.java,"right")
            f("snapshotOffset",BridgeSnapshot::class.java,"offset");f("editor",Ime::class.java,"editor")
            f("active",man,"active");f("callback",man,"callback");f("eventKind",e,"kind");f("press",FakeKind::class.java,"PRESS")
            f("actions",e,"actions");f("modifiers",e,"modifiers");f("code",FakeAction::class.java,"code");f("payload",FakeAction::class.java,"payload")
            access=Access(methods,fields)
            callback.onBegin={ manager.reset() }
            session=ComposerSession(ime,manager,access) { GuardedHost(AndroidEditor(ime,it,access)) }
        }
        fun restart() {
            session.finish();session.abandon();manager.reset()
            session=ComposerSession(ime,manager,access) { GuardedHost(AndroidEditor(ime,it,access)) }
        }
        fun key(c:Char):Boolean {
            val event=FakeEvent(FakeKind.PRESS,arrayOf(FakeAction(if(c=='\b') 67 else 29,c.toString())))
            val handled=event(event)
            if(!handled) { if(c=='\b') backend.backspace() else backend.stock(c.toString()) }
            return handled
        }
        fun event(event: FakeEvent):Boolean {
            return if(session.beforeHostHandle(event)) true else {
                session.overrideAccept(event)
                session.beforeDispatch(event) ?: (manager.active?.let { active ->
                    val value=active.event(event);if(!value) manager.retire(active);value
                } ?: false)
            }
        }
        fun keys(s:String) { s.forEach(::key) }
        fun hostAction() {
            val event=FakeEvent(FakeKind.PRESS,arrayOf(FakeAction(-300,"clipboard")))
            assertFalse(session.beforeHostHandle(event))
        }
    }
    @Test fun pasteThenTelexUsesTheNewSurroundingWord() {
        val f=Fixture(); f.keys("aa");f.hostAction()
        f.backend.replaceAll("prefix ca")
        f.keys("f")
        assertEquals("prefix cà",f.backend.text)
    }
    @Test fun backspaceAcrossThePreviousWordBoundaryCanResumeTelex() {
        val f=Fixture();f.backend.replaceAll("ca a")
        f.keys("\b\bf")
        assertEquals("cà",f.backend.text)
    }
    @Test fun movingAfterAHandoffStillRecomposesAtTheCurrentCursor() {
        val f=Fixture();f.keys("aa");f.hostAction()
        f.backend.replaceAll("ca, suffix");f.backend.cursor=2;f.backend.end=2
        f.keys("f")
        assertEquals("cà, suffix",f.backend.text)
    }
    @Test fun externalSelectionReplacementThenVietnameseStartsNormally() {
        val f=Fixture(); f.keys("aa")
        f.backend.finish();f.backend.cursor=0;f.backend.end=f.backend.text.length
        f.manager.active?.context(FakeReason.EXTERNAL)
        f.keys("caaf")
        assertEquals("cầ",f.backend.text)
    }
    @Test fun contextChangedByBeginCannotOverwriteTheNewField() {
        val f=Fixture()
        f.callback.onBegin={ f.backend.replaceAll("external") }
        f.keys("a")
        assertEquals("external",f.backend.text)
    }
    @Test fun hostEndingCompositionBetweenLettersCannotDuplicateTheWord() {
        val f=Fixture();f.keys("ca");f.backend.finish();f.keys("f")
        assertEquals("cà",f.backend.text)
    }
    @Test fun anUnchangedHostActionDoesNotBreakAWordOrDuplicateIt() {
        val f=Fixture();f.keys("ca");f.hostAction();f.keys("f")
        assertEquals("cà",f.backend.text)
    }

    @Test fun everyKeyBoundaryCanLoseTheHostSpanWithoutChangingVietnameseOutput() {
        for((keys,expected) in listOf("caf" to "cà","caas" to "cấ","ddawng" to "đăng",
            "tooi" to "tôi","buwosng" to "bướng","nghieeng" to "nghiêng")) {
            for(mask in 0 until (1 shl keys.length)) {
                val f=Fixture();f.backend.replaceAll("prefix 🙂 , suffix")
                f.backend.cursor="prefix 🙂 ".length;f.backend.end=f.backend.cursor
                keys.forEachIndexed { i,c -> f.key(c);if(mask and (1 shl i)!=0) f.backend.finish() }
                f.session.finish()
                assertEquals("keys=$keys mask=$mask","prefix 🙂 $expected, suffix",f.backend.text)
                assertEquals("prefix 🙂 $expected".length,f.backend.cursor)
            }
        }
    }
    @Test fun stableLanguageSwitchPrefixesCanResumeVietnameseWithoutDuplicatingIt() {
        for((keys,expected) in listOf("caf" to "cà","caas" to "cấ","ddawng" to "đăng",
            "tooi" to "tôi","nghieeng" to "nghiêng")) {
            for(mask in 0 until (1 shl keys.length)) {
                val f=Fixture()
                keys.forEachIndexed { i,c -> f.key(c);if(mask and (1 shl i)!=0) f.restart() }
                f.session.finish()
                assertEquals("keys=$keys mask=$mask",expected,f.backend.text)
            }
        }
    }
    @Test fun closingAnIncompleteAmbiguousWordPreservesTheVisibleWord() {
        val f=Fixture();f.keys("buwo");f.restart()
        assertEquals("bưo",f.backend.text)
        f.keys("sng");f.session.finish()
        assertEquals("bướng",f.backend.text)
    }
    @Test fun reeditingWorksAcrossVisibleWordFormsAndNeighborBoundaries() {
        val words=listOf(Triple("ca","f","cà"),Triple("cà","s","cá"),Triple("Ca","f","Cà"),
            Triple("đ","a","đa"),Triple("bướng","f","bường"),Triple("BƯỚNG","f","BƯỜNG"),
            Triple("ca\u0300","s","cá"),Triple("cà","\b","c"))
        for((before,keys,expected) in words) for(prefix in listOf("","prefix ","🙂 ","line\n"))
            for(suffix in listOf("",", suffix","🙂","\nnext")) {
                val f=Fixture();f.backend.replaceAll(prefix+before+suffix)
                f.backend.cursor=prefix.length+before.length;f.backend.end=f.backend.cursor
                f.keys(keys);f.session.finish()
                assertEquals("before=$before keys=$keys",prefix+expected+suffix,f.backend.text)
                assertEquals(prefix.length+expected.length,f.backend.cursor)
            }
    }
    @Test fun forwardAndReverseSelectionsReplaceOnlyTheSelectedText() {
        for(reverse in listOf(false,true)) for(pending in listOf(false,true)) {
            val f=Fixture();f.backend.replaceAll("prefix ")
            if(pending) f.keys("aa") else f.backend.stock("old")
            f.backend.finish()
            val start="prefix ".length;val end=f.backend.text.length
            f.backend.cursor=if(reverse) end else start;f.backend.end=if(reverse) start else end
            f.manager.active?.context(FakeReason.EXTERNAL)
            f.keys("caaf");f.session.finish()
            assertEquals("prefix cầ",f.backend.text)
        }
    }
    @Test fun externalPasteAndCursorMovesDropOldWordOwnership() {
        for(action in listOf("paste","move","dictation","candidate")) {
            val f=Fixture();f.keys("aa")
            f.backend.replaceAll("prefix ca, suffix");f.backend.cursor=9;f.backend.end=9
            f.manager.active?.context(FakeReason.EXTERNAL)
            f.keys("f");f.session.finish()
            assertEquals(action,"prefix cà, suffix",f.backend.text)
        }
    }
    @Test fun obsoleteSessionsCannotWriteOrResetTheNewNativeOwner() {
        val old=Fixture();old.keys("aa")
        val next=Fixture();next.keys("ca")
        old.session.finish();old.session.abandon();old.manager.reset()
        next.keys("f");next.session.finish()
        assertEquals("cà",next.backend.text);assertEquals("â",old.backend.text)
    }
    @Test fun contextChangeDuringAWriteCannotOverwriteNewText() {
        val f=Fixture();f.keys("ca")
        f.backend.onPatch={ f.backend.replaceAll("external") }
        f.keys("f")
        assertEquals("external",f.backend.text)
    }

    @Test fun contextChangeDuringACommittedReplacementStopsTheFollowingCompose() {
        val f=Fixture();f.backend.replaceAll("ca")
        f.backend.onPatch={ f.backend.replaceAll("external") }
        f.keys("f")
        assertEquals("external",f.backend.text)
    }
    @Test fun midwordToneEditsPreserveAllTextAfterTheCursor() {
        val f=Fixture();f.backend.replaceAll("prefix cat🙂suffix")
        f.backend.cursor=9;f.backend.end=9
        f.keys("f");f.session.finish()
        assertEquals("prefix càt🙂suffix",f.backend.text)
        assertEquals(9,f.backend.cursor)
    }
    @Test fun sameLengthHostReplacementWithoutNotificationUsesTheCurrentWord() {
        val f=Fixture();f.keys("ca")
        f.backend.replaceAll("ba")
        f.keys("f");f.session.finish()
        assertEquals("bà",f.backend.text)
    }
    @Test fun cursorMoveWithoutNotificationRecomposesOnlyTheCurrentWord() {
        val f=Fixture();f.backend.replaceAll("ca, ");f.keys("aa")
        f.backend.finish();f.backend.cursor=2;f.backend.end=2
        f.keys("f");f.session.finish()
        assertEquals("cà, â",f.backend.text)
    }
    @Test fun stockDeletionWithoutNotificationDoesNotLoseTheNextToneKey() {
        val f=Fixture();f.keys("caan")
        f.backend.backspace()
        f.keys("f");f.session.finish()
        assertEquals("cầ",f.backend.text)
    }
    @Test fun aNewEditorCannotBeAdoptedThroughAnOldSession() {
        val f=Fixture();f.keys("ca")
        val next=Backend();next.replaceAll("ba");f.ime.editor=next
        f.keys("f")
        assertEquals("ba",next.text)
    }
    @Test fun deletingAnOversizedTokenAllowsVietnameseWithoutASpace() {
        val f=Fixture();f.keys("b".repeat(520));f.keys("\b".repeat(520))
        assertEquals("",f.backend.text)
        f.keys("aas");f.session.finish()
        assertEquals("ấ",f.backend.text)
    }
    @Test fun oversizedBypassEndsAtAnObservedEmptyWordAcrossPrefixes() {
        for(prefix in listOf("", "prefix ", "🙂 ", "line\n")) {
            val f=Fixture();f.backend.replaceAll(prefix);f.keys("b".repeat(520))
            f.keys("\b".repeat(520));f.keys("aas");f.session.finish()
            assertEquals(prefix+"ấ",f.backend.text)
        }
    }
    @Test fun oversizedBypassCannotInterpretAStillLongTokenSuffixAsANewWord() {
        val f=Fixture();f.keys("b".repeat(520));f.keys("\b".repeat(4));f.keys("aas")
        assertEquals("b".repeat(516)+"aas",f.backend.text)
    }
    @Test fun notificationFreeSelectionReplacementKeepsNeighbors() {
        for(reverse in listOf(false,true)) {
            val f=Fixture();f.backend.replaceAll("prefix ");f.keys("aa");f.backend.finish()
            f.backend.cursor=if(reverse) 8 else 7;f.backend.end=if(reverse) 7 else 8
            f.keys("caaf");f.session.finish()
            assertEquals("prefix cầ",f.backend.text)
        }
    }
    @Test fun deletingASwipeInsertedDigitLetsTheExposedWordAcceptATone() {
        val f=Fixture();f.keys("ca")
        val swipe=FakeEvent(FakeKind.SLIDE_DOWN,arrayOf(FakeAction(-10027,"1")))
        assertFalse(f.session.beforeHostHandle(swipe));f.backend.stock("1")
        f.keys("\bf");f.session.finish()
        assertEquals("cà",f.backend.text)
    }
    @Test fun deletionAfterStockAlternatesRecoversTheExposedWord() {
        for(symbol in "1_-+@#") for(word in listOf("ca","Ca","ba")) {
            val f=Fixture();f.keys(word)
            assertFalse(f.session.beforeHostHandle(FakeEvent(FakeKind.SLIDE_DOWN,
                arrayOf(FakeAction(-10027,symbol.toString())))))
            f.backend.stock(symbol.toString());f.keys("\bf");f.session.finish()
            val expected=when(word) { "Ca"->"Cà";"ba"->"bà";else->"cà" }
            assertEquals("symbol=$symbol word=$word",expected,f.backend.text)
        }
    }
    @Test fun unannouncedEditsReanchorAcrossToneCaseAndNeighborCombinations() {
        for(word in listOf("ca","Ca","câ","ba"))
            for(prefix in listOf("","prefix ","🙂 ","line\n"))
                for(suffix in listOf("",", next","🙂","\nnext")) {
                    val f=Fixture();f.keys("aa")
                    f.backend.replaceAll(prefix+word+suffix)
                    f.backend.cursor=prefix.length+word.length;f.backend.end=f.backend.cursor
                    f.keys("f");f.session.finish()
                    val expected=when(word) { "Ca"->"Cà";"câ"->"cầ";"ba"->"bà";else->"cà" }
                    assertEquals(prefix+expected+suffix,f.backend.text)
                }
    }
    @Test fun lateExternalNotificationAfterRecoveryDoesNotDuplicateTheNextEdit() {
        val f=Fixture();f.keys("aa");f.backend.replaceAll("ca")
        f.keys("f");f.manager.active?.context(FakeReason.EXTERNAL)
        f.keys("s");f.session.finish()
        assertEquals("cá",f.backend.text)
    }
    @Test fun repeatedFocusAndLanguageSessionsPreserveTheVisibleWord() {
        val words=listOf("caf" to "cà","safe" to "saè","buwosng" to "bướng")
        for((keys,expected) in words) {
            val f=Fixture();f.keys(keys);f.session.finish();f.session.abandon();f.manager.reset()
            assertEquals(expected,f.backend.text)
            assertEquals(-1,f.backend.composing)
        }
    }
    @Test fun aLongLiteralTokenKeepsItsSegmentInsideTheSnapshotWindow() {
        val f=Fixture()
        val token="my_"+"a".repeat(600)
        f.keys(token)
        assertEquals(token,f.backend.text)
        // The token ends at real whitespace, so the next word composes again.
        f.keys(" aays ");f.session.finish()
        assertEquals("$token ấy ",f.backend.text)
    }
    @Test fun deletingTheLiteralMarkerEndsLiteralOwnership() {
        val f=Fixture()
        f.keys("ban.dir")
        assertEquals("ban.dir",f.backend.text)
        f.keys("\b\b\b\b")
        assertEquals("ban",f.backend.text)
        // The marker is gone, so the word is no longer an identifier: Telex
        // owns the next key again instead of appending it literally.
        assertTrue(f.key('f'))
        assertEquals("bàn",f.backend.text)
    }
    @Test fun anExternalMoveDuringALiteralTokenNeverRewritesTheOldRange() {
        val f=Fixture()
        f.keys("obj.dir")
        var patched=false
        f.backend.onPatch={ patched=true }
        f.backend.replaceAll("prefix ")
        f.keys("x")
        assertFalse(patched)
        assertEquals("prefix x",f.backend.text)
    }
    @Test fun aCorrectionUndoneByBackspaceIsNotReappliedByItsSeparator() {
        val f=Fixture()
        f.keys("safe ")
        assertEquals("safe ",f.backend.text)
        f.keys("\b")
        assertEquals("safe",f.backend.text)
        f.keys(" ")
        assertEquals("safe ",f.backend.text)
        f.keys("aays ");f.session.finish()
        assertEquals("safe ấy ",f.backend.text)
    }
    @Test fun anExternalEditAfterACorrectionDoesNotReplayTheUndo() {
        val f=Fixture()
        f.keys("safe ")
        assertEquals("safe ",f.backend.text)
        // The app replaced the text without notifying the module. The retained
        // correction must be revalidated against the visible word, never
        // replayed into it: Backspace deletes one letter instead of restoring
        // the pre-correction "saè".
        f.backend.replaceAll("prefix saf")
        f.keys("\b")
        assertEquals("prefix sa",f.backend.text)
    }
    @Test fun closingAFieldDoesNotRewriteOrRereadTheVisibleWord() {
        val f=Fixture();f.keys("safe")
        val reads=f.backend.reads;val writes=f.backend.writes
        f.session.finish()
        assertEquals("saè",f.backend.text)
        assertEquals(reads,f.backend.reads)
        assertEquals(writes,f.backend.writes)
    }
    @Test fun aFailedFinalizationConsumesTheEnterInsteadOfLettingStockInsertIt() {
        val f=Fixture();f.keys("cheese")
        f.backend.onPatch={ throw IllegalStateException("injected-after-write") }
        val enter=FakeEvent(FakeKind.PRESS,arrayOf(FakeAction(66,"\n")))
        assertTrue(f.session.beforeHostHandle(enter))
        f.backend.onPatch=null
        assertEquals("cheese",f.backend.text)
        assertFalse(f.session.historyRetained)
        assertNull(f.manager.active)
    }
    @Test fun preexistingMaxLengthWordsDoNotRecurseAndHandOffCleanly() {
        for (len in listOf(511, 512, 513)) {
            val f = Fixture()
            val base = "b".repeat(len)
            f.backend.replaceAll(base)
            f.keys("a")
            assertEquals("len=$len", base + "a", f.backend.text)
            val fBs = Fixture()
            fBs.backend.replaceAll(base)
            fBs.keys("\b")
            assertEquals("bs len=$len", "b".repeat(len - 1), fBs.backend.text)
        }
    }
    @Test fun silentCaretMoveAppliesFirstKeyDigitAndSplitGraphemeGuards() {
        val f = Fixture()
        f.keys("ca")
        assertEquals("ca", f.backend.text)
        // Silent caret move to "100|" without composerContext notification: W must stay literal.
        f.backend.replaceAll("100")
        f.keys("w")
        assertEquals("100w", f.backend.text)
        // Silent caret move into a split grapheme ("a|\u0301"): stock must own the key.
        val f2 = Fixture()
        f2.keys("ca")
        f2.backend.text = "a\u0301"; f2.backend.cursor = 1; f2.backend.end = 1
        val writesBefore = f2.backend.writes
        assertFalse(f2.event(FakeEvent(FakeKind.PRESS, arrayOf(FakeAction(29, "s")))))
        assertEquals(writesBefore, f2.backend.writes)
    }
    @Test fun resumedUrlStaysLiteralAfterReactivation() {
        val f = Fixture()
        f.backend.replaceAll("https://ba")
        f.keys("s ")
        assertEquals("https://bas ", f.backend.text)
    }
    @Test fun editorReadAndMidWordBudgetsStayTight() {
        // First letter: <= 3 reads (1 pre-read, 1 post-begin, 1 readback).
        val f = Fixture()
        f.key('a')
        assertTrue("word start reads=${f.backend.reads}", f.backend.reads <= 3)
        // Steady letter: <= 2 reads (1 pre-read, 1 readback).
        val r0 = f.backend.reads
        f.key('s')
        assertTrue("steady letter reads=${f.backend.reads - r0}", f.backend.reads - r0 <= 2)
        assertEquals("á", f.backend.text)
        // Steady backspace: <= 2 reads.
        val r1 = f.backend.reads
        f.key('\b')
        assertTrue("steady backspace reads=${f.backend.reads - r1}", f.backend.reads - r1 <= 2)

        // Backspace adopting an existing word: <= 4 reads (down from 9).
        val fAdoptBs = Fixture()
        fAdoptBs.backend.replaceAll("prefix cà")
        val rBs = fAdoptBs.backend.reads
        fAdoptBs.key('\b')
        assertEquals("prefix c", fAdoptBs.backend.text)
        assertTrue("adopt backspace reads=${fAdoptBs.backend.reads - rBs}", fAdoptBs.backend.reads - rBs <= 4)

        // Persistent mid-word edits: key 1 <= 3 reads + 1 begin; keys 2..4 <= 2 reads each, 0 extra begins/retires!
        val fMid = Fixture()
        fMid.backend.text = "hoang"; fMid.backend.cursor = 3; fMid.backend.end = 3
        fMid.key('f')
        assertEquals("hoàng", fMid.backend.text)
        assertEquals(3, fMid.backend.cursor)
        assertTrue("mid-word first key reads=${fMid.backend.reads}", fMid.backend.reads <= 3)
        val beginsAfterFirst = fMid.session.begins
        val retiresAfterFirst = fMid.session.retires
        for ((ch, expected) in listOf('s' to "hoáng", 'z' to "hoang", 'f' to "hoàng")) {
            val rBefore = fMid.backend.reads
            fMid.key(ch)
            assertEquals(expected, fMid.backend.text)
            assertEquals(3, fMid.backend.cursor)
            assertTrue("mid-word repeat '$ch' reads=${fMid.backend.reads - rBefore}", fMid.backend.reads - rBefore <= 2)
        }
        assertEquals("mid-word repeats must not re-begin", beginsAfterFirst, fMid.session.begins)
        assertEquals("mid-word repeats must not retire", retiresAfterFirst, fMid.session.retires)

        // Continuous long paragraph (>600 chars) slides cleanly without hitting the 512-char cap.
        val fLong = Fixture()
        repeat(120) { fLong.keys("tooi ") }
        fLong.keys("vieetj ")
        assertTrue(fLong.backend.text.endsWith("tôi việt "))
        assertEquals(1, fLong.session.begins)
    }
}
