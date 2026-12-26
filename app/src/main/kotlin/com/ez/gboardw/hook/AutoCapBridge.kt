package com.ez.gboardw.hook

import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Keeps Gboard's auto-capitalization controller (`InputBundle.m` / `pdt`) in sync when GboardW
 * writes directly through `editor.replaceText(...)` instead of letting Delight5 decode keystrokes.
 *
 * When `LatinIme` has an active Delight5 session, Gboard's `onUpdateSelection` skips recomputing
 * `getCursorCapsMode()` and delegates auto-cap updates exclusively to `editor.G(capsMode)`. Without
 * calling that method after GboardW writes text, `pdt.b` stays non-zero after the first letter on a
 * new line or empty field, keeping auto-shift latched across every subsequent keystroke.
 */
internal class AutoCapBridge internal constructor(
    private val editorField: Field,
    val updateAutoCapMethod: Method,
) {
    private val bridgeCallDepth = ThreadLocal<Int>()

    @Volatile var lastSyncedCapsMode: Int = UNKNOWN_CAPS_MODE
        private set

    val isInsideBridgeCall: Boolean
        get() = (bridgeCallDepth.get() ?: 0) > 0

    fun editorOf(ime: Any?): Any? =
        if (ime == null) null else runCatching { editorField.get(ime) }.getOrNull()

    fun update(ime: Any, capsMode: Int): Boolean {
        val editor = editorOf(ime) ?: return false
        val prev = bridgeCallDepth.get() ?: 0
        bridgeCallDepth.set(prev + 1)
        val ok = try {
            runCatching {
                updateAutoCapMethod.invoke(editor, capsMode)
                true
            }.getOrDefault(false)
        } finally {
            if (prev <= 0) bridgeCallDepth.remove() else bridgeCallDepth.set(prev)
        }
        if (ok) lastSyncedCapsMode = capsMode
        return ok
    }

    /**
     * Blocks a stale off-thread Delight5 `updateAutoCapState(nonZero)` from turning Shift back on
     * while GboardW owns the active text and has already synced capsMode to 0. Always allows 0 so
     * manual Shift-off (`LatinIme.onKeyboardStateChanged`) still clears `pdt.b`.
     */
    fun shouldSuppressExternal(capsMode: Int): Boolean =
        capsMode != 0 && lastSyncedCapsMode == 0

    fun onExternalUpdate(capsMode: Int) {
        lastSyncedCapsMode = capsMode
    }

    fun reset() {
        lastSyncedCapsMode = UNKNOWN_CAPS_MODE
    }

    companion object {
        private const val UNKNOWN_CAPS_MODE = -1

        fun from(access: Access): AutoCapBridge? = runCatching {
            val editorField = access.field("editor")
            val updateAutoCap = editorField.type.methods.singleOrNull {
                it.returnType == Void.TYPE &&
                    it.parameterCount == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            }?.apply { isAccessible = true } ?: return null
            AutoCapBridge(editorField, updateAutoCap)
        }.getOrNull()
    }
}
