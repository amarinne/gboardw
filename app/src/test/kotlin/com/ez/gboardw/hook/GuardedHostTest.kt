package com.ez.gboardw.hook

import com.ez.gboardw.engine.GuardedHost
import com.ez.gboardw.engine.WordComposer
import org.junit.Assert.*
import org.junit.Test

class GuardedHostTest {
    private class Editor : GuardedHost.Editor {
        var text = "prefix 🙂 suffix"
        var cursor = "prefix 🙂".length
        var selectionEnd = cursor
        var from = -1
        var connection: Any = Any()
        var unknown = false
        var writes = 0
        var failWrite = false
        var ignoreWrite = false
        override fun read(): GuardedHost.Snapshot? = if (unknown) null else GuardedHost.Snapshot(
            connection,cursor,selectionEnd,text.substring(maxOf(0,cursor-544),cursor),
            text.substring(cursor,minOf(text.length,cursor+32)))
        override fun begin() {}
        private fun write(value: String, commit: Boolean) {
            writes++
            if (failWrite) error("Editor closed")
            if (ignoreWrite) return
            val start = if (from < 0) cursor else from
            text = text.substring(0,start) + value + text.substring(cursor)
            cursor = start + value.length; selectionEnd = cursor
            from = if(commit || value.isEmpty()) -1 else start
        }
        override fun compose(value: String) = write(value,false)
        override fun commit(value: String) = write(value,true)
        override fun replace(before: Int, value: String) {
            check(from == -1)
            from = cursor-before
            write(value,true)
        }
        fun keys(composer: WordComposer, value: String) { value.forEach { assertTrue(composer.type(it)) } }
    }
    private fun fixture(): Pair<Editor,WordComposer> {
        val e=Editor(); return e to WordComposer(GuardedHost(e))
    }
    @Test fun aWordBoundaryCommitsAndTheNextWordHasItsOwnPreedit() {
        val(e,c)=fixture()
        e.keys(c,"bwosng ")
        assertEquals("prefix 🙂bướng  suffix",e.text); assertEquals(-1,e.from)
        assertFalse(c.hasPending()); assertTrue(c.hasHistory())
        e.keys(c,"tooi")
        assertEquals("prefix 🙂bướng tôi suffix",e.text)
        assertEquals("prefix 🙂bướng ".length,e.from)
    }
    @Test fun bilingualRepairRewritesCommittedHistoryAndPreservesBothSides() {
        val(e,c)=fixture(); e.keys(c,"this ")
        assertEquals("prefix 🙂thí  suffix",e.text); assertEquals(-1,e.from)
        e.keys(c,"makes ")
        assertEquals("prefix 🙂this makes  suffix",e.text); assertEquals(-1,e.from)
    }
    @Test fun undoReopensOnlyTheLastWordAndRetainsItsRawKeys() {
        val(e,c)=fixture(); e.keys(c,"booj source vaay ")
        assertEquals(-1,e.from)
        e.keys(c,"\b")
        assertEquals("prefix 🙂bộ source vaay suffix",e.text)
        assertEquals("prefix 🙂bộ source ".length,e.from)
        e.keys(c,"j ")
        assertEquals("prefix 🙂bộ source vậy  suffix",e.text); assertEquals(-1,e.from)
    }
    @Test fun anAutomaticEnglishFixIsActuallyUndone() {
        val(e,c)=fixture();e.keys(c,"more ")
        assertEquals("prefix 🙂more  suffix",e.text)
        e.keys(c,"\b")
        assertEquals("prefix 🙂moẻ suffix",e.text)
        assertEquals("prefix 🙂".length,e.from)
    }
    @Test fun aMovedCursorCannotRewriteAnIdenticalSuffixElsewhere() {
        val(e,c)=fixture();e.keys(c,"aa ")
        e.text += "â "; e.cursor=e.text.length;e.selectionEnd=e.cursor
        val before=e.text;val writes=e.writes
        assertFalse(c.type('\b'));assertEquals(before,e.text);assertEquals(writes,e.writes)
    }
    @Test fun anExternalEditWithTheSameCursorRejectsRepair() {
        val(e,c)=fixture();e.keys(c,"this ")
        e.text=e.text.replace("thí","xxx")
        val before=e.text;val writes=e.writes
        assertFalse(c.type('\b'));assertEquals(before,e.text);assertEquals(writes,e.writes)
    }
    @Test fun changesToTheAnchoredPrefixOrFollowingTextRejectRepair() {
        for (side in listOf("left","right")) {
            val(e,c)=fixture();e.keys(c,"this ")
            e.text=if(side=="left") e.text.replace("prefix","abcdef") else e.text.replace("suffix","edited")
            val before=e.text;val writes=e.writes
            assertFalse(c.type('\b'));assertEquals(before,e.text);assertEquals(writes,e.writes)
        }
    }
    @Test fun selectionAndUnavailableSnapshotsDoNotWrite() {
        for (mode in 0..2) {
            val(e,c)=fixture();e.keys(c,"this ")
            when(mode) { 0->e.selectionEnd=e.cursor+1;1->e.unknown=true;2->e.connection=Any() }
            val before=e.text;val writes=e.writes
            assertFalse(c.type('\b'));assertEquals(before,e.text);assertEquals(writes,e.writes)
        }
    }
    @Test fun anUnavailableFirstSnapshotHandsOffWithoutStartingComposition() {
        val(e,c)=fixture();e.unknown=true
        assertFalse(c.type('a'));assertEquals(0,e.writes)
    }
    @Test fun aWriteFailureConsumesTheKeyAndRetiresTheSession() {
        val(e,c)=fixture();e.keys(c,"this ")
        e.failWrite=true
        assertTrue(c.type('\b'))
        e.failWrite=false
        val writes=e.writes
        assertFalse(c.type('a'));assertEquals(writes,e.writes)
    }
    @Test fun silentEditorWriteFailureIsDetectedByReadbackAndRetires() {
        val(e,c)=fixture();e.keys(c,"this ")
        e.ignoreWrite=true
        assertTrue(c.type('\b'))
        val writes=e.writes
        assertFalse(c.type('a'));assertEquals(writes,e.writes)
    }
    @Test fun closingOrMovingAnObsoleteFieldNeverWritesToItsNewConnection() {
        val(e,c)=fixture();e.keys(c,"safe")
        e.connection=Any()
        val before=e.text;val writes=e.writes
        c.close();assertEquals(before,e.text);assertEquals(writes,e.writes)
    }
    @Test fun unknownAbsolutePositionNeverEstablishesOwnership() {
        val host=GuardedHost(object : GuardedHost.Editor {
            override fun read()=GuardedHost.Snapshot(this,-1,-1,"","")
            override fun begin()=fail("Unexpected write")
            override fun compose(value:String)=fail("Unexpected write")
            override fun commit(value:String)=fail("Unexpected write")
            override fun replace(before:Int,value:String)=fail("Unexpected write")
        })
        assertEquals(WordComposer.Result.REJECTED,host.apply("","","","a"))
    }
    @Test fun historyCapacityAtABoundaryDoesNotTreatANewWordAsAnOversizedSuffix() {
        val(e,c)=fixture()
        repeat(256) { e.keys(c,"b ") }
        e.keys(c,"aas ")
        assertTrue(e.text.endsWith("b ấ  suffix"));assertEquals(-1,e.from)
    }
}
