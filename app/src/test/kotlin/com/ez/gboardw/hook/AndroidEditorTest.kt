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
    var reject=false
    fun read(before: Int, after: Int, flags: Int): BridgeSnapshot {
        check(before==544 && after==32 && flags==0)
        return snapshot
    }
    fun patch(before: Int, after: Int, value: CharSequence, preserve: Boolean, correction: Boolean) {
        arguments=listOf(before,after,value,preserve,correction)
        if(reject) error("Closed editor")
        snapshot.before=snapshot.before.dropLast(before)+value
    }
}
class BridgeIme(@JvmField var editor: BridgeBackend)
class BridgeCallback(private val backend: BridgeBackend) {
    var writes=0
    private var pendingLength=0
    fun begin() {}
    fun compose(value:String) { writes++;backend.snapshot.before=backend.snapshot.before.dropLast(pendingLength)+value;pendingLength=value.length }
    fun commit(value:String) { compose(value);pendingLength=0 }
}
class AndroidEditorTest {
    private fun fixture(): Triple<AndroidEditor,BridgeIme,BridgeCallback> {
        val ime=BridgeIme(BridgeBackend());val callback=BridgeCallback(ime.editor)
        val access=Access(mapOf(
            "surroundingText" to BridgeBackend::class.java.getMethod("read",Integer.TYPE,Integer.TYPE,Integer.TYPE),
            "replaceText" to BridgeBackend::class.java.getMethod("patch",Integer.TYPE,Integer.TYPE,CharSequence::class.java,java.lang.Boolean.TYPE,java.lang.Boolean.TYPE),
            "snapshotBefore" to BridgeSnapshot::class.java.getMethod("left"),
            "snapshotSelected" to BridgeSnapshot::class.java.getMethod("selection"),
            "snapshotAfter" to BridgeSnapshot::class.java.getMethod("right")),mapOf(
            "editor" to BridgeIme::class.java.getField("editor"),
            "snapshotOffset" to BridgeSnapshot::class.java.getField("offset")))
        return Triple(AndroidEditor(ime,CallbackHost(callback,BridgeCallback::class.java.getMethod("begin"),
            BridgeCallback::class.java.getMethod("compose",String::class.java),
            BridgeCallback::class.java.getMethod("commit",String::class.java)),access),ime,callback)
    }
    @Test fun snapshotUsesTheAbsoluteOffsetAndCorrectBeforeSelectedAfterRoles() {
        val(editor,ime,_)=fixture();val state=editor.read()!!
        assertEquals(108,state.start());assertEquals(108,state.end())
        assertEquals("before🙂",state.before());assertEquals("after",state.after())
        assertSame(ime.editor,state.connection())
    }
    @Test fun unknownPositionsAndNonemptySelectionsAreUnavailable() {
        val(editor,ime,_)=fixture()
        ime.editor.snapshot.offset=-1;assertNull(editor.read())
        ime.editor.snapshot.offset=100;ime.editor.snapshot.selected="selected";assertNull(editor.read())
    }
    @Test fun replacementUsesBeforeCountWithoutFollowingTextOrCorrectionSpans() {
        val(editor,ime,_)=fixture();editor.replace(2,"replacement")
        assertEquals(listOf(2,0,"replacement",false,false),ime.editor.arguments)
        assertEquals("after",ime.editor.snapshot.after)
    }
    @Test fun anEditorObjectChangeCannotWriteThroughAnOldCallback() {
        val(editor,ime,callback)=fixture();ime.editor=BridgeBackend()
        assertTrue(runCatching { editor.compose("a") }.isFailure)
        assertEquals(0,callback.writes)
    }
    @Test fun reflectedWriteExceptionsAreReportedAsConsumedFailure() {
        val(editor,ime,_)=fixture();val host=GuardedHost(editor)
        assertEquals(WordComposer.Result.APPLIED,host.apply("","","abc",""))
        ime.editor.reject=true
        assertEquals(WordComposer.Result.FAILED,host.apply("abc","","xyz",""))
    }
    @Test fun queuedAppWritesDoNotInvalidateTheHostOrderedSnapshot() {
        val(editor,ime,_)=fixture();val host=GuardedHost(editor)
        // Gboard's tracker has its queued text before the application displays it.
        assertEquals(WordComposer.Result.APPLIED,host.apply("","","","a"))
        assertEquals("before🙂a",ime.editor.snapshot.before)
        assertEquals(WordComposer.Result.APPLIED,host.apply("","a","","as"))
    }
}
