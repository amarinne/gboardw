package com.ez.gboardw.hook

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.inputmethodservice.InputMethodService
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.TextView
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.function.Consumer

/**
 * Policy for Gboard's native AutoPasteSuggestionHelper:
 * - Dismiss reason codes:
 *   0 = text chip clicked, 1 = image chip clicked, 11 = screenshot chip clicked (allow dismiss on paste),
 *   10 = clip deleted / system clipboard cleared (allow dismiss),
 *   7 = spurious text-match auto-dismiss (suppress),
 *   9 = 2-minute timeout expired (suppress so unpasted clip stays ready).
 * - Priority coexistence:
 *   PREEMPTIVE_WITH_SUPPRESSION is demoted to PREEMPTIVE so the native idle paste chip still shows
 *   when the suggestion strip is empty, while never blocking the auto-suggestion strip (which now
 *   includes the easy-paste option as a native pill alongside suggestions).
 */
internal object NativeAutoPastePolicy {
    fun shouldSuppressDismiss(reasonCode: Int, isSensitive: Boolean = false): Boolean =
        reasonCode == 7 || (reasonCode == 9 && !isSensitive)

    fun shouldDemoteToCoexist(priorityName: String?): Boolean =
        priorityName == "PREEMPTIVE_WITH_SUPPRESSION"
}

/**
 * Privacy gate for clipboard capture and retention:
 * - Blocks capture completely from password fields (text or numeric) and no-personalized-learning fields.
 * - Detects Android 13+ EXTRA_IS_SENSITIVE clips so they never enter persistent history or LongClipCache.
 */
internal object ClipPrivacyPolicy {
    const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

    fun isSensitiveDescription(description: ClipDescription?): Boolean {
        if (description == null) return false
        return runCatching {
            description.extras?.getBoolean(EXTRA_IS_SENSITIVE, false) == true
        }.getOrDefault(false)
    }

    fun allowsCapture(editor: EditorInfo?): Boolean =
        editor == null || InputPolicy.allowsClipboardCapture(editor.inputType, editor.imeOptions)

    fun shouldBlockCapture(vararg editors: EditorInfo?): Boolean =
        editors.any { it != null && !allowsCapture(it) }
}

internal data class ActiveClipInfo(
    val fullText: String,
    val uri: String,
    val sensitive: Boolean,
    val chipLabel: String,
    val contentDesc: String,
    val clipId: Int = 0,
    val fieldToken: Any? = null,
)

internal enum class PasteOutcome {
    NONE,
    NATIVE_CLICK,
    FALLBACK_COMMIT,
}

/**
 * Shared semantic probe for Gboard's ClipItem -> ClipItemContent fields (text, uri, itemType, isSensitive).
 */
internal class ClipContentAccessor(
    private val contentField: Field?,
    private val textField: Field?,
    private val uriField: Field?,
    private val itemTypeField: Field?,
    private val isSensitiveField: Field? = null,
) {
    data class ClipContent(
        val text: String,
        val uri: String,
        val itemType: Int,
        val isSensitive: Boolean = false,
    )

    fun read(item: Any): ClipContent {
        val content = runCatching { contentField?.get(item) }.getOrNull() ?: return ClipContent("", "", 0, false)
        val text = runCatching { textField?.get(content) as? String }.getOrNull().orEmpty()
        val uri = runCatching { uriField?.get(content) as? String }.getOrNull().orEmpty()
        val itemType = runCatching { itemTypeField?.getInt(content) ?: 0 }.getOrDefault(0)
        val isSensitive = runCatching { isSensitiveField?.getBoolean(content) ?: false }.getOrDefault(false)
        return ClipContent(text, uri, itemType, isSensitive)
    }

    fun dedupKey(item: Any): String? {
        val (text, uri, _, _) = read(item)
        if (text.isEmpty() && uri.isEmpty()) return null
        return if (text.isNotEmpty()) "t:$text" else "u:$uri"
    }

    companion object {
        private val TEXT_MARKER_REGEX = Regex("text=(__GWC\\d+__)")
        private val URI_MARKER_REGEX = Regex("uri=(__GWC\\d+__)")
        private val ITEM_TYPE_MARKER_REGEX = Regex("itemType=(\\d+)")

        fun probe(itemClass: Class<*>): ClipContentAccessor {
            val contentField = itemClass.declaredFields.firstOrNull { f ->
                !Modifier.isStatic(f.modifiers) && !f.type.isPrimitive && f.type != CharSequence::class.java &&
                    f.type.declaredFields.count { !Modifier.isStatic(it.modifiers) && it.type == String::class.java } >= 3
            }?.apply { isAccessible = true }
            if (contentField == null) return ClipContentAccessor(null, null, null, null, null)

            val contentType = contentField.type
            val strFields = contentType.declaredFields.filter { f ->
                !Modifier.isStatic(f.modifiers) && f.type == String::class.java
            }.onEach { it.isAccessible = true }
            val intFields = contentType.declaredFields.filter { f ->
                !Modifier.isStatic(f.modifiers) && f.type == Int::class.javaPrimitiveType
            }.onEach { it.isAccessible = true }
            val boolFields = contentType.declaredFields.filter { f ->
                !Modifier.isStatic(f.modifiers) && f.type == Boolean::class.javaPrimitiveType
            }.onEach { it.isAccessible = true }
            val probeCtor = contentType.declaredConstructors.filter { c ->
                c.parameterCount >= 5 && c.parameterTypes[0] == String::class.java
            }.maxByOrNull { it.parameterCount }?.apply { isAccessible = true }

            var textField: Field? = null
            var uriField: Field? = null
            var itemTypeField: Field? = null
            var isSensitiveField: Field? = null
            if (probeCtor != null) {
                fun instantiate(trueBoolParamIdx: Int): Any? = runCatching {
                    val args: Array<Any?> = Array(probeCtor.parameterCount) { idx ->
                        when (probeCtor.parameterTypes[idx]) {
                            String::class.java -> "__GWC${idx}__"
                            Int::class.javaPrimitiveType -> 7300 + idx
                            Long::class.javaPrimitiveType -> 0L
                            Boolean::class.javaPrimitiveType -> (idx == trueBoolParamIdx)
                            else -> null
                        }
                    }
                    probeCtor.newInstance(*args)
                }.getOrNull()

                val boolParamIndices = probeCtor.parameterTypes.indices.filter {
                    probeCtor.parameterTypes[it] == Boolean::class.javaPrimitiveType
                }
                val baseFalseProbe = instantiate(-1)
                val baseProbe = if (boolParamIndices.size == 1) instantiate(boolParamIndices[0]) else baseFalseProbe
                if (baseProbe != null) {
                    val contentStr = baseProbe.toString()
                    val textMarker = TEXT_MARKER_REGEX.find(contentStr)?.groupValues?.get(1)
                    val uriMarker = URI_MARKER_REGEX.find(contentStr)?.groupValues?.get(1)
                    val itemTypeMarker = ITEM_TYPE_MARKER_REGEX.find(contentStr)?.groupValues?.get(1)?.toIntOrNull()
                    textField = strFields.firstOrNull { runCatching { it.get(baseProbe) == textMarker }.getOrDefault(false) }
                    uriField = strFields.firstOrNull { runCatching { it.get(baseProbe) == uriMarker }.getOrDefault(false) }
                    itemTypeField = if (itemTypeMarker != null) {
                        intFields.firstOrNull { runCatching { it.getInt(baseProbe) == itemTypeMarker }.getOrDefault(false) }
                    } else null
                    // Diff each boolean constructor param against the all-false baseline so derived
                    // or default-true boolean fields never mask discovery of isSensitive.
                    for (boolParamIdx in boolParamIndices) {
                        val probe = if (boolParamIndices.size == 1) baseProbe else (instantiate(boolParamIdx) ?: continue)
                        if (probe.toString().contains("isSensitive=true")) {
                            val candidate = boolFields.singleOrNull { f ->
                                val isTrue = runCatching { f.getBoolean(probe) }.getOrDefault(false)
                                val wasFalse = baseFalseProbe == null ||
                                    !runCatching { f.getBoolean(baseFalseProbe) }.getOrDefault(true)
                                isTrue && wasFalse
                            }
                            if (candidate != null) {
                                isSensitiveField = candidate
                                break
                            }
                        }
                    }
                }
            }
            return ClipContentAccessor(contentField, textField, uriField, itemTypeField, isSensitiveField)
        }
    }
}

/**
 * Reflection controller for Gboard's AutoPasteSuggestionHelper:
 * - Exposes [preemptive] so showWithPriority hooks demote PREEMPTIVE_WITH_SUPPRESSION to
 *   PREEMPTIVE (idle chip shows when strip is empty; auto-suggestions remain visible when active).
 * - Reads the active unpasted clip metadata ([activeClipInfo]) for injection as an extra pill
 *   inside Gboard's native suggestion strip.
 * - Triggers Gboard's own native chip click handler ([triggerPaste]) when the in-strip pill is
 *   tapped so text/HTML/image paste, Undo chip, and auto-dismiss work identically to stock Gboard.
 */
internal class AutoPasteController internal constructor(
    val showWithPriorityMethod: Method,
    val preemptive: Any,
    private val dismissMethod: Method?,
    private val clipItemsField: Field,
    private val proactiveSuggestionsField: Field,
    private val mapFields: List<Field>,
    private val plainTextSetField: Field?,
    private val customViewTextReader: ((Any) -> String?)? = null,
) {
    @Volatile private var activeHelperRef: WeakReference<Any>? = null
    @Volatile private var cachedAccessor: Pair<Class<*>, ClipContentAccessor>? = null
    @Volatile private var cachedClip: ActiveClipInfo? = null
    @Volatile private var dismissingClipId: Int = 0
    @Volatile var longClipCache: LongClipCache? = null

    fun trackHelper(helper: Any?) {
        if (helper != null) activeHelperRef = WeakReference(helper)
    }

    /** Thread-safe cached clip info for off-main callers (never walks Android Views). */
    fun cachedClipInfo(): ActiveClipInfo? = cachedClip

    fun clearCachedClip() {
        cachedClip = null
    }

    fun activeFirstClipId(): Int {
        val helper = activeHelperRef?.get() ?: return 0
        val items = runCatching { clipItemsField.get(helper) as? List<*> }.getOrNull()
        val firstClip = items?.firstOrNull() ?: return 0
        return System.identityHashCode(firstClip)
    }

    private fun isDismissing(firstClip: Any): Boolean {
        val dismissing = dismissingClipId
        if (dismissing == 0) return false
        val liveId = System.identityHashCode(firstClip)
        if (liveId == dismissing) return true
        // A newer clip replaced the one being dismissed.
        dismissingClipId = 0
        return false
    }

    fun hasActiveClip(): Boolean {
        val helper = activeHelperRef?.get() ?: return false
        val items = runCatching { clipItemsField.get(helper) as? List<*> }.getOrNull()
        val firstClip = items?.firstOrNull() ?: return false
        if (isDismissing(firstClip)) return false
        return runCatching { proactiveSuggestionsField.get(helper) != null }.getOrDefault(false)
    }

    /** Returns live attached native paste chip views currently tracked by AutoPasteSuggestionHelper. */
    fun activeChipViews(): List<View> {
        val helper = activeHelperRef?.get() ?: return emptyList()
        val items = runCatching { clipItemsField.get(helper) as? List<*> }.getOrNull()
        val firstClip = items?.firstOrNull() ?: return emptyList()
        if (isDismissing(firstClip)) return emptyList()
        if (!runCatching { proactiveSuggestionsField.get(helper) != null }.getOrDefault(false)) {
            return emptyList()
        }
        val views = ArrayList<View>(4)
        for (field in mapFields) {
            val map = runCatching { field.get(helper) as? Map<*, *> }.getOrNull() ?: continue
            for (k in map.keys) {
                if (k is View && k.isAttachedToWindow && k.isShown && views.none { it === k }) {
                    views.add(k)
                }
            }
        }
        return views
    }

    /**
     * Marks the active clip as dismissing immediately upon swipe commit so typing or strip
     * refreshes during the fly-out animation cannot resurrect the swiped chip.
     */
    fun beginUserDismiss(expectedClipId: Int = 0): Boolean {
        val helper = activeHelperRef?.get() ?: return false
        val items = runCatching { clipItemsField.get(helper) as? List<*> }.getOrNull()
        val firstClip = items?.firstOrNull() ?: run {
            cachedClip = null
            return false
        }
        val liveId = System.identityHashCode(firstClip)
        if (expectedClipId != 0 && liveId != expectedClipId) return false
        dismissingClipId = liveId
        cachedClip = null
        return true
    }

    /**
     * Completes user swipe dismissal by invoking Gboard's AutoPasteSuggestionHelper.dismiss(10).
     * Guarded by [expectedClipId] so a newer clip copied mid-animation is never dismissed.
     */
    fun completeUserDismiss(expectedClipId: Int = 0): Boolean {
        if (expectedClipId == 0 || dismissingClipId == expectedClipId) {
            dismissingClipId = 0
        }
        val helper = activeHelperRef?.get() ?: return false
        val items = runCatching { clipItemsField.get(helper) as? List<*> }.getOrNull()
        val firstClip = items?.firstOrNull() ?: run {
            cachedClip = null
            return false
        }
        if (expectedClipId != 0 && System.identityHashCode(firstClip) != expectedClipId) {
            return false
        }
        cachedClip = null
        val method = dismissMethod ?: return false
        return runCatching {
            method.invoke(helper, USER_DISMISS_REASON)
            true
        }.getOrDefault(false)
    }

    fun dismissActiveClip(expectedClipId: Int = 0): Boolean {
        if (!beginUserDismiss(expectedClipId)) return false
        return completeUserDismiss(expectedClipId)
    }

    fun isActiveClipSensitive(): Boolean {
        cachedClip?.let { return it.sensitive }
        val helper = activeHelperRef?.get() ?: return false
        val items = runCatching { clipItemsField.get(helper) as? List<*> }.getOrNull()
        return containsSensitiveClip(items)
    }

    fun containsSensitiveClip(items: List<*>?): Boolean {
        if (items.isNullOrEmpty()) return false
        val helper = activeHelperRef?.get()
        for (item in items) {
            if (item == null) continue
            val content = accessorFor(item.javaClass).read(item)
            if (content.isSensitive) return true
            if (helper != null && isClipViewMasked(helper, item, content.text)) return true
        }
        return false
    }

    private fun readChipViewText(helper: Any, targetClip: Any): String {
        val reader = customViewTextReader
        if (reader != null) {
            val key = findPrimaryChipKey(helper, targetClip, requireAndroidView = false) ?: return ""
            return runCatching { reader(key) }.getOrNull().orEmpty()
        }
        val primaryView = findPrimaryChipView(helper, targetClip) ?: return ""
        return findFirstTextViewText(primaryView).orEmpty()
    }

    private fun isClipViewMasked(helper: Any, targetClip: Any, contentText: String): Boolean {
        val viewText = readChipViewText(helper, targetClip)
        return viewText.isNotEmpty() && isMaskedText(viewText) && viewText != contentText
    }

    fun activeClipInfo(fieldToken: Any? = null): ActiveClipInfo? {
        val helper = activeHelperRef?.get() ?: run { cachedClip = null; return null }
        val items = runCatching { clipItemsField.get(helper) as? List<*> }.getOrNull()
        if (items == null || items.isEmpty()) { cachedClip = null; return null }
        if (!runCatching { proactiveSuggestionsField.get(helper) != null }.getOrDefault(false)) {
            cachedClip = null
            return null
        }
        val firstClip = items[0] ?: run { cachedClip = null; return null }
        if (isDismissing(firstClip)) { cachedClip = null; return null }

        val accessor = accessorFor(firstClip.javaClass)
        val content = accessor.read(firstClip)
        val viewText = readChipViewText(helper, firstClip)

        val maskedByView = viewText.isNotEmpty() && isMaskedText(viewText) && viewText != content.text
        val sensitive = maskedByView || content.isSensitive
        val displaySource = if (viewText.isNotEmpty()) viewText else content.text
        val label = formatStripLabel(displaySource, content.uri, sensitive) ?: run { cachedClip = null; return null }
        val contentDesc = if (sensitive) {
            "Paste clipboard"
        } else {
            "Paste ${label.removePrefix("$CLIP_ICON ")}"
        }
        val info = ActiveClipInfo(
            fullText = content.text,
            uri = content.uri,
            sensitive = sensitive,
            chipLabel = label,
            contentDesc = contentDesc,
            clipId = System.identityHashCode(firstClip),
            fieldToken = fieldToken,
        )
        cachedClip = info
        return info
    }

    /**
     * Pure pre-validation called BEFORE tearing down active composition (`beforeExternalPaste()`):
     * verifies the tapped paste chip matches the current field, active proactive suggestions,
     * and live first clipboard item.
     */
    fun canTriggerPaste(expectedClip: ActiveClipInfo?, currentFieldToken: Any? = null): Boolean {
        if (expectedClip != null && expectedClip.fieldToken != null &&
            expectedClip.fieldToken !== currentFieldToken) {
            return false
        }
        val helper = activeHelperRef?.get() ?: return false
        if (!runCatching { proactiveSuggestionsField.get(helper) != null }.getOrDefault(false)) {
            cachedClip = null
            return false
        }
        val items = runCatching { clipItemsField.get(helper) as? List<*> }.getOrNull()
        val firstClip = items?.firstOrNull() ?: return false
        if (isDismissing(firstClip)) return false
        val content = accessorFor(firstClip.javaClass).read(firstClip)
        if (expectedClip != null) {
            if (expectedClip.clipId != 0 && System.identityHashCode(firstClip) != expectedClip.clipId) {
                return false
            }
            if ((content.text !== expectedClip.fullText && content.text != expectedClip.fullText) ||
                content.uri != expectedClip.uri) {
                return false
            }
        }
        return true
    }

    fun triggerPaste(
        ims: InputMethodService?,
        expectedClip: ActiveClipInfo? = null,
        currentFieldToken: Any? = null,
    ): PasteOutcome {
        if (expectedClip != null && expectedClip.fieldToken != null &&
            expectedClip.fieldToken !== currentFieldToken) {
            return PasteOutcome.NONE
        }
        val helper = activeHelperRef?.get() ?: return PasteOutcome.NONE
        if (!runCatching { proactiveSuggestionsField.get(helper) != null }.getOrDefault(false)) {
            cachedClip = null
            return PasteOutcome.NONE
        }
        val items = runCatching { clipItemsField.get(helper) as? List<*> }.getOrNull()
        val firstClip = items?.firstOrNull() ?: return PasteOutcome.NONE
        if (isDismissing(firstClip)) return PasteOutcome.NONE
        val content = accessorFor(firstClip.javaClass).read(firstClip)
        if (expectedClip != null) {
            if (expectedClip.clipId != 0 && System.identityHashCode(firstClip) != expectedClip.clipId) {
                return PasteOutcome.NONE
            }
            if ((content.text !== expectedClip.fullText && content.text != expectedClip.fullText) ||
                content.uri != expectedClip.uri) {
                return PasteOutcome.NONE
            }
        }

        val primaryView = findPrimaryChipView(helper, firstClip)
        if (primaryView != null) {
            val clicked = runCatching { primaryView.callOnClick() }.getOrDefault(false)
            if (clicked) {
                cachedClip = null
                return PasteOutcome.NATIVE_CLICK
            }
        }

        val rawText = longClipCache?.resolve(content.text) ?: content.text
        if (rawText.isNotEmpty()) {
            val ic = ims?.currentInputConnection
            val committed = runCatching {
                ClipboardTextSafety.commitTextChunked(
                    ic = ic,
                    text = rawText,
                    asyncExecutor = ClipboardTextSafety.pasteExecutor,
                    isStillActive = {
                        ClipboardTextSafety.isConnectionStillActive(
                            ims = ims,
                            expectedIc = ic,
                            expectedEditor = currentFieldToken as? EditorInfo,
                            liveEditor = { runCatching { ims?.currentInputEditorInfo }.getOrNull() },
                        )
                    },
                )
            }.getOrDefault(false)
            if (committed) {
                cachedClip = null
                runCatching { dismissMethod?.invoke(helper, 0) }
                return PasteOutcome.FALLBACK_COMMIT
            }
        }
        return PasteOutcome.NONE
    }

    private fun accessorFor(itemClass: Class<*>): ClipContentAccessor {
        val existing = cachedAccessor
        if (existing != null && existing.first === itemClass) return existing.second
        return ClipContentAccessor.probe(itemClass).also {
            cachedAccessor = itemClass to it
        }
    }

    private fun findPrimaryChipView(helper: Any, targetClip: Any): View? =
        findPrimaryChipKey(helper, targetClip, requireAndroidView = true) as? View

    private fun findPrimaryChipKey(helper: Any, targetClip: Any, requireAndroidView: Boolean): Any? {
        val plainTextViews = runCatching { plainTextSetField?.get(helper) as? Set<*> }.getOrNull()
        var fallback: Any? = null
        for (field in mapFields) {
            val map = runCatching { field.get(helper) as? Map<*, *> }.getOrNull() ?: continue
            for ((k, v) in map) {
                if (k != null && (!requireAndroidView || k is View) && v === targetClip) {
                    if (plainTextViews == null || !plainTextViews.contains(k)) {
                        return k
                    }
                    if (fallback == null) fallback = k
                }
            }
        }
        return fallback
    }

    private fun findFirstTextViewText(node: View): String? {
        if (node is TextView) {
            val t = node.text?.toString()
            if (!t.isNullOrEmpty()) return t
        }
        if (node is ViewGroup) {
            for (i in 0 until node.childCount) {
                val found = findFirstTextViewText(node.getChildAt(i))
                if (!found.isNullOrEmpty()) return found
            }
        }
        return null
    }

    companion object {
        const val CLIP_ICON = "\uD83D\uDCCB"
        // Matches Gboard's explicit clipboard clear/delete dismiss reason (not suppressed by
        // NativeAutoPastePolicy, leaves the item intact in persistent clipboard history).
        const val USER_DISMISS_REASON = 10
        // Cap length without adding a manual ellipsis: Gboard's chip_candidate_layout
        // AutoCenterScaleTextView scales and ellipsizes to the exact slot pixel width.
        private const val MAX_LABEL_CODEPOINTS = 24
        private const val MAX_LABEL_SCAN_CHARS = 160
        private val WHITESPACE_REGEX = Regex("\\s+")

        fun formatStripLabel(text: String, uri: String, sensitive: Boolean): String? {
            if (sensitive) return "$CLIP_ICON •••••"
            val sample = if (text.length > MAX_LABEL_SCAN_CHARS) {
                text.substring(0, ClipboardTextSafety.safeBoundary(text, MAX_LABEL_SCAN_CHARS))
            } else {
                text
            }
            val collapsed = WHITESPACE_REGEX.replace(sample, " ").trim()
            if (collapsed.isNotEmpty()) {
                val preview = truncateCodePoints(collapsed, MAX_LABEL_CODEPOINTS)
                return "$CLIP_ICON $preview"
            }
            if (uri.isNotEmpty()) return "$CLIP_ICON Image"
            return null
        }

        internal fun isMaskedText(text: String): Boolean {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return false
            return trimmed.all { it == '•' || it == '\u25CF' || it == '*' }
        }

        private fun truncateCodePoints(value: String, maxCodePoints: Int): String {
            val total = value.codePointCount(0, value.length)
            if (total <= maxCodePoints) return value
            val cut = value.offsetByCodePoints(0, maxCodePoints)
            return value.substring(0, cut).trimEnd()
        }

        internal fun from(
            helperClass: Class<*>,
            dismissMethod: Method? = null,
            customViewTextReader: ((Any) -> String?)? = null,
        ): AutoPasteController? = runCatching {
            val priorityField = helperClass.declaredFields.single { f ->
                !Modifier.isStatic(f.modifiers) && f.type.isEnum &&
                    f.type.enumConstants?.any { (it as Enum<*>).name == "PREEMPTIVE_WITH_SUPPRESSION" } == true &&
                    f.type.enumConstants?.any { (it as Enum<*>).name == "PREEMPTIVE" } == true
            }.apply { isAccessible = true }

            val priorityType = priorityField.type
            val preemptive = priorityType.enumConstants!!.first {
                (it as Enum<*>).name == "PREEMPTIVE"
            }

            val showWithPriority = helperClass.declaredMethods.single { m ->
                !Modifier.isStatic(m.modifiers) && m.returnType == Void.TYPE &&
                    m.parameterCount == 2 &&
                    m.parameterTypes[0] == priorityType &&
                    m.parameterTypes[1] == Boolean::class.javaPrimitiveType
            }.apply { isAccessible = true }

            val clipItemsField = helperClass.declaredFields.single { f ->
                !Modifier.isStatic(f.modifiers) && List::class.java.isAssignableFrom(f.type)
            }.apply { isAccessible = true }

            val proactiveField = helperClass.declaredFields.single { f ->
                !Modifier.isStatic(f.modifiers) && !f.type.isPrimitive && !f.type.isEnum &&
                    f.type.declaredFields.any { inner ->
                        !Modifier.isStatic(inner.modifiers) && inner.type.isEnum &&
                            inner.type.enumConstants?.any { (it as Enum<*>).name == "CLIPBOARD" } == true
                    } &&
                    f.type.declaredFields.any { inner ->
                        !Modifier.isStatic(inner.modifiers) && List::class.java.isAssignableFrom(inner.type)
                    }
            }.apply { isAccessible = true }

            val mapFields = helperClass.declaredFields.filter { f ->
                !Modifier.isStatic(f.modifiers) && Map::class.java.isAssignableFrom(f.type)
            }.onEach { it.isAccessible = true }

            val plainTextSetField = helperClass.declaredFields.singleOrNull { f ->
                !Modifier.isStatic(f.modifiers) && Set::class.java.isAssignableFrom(f.type)
            }?.apply { isAccessible = true }

            AutoPasteController(
                showWithPriorityMethod = showWithPriority,
                preemptive = preemptive,
                dismissMethod = dismissMethod?.apply { isAccessible = true },
                clipItemsField = clipItemsField,
                proactiveSuggestionsField = proactiveField,
                mapFields = mapFields,
                plainTextSetField = plainTextSetField,
                customViewTextReader = customViewTextReader,
            )
        }.getOrNull()
    }
}

/**
 * Policy for Fcitx5-style persistent clipboard history in Gboard:
 * - Disables Gboard's 1-hour auto-expiration of unpinned clips (10-year safe retention window).
 * - Replaces Gboard's 5-item unpinned display cap and destructive threshold timestamp with a
 *   generous deduplicated newest-first list (up to 50 unpinned + 100 pinned).
 */
internal object ClipboardHistoryPolicy {
    // 10 years in ms: keeps items indefinitely without risking Instant.minusMillis underflow.
    const val RETENTION_MS: Long = 10L * 365 * 24 * 60 * 60 * 1000L
    const val MAX_UNPINNED_ITEMS: Int = 50
    const val MAX_PINNED_ITEMS: Int = 100

    fun <T> mergeAndDeduplicate(
        unpinned: List<T>,
        pinned: List<T>,
        other: List<T>,
        includeHeaders: Boolean,
        headerRecent: T?,
        headerPinned: T?,
        headerOther: T?,
        maxUnpinned: Int = MAX_UNPINNED_ITEMS,
        maxPinned: Int = MAX_PINNED_ITEMS,
        dedupKey: (T) -> String? = { null },
        excludeUnpinned: (T) -> Boolean = { false },
    ): List<T> {
        val keptUnpinned = ArrayList<T>(minOf(unpinned.size, maxUnpinned))
        val seenKeys = HashSet<String>()
        for (item in unpinned) {
            if (keptUnpinned.size >= maxUnpinned) break
            if (excludeUnpinned(item)) continue
            val key = dedupKey(item)
            if (key != null && !seenKeys.add(key)) continue
            keptUnpinned.add(item)
        }
        val keptPinned = if (pinned.size > maxPinned) pinned.subList(0, maxPinned) else pinned
        val result = ArrayList<T>(keptUnpinned.size + keptPinned.size + other.size + if (includeHeaders) 3 else 0)
        if (includeHeaders && headerRecent != null) result.add(headerRecent)
        result.addAll(keptUnpinned)
        if (includeHeaders && headerPinned != null) result.add(headerPinned)
        result.addAll(keptPinned)
        if (includeHeaders && headerOther != null) result.add(headerOther)
        result.addAll(other)
        return result
    }
}

/**
 * Reflection bridge for Gboard's ClipboardContentProviderUtils, allowing persistent clipboard
 * history queries without timestamp expiration or the stock 5-item unpinned cap.
 */
internal class ClipboardHistoryBridge internal constructor(
    val loadItemsMethod: Method,
    private val queryItemsMethod: Method,
    private val copyOfMethod: Method,
    private val headerRecent: Any,
    private val headerPinned: Any,
    private val headerOther: Any,
    private val contentAccessor: ClipContentAccessor,
) {
    fun loadPersistentHistory(context: Any?, includeHeaders: Boolean): Any? = runCatching {
        val unpinned = (queryItemsMethod.invoke(
            null, context, "(item_type & 1) = 0 AND (item_type & 2) = 0", null, "timestamp DESC LIMIT 100"
        ) as? List<*>)?.filterNotNull() ?: emptyList()
        val pinned = (queryItemsMethod.invoke(
            null, context, "(item_type & 1) != 0", null, "timestamp DESC LIMIT 120"
        ) as? List<*>)?.filterNotNull() ?: emptyList()
        val other = (queryItemsMethod.invoke(
            null, context, "(item_type & 1) = 0 AND (item_type & 2) != 0", null, "timestamp DESC LIMIT 50"
        ) as? List<*>)?.filterNotNull() ?: emptyList()

        val merged = ClipboardHistoryPolicy.mergeAndDeduplicate(
            unpinned = unpinned,
            pinned = pinned,
            other = other.filterNot { contentAccessor.read(it).isSensitive },
            includeHeaders = includeHeaders,
            headerRecent = headerRecent,
            headerPinned = headerPinned,
            headerOther = headerOther,
            dedupKey = contentAccessor::dedupKey,
            excludeUnpinned = { contentAccessor.read(it).isSensitive },
        )
        copyOfMethod.invoke(null, merged)
    }.getOrNull()

    companion object {
        private val VIEW_TYPE_REGEX = Regex("viewType=(\\d+)")

        fun from(utilsClass: Class<*>): ClipboardHistoryBridge? = runCatching {
            val loadItems = utilsClass.declaredMethods.single { m ->
                Modifier.isStatic(m.modifiers) && List::class.java.isAssignableFrom(m.returnType) &&
                    m.parameterCount == 2 &&
                    m.parameterTypes[0] == Context::class.java &&
                    m.parameterTypes[1] == Boolean::class.javaPrimitiveType
            }.apply { isAccessible = true }

            val queryItems = utilsClass.declaredMethods.single { m ->
                Modifier.isStatic(m.modifiers) && List::class.java.isAssignableFrom(m.returnType) &&
                    m.parameterCount == 4 &&
                    m.parameterTypes[0] == Context::class.java &&
                    m.parameterTypes[1] == String::class.java &&
                    m.parameterTypes[2] == Array<String>::class.java &&
                    m.parameterTypes[3] == String::class.java
            }.apply { isAccessible = true }

            val listType = loadItems.returnType
            val copyOf = listType.declaredMethods.single { m ->
                Modifier.isStatic(m.modifiers) && m.returnType == listType &&
                    m.parameterCount == 1 && m.parameterTypes[0] == Collection::class.java
            }.apply { isAccessible = true }

            // Find ClipItem class via static ContentValues toValues(ClipItem).
            val itemClass = utilsClass.declaredMethods.single { m ->
                Modifier.isStatic(m.modifiers) && m.parameterCount == 1 &&
                    m.returnType.name == "android.content.ContentValues"
            }.parameterTypes[0]

            val staticHeaders = itemClass.declaredFields.filter { f ->
                Modifier.isStatic(f.modifiers) && f.type == itemClass
            }.onEach { it.isAccessible = true }.mapNotNull { runCatching { it.get(null) }.getOrNull() }

            val byViewType = HashMap<Int, Any>()
            for (header in staticHeaders) {
                val vt = VIEW_TYPE_REGEX.find(header.toString())?.groupValues?.get(1)?.toIntOrNull()
                if (vt != null) byViewType[vt] = header
            }
            val recent = byViewType[1] ?: return null
            val pinned = byViewType[2] ?: return null
            val other = byViewType[3] ?: return null

            ClipboardHistoryBridge(
                loadItemsMethod = loadItems,
                queryItemsMethod = queryItems,
                copyOfMethod = copyOf,
                headerRecent = recent,
                headerPinned = pinned,
                headerOther = other,
                contentAccessor = ClipContentAccessor.probe(itemClass),
            )
        }.getOrNull()
    }
}

/**
 * Pure text-boundary and IPC-chunking helpers for long clipboard entries and verbatim symbols:
 * - Raises capture beyond Gboard's 20,000-char limit while staying safely under Android's 2 MB
 *   SQLite CursorWindow row budget.
 * - Never slices mid-UTF-16 surrogate pair or mid-CRLF (\r\n).
 * - Splits large InputConnection commits into safe ~16 KB UTF-16 chunks inside a batch edit so
 *   Binder IPC never fails with TransactionTooLargeException.
 */
internal object ClipboardTextSafety {
    const val MAX_DB_CHARS: Int = 500_000
    const val MAX_DB_UTF8_BYTES: Int = 1_200_000
    const val MAX_ENTITY_EXTRACT_CHARS: Int = 4_000
    const val PASTE_CHUNK_CHARS: Int = 16_384
    // Window size (~196 KB UTF-16) stays well below Android's 512 KB kernel oneway Binder limit.
    // Pastes up to ~98K chars complete synchronously in one atomic batch edit; ultra-long pastes
    // run off Gboard's main thread on [pasteExecutor] with verified drain barriers between windows.
    const val SYNC_BARRIER_CHARS: Int = 98_304
    const val BARRIER_TIMEOUT_THRESHOLD_MS: Long = 1_800L
    const val MAX_BARRIER_RETRIES: Int = 6

    val pasteExecutor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "gboardw-paste").apply { isDaemon = true }
        }
    }

    fun safeBoundary(text: CharSequence, limit: Int): Int {
        var end = limit.coerceIn(0, text.length)
        if (end in 1 until text.length) {
            val prev = text[end - 1]
            val next = text[end]
            if (Character.isHighSurrogate(prev) && Character.isLowSurrogate(next)) {
                end--
            } else if (prev == '\r' && next == '\n') {
                end--
            }
        }
        return end
    }

    fun safeStorageSlice(
        text: CharSequence,
        maxChars: Int = MAX_DB_CHARS,
        maxUtf8Bytes: Int = MAX_DB_UTF8_BYTES,
    ): String {
        val len = text.length
        if (len == 0) return ""
        if (len <= maxChars && len.toLong() * 3L <= maxUtf8Bytes.toLong()) {
            return text.toString()
        }
        val charLimit = minOf(len, maxChars)
        var i = 0
        var bytes = 0
        while (i < charLimit) {
            val c = text[i]
            if (c.code <= 0x7F) {
                if (bytes + 1 > maxUtf8Bytes) break
                bytes += 1
                i += 1
            } else if (c.code <= 0x7FF) {
                if (bytes + 2 > maxUtf8Bytes) break
                bytes += 2
                i += 1
            } else if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(text[i + 1])) {
                if (i + 2 > charLimit || bytes + 4 > maxUtf8Bytes) break
                bytes += 4
                i += 2
            } else {
                if (bytes + 3 > maxUtf8Bytes) break
                bytes += 3
                i += 1
            }
        }
        val end = safeBoundary(text, i)
        return if (end == len) text.toString() else text.subSequence(0, end).toString()
    }

    fun safeChunkEnd(
        text: CharSequence,
        start: Int,
        maxChunkChars: Int = PASTE_CHUNK_CHARS,
    ): Int {
        val step = maxChunkChars.coerceAtLeast(2)
        val rawEnd = minOf(text.length, start + step)
        if (rawEnd >= text.length) return text.length
        val safe = safeBoundary(text, rawEnd)
        return if (safe > start) safe else rawEnd
    }

    fun splitForCommit(
        text: CharSequence,
        maxChunkChars: Int = PASTE_CHUNK_CHARS,
    ): List<CharSequence> {
        if (text.length <= maxChunkChars) return listOf(text)
        val result = ArrayList<CharSequence>((text.length / maxChunkChars) + 1)
        var offset = 0
        while (offset < text.length) {
            val end = safeChunkEnd(text, offset, maxChunkChars)
            result.add(text.subSequence(offset, end))
            offset = end
        }
        return result
    }

    fun isConnectionStillActive(
        ims: InputMethodService?,
        expectedIc: InputConnection?,
        expectedEditor: Any? = null,
        liveEditor: () -> Any? = { null },
    ): Boolean = isConnectionStillActive(
        hasService = ims != null,
        liveIc = if (ims != null) runCatching { ims.currentInputConnection }.getOrNull() else null,
        expectedIc = expectedIc,
        expectedEditor = expectedEditor,
        liveEditor = liveEditor(),
    )

    internal fun isConnectionStillActive(
        hasService: Boolean,
        liveIc: InputConnection?,
        expectedIc: InputConnection?,
        expectedEditor: Any? = null,
        liveEditor: Any? = null,
    ): Boolean {
        if (expectedIc == null) return false
        if (hasService && liveIc !== expectedIc) return false
        if (expectedEditor != null && liveEditor !== expectedEditor) return false
        return true
    }

    fun commitTextChunked(
        ic: InputConnection?,
        text: CharSequence,
        maxChunkChars: Int = PASTE_CHUNK_CHARS,
        syncBarrierChars: Int = SYNC_BARRIER_CHARS,
        asyncExecutor: Executor? = null,
        isStillActive: () -> Boolean = { true },
        clockNanos: () -> Long = System::nanoTime,
    ): Boolean {
        if (ic == null || !runCatching { isStillActive() }.getOrDefault(false)) return false
        if (text.length <= maxChunkChars) {
            return runCatching { ic.commitText(text, 1) }.getOrDefault(false)
        }
        if (asyncExecutor != null && syncBarrierChars > 0 && text.length > syncBarrierChars) {
            val immutableSnapshot = text.toString()
            asyncExecutor.execute {
                runCatching {
                    commitTextChunkedSync(ic, immutableSnapshot, maxChunkChars, syncBarrierChars, isStillActive, clockNanos)
                }
            }
            return true
        }
        return commitTextChunkedSync(ic, text, maxChunkChars, syncBarrierChars, isStillActive, clockNanos)
    }

    private fun commitTextChunkedSync(
        ic: InputConnection,
        text: CharSequence,
        maxChunkChars: Int,
        syncBarrierChars: Int,
        isStillActive: () -> Boolean,
        clockNanos: () -> Long,
    ): Boolean {
        var offset = 0
        var windowChars = 0
        var inBatch = false
        return try {
            ic.beginBatchEdit()
            inBatch = true
            while (offset < text.length) {
                if (!isStillActive()) return false
                val end = safeChunkEnd(text, offset, maxChunkChars)
                if (!ic.commitText(text.subSequence(offset, end), 1)) return false
                windowChars += (end - offset)
                offset = end
                if (offset < text.length && syncBarrierChars > 0 && windowChars >= syncBarrierChars) {
                    ic.endBatchEdit()
                    inBatch = false
                    if (!drainOneWayQueue(ic, isStillActive, clockNanos)) return false
                    ic.beginBatchEdit()
                    inBatch = true
                    windowChars = 0
                }
            }
            true
        } catch (_: Throwable) {
            false
        } finally {
            if (inBatch) runCatching { ic.endBatchEdit() }
        }
    }

    // Two-way Binder barrier: Android's RemoteInputConnection times out at 2000 ms if the target
    // app is still laying out a huge window; retry until a fast reply confirms the queue drained.
    private fun drainOneWayQueue(
        ic: InputConnection,
        isStillActive: () -> Boolean,
        clockNanos: () -> Long,
    ): Boolean {
        for (attempt in 0 until MAX_BARRIER_RETRIES) {
            if (!isStillActive()) return false
            val startNs = clockNanos()
            if (runCatching { ic.getCursorCapsMode(0) }.isFailure) return false
            if (!isStillActive()) return false
            val elapsedMs = (clockNanos() - startNs) / 1_000_000L
            if (elapsedMs < BARRIER_TIMEOUT_THRESHOLD_MS) return true
        }
        return false
    }
}

/**
 * Bounded in-memory sidecar preserving ultra-long clipboard payloads that exceed SQLite's safe
 * CursorWindow budget so auto-paste and recent clipboard pastes still deliver 100% of the text.
 */
internal class LongClipCache(
    private val maxEntries: Int = 2,
    private val maxTotalChars: Int = 2_000_000,
) {
    private data class Entry(
        val dbLength: Int,
        val dbHash: Int,
        val dbPrefix: String,
        val dbSuffix: String,
        val fullText: String,
    )

    private val lock = Any()
    private val entries = ArrayDeque<Entry>(maxEntries)
    private var totalChars = 0

    fun remember(dbText: String, fullText: String) {
        if (maxEntries <= 0 || dbText.isEmpty() || fullText.length <= dbText.length || fullText.length > maxTotalChars) return
        val entry = Entry(
            dbLength = dbText.length,
            dbHash = dbText.hashCode(),
            dbPrefix = dbText.take(64),
            dbSuffix = dbText.takeLast(64),
            fullText = fullText,
        )
        synchronized(lock) {
            for (i in entries.size - 1 downTo 0) {
                val e = entries[i]
                if (e.dbLength == entry.dbLength && e.dbHash == entry.dbHash &&
                    e.dbPrefix == entry.dbPrefix && e.dbSuffix == entry.dbSuffix) {
                    totalChars -= e.fullText.length
                    entries.removeAt(i)
                    break
                }
            }
            while (entries.isNotEmpty() && (entries.size >= maxEntries || totalChars + entry.fullText.length > maxTotalChars)) {
                totalChars -= entries.removeFirst().fullText.length
            }
            entries.addLast(entry)
            totalChars += entry.fullText.length
        }
    }

    fun resolve(candidate: String): String {
        if (candidate.isEmpty()) return candidate
        val len = candidate.length
        val hash = candidate.hashCode()
        synchronized(lock) {
            for (i in entries.size - 1 downTo 0) {
                val e = entries[i]
                if (e.dbLength == len && e.dbHash == hash &&
                    candidate.startsWith(e.dbPrefix) && candidate.endsWith(e.dbSuffix) &&
                    e.fullText.startsWith(candidate)) {
                    return e.fullText
                }
            }
        }
        return candidate
    }
}

/**
 * Restores full clipboard text when Gboard's ClipboardDataHandler truncates at 20,000 chars and
 * suppresses slow/failing TextClassifier entity extraction on huge documents.
 */
internal class ClipboardCaptureController internal constructor(
    private val contentAccessor: ClipContentAccessor,
    private val setTextMethod: Method,
    private val longClipCache: LongClipCache,
    private val handlerEditorField: Field? = null,
) {
    fun shouldBlockCapture(handler: Any?, vararg editors: EditorInfo?): Boolean {
        val field = handlerEditorField
        val handlerEditor = if (handler != null && field != null) {
            runCatching { field.get(handler) as? EditorInfo }.getOrNull()
        } else null
        return ClipPrivacyPolicy.shouldBlockCapture(handlerEditor, *editors)
    }

    fun restoreFullText(
        item: Any?,
        clipData: ClipData?,
        clipDescription: ClipDescription? = null,
    ): Boolean {
        if (item == null || clipData == null || clipData.itemCount <= 0) return false
        val rawText = runCatching { clipData.getItemAt(0)?.text }.getOrNull() ?: return false
        val sensitive = ClipPrivacyPolicy.isSensitiveDescription(clipDescription) ||
            ClipPrivacyPolicy.isSensitiveDescription(runCatching { clipData.description }.getOrNull())
        return restoreFullTextRaw(item, rawText, sensitive)
    }

    internal fun restoreFullTextRaw(
        item: Any?,
        rawText: CharSequence?,
        sensitiveDescription: Boolean = false,
    ): Boolean {
        if (item == null || rawText == null || sensitiveDescription) return false
        val content = contentAccessor.read(item)
        if (content.isSensitive) return false
        val currentText = content.text
        if (rawText.length <= currentText.length) return false
        val dbText = ClipboardTextSafety.safeStorageSlice(rawText)
        if (dbText == currentText) return false
        val ok = runCatching { setTextMethod.invoke(item, dbText); true }.getOrDefault(false)
        if (ok && rawText.length > dbText.length) {
            longClipCache.remember(dbText, rawText.toString())
        }
        return ok
    }

    internal val hasHandlerEditorField: Boolean
        get() = handlerEditorField != null

    fun shouldSkipEntityExtraction(item: Any?): Boolean {
        if (item == null) return false
        return contentAccessor.read(item).text.length > ClipboardTextSafety.MAX_ENTITY_EXTRACT_CHARS
    }

    companion object {
        fun from(
            itemClass: Class<*>,
            longClipCache: LongClipCache,
            handlerClass: Class<*>? = null,
        ): ClipboardCaptureController? = runCatching {
            val setText = itemClass.declaredMethods.single { m ->
                !Modifier.isStatic(m.modifiers) && m.returnType == Void.TYPE &&
                    m.parameterCount == 1 && m.parameterTypes[0] == String::class.java
            }.apply { isAccessible = true }
            val handlerEditorField = handlerClass?.declaredFields?.singleOrNull { f ->
                !Modifier.isStatic(f.modifiers) && f.type == EditorInfo::class.java
            }?.apply { isAccessible = true }
            ClipboardCaptureController(
                contentAccessor = ClipContentAccessor.probe(itemClass),
                setTextMethod = setText,
                longClipCache = longClipCache,
                handlerEditorField = handlerEditorField,
            )
        }.getOrNull()
    }
}

/**
 * Rewrites Gboard's -10141 clipboard ReplaceTextInfo event so clipboard pastes ALWAYS bypass
 * Delight5 native text processing (forwardToDecoder = false), preserving zero-width chars,
 * symbols, combining marks, and code verbatim across all lengths.
 */
internal class ClipboardPasteRewriter internal constructor(
    private val actionsField: Field,
    private val codeField: Field,
    private val payloadField: Field,
    private val intentionField: Field,
    private val actionCtor: Constructor<*>,
) {
    private data class ReplaceInfoAccess(
        val type: Class<*>,
        val ctor: Constructor<*>,
        val beforeField: Field,
        val afterField: Field,
        val newTextField: Field,
        val forwardField: Field,
        val reasonField: Field,
        val autoSpaceField: Field,
        val scriptConvField: Field,
        val paramOrder: IntArray,
    )

    @Volatile private var infoAccess: ReplaceInfoAccess? = null

    fun wrapConsumer(
        original: Consumer<Any>,
        resolvedText: String?,
        onRewritten: (() -> Unit)? = null,
    ): Consumer<Any> = Consumer { event ->
        if (runCatching { rewriteEvent(event, resolvedText) }.getOrDefault(false)) {
            onRewritten?.invoke()
        }
        original.accept(event)
    }

    internal fun rewriteEvent(event: Any?, resolvedText: String? = null): Boolean {
        if (event == null) return false
        @Suppress("UNCHECKED_CAST")
        val actions = actionsField.get(event) as? Array<Any?> ?: return false
        if (actions.size != 1) return false
        val action = actions[0] ?: return false
        if (codeField.getInt(action) != KEYCODE_REPLACE_TEXT) return false
        val payload = payloadField.get(action) ?: return false
        val access = accessFor(payload.javaClass, payload) ?: return false
        val forward = access.forwardField.getBoolean(payload)
        val existingText = access.newTextField.get(payload) as? CharSequence ?: ""
        val targetText: CharSequence = if (resolvedText != null && existingText.isNotEmpty() &&
            resolvedText.length > existingText.length && resolvedText.startsWith(existingText)) {
            resolvedText
        } else {
            existingText
        }
        if (!forward && targetText === existingText) return false
        val values = arrayOf<Any?>(
            access.beforeField.getInt(payload),
            access.afterField.getInt(payload),
            targetText,
            false, // forwardToDecoder = false: never mangle clipboard text via Delight5
            access.reasonField.get(payload),
            access.autoSpaceField.getBoolean(payload),
            access.scriptConvField.getBoolean(payload),
        )
        val args = Array<Any?>(7) { idx -> values[access.paramOrder[idx]] }
        val rewritten = access.ctor.newInstance(*args)
        val intention = intentionField.get(action)
        actions[0] = actionCtor.newInstance(KEYCODE_REPLACE_TEXT, intention, rewritten, Int.MAX_VALUE)
        return true
    }

    private fun accessFor(type: Class<*>, sample: Any): ReplaceInfoAccess? {
        val cached = infoAccess
        if (cached != null && cached.type === type) return cached
        return probeReplaceInfo(type, sample)?.also { infoAccess = it }
    }

    companion object {
        const val KEYCODE_REPLACE_TEXT = -10141
        private val BEFORE_REGEX = Regex("beforeLength=(\\d+)")
        private val AFTER_REGEX = Regex("afterLength=(\\d+)")

        fun from(access: Access): ClipboardPasteRewriter? = runCatching {
            val actionsField = access.field("actions")
            val codeField = access.field("code")
            val payloadField = access.field("payload")
            val actionClass = actionsField.type.componentType
            val intentionField = actionClass.declaredFields.single { f ->
                !Modifier.isStatic(f.modifiers) && f.type.isEnum
            }.apply { isAccessible = true }
            val actionCtor = actionClass.declaredConstructors.single { c ->
                c.parameterCount == 4 &&
                    c.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    c.parameterTypes[1] == intentionField.type &&
                    c.parameterTypes[2] == Any::class.java &&
                    c.parameterTypes[3] == Int::class.javaPrimitiveType
            }.apply { isAccessible = true }
            ClipboardPasteRewriter(
                actionsField = actionsField,
                codeField = codeField,
                payloadField = payloadField,
                intentionField = intentionField,
                actionCtor = actionCtor,
            )
        }.getOrNull()

        private fun probeReplaceInfo(type: Class<*>, sample: Any): ReplaceInfoAccess? = runCatching {
            val ctor = type.declaredConstructors.single { c ->
                c.parameterCount == 7 &&
                    c.parameterTypes.count { it == Int::class.javaPrimitiveType } == 2 &&
                    c.parameterTypes.count { it == Boolean::class.javaPrimitiveType } == 3 &&
                    c.parameterTypes.count { it == CharSequence::class.java } == 1 &&
                    c.parameterTypes.count { it.isEnum } == 1
            }.apply { isAccessible = true }

            val intFields = type.declaredFields.filter {
                !Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType
            }.onEach { it.isAccessible = true }
            val boolFields = type.declaredFields.filter {
                !Modifier.isStatic(it.modifiers) && it.type == Boolean::class.javaPrimitiveType
            }.onEach { it.isAccessible = true }
            val textField = type.declaredFields.single {
                !Modifier.isStatic(it.modifiers) && it.type == CharSequence::class.java
            }.apply { isAccessible = true }
            val reasonField = type.declaredFields.single {
                !Modifier.isStatic(it.modifiers) && it.type.isEnum
            }.apply { isAccessible = true }
            val sampleReason = reasonField.get(sample) ?: reasonField.type.enumConstants?.firstOrNull() ?: return null

            // Identify int parameter/field mapping with distinct markers 71 and 72.
            val intParamIndices = ctor.parameterTypes.indices.filter { ctor.parameterTypes[it] == Int::class.javaPrimitiveType }
            val boolParamIndices = ctor.parameterTypes.indices.filter { ctor.parameterTypes[it] == Boolean::class.javaPrimitiveType }
            val textParamIdx = ctor.parameterTypes.indexOfFirst { it == CharSequence::class.java }
            val reasonParamIdx = ctor.parameterTypes.indexOfFirst { it.isEnum }

            fun instantiate(i0: Int, i1: Int, b0: Boolean, b1: Boolean, b2: Boolean): Any {
                val args = arrayOfNulls<Any>(7)
                args[intParamIndices[0]] = i0
                args[intParamIndices[1]] = i1
                args[textParamIdx] = "__GW__"
                args[reasonParamIdx] = sampleReason
                args[boolParamIndices[0]] = b0
                args[boolParamIndices[1]] = b1
                args[boolParamIndices[2]] = b2
                return ctor.newInstance(*args)
            }

            val intProbe = instantiate(71, 72, b0 = false, b1 = false, b2 = false)
            val intStr = intProbe.toString()
            val beforeMarker = BEFORE_REGEX.find(intStr)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            val afterMarker = AFTER_REGEX.find(intStr)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            val beforeField = intFields.single { it.getInt(intProbe) == beforeMarker }
            val afterField = intFields.single { it.getInt(intProbe) == afterMarker }
            val beforeParamIdx = if (beforeMarker == 71) intParamIndices[0] else intParamIndices[1]
            val afterParamIdx = if (afterMarker == 71) intParamIndices[0] else intParamIndices[1]

            // Identify each of the 3 boolean constructor params and fields independently.
            var forwardParamIdx = -1
            var autoSpaceParamIdx = -1
            var scriptConvParamIdx = -1
            var forwardField: Field? = null
            var autoSpaceField: Field? = null
            var scriptConvField: Field? = null
            for (k in 0..2) {
                val probe = instantiate(0, 0, b0 = k == 0, b1 = k == 1, b2 = k == 2)
                val s = probe.toString()
                val trueField = boolFields.single { it.getBoolean(probe) }
                when {
                    s.contains("forwardToDecoder=true") -> {
                        forwardParamIdx = boolParamIndices[k]; forwardField = trueField
                    }
                    s.contains("enableAutoSpace=true") -> {
                        autoSpaceParamIdx = boolParamIndices[k]; autoSpaceField = trueField
                    }
                    s.contains("needScriptConversion=true") -> {
                        scriptConvParamIdx = boolParamIndices[k]; scriptConvField = trueField
                    }
                }
            }
            if (forwardParamIdx < 0 || autoSpaceParamIdx < 0 || scriptConvParamIdx < 0 ||
                forwardField == null || autoSpaceField == null || scriptConvField == null) {
                return null
            }

            // Map each constructor arg slot to logical slot:
            // 0=before, 1=after, 2=newText, 3=forward, 4=reason, 5=autoSpace, 6=scriptConv.
            val paramOrder = IntArray(7)
            paramOrder[beforeParamIdx] = 0
            paramOrder[afterParamIdx] = 1
            paramOrder[textParamIdx] = 2
            paramOrder[forwardParamIdx] = 3
            paramOrder[reasonParamIdx] = 4
            paramOrder[autoSpaceParamIdx] = 5
            paramOrder[scriptConvParamIdx] = 6

            ReplaceInfoAccess(
                type = type,
                ctor = ctor,
                beforeField = beforeField,
                afterField = afterField,
                newTextField = textField,
                forwardField = forwardField,
                reasonField = reasonField,
                autoSpaceField = autoSpaceField,
                scriptConvField = scriptConvField,
                paramOrder = paramOrder,
            )
        }.getOrNull()
    }
}

/**
 * Serialized chunked replaceText bridge for Gboard's InputConnectionWrapper so very long pastes
 * (including over an active selection or composing span) replace with a single safe leading chunk
 * and hand the remainder to InputConnectionWrapper.commitText -> InputConnectionUtil.commitText,
 * where background-thread windowed chunking + Binder sync barriers commit all remaining text in
 * strict FIFO order without overflowing Android's 512 KB oneway Binder buffer.
 */
internal class ChunkedInputConnectionBridge internal constructor(
    private val commitMethod: Method,
) {
    fun replaceTextChunked(
        wrapper: Any,
        text: CharSequence,
        invokeFirst: (CharSequence) -> Unit,
    ): Boolean {
        val firstEnd = ClipboardTextSafety.safeChunkEnd(text, 0)
        invokeFirst(text.subSequence(0, firstEnd))
        if (firstEnd < text.length) {
            commitMethod.invoke(wrapper, text.subSequence(firstEnd, text.length), 1)
        }
        return false
    }

    companion object {
        fun from(access: Access): ChunkedInputConnectionBridge? = runCatching {
            val commit = access.optionalMethod("icWrapperCommit") ?: return null
            ChunkedInputConnectionBridge(commitMethod = commit.apply { isAccessible = true })
        }.getOrNull()
    }
}
