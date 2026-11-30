package com.ez.gboardw.hook

import com.ez.gboardw.engine.CallbackHost
import com.ez.gboardw.engine.GuardedHost
import com.ez.gboardw.engine.WordComposer
import org.junit.Assert.*
import org.junit.Test

class BridgeSnapshot(@JvmField var offset: Int, var before: String, var selected: String, var after: String) {
    fun left(): CharSequence = before
    fun selection(): CharSequence = selected
    fun right(): CharSequence = after
}
class BridgeBackend {
    var snapshot=BridgeSnapshot(100,"before🙂","","after")
    var arguments: List<Any>? = null
    var writes=0
    var reject=false
    var regions=0
    var finishes=0
    var reads=0
    fun region(before: Int, after: Int, text: CharSequence) { regions++; error("Unexpected composing region") }
    var onFinish: (() -> Unit)? = null
    fun finish() { finishes++; onFinish?.invoke() }
    fun read(before: Int, after: Int, flags: Int): BridgeSnapshot {
        check(before==544 && after==32 && flags==0)
        reads++
        return snapshot
    }
    fun erase(before: Int, after: Int) {
        writes++
        snapshot.before=snapshot.before.dropLast(before)
    }
    fun patch(before: Int, after: Int, value: CharSequence, preserve: Boolean, correction: Boolean) {
        writes++
        arguments=listOf(before,after,value,preserve,correction)
        if(reject) error("Closed editor")
        // The host replaceText ignores an empty value: it only updates its own
        // text tracker, so the editor keeps the characters (B9 live finding).
        if(value.isEmpty()) return
        snapshot.before=snapshot.before.dropLast(before)+value
        snapshot.after=snapshot.after.drop(after)
    }
}
class BridgeIme(@JvmField var editor: BridgeBackend)
class BridgeCallback(private val backend: BridgeBackend) {
    fun begin() { backend.finish() }
    fun compose(value:String) { error("Unexpected composing callback") }
    fun commit(value:String) { error("Unexpected commit callback") }
}
class AndroidEditorTest {
    private fun fixture(): Pair<AndroidEditor,BridgeIme> {
        val ime=BridgeIme(BridgeBackend());val callback=BridgeCallback(ime.editor)
        val access=Access(mapOf(
            "composingRegion" to BridgeBackend::class.java.getMethod("region",Integer.TYPE,Integer.TYPE,CharSequence::class.java),
            "finishComposing" to BridgeBackend::class.java.getMethod("finish"),
            "surroundingText" to BridgeBackend::class.java.getMethod("read",Integer.TYPE,Integer.TYPE,Integer.TYPE),
            "replaceText" to BridgeBackend::class.java.getMethod("patch",Integer.TYPE,Integer.TYPE,CharSequence::class.java,java.lang.Boolean.TYPE,java.lang.Boolean.TYPE),
            "deleteText" to BridgeBackend::class.java.getMethod("erase",Integer.TYPE,Integer.TYPE),
            "snapshotBefore" to BridgeSnapshot::class.java.getMethod("left"),
            "snapshotSelected" to BridgeSnapshot::class.java.getMethod("selection"),
            "snapshotAfter" to BridgeSnapshot::class.java.getMethod("right")),mapOf(
            "editor" to BridgeIme::class.java.getField("editor"),
            "snapshotOffset" to BridgeSnapshot::class.java.getField("offset")))
        return Pair(AndroidEditor(ime,CallbackHost(callback,BridgeCallback::class.java.getMethod("begin"),
            BridgeCallback::class.java.getMethod("compose",String::class.java),
            BridgeCallback::class.java.getMethod("commit",String::class.java)),access),ime)
    }
    @Test fun languageSwitchFinalizesOnceEvenAfterTheHostEndsComposition() {
        for (hostFinished in listOf(false,true)) for ((keys, expected) in listOf(
            "caf" to "cà", "safe" to "saè", "booj source vaay" to "bộ source vây")) {
            val(editor,ime)=fixture()
            ime.editor.snapshot.before="prefix 🙂 "
            val composer=WordComposer(GuardedHost(editor))
            keys.forEach { assertTrue(composer.type(it)) }
            assertEquals(1,ime.editor.finishes)
            if(hostFinished) ime.editor.finish()
            val finishes=ime.editor.finishes
            composer.close()
            assertEquals(finishes,ime.editor.finishes)
            assertEquals(0,ime.editor.regions)
            assertEquals("hostFinished=$hostFinished keys=$keys", "prefix 🙂 $expected",ime.editor.snapshot.before)
            assertEquals("after",ime.editor.snapshot.after)
            val writes=ime.editor.writes
            composer.close()
            assertEquals(writes,ime.editor.writes)
            assertEquals(finishes,ime.editor.finishes)
        }
    }
    @Test fun aHostFinishedWordCanCommitASeparatorAndStartTheNextWord() {
        val(editor,ime)=fixture()
        ime.editor.snapshot.before="prefix "
        val composer=WordComposer(GuardedHost(editor))
        "caf".forEach { assertTrue(composer.type(it)) }
        ime.editor.finish()
        assertTrue(composer.type(' '))
        "aas".forEach { assertTrue(composer.type(it)) }
        composer.close()
        assertEquals("prefix cà ấ",ime.editor.snapshot.before)
        assertEquals("after",ime.editor.snapshot.after)
    }
    @Test fun aContextChangeDuringFinalizationCannotDeleteTextOrReplayTheWord() {
        val(editor,ime)=fixture()
        ime.editor.snapshot.before="prefix "
        val host=GuardedHost(editor)
        assertEquals(WordComposer.Result.APPLIED,host.apply("","cà"))
        ime.editor.onFinish={ ime.editor.snapshot.before+="external" }
        // Finalizing already-written text is a no-op: no editor write can delete or replay it.
        assertEquals(WordComposer.Result.APPLIED,host.apply("cà","cà"))
        assertEquals("prefix cà",ime.editor.snapshot.before)
        assertEquals(listOf(0,0,"cà",false,false),ime.editor.arguments)
    }
    @Test fun repeatedLanguageSessionsContinueAtTheCurrentWordWithoutDuplication() {
        val(editor,ime)=fixture()
        ime.editor.snapshot.before="prefix "
        for(keys in listOf("caf","s","f","s")) {
            val composer=WordComposer(GuardedHost(editor))
            keys.forEach { assertTrue(composer.type(it)) }
            composer.close()
        }
        assertEquals("prefix cá",ime.editor.snapshot.before)
    }
    @Test fun snapshotUsesTheAbsoluteOffsetAndCorrectBeforeSelectedAfterRoles() {
        val(editor,ime)=fixture();val state=editor.read()!!
        assertEquals(108,state.start());assertEquals(108,state.end())
        assertEquals("before🙂",state.before());assertEquals("after",state.after())
        assertSame(ime.editor,state.connection())
    }
    @Test fun unknownPositionsAndNonemptySelectionsAreUnavailable() {
        val(editor,ime)=fixture()
        ime.editor.snapshot.offset=-1;assertNull(editor.read())
        ime.editor.snapshot.offset=100;ime.editor.snapshot.selected="selected";assertNull(editor.read())
    }
    @Test fun replacementUsesBeforeCountWithoutFollowingTextOrCorrectionSpans() {
        val(editor,ime)=fixture();editor.replace(2,"replacement")
        assertEquals(listOf(2,0,"replacement",false,false),ime.editor.arguments)
        assertEquals("after",ime.editor.snapshot.after)
    }
    @Test fun anEditorObjectChangeCannotWriteThroughAnOldCallback() {
        val(editor,ime)=fixture()
        val old = ime.editor
        val oldText = old.snapshot.before
        ime.editor=BridgeBackend()
        val newText = ime.editor.snapshot.before
        assertTrue(runCatching { editor.replace(0,"a") }.isFailure)
        assertEquals(0,old.writes)
        assertEquals(0,ime.editor.writes)
        assertEquals(oldText,old.snapshot.before)
        assertEquals(newText,ime.editor.snapshot.before)
    }
    @Test fun reflectedWriteExceptionsAreReportedAsConsumedFailure() {
        val(editor,ime)=fixture();val host=GuardedHost(editor)
        assertEquals(WordComposer.Result.APPLIED,host.apply("","abc"))
        ime.editor.reject=true
        assertEquals(WordComposer.Result.FAILED,host.apply("abc","xyz"))
    }
    @Test fun queuedAppWritesDoNotInvalidateTheHostOrderedSnapshot() {
        val(editor,ime)=fixture();val host=GuardedHost(editor)
        // Gboard's tracker has its queued text before the application displays it.
        assertEquals(WordComposer.Result.APPLIED,host.apply("","a"))
        assertEquals("before🙂a",ime.editor.snapshot.before)
        assertEquals(WordComposer.Result.APPLIED,host.apply("a","as"))
    }
    @Test fun aDeletionKeepsAFullLeftNeighbourCodePoint() {
        val(editor,ime)=fixture()
        ime.editor.snapshot=BridgeSnapshot(0,"🙂a","","after")
        val composer=WordComposer(GuardedHost(editor))
        // Backspace on the adopted word deletes it and must keep the emoji whole.
        assertTrue(composer.type('\b'))
        assertEquals("🙂",ime.editor.snapshot.before)
        assertEquals(listOf(3,0,"🙂",false,false),ime.editor.arguments)
        assertEquals("after",ime.editor.snapshot.after)
    }
    @Test fun aDeletionWithNoLeftNeighbourIsRefusedBeforeAnyHostCall() {
        val(editor,ime)=fixture()
        ime.editor.snapshot=BridgeSnapshot(0,"c","","after")
        val composer=WordComposer(GuardedHost(editor))
        assertFalse(composer.type('\b'))
        // A right-hand survivor cannot be kept without moving the cursor, so the
        // deletion is refused before begin() and the key goes to stock.
        assertEquals("cafter",ime.editor.snapshot.before+ime.editor.snapshot.after)
        assertEquals(0,ime.editor.finishes)
        assertEquals(0,ime.editor.writes)
    }
    @Test fun aFailedBoundaryFinalizationRetiresWithoutReplayingTheWord() {
        val(editor,ime)=fixture()
        ime.editor.snapshot.before="prefix "
        val composer=WordComposer(GuardedHost(editor))
        "safe".forEach { assertTrue(composer.type(it)) }
        assertEquals("prefix saè",ime.editor.snapshot.before)
        ime.editor.reject=true
        composer.finishWord()
        ime.editor.reject=false
        val writes=ime.editor.writes
        assertFalse(composer.type('a'))
        assertEquals(writes,ime.editor.writes)
        assertEquals("prefix saè",ime.editor.snapshot.before)
    }
    @Test fun teardownKeepsTheVisibleWordWithoutReadingOrWritingTheEditor() {
        val(editor,ime)=fixture()
        ime.editor.snapshot.before="prefix "
        val composer=WordComposer(GuardedHost(editor))
        "safe".forEach { assertTrue(composer.type(it)) }
        assertEquals("prefix saè",ime.editor.snapshot.before)
        val writes=ime.editor.writes; val finishes=ime.editor.finishes; val reads=ime.editor.reads
        composer.close()
        assertEquals("prefix saè",ime.editor.snapshot.before)
        assertEquals(writes,ime.editor.writes)
        assertEquals(finishes,ime.editor.finishes)
        assertEquals(reads,ime.editor.reads)
    }
    @Test fun aLiteralTokenIsNeverRepairedAtABoundary() {
        val(editor,ime)=fixture()
        ime.editor.snapshot.before="prefix "
        val composer=WordComposer(GuardedHost(editor))
        "my_var".forEach { assertTrue(composer.type(it)) }
        assertEquals("prefix my_var",ime.editor.snapshot.before)
        composer.finishWord()
        assertEquals("prefix my_var",ime.editor.snapshot.before)
        composer.close()
        assertEquals("prefix my_var",ime.editor.snapshot.before)
    }
    @Test fun anUndoneCorrectionIsNotReappliedByItsSeparator() {
        val(editor,ime)=fixture()
        ime.editor.snapshot.before="prefix "
        val composer=WordComposer(GuardedHost(editor))
        "safe".forEach { assertTrue(composer.type(it)) }
        assertTrue(composer.type(' '))
        assertEquals("prefix safe ",ime.editor.snapshot.before)
        // Backspace deletes the space cleanly without flipping "safe" back to "saè".
        assertTrue(composer.type('\b'))
        assertEquals("prefix safe",ime.editor.snapshot.before)
        assertTrue(composer.type(' '))
        assertEquals("prefix safe ",ime.editor.snapshot.before)
        "aas".forEach { assertTrue(composer.type(it)) }
        composer.close()
        assertEquals("prefix safe ấ",ime.editor.snapshot.before)
    }
}
