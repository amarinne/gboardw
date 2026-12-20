package com.ez.gboardw.hook

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale

internal sealed class PairAction {
    /** Leave Globe/selection untouched for stock Gboard (e.g., module disabled or missing EN/VI pair). */
    object Passthrough : PairAction()

    /** Target language is already active; do nothing. */
    object NoOp : PairAction()

    /** Instant (<1ms) in-place toggle between EN and VI on the live English LatinIme host. */
    data class InstantToggle(val toVi: Boolean) : PairAction()

    /** Perform a real Gboard InputMethodEntryManager switch (for non-pair languages or initial EN handoff). */
    data class SwitchHost(val option: LanguageOption) : PairAction()
}

/**
 * Locks short-tap language switching to the EN <-> VI pair while keeping both engines warm:
 * - Gboard's live LatinIme(en) + Delight5 English engine stays loaded in memory.
 * - GboardW's native Vikey Telex ComposerSession attaches/detaches in-place on that same LatinIme.
 * - Short-tap Globe toggles EN <-> VI in <1 ms with zero InputBundle/View/Decoder teardown.
 * - Non-EN/VI languages (JA, RU, KO, ZH, etc.) are loaded only via long-hold LanguagePopupMenu;
 *   short-tapping Globe from any non-pair language returns directly to the EN <-> VI pair.
 */
internal class FastPairSwitcher {
    @Volatile var virtualViMode: Boolean = false; private set
    @Volatile var lastPairWasVi: Boolean = false; private set
    @Volatile var pendingVirtualViOnEnActivate: Boolean? = null; private set
    @Volatile var instantToggles: Int = 0; private set
    @Volatile var lastToggleNanos: Long = 0L; private set

    fun effectiveLanguage(hostLang: String): String =
        if (hostLang == "en" && virtualViMode) "vi" else hostLang

    fun isEffectivelyVi(
        enabled: Boolean,
        hostLang: String,
        hostImeId: String,
        configuredIme: String,
    ): Boolean {
        if (!enabled) return false
        if (hostLang == "en" && virtualViMode) return true
        return hostLang == "vi" && hostImeId == configuredIme
    }

    /**
     * Handles a short-tap Globe key (-10011) / switchToNextInputMethodEntry event.
     * Always locks switching to the EN <-> VI pair when both languages are enabled.
     */
    fun onGlobeShortTap(
        enabled: Boolean,
        hostLang: String,
        options: List<LanguageOption>,
    ): PairAction {
        if (!enabled) return PairAction.Passthrough
        val enOpt = options.firstOrNull { it.langTag == "en" } ?: return PairAction.Passthrough
        if (options.none { it.langTag == "vi" }) return PairAction.Passthrough

        return when (hostLang) {
            "en" -> {
                val nextVi = !virtualViMode
                virtualViMode = nextVi
                lastPairWasVi = nextVi
                pendingVirtualViOnEnActivate = null
                instantToggles++
                PairAction.InstantToggle(toVi = nextVi)
            }
            "vi" -> {
                // Host started on native ime_vietnamese: move once to EN host so all subsequent
                // EN <-> VI toggles stay instant in-place.
                virtualViMode = false
                lastPairWasVi = false
                pendingVirtualViOnEnActivate = false
                PairAction.SwitchHost(enOpt)
            }
            else -> {
                // Coming back from a long-hold language (JA/RU/KO/ZH): jump straight back into
                // the EN <-> VI pair instead of cycling through other languages.
                virtualViMode = false
                pendingVirtualViOnEnActivate = lastPairWasVi
                PairAction.SwitchHost(enOpt)
            }
        }
    }

    /**
     * Handles an explicit selection from the long-hold LanguagePopupMenu.
     * EN/VI selections while already on the EN host toggle instantaneously; non-pair languages
     * switch the Gboard host normally.
     */
    fun onPopupSelect(
        enabled: Boolean,
        hostLang: String,
        chosen: LanguageOption,
        options: List<LanguageOption>,
    ): PairAction {
        if (!enabled) {
            return if (chosen.isActive) PairAction.NoOp else PairAction.SwitchHost(chosen)
        }
        val enOpt = options.firstOrNull { it.langTag == "en" }
        val hasPair = enOpt != null && options.any { it.langTag == "vi" }
        if (!hasPair) {
            return if (chosen.isActive) PairAction.NoOp else PairAction.SwitchHost(chosen)
        }

        return when (chosen.langTag) {
            "vi" -> when (hostLang) {
                "en" -> if (!virtualViMode) {
                    virtualViMode = true
                    lastPairWasVi = true
                    pendingVirtualViOnEnActivate = null
                    instantToggles++
                    PairAction.InstantToggle(toVi = true)
                } else {
                    PairAction.NoOp
                }
                "vi" -> PairAction.NoOp
                else -> {
                    // Load EN host directly in virtual VI mode so subsequent swaps stay instant.
                    virtualViMode = false
                    lastPairWasVi = true
                    pendingVirtualViOnEnActivate = true
                    PairAction.SwitchHost(enOpt!!)
                }
            }
            "en" -> when (hostLang) {
                "en" -> if (virtualViMode) {
                    virtualViMode = false
                    lastPairWasVi = false
                    pendingVirtualViOnEnActivate = null
                    instantToggles++
                    PairAction.InstantToggle(toVi = false)
                } else {
                    PairAction.NoOp
                }
                else -> {
                    virtualViMode = false
                    lastPairWasVi = false
                    pendingVirtualViOnEnActivate = false
                    PairAction.SwitchHost(chosen)
                }
            }
            else -> {
                // Explicit long-hold selection of another language (JA, RU, KO, ZH, ...).
                if (hostLang == "en") {
                    lastPairWasVi = virtualViMode
                } else if (hostLang == "vi") {
                    lastPairWasVi = true
                }
                virtualViMode = false
                pendingVirtualViOnEnActivate = null
                if (hostLang == chosen.langTag && chosen.isActive) PairAction.NoOp
                else PairAction.SwitchHost(chosen)
            }
        }
    }

    /** Called when Gboard activates a host LatinIme (or other IME) after a real host switch or field focus. */
    fun onHostActivated(hostLang: String) {
        if (hostLang == "en") {
            val pending = pendingVirtualViOnEnActivate
            if (pending != null) {
                virtualViMode = pending
                pendingVirtualViOnEnActivate = null
            }
            lastPairWasVi = virtualViMode
        } else {
            virtualViMode = false
            pendingVirtualViOnEnActivate = null
            if (hostLang == "vi") {
                lastPairWasVi = true
            }
        }
    }

    fun recordToggleDuration(nanos: Long) {
        lastToggleNanos = nanos
    }

    fun resetForDisabled() {
        virtualViMode = false
        pendingVirtualViOnEnActivate = null
    }
}

/**
 * Synchronizes Gboard's spacebar language label in-place ("English" <-> "Tiếng Việt")
 * in <0.1 ms when toggling Virtual VI Mode on the live English LatinIme host.
 */
internal class SpacebarLabelController(
    private val updateMethod: Method,
    private val spacebarField: Field,
) {
    private var decoratorRef: WeakReference<Any>? = null
    private var spacebarViewRef: WeakReference<View>? = null
    private var labelViewRef: WeakReference<TextView>? = null
    private var savedEnLabel: String = "English"
    private var labelIdsResolved = false
    private var labelSupId = 0
    private var labelId = 0
    private var spacePosId = 0
    private var inSelfUpdate = false

    fun onDecoratorUpdated(decorator: Any, isVirtualVi: Boolean, hostLang: String) {
        if (inSelfUpdate) return
        decoratorRef = WeakReference(decorator)
        val spacebar = runCatching { spacebarField.get(decorator) as? View }.getOrNull() ?: return
        spacebarViewRef = WeakReference(spacebar)
        val tv = resolveLabelView(spacebar) ?: return
        if (isVirtualVi) {
            val current = tv.text?.toString()?.trim().orEmpty()
            if (current.isNotEmpty() && current != VI_LABEL) {
                savedEnLabel = current
            }
            if (tv.text?.toString() != VI_LABEL) {
                tv.text = VI_LABEL
            }
        } else if (hostLang == "en") {
            val current = tv.text?.toString()?.trim().orEmpty()
            if (current.isNotEmpty() && current != VI_LABEL) {
                savedEnLabel = current
            }
        }
    }

    fun applyLabel(isVirtualVi: Boolean, fallbackRoot: View?) {
        val spacebar = spacebarViewRef?.get()?.takeIf { it.isAttachedToWindow }
            ?: fallbackRoot?.let(::findSpacebarKey)
        if (isVirtualVi) {
            val tv = spacebar?.let(::resolveLabelView) ?: labelViewRef?.get()?.takeIf { it.isAttachedToWindow }
            if (tv != null) {
                val cur = tv.text?.toString()?.trim().orEmpty()
                if (cur.isNotEmpty() && cur != VI_LABEL) {
                    savedEnLabel = cur
                }
                if (tv.text?.toString() != VI_LABEL) {
                    tv.text = VI_LABEL
                }
            }
        } else {
            val decorator = decoratorRef?.get()
            if (decorator != null) {
                inSelfUpdate = true
                try {
                    runCatching { updateMethod.invoke(decorator) }
                } finally {
                    inSelfUpdate = false
                }
            }
            val tv = spacebar?.let(::resolveLabelView) ?: labelViewRef?.get()?.takeIf { it.isAttachedToWindow }
            if (tv != null && tv.text?.toString() == VI_LABEL) {
                tv.text = savedEnLabel
            }
        }
    }

    private fun resolveLabelView(spacebar: View): TextView? {
        val cached = labelViewRef?.get()
        if (cached != null && cached.isAttachedToWindow && isDescendant(cached, spacebar)) {
            return cached
        }
        resolveIds(spacebar)
        val found = (if (labelSupId != 0) spacebar.findViewById<View>(labelSupId) as? TextView else null)
            ?: (if (labelId != 0) spacebar.findViewById<View>(labelId) as? TextView else null)
            ?: findFirstTextView(spacebar)
        if (found != null) {
            labelViewRef = WeakReference(found)
        }
        return found
    }

    private fun findSpacebarKey(root: View): View? {
        resolveIds(root)
        if (spacePosId == 0) return null
        return root.findViewById<View>(spacePosId)?.also { spacebarViewRef = WeakReference(it) }
    }

    private fun resolveIds(view: View) {
        if (labelIdsResolved) return
        labelIdsResolved = true
        val res = view.context.resources
        labelSupId = res.getIdentifier("label_sup", "id", EngineHook.TARGET)
        labelId = res.getIdentifier("label", "id", EngineHook.TARGET)
        spacePosId = res.getIdentifier("key_pos_space", "id", EngineHook.TARGET)
    }

    private fun findFirstTextView(node: View): TextView? {
        if (node is TextView) return node
        if (node is ViewGroup) {
            for (i in 0 until node.childCount) {
                val found = findFirstTextView(node.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun isDescendant(child: View, ancestor: View): Boolean {
        var p = child.parent
        while (p is View) {
            if (p === ancestor) return true
            p = p.parent
        }
        return false
    }

    companion object {
        const val VI_LABEL = "Tiếng Việt"

        fun from(access: Access): SpacebarLabelController? {
            val updateMethod = access.optionalMethod("spacebarUpdate") ?: return null
            val owner = updateMethod.declaringClass
            val spacebarField = owner.declaredFields.singleOrNull {
                !Modifier.isStatic(it.modifiers) &&
                    it.type.name == "com.google.android.libraries.inputmethod.widgets.SoftKeyView"
            }?.apply { isAccessible = true } ?: return null
            return SpacebarLabelController(updateMethod, spacebarField)
        }
    }
}
