package com.ez.gboardw.hook

import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.IdentityHashMap

/**
 * Bridges Vietnamese mid-word suggestions directly into Gboard's own native candidate strip
 * (IImeDelegate.textCandidatesUpdated + appendTextCandidates + LatinIme.requestCandidates /
 * selectTextCandidate), hands post-Space next-word prediction back to Gboard's Delight5
 * engine (LatinIme.resetInputContext + asyncFetchSuggestions), and injects an extra native
 * clipboard easy-paste pill (renderStyle = CHIP) into any active suggestion strip.
 *
 * All host handles are discovered via reflection off HostProfile's existing editor & LatinIme
 * handles (zero new DexKit queries).
 */
internal class NativeCandidateBridge internal constructor(
    private val editorField: Field,
    val textCandidatesUpdated: Method,
    val appendTextCandidates: Method,
    val requestCandidatesMethod: Method,
    val selectCandidateMethods: List<Method>,
    private val resetInputContextMethod: Method?,
    private val emptyExternalEdits: Any?,
    private val asyncFetchSuggestionsMethod: Method?,
    private val builderCtor: Constructor<*>,
    private val builderBuild: Method,
    private val textField: Field,
    private val rankField: Field?,
    private val positionField: Field?,
    private val typeField: Field?,
    private val recommendationType: Any?,
    private val predictionType: Any?,
    private val renderStyleField: Field? = null,
    private val uiDataField: Field? = null,
    private val contentDescField: Field? = null,
    private val candidatePositionField: Field? = null,
    private val candidateRankField: Field? = null,
    private val candidateTextField: Field? = null,
    private val candidateRenderStyleField: Field? = null,
) {
    internal data class BoundCandidate(
        val item: SuggestionItem,
        val sourceWord: String,
        val connection: Any?,
        val caretOffset: Int,
        val beforeContext: String = "",
        val afterContext: String = "",
        val generation: Long = 0L,
    )

    private val stateLock = Any()
    private var publishGen: Long = 0L
    private var pendingIme: Any? = null
    private var pendingItems: List<SuggestionItem> = emptyList()
    private var pendingSourceWord: String = ""
    private var pendingConnection: Any? = null
    private var pendingCaretOffset: Int = -1
    private var pendingBeforeContext: String = ""
    private var pendingAfterContext: String = ""
    private var lastPublishedTexts: List<String> = emptyList()
    private var lastPublishedClipLabel: String? = null
    private var lastPublishedClip: ActiveClipInfo? = null
    private val activeByCandidate = IdentityHashMap<Any, BoundCandidate>()
    private val pasteLock = Any()
    private val activePasteRing = ArrayDeque<Pair<Any, ActiveClipInfo>>(PASTE_RING_CAPACITY)
    private val syntheticPasteBarrier = ArrayDeque<Any>(PASTE_BARRIER_CAPACITY)
    private val bridgeCallDepth = ThreadLocal<Int>()

    @Volatile var isOwningStrip: Boolean = false
        private set
    val isInsideBridgeCall: Boolean
        get() = (bridgeCallDepth.get() ?: 0) > 0
    private var stripShown: Boolean = false

    val publishedCount: Int get() = synchronized(stateLock) { pendingItems.size }
    internal val currentPublishGen: Long get() = synchronized(stateLock) { publishGen }
    val hostNextWordHooked: Boolean
        get() = resetInputContextMethod != null && emptyExternalEdits != null && asyncFetchSuggestionsMethod != null
    val pasteChipStyleHooked: Boolean
        get() = renderStyleField != null && uiDataField != null

    fun editorOf(ime: Any?): Any? = if (ime == null) null else runCatching { editorField.get(ime) }.getOrNull()

    /**
     * Lightweight (<1us) synchronous ownership claim called during keystroke dispatch and before
     * stock Backspace so off-main Delight5 callbacks cannot leak while the deferred strip update
     * is queued for the next frame. Keeps any currently pending items for the same IME intact so
     * the strip never flashes blank between keystrokes.
     */
    fun claimStripForWord(ime: Any) {
        synchronized(stateLock) {
            if (!isOwningStrip || pendingIme !== ime) {
                publishGen++
            }
            if (pendingIme !== ime) {
                pendingIme = ime
                pendingItems = emptyList()
                pendingSourceWord = ""
                pendingConnection = null
                pendingCaretOffset = -1
                pendingBeforeContext = ""
                pendingAfterContext = ""
                lastPublishedTexts = emptyList()
                lastPublishedClipLabel = null
                lastPublishedClip = null
                activeByCandidate.clear()
            }
            isOwningStrip = true
        }
    }

    /**
     * Takes ownership of Gboard's native candidate strip for an active Vietnamese word,
     * tagging published candidates with the exact source word and caret context.
     * Deduplicates identical candidate lists for the same caret & clipboard state and releases
     * ownership cleanly if the reflected host update throws.
     */
    fun publishWord(
        ime: Any,
        items: List<SuggestionItem>,
        sourceWord: String = "",
        connection: Any? = null,
        caretOffset: Int = -1,
        activeClipLabel: String? = null,
        beforeContext: String = "",
        afterContext: String = "",
        activeClip: ActiveClipInfo? = null,
    ) {
        val editor = editorOf(ime) ?: run {
            resetOwnershipState()
            return
        }
        val effectiveClipLabel = activeClipLabel ?: activeClip?.chipLabel
        // An unknown word has no suggestions, but an active clip still needs its paste pill.
        if (items.isEmpty() && effectiveClipLabel == null) {
            val (shouldClear, gen) = synchronized(stateLock) {
                val clearNeeded = stripShown || isOwningStrip
                val nextGen = ++publishGen
                pendingIme = ime
                pendingItems = emptyList()
                pendingSourceWord = sourceWord
                pendingConnection = connection
                pendingCaretOffset = caretOffset
                pendingBeforeContext = beforeContext
                pendingAfterContext = afterContext
                lastPublishedTexts = emptyList()
                lastPublishedClipLabel = null
                lastPublishedClip = null
                activeByCandidate.clear()
                isOwningStrip = true
                clearNeeded to nextGen
            }
            clearPasteCandidates()
            if (shouldClear) {
                val ok = invokeBridge { textCandidatesUpdated.invoke(editor, false) }
                synchronized(stateLock) {
                    if (publishGen == gen) {
                        if (ok) stripShown = false else resetOwnershipStateLocked()
                    }
                }
            }
            return
        }
        val immutableItems = items.toList()
        val texts = immutableItems.map { it.text }
        val gen: Long = synchronized(stateLock) {
            if (isOwningStrip && stripShown && ime === pendingIme && texts == lastPublishedTexts &&
                effectiveClipLabel == lastPublishedClipLabel && activeClip == lastPublishedClip &&
                sourceWord == pendingSourceWord && connection === pendingConnection &&
                caretOffset == pendingCaretOffset && beforeContext == pendingBeforeContext &&
                afterContext == pendingAfterContext) {
                -1L
            } else {
                val nextGen = ++publishGen
                pendingIme = ime
                pendingItems = immutableItems
                pendingSourceWord = sourceWord
                pendingConnection = connection
                pendingCaretOffset = caretOffset
                pendingBeforeContext = beforeContext
                pendingAfterContext = afterContext
                activeByCandidate.clear()
                isOwningStrip = true
                nextGen
            }
        }
        if (gen < 0L) return
        val ok = invokeBridge { textCandidatesUpdated.invoke(editor, true) }
        synchronized(stateLock) {
            if (publishGen == gen) {
                if (ok) {
                    lastPublishedTexts = texts
                    lastPublishedClipLabel = effectiveClipLabel
                    lastPublishedClip = activeClip
                    stripShown = true
                } else {
                    resetOwnershipStateLocked()
                }
            }
        }
    }

    /** Resets Gboard's native Delight5 input context without forcing next-word suggestions. */
    fun resetHostInputContext(ime: Any) {
        val reset = resetInputContextMethod
        val edits = emptyExternalEdits
        if (reset != null && edits != null) {
            runCatching { reset.invoke(ime, true, edits, 6) }
        }
    }

    /**
     * Releases strip ownership back to Gboard and triggers Delight5's native Vietnamese
     * next-word prediction (resetInputContext + asyncFetchSuggestions) after a completed word.
     */
    fun handOffToHostNextWord(ime: Any) {
        resetOwnershipState()
        val reset = resetInputContextMethod
        val edits = emptyExternalEdits
        val fetch = asyncFetchSuggestionsMethod
        if (reset != null && edits != null && fetch != null) {
            runCatching {
                reset.invoke(ime, true, edits, 6)
                fetch.invoke(ime, true, 0L, false)
            }
        } else {
            val editor = editorOf(ime) ?: return
            invokeBridge { textCandidatesUpdated.invoke(editor, false) }
        }
    }

    /**
     * Releases strip ownership in memory without synchronous host IPC (used on the sub-500us
     * VI -> EN toggle tap frame when handOffToHostNextWord / clearForce is deferred to next tick).
     * Returns true if the strip had been shown or owned.
     */
    fun releaseOwnershipWithoutHostCall(): Boolean {
        val wasShown = synchronized(stateLock) {
            if (!stripShown && !isOwningStrip) return false
            resetOwnershipStateLocked()
            true
        }
        clearPasteCandidates()
        return wasShown
    }

    /** Forces a host strip clear (`textCandidatesUpdated(false)`) unconditionally. */
    fun clearForce(ime: Any?) {
        val target = ime ?: synchronized(stateLock) { pendingIme }
        resetOwnershipState()
        clearPasteCandidates()
        if (target != null) {
            val editor = editorOf(target)
            if (editor != null) {
                invokeBridge { textCandidatesUpdated.invoke(editor, false) }
            }
        }
    }

    /**
     * Releases strip ownership without forcing next-word prediction (e.g., when switching
     * languages, deactivating, external caret moves, or clearing an empty field).
     */
    fun clear(ime: Any?) {
        val target = synchronized(stateLock) {
            if (!stripShown && !isOwningStrip) return
            val t = ime ?: pendingIme
            resetOwnershipStateLocked()
            t
        }
        clearPasteCandidates()
        if (target != null) {
            val editor = editorOf(target)
            if (editor != null) {
                invokeBridge { textCandidatesUpdated.invoke(editor, false) }
            }
        }
    }

    /**
     * Releases strip ownership only if [ime] currently owns it, preventing a non-active IME's
     * deactivation from wiping another active IME's suggestion strip or bindings.
     */
    fun clearIfOwnedBy(ime: Any?): Boolean {
        if (ime == null) return false
        val wasShown = synchronized(stateLock) {
            if (pendingIme !== ime || !(stripShown || isOwningStrip)) return false
            resetOwnershipStateLocked()
            true
        }
        clearPasteCandidates()
        if (wasShown) {
            val editor = editorOf(ime)
            if (editor != null) {
                invokeBridge { textCandidatesUpdated.invoke(editor, false) }
            }
        }
        return true
    }

    /**
     * Called from hooked LatinIme.requestCandidates(maxCount, ...).
     * Returns true when we own the strip (caller suppresses stock Delight5 candidate fetch).
     * When [activeClip] is present, keeps top Vietnamese suggestions and reserves the rightmost
     * visible slot for the easy-paste pill.
     */
    fun handleRequestCandidates(
        ime: Any,
        maxCount: Int,
        activeClip: ActiveClipInfo? = null,
        visibleSlots: Int = DEFAULT_VISIBLE_SLOTS,
    ): Boolean {
        val snapshot = synchronized(stateLock) {
            if (!isOwningStrip || ime !== pendingIme) return false
            PendingSnapshot(
                gen = publishGen,
                items = pendingItems,
                sourceWord = pendingSourceWord,
                connection = pendingConnection,
                caretOffset = pendingCaretOffset,
                beforeContext = pendingBeforeContext,
                afterContext = pendingAfterContext,
            )
        }
        val editor = editorOf(ime) ?: return false
        val items = snapshot.items
        if (items.isEmpty() && activeClip == null) {
            val stillCurrent = synchronized(stateLock) {
                if (publishGen != snapshot.gen || !isOwningStrip || pendingIme !== ime) {
                    return isOwningStrip && pendingIme === ime
                }
                activeByCandidate.clear()
                true
            }
            if (!stillCurrent) return false
            return invokeBridge { appendTextCandidates.invoke(editor, emptyList<Any>(), null, false) }
        }
        val limit = if (activeClip != null) {
            val slots = visibleSlots.coerceAtLeast(2)
            val effectiveMax = if (maxCount > 0) minOf(maxCount, slots) else slots
            minOf(items.size, maxOf(1, effectiveMax - 1))
        } else {
            if (maxCount > 0) minOf(maxCount, items.size) else items.size
        }
        val built = ArrayList<Any>(limit + if (activeClip != null) 1 else 0)
        val builtBindings = ArrayList<Pair<Any, BoundCandidate>>(limit)
        for (i in 0 until limit) {
            val item = items[i]
            val candidate = buildCandidate(item, i) ?: continue
            built.add(candidate)
            builtBindings.add(
                candidate to BoundCandidate(
                    item = item,
                    sourceWord = snapshot.sourceWord,
                    connection = snapshot.connection,
                    caretOffset = snapshot.caretOffset,
                    beforeContext = snapshot.beforeContext,
                    afterContext = snapshot.afterContext,
                    generation = snapshot.gen,
                )
            )
        }
        val pasteCand = if (activeClip != null) {
            val pastePos = built.size
            buildPasteCandidate(activeClip, rank = pastePos, position = pastePos)?.also { built.add(it) }
        } else null
        if (built.isEmpty() && items.isNotEmpty()) return false
        val immutableBatch = java.util.Collections.unmodifiableList(built)
        // Monotonic publishGen guard: if a newer publishWord/clear arrived while building this batch,
        // discard it cleanly so stale candidates NEVER overwrite newer activeByCandidate bindings.
        synchronized(stateLock) {
            if (publishGen != snapshot.gen || !isOwningStrip || pendingIme !== ime) {
                return isOwningStrip && pendingIme === ime
            }
            activeByCandidate.clear()
            for ((cand, bound) in builtBindings) {
                activeByCandidate[cand] = bound
            }
        }
        if (pasteCand != null && activeClip != null) {
            recordPasteCandidate(pasteCand, activeClip)
        }
        return invokeBridge {
            // Pass highlighted=null so Gboard never auto-commits on Space (zero-autocorrect preserved).
            appendTextCandidates.invoke(editor, immutableBatch, null, false)
        }
    }

    private class PendingSnapshot(
        val gen: Long,
        val items: List<SuggestionItem>,
        val sourceWord: String,
        val connection: Any?,
        val caretOffset: Int,
        val beforeContext: String,
        val afterContext: String,
    )

    /**
     * Augments a host-provided candidate batch (Delight5 Vietnamese next-word, or English/other
     * language mid-word & next-word) with an extra easy-paste pill in the rightmost visible slot.
     *
     * Returns null when the batch is empty or an overflow batch (min position > 0), leaving the
     * host call untouched.
     */
    fun injectPasteCandidate(
        list: List<*>,
        highlighted: Any?,
        clip: ActiveClipInfo,
        visibleSlots: Int = DEFAULT_VISIBLE_SLOTS,
    ): List<Any>? {
        val items = list.filterNotNull()
        if (items.isEmpty()) return null
        val positions = IntArray(items.size) { idx -> positionOf(items[idx], idx) }
        var minPos = positions[0]
        var maxPos = positions[0]
        for (i in 1 until positions.size) {
            if (positions[i] < minPos) minPos = positions[i]
            if (positions[i] > maxPos) maxPos = positions[i]
        }
        // Only inject into the primary visible header strip batch (starting at position 0).
        if (minPos > 0) return null

        val slots = visibleSlots.coerceAtLeast(2)
        if (items.size < slots) {
            val pastePos = maxPos + 1
            val pasteCand = buildPasteCandidate(clip, rank = items.size, position = pastePos) ?: return null
            recordPasteCandidate(pasteCand, clip)
            return ArrayList<Any>(items.size + 1).apply {
                addAll(items)
                add(pasteCand)
            }
        }

        // Visible window: candidates whose position fits in [0, slots).
        var targetIdx = -1
        var targetIsHighlighted = true
        var targetPos = Int.MIN_VALUE
        for (i in items.indices) {
            val pos = positions[i]
            if (pos >= slots) continue
            val isHl = items[i] === highlighted
            val better = targetIdx < 0 ||
                (targetIsHighlighted && !isHl) ||
                (targetIsHighlighted == isHl && pos >= targetPos)
            if (better) {
                targetIdx = i
                targetIsHighlighted = isHl
                targetPos = pos
            }
        }
        if (targetIdx < 0) {
            targetIdx = minOf(slots - 1, items.size - 1)
            targetPos = positions[targetIdx]
        }
        val targetRank = rankOf(items[targetIdx], targetPos)
        val pasteCand = buildPasteCandidate(clip, rank = targetRank, position = targetPos) ?: return null
        recordPasteCandidate(pasteCand, clip)
        return ArrayList<Any>(items).apply { set(targetIdx, pasteCand) }
    }

    fun lookupSelection(candidate: Any?): BoundCandidate? {
        if (candidate == null) return null
        return synchronized(stateLock) { activeByCandidate[candidate] }
    }

    fun lookupPasteSelection(candidate: Any?): ActiveClipInfo? {
        if (candidate == null) return null
        synchronized(pasteLock) {
            for (i in activePasteRing.size - 1 downTo 0) {
                val entry = activePasteRing[i]
                if (entry.first === candidate) return entry.second
            }
            return null
        }
    }

    /**
     * Fallback barrier: true if [candidate] is ANY synthetic paste chip we ever built recently
     * (even after [clearPasteCandidates]) or bears our synthetic chip style + clipboard icon,
     * so racing taps can NEVER fall through to stock selectTextCandidate committing "📋 •••••".
     */
    fun isSyntheticPasteCandidate(candidate: Any?): Boolean {
        if (candidate == null) return false
        synchronized(pasteLock) {
            for (i in syntheticPasteBarrier.size - 1 downTo 0) {
                if (syntheticPasteBarrier[i] === candidate) return true
            }
        }
        val text = candidateTextField?.let { runCatching { it.get(candidate) as? CharSequence }.getOrNull() }
        if (text != null && text.startsWith("${AutoPasteController.CLIP_ICON} ")) {
            val styleField = candidateRenderStyleField
            if (styleField == null || runCatching { styleField.getInt(candidate) == RENDER_STYLE_CHIP }.getOrDefault(false)) {
                return true
            }
        }
        return false
    }

    fun clearPasteCandidates() {
        synchronized(pasteLock) { activePasteRing.clear() }
    }

    private fun recordPasteCandidate(candidate: Any, clip: ActiveClipInfo) {
        synchronized(pasteLock) {
            // Bounded identity LRU ring: retain recent synthetic paste Candidates across rapid
            // batch refreshes so a racing tap still resolves to its exact clip.
            for (i in activePasteRing.size - 1 downTo 0) {
                if (activePasteRing[i].first === candidate) {
                    activePasteRing.removeAt(i)
                    break
                }
            }
            if (activePasteRing.size >= PASTE_RING_CAPACITY) {
                activePasteRing.removeFirst()
            }
            activePasteRing.addLast(candidate to clip)

            if (syntheticPasteBarrier.size >= PASTE_BARRIER_CAPACITY) {
                syntheticPasteBarrier.removeFirst()
            }
            syntheticPasteBarrier.addLast(candidate)
        }
    }

    private fun positionOf(candidate: Any, fallback: Int): Int {
        val f = candidatePositionField ?: return fallback
        return runCatching { f.getInt(candidate) }.getOrDefault(fallback)
    }

    private fun rankOf(candidate: Any, fallback: Int): Int {
        val f = candidateRankField ?: return fallback
        return runCatching { f.getInt(candidate) }.getOrDefault(fallback)
    }

    private fun resetOwnershipState() {
        synchronized(stateLock) { resetOwnershipStateLocked() }
    }

    private fun resetOwnershipStateLocked() {
        publishGen++
        isOwningStrip = false
        stripShown = false
        pendingIme = null
        pendingItems = emptyList()
        pendingSourceWord = ""
        pendingConnection = null
        pendingCaretOffset = -1
        pendingBeforeContext = ""
        pendingAfterContext = ""
        lastPublishedTexts = emptyList()
        lastPublishedClipLabel = null
        lastPublishedClip = null
        activeByCandidate.clear()
    }

    private inline fun invokeBridge(block: () -> Unit): Boolean {
        val prev = bridgeCallDepth.get() ?: 0
        bridgeCallDepth.set(prev + 1)
        return try {
            runCatching { block(); true }.getOrDefault(false)
        } finally {
            if (prev <= 0) bridgeCallDepth.remove() else bridgeCallDepth.set(prev)
        }
    }

    private fun buildCandidate(item: SuggestionItem, index: Int): Any? = runCatching {
        val builder = builderCtor.newInstance()
        textField.set(builder, item.text)
        rankField?.setInt(builder, index)
        positionField?.setInt(builder, index)
        if (typeField != null) {
            val t = if (item.isNextWord) (predictionType ?: recommendationType) else recommendationType
            if (t != null) typeField.set(builder, t)
        }
        builderBuild.invoke(builder)
    }.getOrNull()

    private fun buildPasteCandidate(clip: ActiveClipInfo, rank: Int, position: Int): Any? = runCatching {
        val builder = builderCtor.newInstance()
        textField.set(builder, clip.chipLabel)
        rankField?.setInt(builder, rank)
        positionField?.setInt(builder, position)
        if (typeField != null && recommendationType != null) {
            typeField.set(builder, recommendationType)
        }
        contentDescField?.set(builder, clip.contentDesc)
        if (renderStyleField != null && uiDataField != null) {
            renderStyleField.setInt(builder, RENDER_STYLE_CHIP)
            uiDataField.set(builder, clip.chipLabel)
        }
        builderBuild.invoke(builder)
    }.getOrNull()

    companion object {
        const val DEFAULT_VISIBLE_SLOTS = 3
        internal const val PASTE_RING_CAPACITY = 16
        internal const val PASTE_BARRIER_CAPACITY = 32
        internal const val RENDER_STYLE_CHIP = 9
        private const val RENDER_STYLE_ICON_HOLDER = 10
        private val TEXT_REGEX = Regex("Candidate : text = '(__GWCS(\\d+)__)'")
        private val RANK_REGEX = Regex(" : rank = (\\d+)")
        private val POS_REGEX = Regex(" : position = (\\d+)")

        fun from(access: Access): NativeCandidateBridge? = runCatching {
            val editorField = access.field("editor")
            val editorType = editorField.type
            val latinClass = access.method("handle").declaringClass

            val appendText = editorType.methods.single {
                it.returnType == Void.TYPE && it.parameterCount == 3 &&
                    it.parameterTypes[0] == List::class.java &&
                    !it.parameterTypes[1].isPrimitive &&
                    it.parameterTypes[2] == Boolean::class.javaPrimitiveType
            }.apply { isAccessible = true }

            val candidatesUpdated = editorType.methods.single {
                it.returnType == Void.TYPE && it.parameterCount == 1 &&
                    it.parameterTypes[0] == Boolean::class.javaPrimitiveType
            }.apply { isAccessible = true }

            val candidateClass = appendText.parameterTypes[1]
            val requestCandidates = latinClass.declaredMethods.single {
                !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                    it.parameterCount == 2 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType
            }.apply { isAccessible = true }

            val selectMethods = latinClass.declaredMethods.filter {
                !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                    it.parameterCount == 2 &&
                    it.parameterTypes[0] == candidateClass &&
                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType
            }.onEach { it.isAccessible = true }
            require(selectMethods.isNotEmpty())

            // Unique LatinIme.resetInputContext(boolean, ExternalEditsInfo, int) -> SurroundingText
            val resetInputContext = latinClass.declaredMethods.singleOrNull {
                !Modifier.isStatic(it.modifiers) && it.returnType != Void.TYPE && !it.returnType.isPrimitive &&
                    it.parameterCount == 3 &&
                    it.parameterTypes[0] == Boolean::class.javaPrimitiveType &&
                    !it.parameterTypes[1].isPrimitive &&
                    it.parameterTypes[2] == Int::class.javaPrimitiveType
            }?.apply { isAccessible = true }

            val emptyExternalEdits = resetInputContext?.let { findDefaultExternalEdits(it.parameterTypes[1]) }

            // Unique LatinIme.asyncFetchSuggestions(boolean, long, boolean) -> void
            val asyncFetchSuggestions = latinClass.declaredMethods.singleOrNull {
                !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                    it.parameterCount == 3 &&
                    it.parameterTypes[0] == Boolean::class.javaPrimitiveType &&
                    it.parameterTypes[1] == Long::class.javaPrimitiveType &&
                    it.parameterTypes[2] == Boolean::class.javaPrimitiveType
            }?.apply { isAccessible = true }

            val builderClass = candidateClass.declaredConstructors.single { it.parameterCount == 1 }.parameterTypes[0]
            val builderCtor = builderClass.getDeclaredConstructor().apply { isAccessible = true }
            val builderBuild = builderClass.declaredMethods.single {
                !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && it.returnType == candidateClass
            }.apply { isAccessible = true }

            val probe = probeBuilderFields(candidateClass, builderClass, builderCtor, builderBuild) ?: return null

            NativeCandidateBridge(
                editorField = editorField,
                textCandidatesUpdated = candidatesUpdated,
                appendTextCandidates = appendText,
                requestCandidatesMethod = requestCandidates,
                selectCandidateMethods = selectMethods,
                resetInputContextMethod = resetInputContext,
                emptyExternalEdits = emptyExternalEdits,
                asyncFetchSuggestionsMethod = asyncFetchSuggestions,
                builderCtor = builderCtor,
                builderBuild = builderBuild,
                textField = probe.textField,
                rankField = probe.rankField,
                positionField = probe.positionField,
                typeField = probe.typeField,
                recommendationType = probe.recommendationType,
                predictionType = probe.predictionType,
                renderStyleField = probe.renderStyleField,
                uiDataField = probe.uiDataField,
                contentDescField = probe.contentDescField,
                candidatePositionField = probe.candidatePositionField,
                candidateRankField = probe.candidateRankField,
                candidateTextField = probe.candidateTextField,
                candidateRenderStyleField = probe.candidateRenderStyleField,
            )
        }.getOrNull()

        internal data class BuilderProbeResult(
            val textField: Field,
            val rankField: Field?,
            val positionField: Field?,
            val typeField: Field?,
            val recommendationType: Any?,
            val predictionType: Any?,
            val renderStyleField: Field?,
            val uiDataField: Field?,
            val contentDescField: Field?,
            val candidatePositionField: Field?,
            val candidateRankField: Field?,
            val candidateTextField: Field? = null,
            val candidateRenderStyleField: Field? = null,
        )

        internal fun probeBuilderFields(
            candidateClass: Class<*>,
            builderClass: Class<*>,
            builderCtor: Constructor<*>,
            builderBuild: Method,
        ): BuilderProbeResult? {
            val probe = builderCtor.newInstance()
            val csFields = builderClass.declaredFields.filter {
                !Modifier.isStatic(it.modifiers) && it.type == CharSequence::class.java
            }.onEach { it.isAccessible = true }
            csFields.forEachIndexed { i, f -> f.set(probe, "__GWCS${i}__") }

            val intFields = builderClass.declaredFields.filter {
                !Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType
            }.onEach { it.isAccessible = true }
            val defaultOneIntFields = ArrayList<Field>()
            val probedIntFields = ArrayList<Pair<Int, Field>>()
            intFields.forEachIndexed { idx, f ->
                when (f.getInt(probe)) {
                    0 -> {
                        val marker = 7100 + idx
                        f.setInt(probe, marker)
                        probedIntFields.add(marker to f)
                    }
                    1 -> defaultOneIntFields.add(f)
                }
            }

            val sampleText = builderBuild.invoke(probe)?.toString() ?: return null
            val textIdx = TEXT_REGEX.find(sampleText)?.groupValues?.get(2)?.toIntOrNull() ?: return null
            val textField = csFields[textIdx]
            val rankMarker = RANK_REGEX.find(sampleText)?.groupValues?.get(1)?.toIntOrNull()
            val posMarker = POS_REGEX.find(sampleText)?.groupValues?.get(1)?.toIntOrNull()
            val rankField = probedIntFields.firstOrNull { it.first == rankMarker }?.second
            val posField = probedIntFields.firstOrNull { it.first == posMarker }?.second

            val typeField = builderClass.declaredFields.firstOrNull { f ->
                !Modifier.isStatic(f.modifiers) && f.type.isEnum &&
                    f.type.enumConstants?.any { (it as Enum<*>).name == "RECOMMENDATION" } == true
            }?.apply { isAccessible = true }
            val recType = typeField?.type?.enumConstants?.firstOrNull { (it as Enum<*>).name == "RECOMMENDATION" }
            val predType = typeField?.type?.enumConstants?.firstOrNull { (it as Enum<*>).name == "PREDICTION" }

            // Probe renderStyle (int field defaulting to 1 whose value 9 prints " : renderStyle = CHIP").
            val renderStyleField = defaultOneIntFields.singleOrNull { f ->
                runCatching {
                    val b = builderCtor.newInstance()
                    f.setInt(b, RENDER_STYLE_CHIP)
                    builderBuild.invoke(b)?.toString()?.contains(" : renderStyle = CHIP") == true
                }.getOrDefault(false)
            }

            // Probe uiData (Object field validated when renderStyle = ICON_HOLDER = 10).
            val uiDataField = if (renderStyleField != null) {
                val objFields = builderClass.declaredFields.filter {
                    !Modifier.isStatic(it.modifiers) && it.type == Any::class.java
                }.onEach { it.isAccessible = true }
                objFields.singleOrNull { f ->
                    runCatching {
                        val b = builderCtor.newInstance()
                        renderStyleField.setInt(b, RENDER_STYLE_ICON_HOLDER)
                        f.set(b, Integer.valueOf(1))
                        builderBuild.invoke(b) != null
                    }.getOrDefault(false)
                }
            } else null

            // Probe contentDescription String field.
            val contentDescField = builderClass.declaredFields.filter {
                !Modifier.isStatic(it.modifiers) && it.type == String::class.java
            }.onEach { it.isAccessible = true }.singleOrNull { f ->
                runCatching {
                    val b = builderCtor.newInstance()
                    f.set(b, "__GWCD__")
                    builderBuild.invoke(b)?.toString()?.contains(" : contentDescription = __GWCD__") == true
                }.getOrDefault(false)
            }

            // Probe position, rank, text, and renderStyle fields directly on Candidate.
            var candidatePositionField: Field? = null
            var candidateRankField: Field? = null
            var candidateTextField: Field? = null
            var candidateRenderStyleField: Field? = null
            val candProbe = runCatching {
                val b = builderCtor.newInstance()
                textField.set(b, "__GWCT__")
                posField?.setInt(b, 7321)
                rankField?.setInt(b, 7320)
                if (renderStyleField != null && uiDataField != null) {
                    renderStyleField.setInt(b, RENDER_STYLE_CHIP)
                    uiDataField.set(b, "__GWCT__")
                }
                builderBuild.invoke(b)
            }.getOrNull()
            if (candProbe != null) {
                val candIntFields = candidateClass.declaredFields.filter {
                    !Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType
                }.onEach { it.isAccessible = true }
                if (posField != null) {
                    candidatePositionField = candIntFields.singleOrNull {
                        runCatching { it.getInt(candProbe) == 7321 }.getOrDefault(false)
                    }
                }
                if (rankField != null) {
                    candidateRankField = candIntFields.singleOrNull {
                        runCatching { it.getInt(candProbe) == 7320 }.getOrDefault(false)
                    }
                }
                if (renderStyleField != null) {
                    candidateRenderStyleField = candIntFields.singleOrNull {
                        runCatching { it.getInt(candProbe) == RENDER_STYLE_CHIP }.getOrDefault(false)
                    }
                }
                candidateTextField = candidateClass.declaredFields.filter {
                    !Modifier.isStatic(it.modifiers) && it.type == CharSequence::class.java
                }.onEach { it.isAccessible = true }.singleOrNull {
                    runCatching { it.get(candProbe)?.toString() == "__GWCT__" }.getOrDefault(false)
                }
            }

            return BuilderProbeResult(
                textField = textField,
                rankField = rankField,
                positionField = posField,
                typeField = typeField,
                recommendationType = recType,
                predictionType = predType,
                renderStyleField = renderStyleField,
                uiDataField = uiDataField,
                contentDescField = contentDescField,
                candidatePositionField = candidatePositionField,
                candidateRankField = candidateRankField,
                candidateTextField = candidateTextField,
                candidateRenderStyleField = candidateRenderStyleField,
            )
        }

        internal fun findDefaultExternalEdits(editsClass: Class<*>): Any? {
            val staticSelfFields = editsClass.declaredFields.filter {
                Modifier.isStatic(it.modifiers) && it.type == editsClass
            }.onEach { it.isAccessible = true }
            if (staticSelfFields.isEmpty()) return null
            val intFields = editsClass.declaredFields.filter {
                !Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType
            }.onEach { it.isAccessible = true }
            // Prefer the default NO_ACTION constant (action == 1) over RESET/OTHER constants (e.g. 5).
            for (field in staticSelfFields) {
                val value = runCatching { field.get(null) }.getOrNull() ?: continue
                if (intFields.any { runCatching { it.getInt(value) == 1 }.getOrDefault(false) }) {
                    return value
                }
            }
            return runCatching { staticSelfFields.first().get(null) }.getOrNull()
        }
    }
}
