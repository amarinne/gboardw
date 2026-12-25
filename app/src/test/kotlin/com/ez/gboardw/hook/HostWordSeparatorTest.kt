package com.ez.gboardw.hook

import org.junit.Assert.*
import org.junit.Test

/**
 * Runs the real session against a LatinIme(en) model. As observed on Gboard, LatinIme autocorrects a word
 * it has touch history for even after finishComposingText and resetInputContext.
 */
class HostWordSeparatorTest {
    private class Keyboard {
        val f = UxAuditTest.Fixture()
        val editor get() = f.backend
        var virtualVi = true
        private var touched = ""

        fun event(event: FakeEvent) {
            // Same order as EngineHook's LatinIme.handle hook.
            if (f.session.beforeHostHandle(event)) return
            if (virtualVi && f.session.commitSeparatorAfterHostWord(event)) return
            if (virtualVi && f.session.isEnterAfterHostWord(event)) {
                editor.finish()
                editor.stock("\n")
                return
            }
            val decided = f.session.overrideAccept(event)
            if (decided == true && (f.session.beforeDispatch(event) ?: f.manager.active!!.event(event))) { touched = ""; return }
            latinIme(event)
        }

        fun press(text: String?, code: Int = 29) = event(FakeEvent(FakeKind.PRESS, arrayOf(FakeAction(code, text))))
        fun type(text: String) = text.forEach { if (it == '\b') press(null, 67) else press(it.toString()) }
        fun english(text: String) { virtualVi = false; text.forEach { touch(it.toString()) }; virtualVi = true }
        /** LatinIme composes one long-press, glided, or English key sequence. */
        fun touch(text: String) {
            touched += text
            if (editor.composing < 0) editor.stock(text)
            else editor.compose(editor.text.substring(editor.composing, editor.cursor) + text)
        }

        private fun latinIme(event: FakeEvent) {
            val action = event.actions.single()
            val text = action.payload as? String
            when {
                event.kind == FakeKind.DOWN || event.kind == FakeKind.UP -> Unit
                action.code == 67 -> { touched = ""; editor.backspace() }
                text != null && text.any { it.isLetterOrDigit() } -> touch(text)
                text != null || action.code == 66 -> {
                    editor.finish()
                    val fixed = AUTOCORRECT[touched]
                    if (fixed != null && editor.text.substring(0, editor.cursor).endsWith(touched)) {
                        editor.write(editor.cursor - touched.length, editor.cursor, fixed)
                    }
                    touched = ""
                    editor.stock(text ?: "\n")
                }
            }
        }
    }

    @Test fun englishWordFromBeforeTheToggleSurvivesEverySeparator() {
        for (separator in listOf(" ", ".", ",", "?", "…", "”", "₫")) {
            val k = Keyboard()
            k.english("wrold")
            k.press(separator, if (separator == " ") 62 else -10027)
            assertEquals("wrold$separator", k.editor.text)
        }
        for (enter in listOf(66, 160)) {
            val k = Keyboard()
            k.english("wrold")
            k.press(null, enter)
            assertEquals("wrold\n", k.editor.text)
        }
    }

    @Test fun swipeDownSymbolAfterAnEnglishWordDoesNotCorrectIt() {
        val k = Keyboard()
        k.english("wrold")
        k.event(FakeEvent(FakeKind.SLIDE_DOWN, arrayOf(FakeAction(-10027, "-"))))
        assertEquals("wrold-", k.editor.text)
    }

    @Test fun longPressNonAsciiAndGlidedWordsAreNeverCorrected() {
        for (word in listOf("é", "ñu", "teh")) {
            val k = Keyboard()
            k.type("xin ")
            k.touch(word)
            k.press(" ", 62)
            assertEquals("xin $word ", k.editor.text)
        }
    }

    @Test fun typingContinuesNormallyAfterTheSeparator() {
        val k = Keyboard()
        k.english("wrold")
        k.type(" vieetj")
        assertEquals("wrold việt", k.editor.text)
        k.type("\b\b\b\b\b")
        assertEquals("wrold", k.editor.text)
        k.type(" ")
        assertEquals("wrold ", k.editor.text)
    }

    @Test fun doubleSpaceDigitsAndSelectionsStayWithTheHost() {
        val session = Keyboard().also { it.english("wrold"); it.type(" ") }.f.session
        val space = FakeEvent(FakeKind.PRESS, arrayOf(FakeAction(62, " ")))
        assertFalse("Gboard turns the second space into a period", session.commitSeparatorAfterHostWord(space))

        val digits = Keyboard().also { it.touch("100") }
        assertFalse(digits.f.session.commitSeparatorAfterHostWord(space))
        assertFalse(digits.f.session.isEnterAfterHostWord(FakeEvent(FakeKind.PRESS, arrayOf(FakeAction(66, null)))))

        val selected = Keyboard().also { it.english("wrold"); it.editor.finish(); it.editor.cursor = 0 }
        assertFalse(selected.f.session.commitSeparatorAfterHostWord(space))
        assertEquals("wrold", selected.editor.text)
    }

    @Test fun lettersPhasesShortcutsAndClosedSessionsAreNotSeparators() {
        val k = Keyboard()
        k.english("wrold")
        for (event in listOf(
            FakeEvent(FakeKind.PRESS, arrayOf(FakeAction(-10027, "é"))),
            FakeEvent(FakeKind.PRESS, arrayOf(FakeAction(67, null))),
            FakeEvent(FakeKind.UP, arrayOf(FakeAction(62, " "))),
            FakeEvent(FakeKind.PRESS, arrayOf(FakeAction(-10028, "touch data"))),
            FakeEvent(FakeKind.PRESS, arrayOf(FakeAction(-10011, null))),
        )) assertFalse(k.f.session.commitSeparatorAfterHostWord(event))
        k.f.session.finish()
        assertFalse(k.f.session.commitSeparatorAfterHostWord(FakeEvent(FakeKind.PRESS, arrayOf(FakeAction(62, " ")))))
        assertEquals("wrold", k.editor.text)
    }

    @Test fun plainEnglishKeepsItsAutocorrect() {
        val k = Keyboard()
        k.english("wrold")
        k.virtualVi = false
        k.f.session.finish()
        k.press(" ", 62)
        assertEquals("world ", k.editor.text)
    }

    private companion object {
        val AUTOCORRECT = mapOf("wrold" to "world", "teh" to "the", "é" to "e", "ñu" to "nu")
    }
}
