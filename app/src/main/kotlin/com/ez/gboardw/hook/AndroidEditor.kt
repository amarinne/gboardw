package com.ez.gboardw.hook

import com.ez.gboardw.engine.CallbackHost
import com.ez.gboardw.engine.GuardedHost
import com.ez.gboardw.engine.RenderedWord

internal class AndroidEditor(private val ime: Any, private val callback: CallbackHost,
    access: Access) : GuardedHost.Editor {
    private val editorField = access.field("editor")
    private val surroundingTextMethod = access.method("surroundingText")
    private val replaceTextMethod = access.method("replaceText")
    private val snapshotOffsetField = access.field("snapshotOffset")
    private val snapshotBeforeMethod = access.method("snapshotBefore")
    private val snapshotSelectedMethod = access.method("snapshotSelected")
    private val snapshotAfterMethod = access.method("snapshotAfter")
    private val editor = requireNotNull(editorField.get(ime))

    private fun verifyEditor() = reflected { check(editorField.get(ime) === editor) }

    override fun read(): GuardedHost.Snapshot? = read(GuardedHost.BEFORE_LENGTH)

    override fun read(beforeHint: Int): GuardedHost.Snapshot? = reflected {
        verifyEditor()
        val req = beforeHint.coerceIn(GuardedHost.MIN_BEFORE_LENGTH, GuardedHost.BEFORE_LENGTH)
        var snapshot = readWindow(req) ?: return@reflected null
        if (req < GuardedHost.BEFORE_LENGTH && snapshot.start() > snapshot.before().length &&
            snapshot.before().length >= req && lastWhitespaceIndex(snapshot.before()) < GuardedHost.CONTEXT_LENGTH) {
            snapshot = readWindow(GuardedHost.BEFORE_LENGTH) ?: return@reflected null
        }
        snapshot
    }

    private fun readWindow(beforeChars: Int): GuardedHost.Snapshot? {
        val state = surroundingTextMethod.invoke(editor, beforeChars, GuardedHost.CONTEXT_LENGTH, 0) ?: return null
        val offset = snapshotOffsetField.getInt(state)
        val before = snapshotBeforeMethod.invoke(state) as? CharSequence ?: return null
        val selected = snapshotSelectedMethod.invoke(state) as? CharSequence ?: return null
        val after = snapshotAfterMethod.invoke(state) as? CharSequence ?: return null
        if (offset < 0 || selected.isNotEmpty()) return null
        val cursor = Math.addExact(offset, before.length)
        return GuardedHost.Snapshot(editor, cursor, cursor, before.toString(), after.toString())
    }

    private fun lastWhitespaceIndex(text: String): Int {
        var i = text.length
        while (i > 0) {
            val cp = text.codePointBefore(i)
            i -= Character.charCount(cp)
            if (Character.isWhitespace(cp)) return i
        }
        return -1
    }

    override fun begin() { verifyEditor(); callback.begin() }

    override fun canDelete(snapshot: GuardedHost.Snapshot?, before: Int): Boolean =
        snapshot != null && snapshot.before().length > before

    override fun delete(expected: GuardedHost.Snapshot, before: Int): Boolean = reflected {
        verifyEditor()
        val beforeText = expected.before()
        if (beforeText.length <= before) return@reflected false
        // The host replaceText ignores an empty value (it only updates the
        // host's text tracker), so every deletion widens the range to a full
        // surviving grapheme cluster (combining marks, ZWJ, flags, VS) and writes it back.
        val keepEnd = beforeText.length - before
        val keepStart = RenderedWord.previousGraphemeStart(beforeText, keepEnd)
        val keep = beforeText.substring(keepStart, keepEnd)
        replaceTextMethod.invoke(editor, before + keep.length, 0, keep, false, false)
        true
    }

    override fun replace(before: Int, value: String) = reflected {
        verifyEditor()
        replaceTextMethod.invoke(editor, before, 0, value, false, false)
        Unit
    }

    private inline fun <T> reflected(block: () -> T): T = try { block() }
        catch (error: ReflectiveOperationException) { throw IllegalStateException("Editor operation failed", error) }
}
