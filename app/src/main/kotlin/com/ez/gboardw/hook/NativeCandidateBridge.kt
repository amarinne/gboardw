package com.ez.gboardw.hook

import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.IdentityHashMap

/**
 * Bridges Vietnamese suggestions directly into Gboard's own native candidate strip
 * (IImeDelegate.textCandidatesUpdated + appendTextCandidates + LatinIme.requestCandidates /
 * selectTextCandidate) using pure reflection off HostProfile's discovered editor & LatinIme.
 * Zero custom suggestion-strip overlay views are created.
 */
internal class NativeCandidateBridge private constructor(
    private val editorField: Field,
    private val textCandidatesUpdated: Method,
    private val appendTextCandidates: Method,
    val requestCandidatesMethod: Method,
    val selectCandidateMethods: List<Method>,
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
    private val activeByCandidate = IdentityHashMap<Any, SuggestionItem>()

    val publishedCount: Int get() = pendingItems.size

    fun publish(ime: Any, items: List<SuggestionItem>) {
        val editor = runCatching { editorField.get(ime) }.getOrNull() ?: return
        pendingIme = ime
        pendingItems = items
        activeByCandidate.clear()
        runCatching {
            textCandidatesUpdated.invoke(editor, items.isNotEmpty())
        }
    }

    fun clear(ime: Any?) {
        val target = ime ?: pendingIme
        pendingItems = emptyList()
        activeByCandidate.clear()
        if (target != null) {
            val editor = runCatching { editorField.get(target) }.getOrNull()
            if (editor != null) {
                runCatching { textCandidatesUpdated.invoke(editor, false) }
            }
        }
        pendingIme = null
    }

    /**
     * Called from hooked LatinIme.requestCandidates(maxCount, ...).
     * Returns true when we served our pending VN candidates (caller suppresses stock handler).
     */
    fun handleRequestCandidates(ime: Any, maxCount: Int): Boolean {
        val items = pendingItems
        if (ime !== pendingIme || items.isEmpty()) return false
        val editor = runCatching { editorField.get(ime) }.getOrNull() ?: return false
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
        return runCatching {
            // Pass highlighted=null so Gboard never auto-commits on Space (zero-autocorrect preserved).
            appendTextCandidates.invoke(editor, built, null, false)
            true
        }.getOrDefault(false)
    }

    fun lookupSelection(candidate: Any?): SuggestionItem? {
        if (candidate == null) return null
        return activeByCandidate[candidate]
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
    }
}
