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
internal class NativeCandidateBridge private constructor(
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
    private var pendingIme: Any? = null
    private var pendingItems: List<SuggestionItem> = emptyList()
    private var lastPublishedTexts: List<String> = emptyList()
    private val activeByCandidate = IdentityHashMap<Any, SuggestionItem>()

    @Volatile var isOwningStrip: Boolean = false
        private set
    @Volatile var isInsideBridgeCall: Boolean = false
        private set
    private var stripShown: Boolean = false

    val publishedCount: Int get() = pendingItems.size
    val hostNextWordHooked: Boolean
        get() = resetInputContextMethod != null && emptyExternalEdits != null && asyncFetchSuggestionsMethod != null

    fun editorOf(ime: Any?): Any? = if (ime == null) null else runCatching { editorField.get(ime) }.getOrNull()

    /**
     * Takes ownership of Gboard's native candidate strip for an active Vietnamese word.
     * Deduplicates identical candidate lists to avoid unnecessary strip re-layout/jank.
     */
    fun publishWord(ime: Any, items: List<SuggestionItem>) {
        val editor = editorOf(ime) ?: return
        pendingIme = ime
        pendingItems = items
        isOwningStrip = true
        if (items.isEmpty()) {
            lastPublishedTexts = emptyList()
            activeByCandidate.clear()
            if (stripShown) {
                stripShown = false
                invokeBridge { textCandidatesUpdated.invoke(editor, false) }
            }
            return
        }
        val texts = items.map { it.text }
        if (stripShown && texts == lastPublishedTexts) return
        lastPublishedTexts = texts
        activeByCandidate.clear()
        stripShown = true
        invokeBridge { textCandidatesUpdated.invoke(editor, true) }
    }

    /**
     * Releases strip ownership back to Gboard and triggers Delight5's native Vietnamese
     * next-word prediction (resetInputContext + asyncFetchSuggestions) after a completed word.
     */
    fun handOffToHostNextWord(ime: Any) {
        isOwningStrip = false
        pendingIme = null
        pendingItems = emptyList()
        lastPublishedTexts = emptyList()
        activeByCandidate.clear()
        stripShown = false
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
     * languages, deactivating, or clearing an empty field).
     */
    fun clear(ime: Any?) {
        val target = ime ?: pendingIme
        val wasShown = stripShown || isOwningStrip
        isOwningStrip = false
        pendingItems = emptyList()
        lastPublishedTexts = emptyList()
        activeByCandidate.clear()
        stripShown = false
        pendingIme = null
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
            return invokeBridge { appendTextCandidates.invoke(editor, emptyList<Any>(), null, false); true }
        }
        val limit = if (maxCount > 0) minOf(maxCount, items.size) else items.size
        val built = ArrayList<Any>(limit)
        activeByCandidate.clear()
        for (i in 0 until limit) {
            val item = items[i]
            val candidate = buildCandidate(item, i) ?: continue
            built.add(candidate)
            activeByCandidate[candidate] = item
        }
        if (built.isEmpty()) return false
        return invokeBridge {
            // Pass highlighted=null so Gboard never auto-commits on Space (zero-autocorrect preserved).
            appendTextCandidates.invoke(editor, built, null, false)
            true
        }
    }

    fun lookupSelection(candidate: Any?): SuggestionItem? {
        if (candidate == null) return null
        return activeByCandidate[candidate]
    }

    private inline fun invokeBridge(block: () -> Any?): Boolean {
        isInsideBridgeCall = true
        return try {
            runCatching { block(); true }.getOrDefault(false)
        } finally {
            isInsideBridgeCall = false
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
