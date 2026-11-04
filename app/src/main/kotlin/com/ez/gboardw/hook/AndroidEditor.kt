package com.ez.gboardw.hook

import com.ez.gboardw.engine.CallbackHost
import com.ez.gboardw.engine.GuardedHost

/** Uses the host's ordered context tracker, including its queued writes and selection updates. */
internal class AndroidEditor(private val ime: Any, private val callback: CallbackHost,
    private val access: Access) : GuardedHost.Editor {
    private val editor = requireNotNull(access.field("editor").get(ime))
    private fun verifyEditor() = reflected { check(access.field("editor").get(ime) === editor) }
    override fun read(): GuardedHost.Snapshot? = reflected {
        verifyEditor()
        val state = access.method("surroundingText").invoke(editor, 544, 32, 0) ?: return@reflected null
        val offset = access.field("snapshotOffset").getInt(state)
        val before = access.method("snapshotBefore").invoke(state) as? CharSequence ?: return@reflected null
        val selected = access.method("snapshotSelected").invoke(state) as? CharSequence ?: return@reflected null
        val after = access.method("snapshotAfter").invoke(state) as? CharSequence ?: return@reflected null
        if (offset < 0 || selected.isNotEmpty()) return@reflected null
        val cursor = Math.addExact(offset, before.length)
        GuardedHost.Snapshot(editor, cursor, cursor, before.toString(), after.toString())
    }
    override fun begin() { verifyEditor(); callback.begin() }
    override fun compose(value: String) { verifyEditor(); callback.compose(value) }
    override fun commit(value: String) { verifyEditor(); callback.commit(value) }
    override fun replace(before: Int, value: String) = reflected {
        verifyEditor()
        access.method("replaceText").invoke(editor, before, 0, value, false, false)
        Unit
    }
    private inline fun <T> reflected(block: () -> T): T = try { block() }
        catch (error: ReflectiveOperationException) { throw IllegalStateException("Editor operation failed", error) }
}
