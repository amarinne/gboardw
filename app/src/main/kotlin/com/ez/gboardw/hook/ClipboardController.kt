package com.ez.gboardw.hook

import android.content.Context
import android.inputmethodservice.InputMethodService
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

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
    fun shouldSuppressDismiss(reasonCode: Int): Boolean =
        reasonCode == 7 || reasonCode == 9

    fun shouldDemoteToCoexist(priorityName: String?): Boolean =
        priorityName == "PREEMPTIVE_WITH_SUPPRESSION"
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
 * Shared semantic probe for Gboard's ClipItem -> ClipItemContent fields (text, uri, itemType).
 */
internal class ClipContentAccessor(
    private val contentField: Field?,
    private val textField: Field?,
    private val uriField: Field?,
    private val itemTypeField: Field?,
) {
    data class ClipContent(val text: String, val uri: String, val itemType: Int)

    fun read(item: Any): ClipContent {
        val content = runCatching { contentField?.get(item) }.getOrNull() ?: return ClipContent("", "", 0)
        val text = runCatching { textField?.get(content) as? String }.getOrNull().orEmpty()
        val uri = runCatching { uriField?.get(content) as? String }.getOrNull().orEmpty()
        val itemType = runCatching { itemTypeField?.getInt(content) ?: 0 }.getOrDefault(0)
        return ClipContent(text, uri, itemType)
    }

    fun dedupKey(item: Any): String? {
        val (text, uri, _) = read(item)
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
            if (contentField == null) return ClipContentAccessor(null, null, null, null)

            val contentType = contentField.type
            val strFields = contentType.declaredFields.filter { f ->
                !Modifier.isStatic(f.modifiers) && f.type == String::class.java
            }.onEach { it.isAccessible = true }
            val intFields = contentType.declaredFields.filter { f ->
                !Modifier.isStatic(f.modifiers) && f.type == Int::class.javaPrimitiveType
            }.onEach { it.isAccessible = true }
            val probeCtor = contentType.declaredConstructors.firstOrNull { c ->
                c.parameterCount >= 5 && c.parameterTypes[0] == String::class.java
            }?.apply { isAccessible = true }

            var textField: Field? = null
            var uriField: Field? = null
            var itemTypeField: Field? = null
            if (probeCtor != null) {
                val sampleContent = runCatching {
                    val args: Array<Any?> = Array(probeCtor.parameterCount) { idx ->
                        when (probeCtor.parameterTypes[idx]) {
                            String::class.java -> "__GWC${idx}__"
                            Int::class.javaPrimitiveType -> 7300 + idx
                            Long::class.javaPrimitiveType -> 0L
                            Boolean::class.javaPrimitiveType -> false
                            else -> null
                        }
                    }
                    probeCtor.newInstance(*args)
                }.getOrNull()
                if (sampleContent != null) {
                    val contentStr = sampleContent.toString()
                    val textMarker = TEXT_MARKER_REGEX.find(contentStr)?.groupValues?.get(1)
                    val uriMarker = URI_MARKER_REGEX.find(contentStr)?.groupValues?.get(1)
                    val itemTypeMarker = ITEM_TYPE_MARKER_REGEX.find(contentStr)?.groupValues?.get(1)?.toIntOrNull()
                    textField = strFields.firstOrNull { runCatching { it.get(sampleContent) == textMarker }.getOrDefault(false) }
                    uriField = strFields.firstOrNull { runCatching { it.get(sampleContent) == uriMarker }.getOrDefault(false) }
                    itemTypeField = if (itemTypeMarker != null) {
                        intFields.firstOrNull { runCatching { it.getInt(sampleContent) == itemTypeMarker }.getOrDefault(false) }
                    } else null
                }
            }
            return ClipContentAccessor(contentField, textField, uriField, itemTypeField)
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
) {
    @Volatile private var activeHelperRef: WeakReference<Any>? = null
    @Volatile private var probedItemClass: Class<*>? = null
    @Volatile private var contentAccessor: ClipContentAccessor? = null
    @Volatile private var cachedClip: ActiveClipInfo? = null

    fun trackHelper(helper: Any?) {
        if (helper != null) activeHelperRef = WeakReference(helper)
    }

    /** Thread-safe cached clip info for off-main callers (never walks Android Views). */
    fun cachedClipInfo(): ActiveClipInfo? = cachedClip

    fun clearCachedClip() {
        cachedClip = null
    }

    fun hasActiveClip(): Boolean {
        val helper = activeHelperRef?.get() ?: return false
        val items = runCatching { clipItemsField.get(helper) as? List<*> }.getOrNull()
        if (items == null || items.isEmpty()) return false
        return runCatching { proactiveSuggestionsField.get(helper) != null }.getOrDefault(false)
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

        val accessor = accessorFor(firstClip.javaClass)
        val content = accessor.read(firstClip)
        val primaryView = findPrimaryChipView(helper, firstClip)
        val viewText = primaryView?.let(::findFirstTextViewText).orEmpty()

        val maskedByView = viewText.isNotEmpty() && isMaskedText(viewText) && viewText != content.text
        val sensitive = maskedByView || (content.itemType and SENSITIVE_ITEM_TYPE_FLAG) != 0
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
            currentFieldToken != null && expectedClip.fieldToken !== currentFieldToken) {
            return false
        }
        val helper = activeHelperRef?.get() ?: return false
        if (!runCatching { proactiveSuggestionsField.get(helper) != null }.getOrDefault(false)) {
            cachedClip = null
            return false
        }
        val items = runCatching { clipItemsField.get(helper) as? List<*> }.getOrNull()
        val firstClip = items?.firstOrNull() ?: return false
        val content = accessorFor(firstClip.javaClass).read(firstClip)
        if (expectedClip != null) {
            if (expectedClip.clipId != 0 && System.identityHashCode(firstClip) != expectedClip.clipId) {
                return false
            }
            if (content.text != expectedClip.fullText || content.uri != expectedClip.uri) {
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
            currentFieldToken != null && expectedClip.fieldToken !== currentFieldToken) {
            return PasteOutcome.NONE
        }
        val helper = activeHelperRef?.get() ?: return PasteOutcome.NONE
        if (!runCatching { proactiveSuggestionsField.get(helper) != null }.getOrDefault(false)) {
            cachedClip = null
            return PasteOutcome.NONE
        }
        val items = runCatching { clipItemsField.get(helper) as? List<*> }.getOrNull()
        val firstClip = items?.firstOrNull() ?: return PasteOutcome.NONE
        val content = accessorFor(firstClip.javaClass).read(firstClip)
        if (expectedClip != null) {
            if (expectedClip.clipId != 0 && System.identityHashCode(firstClip) != expectedClip.clipId) {
                return PasteOutcome.NONE
            }
            if (content.text != expectedClip.fullText || content.uri != expectedClip.uri) {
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

        val rawText = content.text
        if (rawText.isNotEmpty()) {
            val committed = runCatching {
                ims?.currentInputConnection?.commitText(rawText, 1) == true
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
        val existing = contentAccessor
        if (existing != null && probedItemClass === itemClass) return existing
        return ClipContentAccessor.probe(itemClass).also {
            contentAccessor = it
            probedItemClass = itemClass
        }
    }

    private fun findPrimaryChipView(helper: Any, targetClip: Any): View? {
        val plainTextViews = runCatching { plainTextSetField?.get(helper) as? Set<*> }.getOrNull()
        var fallback: View? = null
        for (field in mapFields) {
            val map = runCatching { field.get(helper) as? Map<*, *> }.getOrNull() ?: continue
            for ((k, v) in map) {
                if (k is View && v === targetClip) {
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
        // Cap length without adding a manual ellipsis: Gboard's chip_candidate_layout
        // AutoCenterScaleTextView scales and ellipsizes to the exact slot pixel width.
        private const val MAX_LABEL_CODEPOINTS = 24
        private const val SENSITIVE_ITEM_TYPE_FLAG = 4
        private val WHITESPACE_REGEX = Regex("\\s+")

        fun formatStripLabel(text: String, uri: String, sensitive: Boolean): String? {
            if (sensitive) return "$CLIP_ICON •••••"
            val collapsed = WHITESPACE_REGEX.replace(text, " ").trim()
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

        fun from(helperClass: Class<*>, dismissMethod: Method? = null): AutoPasteController? = runCatching {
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
    ): List<T> {
        val keptUnpinned = ArrayList<T>(minOf(unpinned.size, maxUnpinned))
        val seenKeys = HashSet<String>()
        for (item in unpinned) {
            if (keptUnpinned.size >= maxUnpinned) break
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
            null, context, "(item_type & 1) = 0 AND (item_type & 2) = 0", null, "timestamp DESC LIMIT 200"
        ) as? List<*>)?.filterNotNull() ?: emptyList()
        val pinned = (queryItemsMethod.invoke(
            null, context, "(item_type & 1) != 0", null, "timestamp DESC LIMIT 200"
        ) as? List<*>)?.filterNotNull() ?: emptyList()
        val other = (queryItemsMethod.invoke(
            null, context, "(item_type & 1) = 0 AND (item_type & 2) != 0", null, "timestamp DESC LIMIT 200"
        ) as? List<*>)?.filterNotNull() ?: emptyList()

        val merged = ClipboardHistoryPolicy.mergeAndDeduplicate(
            unpinned = unpinned,
            pinned = pinned,
            other = other,
            includeHeaders = includeHeaders,
            headerRecent = headerRecent,
            headerPinned = headerPinned,
            headerOther = headerOther,
            dedupKey = contentAccessor::dedupKey,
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
