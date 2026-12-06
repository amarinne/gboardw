package com.ez.gboardw.hook

import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.IdentityHashMap

/**
 * Bridges Vietnamese mid-word suggestions directly into Gboard's own native candidate strip
 * (IImeDelegate.textCandidatesUpdated + appendTextCandidates + LatinIme.requestCandidates /
 * selectTextCandidate) and hands post-Space next-word prediction back to Gboard's Delight5
 * engine (LatinIme.resetInputContext + asyncFetchSuggestions).
 *
 * All host handles are discovered via reflection off HostProfile's existing editor & LatinIme
 * handles (zero new DexKit queries, preserving the warm semantic8 cache).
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
) {
    internal data class BoundCandidate(
        val item: SuggestionItem,
        val sourceWord: String,
        val connection: Any?,
        val caretOffset: Int,
    )

    private var pendingIme: Any? = null
    private var pendingItems: List<SuggestionItem> = emptyList()
    private var pendingSourceWord: String = ""
    private var pendingConnection: Any? = null
    private var pendingCaretOffset: Int = -1
    private var lastPublishedTexts: List<String> = emptyList()
    private val activeByCandidate = IdentityHashMap<Any, BoundCandidate>()
    private val bridgeCallDepth = ThreadLocal<Int>()

    @Volatile var isOwningStrip: Boolean = false
        private set
    val isInsideBridgeCall: Boolean
        get() = (bridgeCallDepth.get() ?: 0) > 0
    private var stripShown: Boolean = false

    val publishedCount: Int get() = pendingItems.size
    val hostNextWordHooked: Boolean
        get() = resetInputContextMethod != null && emptyExternalEdits != null && asyncFetchSuggestionsMethod != null

    fun editorOf(ime: Any?): Any? = if (ime == null) null else runCatching { editorField.get(ime) }.getOrNull()

    /**
     * Lightweight (<1us) synchronous ownership claim called during keystroke dispatch and before
     * stock Backspace so off-main Delight5 callbacks cannot leak while the deferred strip update
     * is queued for the next frame. Keeps any currently pending items for the same IME intact so
     * the strip never flashes blank between keystrokes.
     */
    fun claimStripForWord(ime: Any) {
        if (pendingIme !== ime) {
            pendingIme = ime
            pendingItems = emptyList()
            pendingSourceWord = ""
            pendingConnection = null
            pendingCaretOffset = -1
            lastPublishedTexts = emptyList()
            activeByCandidate.clear()
        }
        isOwningStrip = true
    }

    /**
     * Takes ownership of Gboard's native candidate strip for an active Vietnamese word,
     * tagging published candidates with the exact source word and caret context.
     * Deduplicates identical candidate lists for the same caret context and releases
     * ownership cleanly if the reflected host update throws.
     */
    fun publishWord(
        ime: Any,
        items: List<SuggestionItem>,
        sourceWord: String = "",
        connection: Any? = null,
        caretOffset: Int = -1,
    ) {
        val editor = editorOf(ime) ?: run {
            resetOwnershipState()
            return
        }
        if (items.isEmpty()) {
            val wasShown = stripShown
            pendingIme = ime
            pendingItems = emptyList()
            pendingSourceWord = sourceWord
            pendingConnection = connection
            pendingCaretOffset = caretOffset
            lastPublishedTexts = emptyList()
            activeByCandidate.clear()
            if (wasShown) {
                val ok = invokeBridge { textCandidatesUpdated.invoke(editor, false) }
                if (!ok) {
                    resetOwnershipState()
                    return
                }
                stripShown = false
            }
            isOwningStrip = true
            return
        }
        val texts = items.map { it.text }
        if (isOwningStrip && stripShown && ime === pendingIme && texts == lastPublishedTexts &&
            sourceWord == pendingSourceWord && connection === pendingConnection && caretOffset == pendingCaretOffset) {
            return
        }
        pendingIme = ime
        pendingItems = items
        pendingSourceWord = sourceWord
        pendingConnection = connection
        pendingCaretOffset = caretOffset
        activeByCandidate.clear()
        isOwningStrip = true
        val ok = invokeBridge { textCandidatesUpdated.invoke(editor, true) }
        if (ok) {
            lastPublishedTexts = texts
            stripShown = true
        } else {
            resetOwnershipState()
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
     * Releases strip ownership without forcing next-word prediction (e.g., when switching
     * languages, deactivating, external caret moves, or clearing an empty field).
     */
    fun clear(ime: Any?) {
        val target = ime ?: pendingIme
        val wasShown = stripShown || isOwningStrip
        resetOwnershipState()
        if (wasShown && target != null) {
            val editor = editorOf(target)
            if (editor != null) {
                invokeBridge { textCandidatesUpdated.invoke(editor, false) }
            }
        }
    }

    /**
     * Called from hooked LatinIme.requestCandidates(maxCount, ...).
     * Returns true when we own the strip (caller suppresses stock Delight5 candidate fetch).
     */
    fun handleRequestCandidates(ime: Any, maxCount: Int): Boolean {
        if (!isOwningStrip || ime !== pendingIme) return false
        val editor = editorOf(ime) ?: return false
        val items = pendingItems
        if (items.isEmpty()) {
            activeByCandidate.clear()
            return invokeBridge { appendTextCandidates.invoke(editor, emptyList<Any>(), null, false) }
        }
        val limit = if (maxCount > 0) minOf(maxCount, items.size) else items.size
        val built = ArrayList<Any>(limit)
        activeByCandidate.clear()
        val srcWord = pendingSourceWord
        val conn = pendingConnection
        val caret = pendingCaretOffset
        for (i in 0 until limit) {
            val item = items[i]
            val candidate = buildCandidate(item, i) ?: continue
            built.add(candidate)
            activeByCandidate[candidate] = BoundCandidate(item, srcWord, conn, caret)
        }
        if (built.isEmpty()) return false
        return invokeBridge {
            // Pass highlighted=null so Gboard never auto-commits on Space (zero-autocorrect preserved).
            appendTextCandidates.invoke(editor, built, null, false)
        }
    }

    fun lookupSelection(candidate: Any?): BoundCandidate? {
        if (candidate == null) return null
        return activeByCandidate[candidate]
    }

    private fun resetOwnershipState() {
        isOwningStrip = false
        stripShown = false
        pendingIme = null
        pendingItems = emptyList()
        pendingSourceWord = ""
        pendingConnection = null
        pendingCaretOffset = -1
        lastPublishedTexts = emptyList()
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

    companion object {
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

            // Semantically probe Candidate.Builder fields via Candidate.toString() once at init.
            val probe = builderCtor.newInstance()
            val csFields = builderClass.declaredFields.filter {
                !Modifier.isStatic(it.modifiers) && it.type == CharSequence::class.java
            }.onEach { it.isAccessible = true }
            csFields.forEachIndexed { i, f -> f.set(probe, "__GWCS${i}__") }

            val intFields = builderClass.declaredFields.filter {
                !Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType
            }.onEach { it.isAccessible = true }
            // Preserve any non-zero default int field (e.g. renderStyle = DEFAULT = 1).
            val probedIntFields = ArrayList<Pair<Int, Field>>()
            intFields.forEachIndexed { idx, f ->
                if (f.getInt(probe) == 0) {
                    val marker = 7100 + idx
                    f.setInt(probe, marker)
                    probedIntFields.add(marker to f)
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
                textField = textField,
                rankField = rankField,
                positionField = posField,
                typeField = typeField,
                recommendationType = recType,
                predictionType = predType,
            )
        }.getOrNull()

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
