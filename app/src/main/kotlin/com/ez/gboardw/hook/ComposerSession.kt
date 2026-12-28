package com.ez.gboardw.hook

import com.ez.gboardw.engine.CallbackHost
import com.ez.gboardw.engine.GuardedHost
import com.ez.gboardw.engine.WordComposer
import java.lang.reflect.Proxy

/** One active LatinIme field; all calls run on the host event thread. */
internal class ComposerSession(val ime: Any, val manager: Any, access: Access,
    val suggestionsAllowed: Boolean = true,
    val learningAllowed: Boolean = suggestionsAllowed,
    private val onStateChange: (() -> Unit)? = null,
    private val onWordCommitted: ((prevWord: String, word: String) -> Unit)? = null,
    private val onSpaceCommitted: (() -> Unit)? = null,
    private val onBoundaryReset: (() -> Unit)? = null,
    private val onSuggestionUndone: ((prevWord: String) -> Unit)? = null,
    private val onExternalContextChanged: (() -> Unit)? = null,
    private val onAutoCapSync: ((before: String, caret: Int) -> Unit)? = null,
    private val hostFactory: (CallbackHost) -> WordComposer.Host) {
    private val activeField = access.field("active")
    private val callbackField = access.field("callback")
    private val eventKindField = access.field("eventKind")
    private val pressValue = access.field("press").get(null)
    private val actionsField = access.field("actions")
    private val modifiersField = access.field("modifiers")
    private val codeField = access.field("code")
    private val payloadField = access.field("payload")
    private val physicalMethod = access.method("physical")
    private val selectMethod = access.method("select")
    private val retireMethod = access.method("retire")
    private val beginMethod = access.method("begin")
    private val ownChangeMethod = access.method("ownChange")
    private val composerAcceptMethod = access.method("composerAccept")
    private val composerDispatchMethod = access.method("composerDispatch")
    private val composerPendingMethod = access.method("composerPending")
    private val composerOverrideMethod = access.method("composerOverride")
    private val composerResetMethod = access.method("composerReset")
    private val composerContextMethod = access.method("composerContext")

    private var composer: WordComposer? = null
    private var host: WordComposer.Host? = null
    val preeditActive get() = composer?.hasPending() == true
    val historyRetained get() = composer?.hasHistory() == true
    val currentWord get() = composer?.activeWord() ?: ""
    fun cursorWord(): String {
        val active = currentWord
        if (active.isNotEmpty()) return active
        if (isCaretMidWord) return ""
        return extractCursorWord((host as? GuardedHost)?.lastBefore() ?: "")
    }
    val isMidWord get() = composer?.isMidWord() == true
    val isCaretMidWord get() = isMidWord || (host as? GuardedHost)?.afterStartsWithWordChar() == true
    val isLiteralMode get() = composer?.isLiteralMode() == true
    val editorStatus get() = (host as? GuardedHost)?.status() ?: "idle"
    val reads get() = (host as? GuardedHost)?.reads() ?: 0
    val writes get() = (host as? GuardedHost)?.writes() ?: 0
    val begins get() = (host as? GuardedHost)?.begins() ?: 0
    val adoptions get() = (host as? GuardedHost)?.adoptions() ?: 0
    val readNanos get() = (host as? GuardedHost)?.readNanos() ?: 0L
    val lastReadConnection get() = (host as? GuardedHost)?.lastReadConnection()
    val lastReadCaret get() = (host as? GuardedHost)?.lastReadCaret() ?: -1
    fun lastBefore(): String = (host as? GuardedHost)?.lastBefore() ?: ""
    fun lastAfter(): String = (host as? GuardedHost)?.lastAfter() ?: ""
    fun previousWord(): String = extractPreviousWord((host as? GuardedHost)?.lastBefore() ?: "", cursorWord())
    private val callback = callbackField.get(manager)
    private val composerType = activeField.type
    private var depth = 0
    /** Terminal: once finished/abandoned/failed, stale host calls must never create a composer. */
    @Volatile private var closed = false
    @Volatile var failureReason = ""; private set
    @Volatile var executions = 0; private set
    @Volatile var selects = 0; private set
    @Volatile var retires = 0; private set
    @Volatile var externalClears = 0; private set
    @Volatile var dispatchNanos = 0L; private set
    @Volatile var maxDispatchNanos = 0L; private set

    private data class UndoRecord(
        val originalWord: String,
        val insertedText: String,
        val prevWordBeforeTap: String,
    )

    private var undoRecord: UndoRecord? = null
    private var lastEvent: Any? = null
    private var lastIsPress = false
    private var lastDecision = Decision.NON_INSERTING
    private var lastKey: Char? = null
    private var lastInterestEvent: Any? = null
    private var lastInterestResult = false
    private var lastConsumedEvent: Any? = null

    fun wasEventConsumed(event: Any?): Boolean = event != null && lastConsumedEvent === event

    val proxy: Any = Proxy.newProxyInstance(composerType.classLoader, arrayOf(composerType)) { receiver, method, args ->
        try { when {
            method.declaringClass == Any::class.java -> when (method.name) {
                "equals" -> receiver === args?.get(0)
                "hashCode" -> System.identityHashCode(receiver)
                else -> "PrivateVietnameseComposer"
            }
            method == composerAcceptMethod -> interested(args!![0])
            method == composerDispatchMethod -> dispatch(args!![0])
            method == composerPendingMethod -> composer?.hasPending() == true
            method == composerOverrideMethod -> false
            method == composerResetMethod -> {
                clearInterestCache()
                if (depth == 0) guarded { composer?.preserveWord() }
                onStateChange?.invoke()
                null
            }
            method == composerContextMethod -> {
                if (depth == 0 && ownChangeMethod.invoke(null, args!![0]) != true) {
                    clearInterestCache()
                    undoRecord = null
                    externalClears++
                    composer?.externalContextChanged()
                    if (activeField.get(manager) === receiver) {
                        guarded { retire(receiver) }
                    }
                    if (onExternalContextChanged != null) {
                        onExternalContextChanged.invoke()
                    } else {
                        onStateChange?.invoke()
                    }
                }
                null
            }
            else -> error("Unqualified composer method")
        } } catch (error: Throwable) {
            fail(error)
            if (method.returnType == Boolean::class.javaPrimitiveType) false else null
        }
    }

    fun isPress(event: Any): Boolean {
        classify(event)
        return lastIsPress
    }
    fun isNonInsertingControlPress(event: Any): Boolean {
        classify(event)
        return lastIsPress && lastDecision == Decision.NON_INSERTING
    }
    fun isBackspacePress(event: Any): Boolean {
        classify(event)
        return lastIsPress && lastKey == '\b'
    }
    fun refreshBeforeFromEditor() {
        if (closed) return
        if (host == null) {
            host = hostFactory(CallbackHost(callback, beginMethod))
        }
        (host as? GuardedHost)?.peekBefore()
    }
    fun isOurs(): Boolean = activeField.get(manager) === proxy
    fun maySelect(): Boolean = activeField.get(manager) == null

    /**
     * What one host key event means for this module. Classified once per event
     * object and reused across early handle, accept, and dispatch hooks.
     */
    private enum class Decision { INSERTING, SEPARATOR, NON_INSERTING, HOST_INSERTION, BOUNDARY }
    private fun isInsert(decision: Decision): Boolean =
        decision == Decision.INSERTING || decision == Decision.SEPARATOR

    private fun classify(event: Any): Decision {
        if (lastEvent === event) return lastDecision
        val kind = eventKindField.get(event)
        val press = kind === pressValue
        val key: Char?
        val decision: Decision
        if (!press) {
            key = null
            decision = if ((kind as? Enum<*>)?.name == "SLIDE_DOWN" && physicalMethod.invoke(event) != true)
                Decision.HOST_INSERTION else Decision.NON_INSERTING
        } else {
            val actions = actionsField.get(event) as? Array<*>
            if (actions == null || actions.size != 1) {
                key = null
                decision = Decision.BOUNDARY
            } else {
                val action = actions[0]
                if (action == null) {
                    key = null
                    decision = Decision.BOUNDARY
                } else {
                    val code = codeField.getInt(action)
                    val payload = payloadField.get(action)
                    key = InputPolicy.key(physicalMethod.invoke(event) == true,
                        modifiersField.getInt(event), code, payload)
                    decision = when {
                        key != null -> if (key == '\b' || WordComposer.isWordKey(key)) Decision.INSERTING else Decision.SEPARATOR
                        InputPolicy.isNonInsertingControl(code) -> Decision.NON_INSERTING
                        else -> Decision.BOUNDARY
                    }
                }
            }
        }
        lastEvent = event
        lastIsPress = press
        lastKey = key
        lastDecision = decision
        return decision
    }

    private fun clearInterestCache() { lastInterestEvent = null }

    fun beforeHostHandle(event: Any): Boolean {
        lastConsumedEvent = null
        if (closed || depth != 0 || composer?.hasHistory() != true || !(isOurs() || maySelect())) return false
        return when (classify(event)) {
            // Swipe-down alternates go through Gboard's decoder, which can replace preedit.
            Decision.HOST_INSERTION -> guarded {
                clearInterestCache()
                undoRecord = null
                onBoundaryReset?.invoke()
                val failed = composer!!.handoffInsertion() == WordComposer.Result.FAILED
                if (isOurs()) retire(proxy)
                onStateChange?.invoke()
                if (failed) lastConsumedEvent = event
                failed
            }
            // LatinIme handles unsupported actions before it reaches its composer manager.
            Decision.BOUNDARY -> guarded {
                clearInterestCache()
                undoRecord = null
                onBoundaryReset?.invoke()
                val failed = composer!!.finishWord() == WordComposer.Result.FAILED
                if (isOurs()) retire(proxy)
                onStateChange?.invoke()
                if (failed) lastConsumedEvent = event
                failed
            }
            // Commit separators before LatinIme can replace the active composing region.
            Decision.SEPARATOR -> dispatch(event)
            // Word keys and Backspace belong to the composer dispatch; phases and
            // modifier controls insert nothing and must not finalize the word.
            else -> false
        }
    }

    /**
     * Writes a separator after a word that LatinIme(en) typed: text from before a toggle, a long-press
     * accent, or a glide. LatinIme keeps the touch history of such words, so it would autocorrect them on
     * this key even after finishComposingText and resetInputContext. Returns true when the key is consumed.
     */
    fun commitSeparatorAfterHostWord(event: Any): Boolean {
        if (closed || depth != 0 || !(isOurs() || maySelect())) return false
        classify(event)
        val key = lastKey
        val text = when {
            key != null -> key.toString().takeIf { key != '\b' && !WordComposer.isWordKey(key) }
            (eventKindField.get(event) as? Enum<*>)?.name in PHASE_KINDS -> null
            else -> (actionsField.get(event) as? Array<*>)?.singleOrNull()?.let {
                InputPolicy.separatorText(modifiersField.getInt(event), codeField.getInt(it), payloadField.get(it))
            }
        } ?: return false
        return guarded {
            clearInterestCache()
            ensureComposer()
            val activeComposer = composer!!
            val result = activeComposer.commitAfterHostWord(text)
            if (result == WordComposer.Result.REJECTED) return@guarded false
            lastConsumedEvent = event
            undoRecord = null
            onBoundaryReset?.invoke()
            if (result == WordComposer.Result.APPLIED) {
                executions++
                try {
                    if (maySelect()) select()
                } catch (error: Throwable) {
                    runCatching { activeComposer.close() }
                    fail(error)
                }
                syncAutoCap()
            }
            onStateChange?.invoke()
            true
        }
    }

    /** True for Enter right after a word the Telex composer does not own. */
    fun isEnterAfterHostWord(event: Any): Boolean {
        if (closed || depth != 0 || !(isOurs() || maySelect()) || !isPress(event)) return false
        val action = (actionsField.get(event) as? Array<*>)?.singleOrNull() ?: return false
        if (codeField.getInt(action) !in ENTER_CODES || InputPolicy.isShortcut(modifiersField.getInt(event))) return false
        ensureComposer()
        return composer!!.isAfterHostWord()
    }

    fun overrideAccept(event: Any): Boolean? {
        val decision = classify(event)
        return when {
            isInsert(decision) && (isOurs() || maySelect()) && interested(event) -> true
            isOurs() && !lastIsPress -> false
            else -> null
        }
    }

    fun beforeDispatch(event: Any): Boolean? {
        classify(event)
        if (isOurs() && !lastIsPress) return false
        if (maySelect() && interested(event)) {
            // Match the stock manager: the begin callback resets the manager, so
            // process the first event before selecting this composer.
            return dispatch(event)
        }
        return null
    }

    fun interested(event: Any): Boolean {
        if (closed || depth != 0) return false
        classify(event)
        if (!lastIsPress) return false
        if (lastInterestEvent === event) return lastInterestResult
        val key = lastKey
        if (key != null && (isOurs() || maySelect())) ensureComposer()
        val guardedHost = host as? GuardedHost
        var result = false
        guardedHost?.beginEvent(event)
        try {
            result = composer?.hasHistory() == true || key != null &&
                (composer?.wantsKey(key) ?: (key in 'a'..'z' || key in 'A'..'Z'))
        } finally {
            guardedHost?.endEvent(result)
        }
        lastInterestEvent = event
        lastInterestResult = result
        return result
    }

    private fun select() {
        guarded {
            selectMethod.invoke(manager, proxy)
            selects++
        }
    }

    private fun retire(target: Any) {
        retireMethod.invoke(manager, target)
        retires++
    }

    private fun dispatch(event: Any): Boolean = guarded {
        clearInterestCache()
        lastConsumedEvent = null
        if (closed) return@guarded false
        val decision = classify(event)
        if (!lastIsPress) return@guarded false
        val startNs = System.nanoTime()
        try {
            when (decision) {
                Decision.INSERTING, Decision.SEPARATOR -> {
                    val key = lastKey ?: return@guarded false
                    ensureComposer()
                    val activeComposer = composer!!
                    val pendingUndo = undoRecord
                    undoRecord = null
                    if (key == '\b' && pendingUndo != null &&
                        activeComposer.undoSuggestion(pendingUndo.insertedText, pendingUndo.originalWord)) {
                        lastConsumedEvent = event
                        executions++
                        val hasHistory = activeComposer.hasHistory()
                        try {
                            if (hasHistory && maySelect()) select()
                            else if (!hasHistory && isOurs()) retire(proxy)
                        } catch (error: Throwable) {
                            runCatching { activeComposer.close() }
                            fail(error)
                        }
                        onSuggestionUndone?.invoke(pendingUndo.prevWordBeforeTap)
                        syncAutoCap()
                        onStateChange?.invoke()
                        return@guarded true
                    }
                    val wordBefore = if (decision == Decision.SEPARATOR) activeComposer.activeWord() else ""
                    val prevBefore = if (wordBefore.isNotEmpty()) previousWord() else ""
                    val guardedHost = host as? GuardedHost
                    guardedHost?.beginEvent(event)
                    val handled = try {
                        activeComposer.type(key)
                    } finally {
                        guardedHost?.endEvent(false)
                    }
                    val hasHistory = activeComposer.hasHistory()
                    if (handled) {
                        lastConsumedEvent = event
                        executions++
                        val committedSpace = decision == Decision.SEPARATOR && key == ' ' && wordBefore.isNotEmpty()
                        if (committedSpace) {
                            val committedWord = previousWord()
                            if (committedWord.isNotEmpty()) {
                                onWordCommitted?.invoke(prevBefore, committedWord)
                            }
                        } else if (decision == Decision.SEPARATOR && key != ' ') {
                            onBoundaryReset?.invoke()
                        }
                        try {
                            if (hasHistory && maySelect()) select()
                            else if (!hasHistory && isOurs()) retire(proxy)
                        } catch (error: Throwable) {
                            runCatching { activeComposer.close() }
                            fail(error)
                        }
                        syncAutoCap()
                        if (committedSpace && onSpaceCommitted != null) {
                            onSpaceCommitted.invoke()
                        } else {
                            onStateChange?.invoke()
                        }
                    } else if (!hasHistory && isOurs()) {
                        runCatching { retire(proxy) }
                        onStateChange?.invoke()
                    }
                    handled
                }
                // A press action we do not type ends the word. FAILED may have left a
                // partial write, so the action is consumed instead of reaching stock.
                Decision.BOUNDARY -> {
                    onBoundaryReset?.invoke()
                    val failed = composer?.finishWord() == WordComposer.Result.FAILED
                    if (failed) lastConsumedEvent = event
                    onStateChange?.invoke()
                    failed
                }
                else -> false
            }
        } finally {
            val elapsed = System.nanoTime() - startNs
            dispatchNanos += elapsed
            if (elapsed > maxDispatchNanos) maxDispatchNanos = elapsed
        }
    }

    private fun ensureComposer() {
        if (closed || composer != null) return
        val existing = host ?: hostFactory(CallbackHost(callback, beginMethod)).also { host = it }
        composer = WordComposer(existing)
    }

    fun acceptSuggestion(
        replacement: String,
        appendSpace: Boolean,
        expectedWord: String? = null,
        expectedConnection: Any? = null,
        expectedCaret: Int = -1,
        expectedBefore: String? = null,
        expectedAfter: String? = null,
    ): Boolean = guarded {
        if (closed) return@guarded false
        clearInterestCache()
        ensureComposer()
        val activeComposer = composer ?: return@guarded false
        val applied = activeComposer.acceptSuggestion(
            expectedWord,
            expectedConnection,
            expectedCaret,
            expectedBefore,
            expectedAfter,
            replacement,
            appendSpace,
        )
        if (applied) {
            // Manual candidate taps are intentional choices: Backspace must delete the trailing
            // space and let the user edit the chosen word rather than reverting to the prior typo.
            undoRecord = null
            executions++
            val hasHistory = activeComposer.hasHistory()
            try {
                if (hasHistory && maySelect()) select()
                else if (!hasHistory && isOurs()) retire(proxy)
            } catch (error: Throwable) {
                runCatching { activeComposer.close() }
                fail(error)
            }
            syncAutoCap()
        }
        applied
    }

    fun beforeExternalPaste() {
        if (closed) return
        clearInterestCache()
        undoRecord = null
        guarded {
            composer?.finishWord()
            if (isOurs()) runCatching { retire(proxy) }
        }
        onStateChange?.invoke()
    }

    /**
     * Explicit live VI -> EN language switch: runs guarded finishWord() so an uninterrupted fresh
     * invalid word (e.g. "saè" -> "safe") restores cleanly while imported/edited words stay intact.
     */
    fun finishForLanguageSwitch() {
        closed = true
        clearInterestCache()
        undoRecord = null
        guarded {
            if (isOurs() || maySelect()) {
                composer?.finishWord()
                composer?.close()
            } else {
                composer?.abandon()
            }
            if (isOurs()) retire(proxy)
        }
        onStateChange?.invoke()
    }

    fun finish() {
        closed = true
        clearInterestCache()
        undoRecord = null
        guarded {
            if (isOurs() || maySelect()) composer?.close() else composer?.abandon()
            // Stock deactivation must not process the same composing state through our proxy again.
            if (isOurs()) retire(proxy)
        }
        onStateChange?.invoke()
    }

    fun abandon() {
        closed = true
        clearInterestCache()
        undoRecord = null
        try { composer?.abandon() }
        finally { if (isOurs()) activeField.set(manager, null) }
        onStateChange?.invoke()
    }

    companion object {
        /** KEYCODE_ENTER and KEYCODE_NUMPAD_ENTER. */
        private val ENTER_CODES = setOf(66, 160)
        /** Touch phases that never insert text themselves. */
        private val PHASE_KINDS = setOf("DOWN", "UP", "ON_FOCUS")

        private fun isWordBoundaryToken(text: String, end: Int): Boolean {
            var tokenStart = end
            while (tokenStart > 0) {
                val cp = text.codePointBefore(tokenStart)
                if (Character.isWhitespace(cp)) break
                tokenStart -= Character.charCount(cp)
            }
            val token = text.substring(tokenStart, end)
            return !WordComposer.isLiteralToken(token)
        }

        private fun isAttachedToLiteralOrDigit(text: String, wordStart: Int): Boolean {
            if (wordStart <= 0) return false
            val prevCp = text.codePointBefore(wordStart)
            return Character.isDigit(prevCp) || prevCp == '_'.code || prevCp == '@'.code ||
                prevCp == '/'.code || prevCp == ':'.code || prevCp == '.'.code
        }

        internal fun extractCursorWord(beforeText: String): String {
            if (beforeText.isEmpty()) return ""
            if (!isWordBoundaryToken(beforeText, beforeText.length)) return ""
            var start = beforeText.length
            while (start > 0) {
                val cp = beforeText.codePointBefore(start)
                if (!Character.isLetter(cp) && Character.getType(cp) != Character.NON_SPACING_MARK.toInt()
                    && Character.getType(cp) != Character.COMBINING_SPACING_MARK.toInt()) break
                start -= Character.charCount(cp)
            }
            if (start >= beforeText.length || isAttachedToLiteralOrDigit(beforeText, start)) return ""
            return beforeText.substring(start)
        }

        internal fun extractPreviousWord(beforeText: String, activeWord: String): String {
            if (beforeText.isEmpty()) return ""
            var end = beforeText.length
            if (activeWord.isNotEmpty() && beforeText.endsWith(activeWord)) {
                end -= activeWord.length
            }
            // Only predict across spaces; sentence punctuation or empty prefix yields no previous word.
            var sawSpace = false
            while (end > 0 && beforeText[end - 1] == ' ') {
                sawSpace = true
                end--
            }
            if (!sawSpace || end == 0) return ""
            if (!isWordBoundaryToken(beforeText, end)) return ""
            var start = end
            while (start > 0) {
                val cp = beforeText.codePointBefore(start)
                if (!Character.isLetter(cp) && Character.getType(cp) != Character.NON_SPACING_MARK.toInt()
                    && Character.getType(cp) != Character.COMBINING_SPACING_MARK.toInt()) break
                start -= Character.charCount(cp)
            }
            if (start >= end || isAttachedToLiteralOrDigit(beforeText, start)) return ""
            return beforeText.substring(start, end)
        }
    }

    private fun syncAutoCap() {
        val sink = onAutoCapSync ?: return
        if (lastReadCaret < 0) refreshBeforeFromEditor()
        sink(lastBefore(), lastReadCaret)
    }

    private fun fail(error: Throwable) {
        failureReason = error.javaClass.simpleName
        runCatching { abandon() }
    }

    private inline fun <T> guarded(block: () -> T): T {
        depth++
        try { return block() } finally { depth-- }
    }
}
