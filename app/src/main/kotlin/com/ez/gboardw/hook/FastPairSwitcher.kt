package com.ez.gboardw.hook

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale
import java.util.Properties

internal enum class PairOutcome {
    /** Leave switching untouched for stock Gboard (e.g. module disabled or missing EN/VI pair). */
    Passthrough,
    /** Switch or toggle succeeded (or was a valid NoOp). */
    Handled,
    /** Switch failed; active session and switcher state were preserved without falling through. */
    Failed,
}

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
    internal data class StateSnapshot(
        val virtualViMode: Boolean,
        val lastPairWasVi: Boolean,
        val pendingVirtualViOnEnActivate: Boolean?,
        val instantToggles: Int,
        val lastEnEntry: Any?,
        val lastViEntry: Any?,
    )

    internal data class SwitchTransaction(
        val action: PairAction,
        val nextVirtualViMode: Boolean,
        val nextLastPairWasVi: Boolean,
        val nextPendingVirtualViOnEnActivate: Boolean?,
        val incrementToggles: Boolean,
        val nextLastEnEntry: Any?,
        val nextLastViEntry: Any?,
    )

    @Volatile var virtualViMode: Boolean = false; private set
    @Volatile var lastPairWasVi: Boolean = false; private set
    @Volatile var pendingVirtualViOnEnActivate: Boolean? = null; private set
    @Volatile var instantToggles: Int = 0; private set
    @Volatile var lastToggleNanos: Long = 0L; private set
    @Volatile private var lastEnEntry: Any? = null
    @Volatile private var lastViEntry: Any? = null

    fun snapshot(): StateSnapshot = StateSnapshot(
        virtualViMode = virtualViMode,
        lastPairWasVi = lastPairWasVi,
        pendingVirtualViOnEnActivate = pendingVirtualViOnEnActivate,
        instantToggles = instantToggles,
        lastEnEntry = lastEnEntry,
        lastViEntry = lastViEntry,
    )

    fun restore(snapshot: StateSnapshot) {
        virtualViMode = snapshot.virtualViMode
        lastPairWasVi = snapshot.lastPairWasVi
        pendingVirtualViOnEnActivate = snapshot.pendingVirtualViOnEnActivate
        instantToggles = snapshot.instantToggles
        lastEnEntry = snapshot.lastEnEntry
        lastViEntry = snapshot.lastViEntry
    }

    fun commit(tx: SwitchTransaction) {
        virtualViMode = tx.nextVirtualViMode
        lastPairWasVi = tx.nextLastPairWasVi
        pendingVirtualViOnEnActivate = tx.nextPendingVirtualViOnEnActivate
        lastEnEntry = tx.nextLastEnEntry
        lastViEntry = tx.nextLastViEntry
        if (tx.incrementToggles) {
            instantToggles++
        }
    }

    fun isViOnEnHost(): Boolean = virtualViMode || pendingVirtualViOnEnActivate == true

    fun effectiveLanguage(hostLang: String): String =
        if (hostLang == "en" && isViOnEnHost()) "vi" else hostLang

    fun isEffectivelyVi(
        enabled: Boolean,
        hostLang: String,
        hostImeId: String,
        configuredIme: String,
    ): Boolean {
        if (!enabled) return false
        if (hostLang == "en" && isViOnEnHost()) return true
        return hostLang == "vi" && hostImeId == configuredIme
    }

    private fun preferredEnOption(options: List<LanguageOption>, currentEntry: Any? = null): LanguageOption? {
        if (currentEntry != null) {
            options.firstOrNull { it.langTag == "en" && it.entry == currentEntry }?.let { return it }
        }
        val remembered = lastEnEntry
        if (remembered != null) {
            options.firstOrNull { it.langTag == "en" && it.entry == remembered }?.let { return it }
        }
        return options.firstOrNull { it.langTag == "en" }
    }

    private fun noChange(action: PairAction): SwitchTransaction = SwitchTransaction(
        action = action,
        nextVirtualViMode = virtualViMode,
        nextLastPairWasVi = lastPairWasVi,
        nextPendingVirtualViOnEnActivate = pendingVirtualViOnEnActivate,
        incrementToggles = false,
        nextLastEnEntry = lastEnEntry,
        nextLastViEntry = lastViEntry,
    )

    /**
     * Plans a short-tap Globe key (-10011) / switchToNextInputMethodEntry transition without
     * mutating state. Call [commit] (or use [executeGlobeShortTap]) once ready to apply.
     */
    fun planGlobeShortTap(
        enabled: Boolean,
        hostLang: String,
        options: List<LanguageOption>,
        currentEntry: Any? = null,
    ): SwitchTransaction {
        if (!enabled) return noChange(PairAction.Passthrough)
        val enOpt = preferredEnOption(options, currentEntry) ?: return noChange(PairAction.Passthrough)
        val firstVi = options.firstOrNull { it.langTag == "vi" } ?: return noChange(PairAction.Passthrough)

        return when (hostLang) {
            "en" -> {
                val nextVi = !isViOnEnHost()
                val rememberedEn = if (currentEntry != null) currentEntry else lastEnEntry ?: enOpt.entry
                val rememberedVi = lastViEntry ?: firstVi.entry
                SwitchTransaction(
                    action = PairAction.InstantToggle(toVi = nextVi),
                    nextVirtualViMode = nextVi,
                    nextLastPairWasVi = nextVi,
                    nextPendingVirtualViOnEnActivate = null,
                    incrementToggles = true,
                    nextLastEnEntry = rememberedEn,
                    nextLastViEntry = rememberedVi,
                )
            }
            "vi" -> {
                // Host started on native ime_vietnamese: move once to EN host so all subsequent
                // EN <-> VI toggles stay instant in-place. Keep primary VI identity when multi-VI
                // layouts (e.g. Telex + VNI) are enabled so Virtual VI stays anchored to primary VI.
                val multiVi = options.count { it.langTag == "vi" } > 1
                val rememberedVi = when {
                    multiVi -> firstVi.entry
                    currentEntry != null -> currentEntry
                    else -> lastViEntry ?: firstVi.entry
                }
                SwitchTransaction(
                    action = PairAction.SwitchHost(enOpt),
                    nextVirtualViMode = false,
                    nextLastPairWasVi = false,
                    nextPendingVirtualViOnEnActivate = false,
                    incrementToggles = false,
                    nextLastEnEntry = enOpt.entry,
                    nextLastViEntry = rememberedVi,
                )
            }
            else -> {
                // Coming back from a long-hold language (JA/RU/KO/ZH): jump straight back into
                // the EN <-> VI pair instead of cycling through other languages.
                SwitchTransaction(
                    action = PairAction.SwitchHost(enOpt),
                    nextVirtualViMode = false,
                    nextLastPairWasVi = lastPairWasVi,
                    nextPendingVirtualViOnEnActivate = lastPairWasVi,
                    incrementToggles = false,
                    nextLastEnEntry = enOpt.entry,
                    nextLastViEntry = lastViEntry,
                )
            }
        }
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
        val tx = planGlobeShortTap(enabled, hostLang, options)
        commit(tx)
        return tx.action
    }

    /**
     * Transactional Globe short-tap: only commits state changes when [switchHost] succeeds
     * (rolling back cleanly if a host switch fails).
     */
    fun executeGlobeShortTap(
        enabled: Boolean,
        hostLang: String,
        options: List<LanguageOption>,
        currentEntry: Any? = null,
        switchHost: (LanguageOption) -> Boolean,
    ): PairAction? {
        val tx = planGlobeShortTap(enabled, hostLang, options, currentEntry)
        return executeTransaction(tx, switchHost)
    }

    /**
     * Plans an explicit selection from the long-hold LanguagePopupMenu without mutating state.
     * Distinguishes multi-variant EN/VI entries via [currentEntry] (or active flags) so selecting
     * en-GB while on en-US issues SwitchHost(en-GB) instead of NoOp.
     */
    fun planPopupSelect(
        enabled: Boolean,
        hostLang: String,
        chosen: LanguageOption,
        options: List<LanguageOption>,
        currentEntry: Any? = null,
    ): SwitchTransaction {
        val isSameEntry = if (currentEntry != null) chosen.entry == currentEntry else chosen.isActive
        if (!enabled) {
            return noChange(if (isSameEntry) PairAction.NoOp else PairAction.SwitchHost(chosen))
        }
        val enOpt = preferredEnOption(options, currentEntry)
        val hasPair = enOpt != null && options.any { it.langTag == "vi" }
        if (!hasPair) {
            return noChange(if (isSameEntry) PairAction.NoOp else PairAction.SwitchHost(chosen))
        }

        val multiEn = options.count { it.langTag == "en" } > 1
        val multiVi = options.count { it.langTag == "vi" } > 1
        val primaryVi = options.firstOrNull { it.langTag == "vi" }

        return when (chosen.langTag) {
            "vi" -> when (hostLang) {
                "en" -> {
                    val activeVirtualVi = if (multiVi) primaryVi?.entry else (lastViEntry ?: primaryVi?.entry)
                    if (!isViOnEnHost()) {
                        val rememberedEn = if (currentEntry != null) currentEntry else lastEnEntry ?: enOpt!!.entry
                        if (!multiVi || chosen.entry == activeVirtualVi) {
                            SwitchTransaction(
                                action = PairAction.InstantToggle(toVi = true),
                                nextVirtualViMode = true,
                                nextLastPairWasVi = true,
                                nextPendingVirtualViOnEnActivate = null,
                                incrementToggles = true,
                                nextLastEnEntry = rememberedEn,
                                nextLastViEntry = chosen.entry,
                            )
                        } else {
                            // User explicitly picked a distinct secondary VI variant (e.g. VNI vs Telex).
                            // Do not overwrite lastViEntry with the secondary variant so Virtual VI
                            // stays anchored to the primary Telex entry.
                            SwitchTransaction(
                                action = PairAction.SwitchHost(chosen),
                                nextVirtualViMode = false,
                                nextLastPairWasVi = true,
                                nextPendingVirtualViOnEnActivate = null,
                                incrementToggles = false,
                                nextLastEnEntry = rememberedEn,
                                nextLastViEntry = lastViEntry ?: primaryVi?.entry,
                            )
                        }
                    } else if (multiVi && chosen.entry != activeVirtualVi) {
                        SwitchTransaction(
                            action = PairAction.SwitchHost(chosen),
                            nextVirtualViMode = false,
                            nextLastPairWasVi = true,
                            nextPendingVirtualViOnEnActivate = null,
                            incrementToggles = false,
                            nextLastEnEntry = lastEnEntry,
                            nextLastViEntry = lastViEntry ?: primaryVi?.entry,
                        )
                    } else {
                        noChange(PairAction.NoOp)
                    }
                }
                "vi" -> {
                    val sameVi = if (currentEntry != null) chosen.entry == currentEntry else (!multiVi || chosen.isActive)
                    if (sameVi) noChange(PairAction.NoOp)
                    else SwitchTransaction(
                        action = PairAction.SwitchHost(chosen),
                        nextVirtualViMode = false,
                        nextLastPairWasVi = true,
                        nextPendingVirtualViOnEnActivate = null,
                        incrementToggles = false,
                        nextLastEnEntry = lastEnEntry,
                        nextLastViEntry = if (multiVi) (lastViEntry ?: primaryVi?.entry) else chosen.entry,
                    )
                }
                else -> {
                    // Load EN host directly in virtual VI mode for the primary VI variant,
                    // or switch host directly for a distinct secondary VI variant.
                    val primaryEntry = if (multiVi) primaryVi?.entry else (lastViEntry ?: primaryVi?.entry)
                    if (multiVi && chosen.entry != primaryEntry) {
                        SwitchTransaction(
                            action = PairAction.SwitchHost(chosen),
                            nextVirtualViMode = false,
                            nextLastPairWasVi = true,
                            nextPendingVirtualViOnEnActivate = null,
                            incrementToggles = false,
                            nextLastEnEntry = lastEnEntry,
                            nextLastViEntry = lastViEntry ?: primaryVi?.entry,
                        )
                    } else {
                        SwitchTransaction(
                            action = PairAction.SwitchHost(enOpt!!),
                            nextVirtualViMode = false,
                            nextLastPairWasVi = true,
                            nextPendingVirtualViOnEnActivate = true,
                            incrementToggles = false,
                            nextLastEnEntry = enOpt.entry,
                            nextLastViEntry = chosen.entry,
                        )
                    }
                }
            }
            "en" -> when (hostLang) {
                "en" -> {
                    val effectiveVi = isViOnEnHost()
                    val sameEn = when {
                        currentEntry != null -> chosen.entry == currentEntry
                        !multiEn -> true
                        effectiveVi -> chosen.entry == (lastEnEntry ?: enOpt!!.entry)
                        else -> chosen.isActive
                    }
                    when {
                        !sameEn -> SwitchTransaction(
                            action = PairAction.SwitchHost(chosen),
                            nextVirtualViMode = false,
                            nextLastPairWasVi = false,
                            nextPendingVirtualViOnEnActivate = false,
                            incrementToggles = false,
                            nextLastEnEntry = chosen.entry,
                            nextLastViEntry = lastViEntry,
                        )
                        effectiveVi -> SwitchTransaction(
                            action = PairAction.InstantToggle(toVi = false),
                            nextVirtualViMode = false,
                            nextLastPairWasVi = false,
                            nextPendingVirtualViOnEnActivate = null,
                            incrementToggles = true,
                            nextLastEnEntry = chosen.entry,
                            nextLastViEntry = lastViEntry,
                        )
                        else -> noChange(PairAction.NoOp)
                    }
                }
                else -> SwitchTransaction(
                    action = PairAction.SwitchHost(chosen),
                    nextVirtualViMode = false,
                    nextLastPairWasVi = false,
                    nextPendingVirtualViOnEnActivate = false,
                    incrementToggles = false,
                    nextLastEnEntry = chosen.entry,
                    nextLastViEntry = lastViEntry,
                )
            }
            else -> {
                // Explicit long-hold selection of another language (JA, RU, KO, ZH, ...).
                val sameOther = hostLang == chosen.langTag &&
                    (if (currentEntry != null) chosen.entry == currentEntry else chosen.isActive)
                if (sameOther) {
                    noChange(PairAction.NoOp)
                } else {
                    val nextLastPair = when (hostLang) {
                        "en" -> isViOnEnHost()
                        "vi" -> true
                        else -> lastPairWasVi
                    }
                    SwitchTransaction(
                        action = PairAction.SwitchHost(chosen),
                        nextVirtualViMode = false,
                        nextLastPairWasVi = nextLastPair,
                        nextPendingVirtualViOnEnActivate = null,
                        incrementToggles = false,
                        nextLastEnEntry = lastEnEntry,
                        nextLastViEntry = lastViEntry,
                    )
                }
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
        currentEntry: Any? = null,
    ): PairAction {
        val tx = planPopupSelect(enabled, hostLang, chosen, options, currentEntry)
        commit(tx)
        return tx.action
    }

    /**
     * Transactional popup selection: only commits state changes when [switchHost] succeeds
     * (rolling back cleanly if a host switch fails).
     */
    fun executePopupSelect(
        enabled: Boolean,
        hostLang: String,
        chosen: LanguageOption,
        options: List<LanguageOption>,
        currentEntry: Any? = null,
        switchHost: (LanguageOption) -> Boolean,
    ): PairAction? {
        val tx = planPopupSelect(enabled, hostLang, chosen, options, currentEntry)
        return executeTransaction(tx, switchHost)
    }

    private fun executeTransaction(
        tx: SwitchTransaction,
        switchHost: (LanguageOption) -> Boolean,
    ): PairAction? = when (val action = tx.action) {
        PairAction.Passthrough, PairAction.NoOp -> action
        is PairAction.InstantToggle -> {
            commit(tx)
            action
        }
        is PairAction.SwitchHost -> {
            val prev = snapshot()
            commit(tx)
            val ok = runCatching { switchHost(action.option) }.getOrDefault(false)
            if (ok) {
                action
            } else {
                restore(prev)
                null
            }
        }
    }

    /**
     * Called when Gboard activates a host LatinIme (or other IME) after a real host switch or field focus.
     * Returns true when the persisted pair state changed and must be saved.
     */
    fun onHostActivated(hostLang: String, currentEntry: Any? = null, hasViEnabled: Boolean = true): Boolean {
        val saved = toProperties()
        applyHostActivated(hostLang, currentEntry, hasViEnabled)
        return toProperties() != saved
    }

    private fun applyHostActivated(hostLang: String, currentEntry: Any?, hasViEnabled: Boolean) {
        if (hostLang == "en") {
            if (currentEntry != null) {
                lastEnEntry = currentEntry
            }
            if (!hasViEnabled) {
                virtualViMode = false
                pendingVirtualViOnEnActivate = null
                lastPairWasVi = false
                return
            }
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
                if (currentEntry != null && lastViEntry == null) {
                    lastViEntry = currentEntry
                }
            }
        }
    }

    fun toProperties(): Properties = Properties().apply {
        setProperty("virtualVi", virtualViMode.toString())
        setProperty("lastPairWasVi", lastPairWasVi.toString())
    }

    fun saveToFile(file: File) {
        runCatching { atomicProperties(file, toProperties()) }
    }

    fun loadFromFile(file: File) {
        if (!file.isFile || file.length() > 4096) return
        val props = Properties()
        runCatching { file.inputStream().use { props.load(it) } }.onFailure { return }
        val restoredVi = props.getProperty("virtualVi", "false") == "true"
        val restoredLast = props.getProperty("lastPairWasVi", restoredVi.toString()) == "true"
        virtualViMode = restoredVi
        lastPairWasVi = restoredLast
        pendingVirtualViOnEnActivate = null
    }

    fun recordToggleDuration(nanos: Long) {
        lastToggleNanos = nanos
    }

    fun resetForDisabled() {
        virtualViMode = false
        lastPairWasVi = false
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

    internal val savedEnglishLabel: String get() = savedEnLabel

    internal fun updateLabelText(currentText: String, isVirtualVi: Boolean, hostLang: String): String? {
        val trimmed = currentText.trim()
        // Only capture savedEnLabel when the host keyboard is actually English so a transition
        // from JA/KO/RU into pending Virtual VI never poisons savedEnLabel with "日本語" etc.
        if (hostLang == "en" && trimmed.isNotEmpty() && trimmed != VI_LABEL) {
            savedEnLabel = trimmed
        }
        return if (isVirtualVi && currentText != VI_LABEL) VI_LABEL else null
    }

    fun onDecoratorUpdated(decorator: Any, isVirtualVi: Boolean, hostLang: String) {
        if (inSelfUpdate) return
        decoratorRef = WeakReference(decorator)
        val spacebar = runCatching { spacebarField.get(decorator) as? View }.getOrNull() ?: return
        spacebarViewRef = WeakReference(spacebar)
        val tv = resolveLabelView(spacebar) ?: return
        val next = updateLabelText(tv.text?.toString().orEmpty(), isVirtualVi, hostLang)
        if (next != null) {
            tv.text = next
        }
    }

    /**
     * Ultra-fast (<50us) label update for the synchronous toggle tap frame: updates the cached
     * TextView text directly without invoking Gboard's reflected SpacebarDecorator.update().
     */
    fun applyLabelFast(isVirtualVi: Boolean, fallbackRoot: View?, captureCurrentAsEn: Boolean = true) {
        val cachedTv = labelViewRef?.get()?.takeIf {
            it.isAttachedToWindow && it.visibility == View.VISIBLE && matchesRoot(it, fallbackRoot)
        }
        val tv = cachedTv ?: run {
            val spacebar = spacebarViewRef?.get()?.takeIf {
                it.isAttachedToWindow && matchesRoot(it, fallbackRoot)
            } ?: fallbackRoot?.let(::findSpacebarKey)
            spacebar?.let(::resolveLabelView)
                ?: labelViewRef?.get()?.takeIf { it.isAttachedToWindow && matchesRoot(it, fallbackRoot) }
        } ?: return
        if (isVirtualVi) {
            if (captureCurrentAsEn) {
                val cur = tv.text?.toString()?.trim().orEmpty()
                if (cur.isNotEmpty() && cur != VI_LABEL) {
                    savedEnLabel = cur
                }
            }
            if (tv.text?.toString() != VI_LABEL) {
                tv.text = VI_LABEL
            }
        } else if (tv.text?.toString() == VI_LABEL) {
            tv.text = savedEnLabel
        }
    }

    /** Deferred decorator refresh after restoring EN mode; guards against detached/stale-root decorators. */
    fun syncDecoratorAfterEnRestore(fallbackRoot: View? = null) {
        val decorator = decoratorRef?.get() ?: return
        val spacebar = runCatching { spacebarField.get(decorator) as? View }.getOrNull() ?: return
        if (!spacebar.isAttachedToWindow || !matchesRoot(spacebar, fallbackRoot)) return
        inSelfUpdate = true
        try {
            runCatching { updateMethod.invoke(decorator) }
        } finally {
            inSelfUpdate = false
        }
    }

    fun applyLabel(isVirtualVi: Boolean, fallbackRoot: View?) {
        if (isVirtualVi) {
            applyLabelFast(isVirtualVi = true, fallbackRoot = fallbackRoot)
        } else {
            syncDecoratorAfterEnRestore(fallbackRoot)
            applyLabelFast(isVirtualVi = false, fallbackRoot = fallbackRoot)
        }
    }

    private fun matchesRoot(view: View, root: View?): Boolean =
        root == null || view === root || isDescendant(view, root)

    private fun resolveLabelView(spacebar: View): TextView? {
        val cached = labelViewRef?.get()
        if (cached != null && cached.isAttachedToWindow && cached.visibility == View.VISIBLE &&
            isDescendant(cached, spacebar)) {
            return cached
        }
        resolveIds(spacebar)
        val found = findVisibleTextView(spacebar, labelId)
            ?: findVisibleTextView(spacebar, labelSupId)
            ?: (if (labelId != 0) spacebar.findViewById<View>(labelId) as? TextView else null)
            ?: (if (labelSupId != 0) spacebar.findViewById<View>(labelSupId) as? TextView else null)
            ?: findFirstTextView(spacebar, requireVisible = true)
            ?: findFirstTextView(spacebar, requireVisible = false)
        if (found != null) {
            labelViewRef = WeakReference(found)
        }
        return found
    }

    private fun findVisibleTextView(spacebar: View, id: Int): TextView? {
        if (id == 0) return null
        val tv = spacebar.findViewById<View>(id) as? TextView ?: return null
        return if (tv.visibility == View.VISIBLE) tv else null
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

    private fun findFirstTextView(node: View, requireVisible: Boolean): TextView? {
        if (node is TextView && (!requireVisible || node.visibility == View.VISIBLE)) return node
        if (node is ViewGroup) {
            for (i in 0 until node.childCount) {
                val found = findFirstTextView(node.getChildAt(i), requireVisible)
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

        /**
         * Resolves the decorator's effective host language during synchronous host switches where
         * [lastLanguage] has not yet updated:
         * - Switching away from English (e.g. EN -> JA): trust [targetSwitchLang] so an incoming
         *   non-English decorator is never misclassified as English.
         * - Switching into English (e.g. JA -> EN / pending Virtual VI): classify as "en" once
         *   [liveEntryLang] has flipped to "en" (or is unavailable), never while [liveEntryLang]
         *   is still non-English.
         * - Outside an in-flight switch: prefer live [liveEntryLang], falling back to [lastLanguage].
         */
        internal fun resolveHostLanguage(
            lastLanguage: String,
            targetSwitchLang: String? = null,
            liveEntryLang: String? = null,
        ): String {
            val target = targetSwitchLang?.lowercase(Locale.ROOT).orEmpty()
            val live = liveEntryLang?.lowercase(Locale.ROOT).orEmpty()
            if (target.isNotEmpty()) {
                if (target != "en") return target
                return if (live.isEmpty() || live == "en") "en" else live
            }
            return live.ifEmpty { lastLanguage }
        }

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

internal data class DeferredTogglePlan(
    val toVi: Boolean,
    val finishComposing: Boolean,
    val resetHostContext: Boolean,
    val refreshBeforeAndStrip: Boolean,
    val syncSpacebarDecorator: Boolean,
    val handOffHostNextWord: Boolean,
    val clearStripForce: Boolean,
)

/**
 * Coordinates the next-frame cleanup runnable after an instant EN <-> VI toggle with any
 * burst keystrokes or Shift taps arriving before the Looper tick runs:
 * - EN -> VI + Shift tap keeps composing finish & strip refresh intact while skipping
 *   resetHostInputContext so the user's manual Shift stays armed.
 * - EN -> VI + mutating keystroke cancels the deferred cleanup immediately.
 * - VI -> EN + English keystroke skips handOffToHostNextWord/clearForce so in-progress
 *   English typing and candidates are never wiped, while still syncing the spacebar decorator.
 * - VI -> EN + Shift tap skips resetInputContext so manual Shift stays armed, clearing any
 *   stale VI strip via clearForce instead.
 */
internal class InstantToggleGuard {
    private var gen = 0L
    private var pendingToVi: Boolean? = null
    private var sawControlPress = false
    private var sawMutatingPress = false

    val currentGen: Long get() = gen

    fun begin(toVi: Boolean): Long {
        gen++
        pendingToVi = toVi
        sawControlPress = false
        sawMutatingPress = false
        return gen
    }

    fun cancel(): Long {
        gen++
        pendingToVi = null
        sawControlPress = false
        sawMutatingPress = false
        return gen
    }

    /** Returns true when the caller should remove the queued deferred Runnable immediately. */
    fun onUserKeyPress(isNonInsertingControl: Boolean): Boolean {
        val toVi = pendingToVi ?: return false
        if (isNonInsertingControl) {
            sawControlPress = true
            return false
        }
        sawMutatingPress = true
        if (toVi) {
            gen++
            pendingToVi = null
            sawControlPress = false
            sawMutatingPress = false
            return true
        }
        return false
    }

    fun consume(expectedGen: Long, hadStrip: Boolean, supportsSuggestions: Boolean): DeferredTogglePlan? {
        val toVi = pendingToVi ?: return null
        if (expectedGen != gen) return null
        val control = sawControlPress
        val mutating = sawMutatingPress
        pendingToVi = null
        sawControlPress = false
        sawMutatingPress = false
        return if (toVi) {
            DeferredTogglePlan(
                toVi = true,
                finishComposing = !mutating,
                resetHostContext = !mutating && !control,
                refreshBeforeAndStrip = true,
                syncSpacebarDecorator = false,
                handOffHostNextWord = false,
                clearStripForce = false,
            )
        } else {
            DeferredTogglePlan(
                toVi = false,
                finishComposing = false,
                resetHostContext = false,
                refreshBeforeAndStrip = false,
                syncSpacebarDecorator = true,
                handOffHostNextWord = !mutating && !control && supportsSuggestions,
                clearStripForce = hadStrip && !mutating && (!supportsSuggestions || control),
            )
        }
    }
}
