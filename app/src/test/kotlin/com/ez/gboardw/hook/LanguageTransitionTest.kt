package com.ez.gboardw.hook

import com.ez.gboardw.engine.GuardedHost
import com.ez.gboardw.engine.WordComposer
import org.junit.Assert.*
import org.junit.Test

/** Existing editor text is visible spelling, never a history of Telex keys. */
class LanguageTransitionTest {
    private class Editor(initial: String, position: Int = initial.length) : GuardedHost.Editor {
        var text = initial
        var cursor = position
        var end = position
        var composing = -1
        var writes = 0
        var available = true
        var connection = Any()
        override fun read(): GuardedHost.Snapshot? = if (!available || cursor < 0) null else GuardedHost.Snapshot(
            connection, cursor, end, text.substring(maxOf(0,cursor-GuardedHost.BEFORE_LENGTH),cursor),
            text.substring(cursor,minOf(text.length,cursor+GuardedHost.CONTEXT_LENGTH)))
        override fun begin() {}
        override fun replace(before: Int, value: String) {
            val start = cursor - before
            text = text.substring(0,start) + value + text.substring(cursor)
            cursor = start + value.length; end = cursor
            composing = start
            writes++
        }
        fun keys(composer: WordComposer, keys: String) = keys.forEach { assertTrue("key=$it text=$text",composer.type(it)) }
    }

    @Test fun englishCafSwitchDeleteAndRetypeProducesCaWithGrave() {
        val e = Editor("prefix 🙂 caf")
        val c = WordComposer(GuardedHost(e))
        assertEquals(0,e.writes)
        e.keys(c,"\b")
        assertEquals("prefix 🙂 ca",e.text)
        e.keys(c,"f")
        assertEquals("prefix 🙂 cà",e.text)
        c.close()
        assertEquals("prefix 🙂 cà",e.text)
    }

    @Test fun enteringVietnameseContinuesTheVisibleWordWithoutReinterpretingRawKeys() {
        for ((before,keys,expected) in listOf(
            Triple("ca","f","cà"), Triple("Ca","f","Cà"),
            Triple("cà","s","cá"), Triple("bướng","\b","bướn"),
            Triple("cà","f","caf"),
            Triple("caf","e ","cafe "), Triple("aa","b ","aab "), Triple("dd","b ","ddb "))) {
            val e = Editor("prefix 🙂 $before")
            val c = WordComposer(GuardedHost(e))
            e.keys(c,keys)
            assertEquals("prefix 🙂 $expected",e.text)
            c.close(); assertEquals("prefix 🙂 $expected",e.text)
        }
    }

    @Test fun switchingRepeatedlyPreservesAccentsAndDoesNotDuplicate() {
        val e = Editor("")
        val first = WordComposer(GuardedHost(e)); e.keys(first,"caf")
        assertEquals("cà",e.text)
        repeat(5) {
            first.close(); assertEquals("cà",e.text)
            val next = WordComposer(GuardedHost(e))
            next.close(); assertEquals("cà",e.text)
        }
        val next = WordComposer(GuardedHost(e)); e.keys(next,"s")
        assertEquals("cá",e.text)
    }

    @Test fun recompositionPreservesTextOnBothSidesOfTheCursor() {
        val e = Editor("one 🙂 ca, two", "one 🙂 ca".length)
        val c = WordComposer(GuardedHost(e)); e.keys(c,"f")
        assertEquals("one 🙂 cà, two",e.text)
        assertEquals("one 🙂 cà".length,e.cursor)
    }

    @Test fun backspaceCanDeleteTheWholeAdoptedWordWithoutTouchingAnEmoji() {
        val e = Editor("🙂 cà")
        val c = WordComposer(GuardedHost(e)); e.keys(c,"\b\b")
        assertEquals("🙂 ",e.text)
        assertFalse(c.type('\b'))
        assertEquals("🙂 ",e.text)
    }

    @Test fun rejectedSnapshotsNeverAdoptOrWrite() {
        for (mode in 0..2) {
            val e = Editor("ca")
            when(mode) { 0 -> e.available=false; 1 -> e.end=0; 2 -> e.cursor=-1 }
            val c = WordComposer(GuardedHost(e))
            assertFalse(c.type('f')); assertEquals("ca",e.text); assertEquals(0,e.writes)
        }
    }

    @Test fun canonicalCombiningMarksUseCharacterDeletionAndKeepTheirTone() {
        for ((before,key,expected) in listOf(
            Triple("ca\u0300",'s',"cá"), Triple("ca\u0300",'\b',"c"),
            Triple("BƯỚNG",'f',"BƯỜNG"), Triple("đ",'a',"đa"))) {
            val e=Editor(before); val c=WordComposer(GuardedHost(e))
            e.keys(c,key.toString()); assertEquals(expected,e.text)
        }
    }

    @Test fun separatorsAfterAnUneditedWordPassToStockWithoutRewritingIt() {
        for (word in listOf("cà","cafe","aa","dd")) {
            val e=Editor(word); val c=WordComposer(GuardedHost(e))
            assertFalse(c.type(' ')); assertEquals(word,e.text); assertEquals(0,e.writes)
            c.close(); assertEquals(word,e.text); assertEquals(0,e.writes)
        }
    }

    @Test fun adoptionRejectsAChangedCursorConnectionSelectionOrNeighbor() {
        for (mode in 0..3) {
            val e=Editor("ca"); val host=GuardedHost(e)
            val offer = host.offerSurroundingWord()!!
            assertEquals("ca",offer.text())
            when(mode) {
                0 -> { e.text="ca ca"; e.cursor=5; e.end=5 }
                1 -> e.connection=Any()
                2 -> e.end=0
                3 -> e.text="ca!"
            }
            assertFalse(offer.adopt()); assertEquals(0,e.writes)
        }
    }

    @Test fun clippedWordsAndUnsupportedScriptsKeepStockBackspace() {
        for (word in listOf("a".repeat(600),"中文","𐐀")) {
            val e=Editor(word); val c=WordComposer(GuardedHost(e))
            assertFalse(c.wantsKey('\b')); assertFalse(c.type('\b'))
            assertEquals(word,e.text); assertEquals(0,e.writes)
        }
    }

    @Test fun adoptedWordsDoNotReintroduceLookBackIntoThePreviousLanguage() {
        val e=Editor("this ca"); val c=WordComposer(GuardedHost(e))
        e.keys(c,"f makes sense ")
        assertEquals("this cà makes sến ",e.text)
        c.close(); assertEquals("this cà makes sến ",e.text)
    }
}
