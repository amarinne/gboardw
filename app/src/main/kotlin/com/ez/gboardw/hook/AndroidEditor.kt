package com.ez.gboardw.hook

import com.ez.gboardw.engine.CallbackHost
import com.ez.gboardw.engine.GuardedHost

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

    override fun read(): GuardedHost.Snapshot? = reflected {
        verifyEditor()
        val state = surroundingTextMethod.invoke(editor, GuardedHost.BEFORE_LENGTH, GuardedHost.CONTEXT_LENGTH, 0) ?: return@reflected null
        val offset = snapshotOffsetField.getInt(state)
        val before = snapshotBeforeMethod.invoke(state) as? CharSequence ?: return@reflected null
        val selected = snapshotSelectedMethod.invoke(state) as? CharSequence ?: return@reflected null
        val after = snapshotAfterMethod.invoke(state) as? CharSequence ?: return@reflected null
        if (offset < 0 || selected.isNotEmpty()) return@reflected null
        val cursor = Math.addExact(offset, before.length)
        GuardedHost.Snapshot(editor, cursor, cursor, before.toString(), after.toString())
    }

    override fun begin() { verifyEditor(); callback.begin() }

    override fun canDelete(snapshot: GuardedHost.Snapshot?, before: Int): Boolean =
        snapshot != null && snapshot.before().length > before

    override fun delete(expected: GuardedHost.Snapshot, before: Int): Boolean = reflected {
        verifyEditor()
        val beforeText = expected.before()
        if (beforeText.length <= before) return@reflected false
        // The host replaceText ignores an empty value (it only updates the
        // host's text tracker), so every deletion widens the range by one
        // surviving code point and writes that code point back.
        val keepStart = beforeText.offsetByCodePoints(beforeText.length - before, -1)
        val keep = beforeText.substring(keepStart, beforeText.length - before)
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
