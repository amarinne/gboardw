package com.ez.gboardw.hook

import com.ez.gboardw.engine.CallbackHost
import com.ez.gboardw.engine.GuardedHost

internal class AndroidEditor(private val ime: Any, private val callback: CallbackHost,
    private val access: Access) : GuardedHost.Editor {
    private val editor = requireNotNull(access.field("editor").get(ime))
    private fun verifyEditor() = reflected { check(access.field("editor").get(ime) === editor) }
    override fun read(): GuardedHost.Snapshot? = reflected {
        verifyEditor()
        val state = access.method("surroundingText").invoke(editor, GuardedHost.BEFORE_LENGTH, GuardedHost.CONTEXT_LENGTH, 0) ?: return@reflected null
        val offset = access.field("snapshotOffset").getInt(state)
        val before = access.method("snapshotBefore").invoke(state) as? CharSequence ?: return@reflected null
        val selected = access.method("snapshotSelected").invoke(state) as? CharSequence ?: return@reflected null
        val after = access.method("snapshotAfter").invoke(state) as? CharSequence ?: return@reflected null
        if (offset < 0 || selected.isNotEmpty()) return@reflected null
        val cursor = Math.addExact(offset, before.length)
        GuardedHost.Snapshot(editor, cursor, cursor, before.toString(), after.toString())
    }
    override fun begin() { verifyEditor(); callback.begin() }
    override fun canDelete(snapshot: GuardedHost.Snapshot?, before: Int): Boolean =
        snapshot != null && snapshot.before().length > before
    override fun delete(before: Int): Boolean = reflected {
        verifyEditor()
        val snapshot = read() ?: return@reflected false
        delete(snapshot, before)
    }
    override fun delete(expected: GuardedHost.Snapshot, before: Int): Boolean = reflected {
        verifyEditor()
        val snapshot = read() ?: return@reflected false
        if (snapshot != expected) return@reflected false
        val beforeText = snapshot.before()
        if (beforeText.length <= before) return@reflected false
        // The host replaceText ignores an empty value (it only updates the
        // host's text tracker), so every deletion widens the range by one
        // surviving code point and writes that code point back.
        val keepStart = beforeText.offsetByCodePoints(beforeText.length - before, -1)
        val keep = beforeText.substring(keepStart, beforeText.length - before)
        access.method("replaceText").invoke(editor, before + keep.length, 0, keep, false, false)
        true
    }
    override fun replace(before: Int, value: String) = reflected {
        verifyEditor()
        access.method("replaceText").invoke(editor, before, 0, value, false, false)
        Unit
    }
    private inline fun <T> reflected(block: () -> T): T = try { block() }
        catch (error: ReflectiveOperationException) { throw IllegalStateException("Editor operation failed", error) }
}
