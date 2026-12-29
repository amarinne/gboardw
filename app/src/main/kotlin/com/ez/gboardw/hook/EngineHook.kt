package com.ez.gboardw.hook

import android.Manifest
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.SparseArray
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.ez.gboardw.engine.GuardedHost
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale
import java.util.Properties
import java.util.function.Consumer
import org.json.JSONObject

class EngineHook : XposedModule() {
    @Volatile private var processName = ""
    @Volatile private var processHooked = false
    @Volatile private var session: ComposerSession? = null
    @Volatile private var enabled = false
    @Volatile private var configuredIme = ""
    @Volatile private var lastIme = ""
    @Volatile private var lastLanguage = ""
    @Volatile private var resolution = "starting"
    @Volatile private var generation = ""
    @Volatile private var baseApkFile: File? = null
    @Volatile private var baseSha = ""
    @Volatile private var scanCount = 0
    @Volatile private var bridgeCount = 0
    @Volatile private var reason = ""
    @Volatile private var candidates = 0
    @Volatile private var attempts = 0
    @Volatile private var attachInstallMs = -1L
    @Volatile private var totalExecutions = 0
    @Volatile private var totalReads = 0
    @Volatile private var totalWrites = 0
    @Volatile private var totalBegins = 0
    @Volatile private var totalAdoptions = 0
    @Volatile private var totalSelects = 0
    @Volatile private var totalRetires = 0
    @Volatile private var totalExternalClears = 0
    @Volatile private var totalReadNanos = 0L
    @Volatile private var totalDispatchNanos = 0L
    @Volatile private var maxDispatchNanos = 0L
    @Volatile private var suggestionsAccepted = 0
    @Volatile private var clipsPasted = 0
    @Volatile private var clipsDismissed = 0
    @Volatile private var longClipsCaptured = 0
    @Volatile private var pastesRewritten = 0
    @Volatile private var chunkedCommits = 0
    @Volatile private var nativePasteHooked = false
    @Volatile private var pasteSwipeHooked = false
    @Volatile private var autoPaste: AutoPasteController? = null
    private var pasteChipSwipe: PasteChipSwipeController? = null
    private val longClipCache = LongClipCache()
    @Volatile private var clipboardHistoryHooked = false
    @Volatile private var clipboardAdapterTrimHooked = false
    @Volatile private var clipboardCaptureHooked = false
    @Volatile private var clipboardPasteHooked = false
    @Volatile private var icChunkCommitHooked = false
    @Volatile private var icChunkReplaceHooked = false
    @Volatile private var nativeCandidates: NativeCandidateBridge? = null
    @Volatile private var autoCapBridge: AutoCapBridge? = null
    @Volatile private var editorCandidatesHooked = false
    @Volatile private var editorAutoCapHooked = false
    @Volatile private var autoCapPrefEnabled = true
    private var prefListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    @Volatile private var globeThrottleLatinHooked = false
    @Volatile private var globeThrottleCjkHooked = false
    @Volatile private var subtypeDeferHooked = false
    @Volatile private var viewPoolPreserveHooked = false
    @Volatile private var viDecoderDeferHooked = false
    @Volatile private var fastPairHooked = false
    @Volatile private var spacebarHooked = false
    private val hookedEditorClasses = HashSet<Class<*>>()
    private val hookedCandidateUpdateMethods = HashSet<Method>()
    private val hookedCandidateAppendMethods = HashSet<Method>()
    private val hookedAutoCapMethods = HashSet<Method>()
    @Volatile private var lastHostCandidateTapMs = 0L
    @Volatile private var directory: File? = null
    @Volatile private var imsRef: WeakReference<InputMethodService>? = null
    @Volatile private var lastInputViewRef: WeakReference<View>? = null
    @Volatile private var activeImeRef: WeakReference<Any>? = null
    @Volatile private var activeEditorInfo: EditorInfo? = null
    @Volatile private var currentEditorInfo: EditorInfo? = null
    @Volatile private var installedAccess: Access? = null
    @Volatile private var managerFieldRef: Field? = null
    @Volatile private var predictor: VietnamesePredictor? = null
    @Volatile private var mainHandler: Handler? = null
    @Volatile private var stripBar: SuggestionStripBar? = null
    @Volatile private var languageSwitcher: LanguageSwitcher? = null
    private var languagePopup: LanguagePopupMenu? = null
    @Volatile private var switchAccelerator: SwitchAccelerator? = null
    private val fastPair = FastPairSwitcher()
    @Volatile private var spacebarController: SpacebarLabelController? = null
    private val hostSwitch = HostSwitchScope()
    private var lastCommittedWord = ""
    private var stripSyncGen = 0L
    private val toggleGuard = InstantToggleGuard()
    private val switchLoaderGate = LanguageSwitchLoaderGate()
    private var deferredStripRunnable: Runnable? = null
    private var deferredToggleRunnable: Runnable? = null
    private var pendingExplicitViToEnSwitch = false
    @Volatile private var lastFacilitatorRef: WeakReference<Any>? = null

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        processName = param.processName
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != TARGET || processName != TARGET) return
        if (processHooked) return
        processHooked = true
        hook(Application::class.java.getDeclaredMethod("attach", Context::class.java)).intercept { chain ->
            val result = chain.proceed()
            val context = chain.args[0] as Context
            runCatching { initialize(context, param.classLoader) }.onFailure {
                resolution = "initialization_failed:" + it.javaClass.simpleName
                log(resolution)
            }
            result
        }
        hookInputMethodServiceUi()
    }

    private fun hookInputMethodServiceUi() {
        runCatching {
            hook(InputMethodService::class.java.getDeclaredMethod("setInputView", View::class.java)).intercept { chain ->
                val result = chain.proceed()
                val ims = chain.thisObject as? InputMethodService
                val view = chain.args.getOrNull(0) as? View
                if (ims != null && view != null) {
                    imsRef = WeakReference(ims)
                    lastInputViewRef = WeakReference(view)
                    runCatching {
                        tryAttachStrip(ims, view)
                        if (isVirtualViActive()) {
                            spacebarController?.applyLabelFast(isVirtualVi = true, fallbackRoot = view, captureCurrentAsEn = false)
                        }
                        scheduleStripRefresh()
                    }
                }
                result
            }
            hook(InputMethodService::class.java.getDeclaredMethod("onWindowShown")).intercept { chain ->
                val result = chain.proceed()
                val ims = chain.thisObject as? InputMethodService
                if (ims != null) {
                    imsRef = WeakReference(ims)
                    runCatching {
                        tryAttachStrip(ims, lastInputViewRef?.get())
                        autoPaste?.activeClipInfo(liveEditorInfo())
                        if (isVirtualViActive()) {
                            spacebarController?.applyLabelFast(isVirtualVi = true, fallbackRoot = lastInputViewRef?.get())
                        }
                        scheduleStripRefresh()
                    }
                }
                result
            }
            hook(
                InputMethodService::class.java.getDeclaredMethod(
                    "onStartInput", EditorInfo::class.java, Boolean::class.javaPrimitiveType
                )
            ).intercept { chain ->
                val ims = chain.thisObject as? InputMethodService
                if (ims != null) imsRef = WeakReference(ims)
                val editor = chain.args.getOrNull(0) as? EditorInfo
                currentEditorInfo = editor
                if (editor != null) {
                    runCatching {
                        if (!ClipPrivacyPolicy.allowsCapture(editor)) {
                            autoPaste?.clearCachedClip()
                        }
                        val cur = session
                        if (cur != null) {
                            when (InputPolicy.sessionPolicyAction(
                                inputType = editor.inputType,
                                imeOptions = editor.imeOptions,
                                currentSuggestionsAllowed = cur.suggestionsAllowed,
                                currentLearningAllowed = cur.learningAllowed,
                            )) {
                                InputPolicy.SessionPolicyAction.END -> endSession(finish = false)
                                InputPolicy.SessionPolicyAction.RECREATE -> {
                                    val ime = cur.ime
                                    val access = installedAccess
                                    val mgrField = managerFieldRef
                                    endSession(finish = false)
                                    if (isEffectivelyVi() && access != null && mgrField != null) {
                                        val nextSuggestions = InputPolicy.supportsSuggestions(editor.inputType)
                                        val nextLearning = InputPolicy.supportsLearning(editor.inputType, editor.imeOptions)
                                        session = createSessionFor(ime, access, mgrField, nextSuggestions, nextLearning)
                                        scheduleStripRefresh()
                                    }
                                }
                                InputPolicy.SessionPolicyAction.KEEP -> Unit
                            }
                        }
                    }
                }
                chain.proceed()
            }
            hook(
                InputMethodService::class.java.getDeclaredMethod(
                    "onStartInputView", EditorInfo::class.java, Boolean::class.javaPrimitiveType
                )
            ).intercept { chain ->
                val editor = chain.args.getOrNull(0) as? EditorInfo
                if (editor != null) currentEditorInfo = editor
                val result = chain.proceed()
                val ims = chain.thisObject as? InputMethodService
                if (ims != null) {
                    imsRef = WeakReference(ims)
                    runCatching {
                        tryAttachStrip(ims, lastInputViewRef?.get())
                        autoPaste?.activeClipInfo(liveEditorInfo())
                        if (isVirtualViActive()) {
                            spacebarController?.applyLabelFast(isVirtualVi = true, fallbackRoot = lastInputViewRef?.get())
                        }
                        scheduleStripRefresh()
                    }
                }
                result
            }
            hook(InputMethodService::class.java.getDeclaredMethod("onFinishInput")).intercept { chain ->
                runCatching {
                    cancelDeferredToggle()
                    currentEditorInfo = null
                    activeEditorInfo = null
                    autoPaste?.clearCachedClip()
                }
                chain.proceed()
            }
            hook(InputMethodService::class.java.getDeclaredMethod("onWindowHidden")).intercept { chain ->
                runCatching {
                    languagePopup?.dismiss()
                    pasteChipSwipe?.flushAndReset()
                    clearLanguageLoadingOnMain()
                }
                chain.proceed()
            }
            hook(
                InputMethodService::class.java.getDeclaredMethod(
                    "onFinishInputView", Boolean::class.javaPrimitiveType
                )
            ).intercept { chain ->
                runCatching {
                    cancelDeferredToggle()
                    cancelDeferredStripSync()
                    languagePopup?.dismiss()
                    pasteChipSwipe?.flushAndReset()
                    clearLanguageLoadingOnMain()
                    autoPaste?.clearCachedClip()
                    lastCommittedWord = ""
                    predictor?.flushAsync()
                }
                chain.proceed()
            }
        }.onFailure { log("ui_hook_error:" + it.javaClass.simpleName) }
    }

    private fun tryAttachStrip(ims: InputMethodService?, fallbackView: View?): Boolean {
        val bar = ensureStripBar()
        val decor = runCatching { ims?.window?.window?.decorView }.getOrNull()
        if (decor != null && bar.attach(decor)) return true
        if (fallbackView != null && bar.attach(fallbackView)) return true
        return false
    }

    private fun ensureStripBar(): SuggestionStripBar {
        stripBar?.let { return it }
        return SuggestionStripBar().also { stripBar = it }
    }

    private fun clearLanguageLoadingOnMain() {
        switchLoaderGate.markSettled()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stripBar?.clearLanguageLoading()
        } else {
            mainHandler?.post { stripBar?.clearLanguageLoading() }
        }
    }

    private fun scheduleLanguageLoadingIfPending(token: Long) {
        if (!switchLoaderGate.isPending(token)) return
        mainHandler?.post {
            if (!switchLoaderGate.isPending(token)) return@post
            runCatching {
                tryAttachStrip(imsRef?.get(), lastInputViewRef?.get())
                ensureStripBar().showLanguageLoading(delayMs = 90L)
            }
        }
    }

    private fun isEffectivelyVi(): Boolean =
        fastPair.isEffectivelyVi(enabled, lastLanguage, lastIme, configuredIme)

    private fun isVirtualViActive(): Boolean =
        enabled && lastLanguage == "en" && fastPair.isViOnEnHost()

    private fun isVirtualViOrPending(): Boolean =
        isVirtualViActive() || (enabled && fastPair.pendingVirtualViOnEnActivate == true &&
            (lastLanguage == "en" || hostSwitch.next?.language?.equals("en", ignoreCase = true) == true))

    private fun liveEditorInfo(): EditorInfo? =
        currentEditorInfo ?: activeEditorInfo ?: runCatching { imsRef?.get()?.currentInputEditorInfo }.getOrNull()

    private fun persistPairStateAsync() {
        val dir = directory ?: return
        val props = fastPair.toProperties()
        predictor?.submitBackground {
            runCatching { atomicProperties(File(dir, PAIR_STATE_FILE), props) }
        }
    }

    private fun liveHostLanguage(switcher: LanguageSwitcher?): String {
        val current = switcher?.currentLocale()?.language?.lowercase(Locale.ROOT)
        return if (!current.isNullOrEmpty()) current else lastLanguage
    }

    private fun ensureLanguagePopup(): LanguagePopupMenu {
        languagePopup?.let { return it }
        return LanguagePopupMenu(
            switcherProvider = { languageSwitcher },
            activeLanguageProvider = { fastPair.effectiveLanguage(liveHostLanguage(languageSwitcher)) },
            onSwitching = { option ->
                val loaderToken = switchLoaderGate.begin()
                if (option.langTag != "vi") {
                    val explicitViToEn = isEffectivelyVi() && option.langTag == "en"
                    runCatching { endSession(finish = true, finishForSwitch = explicitViToEn) }
                }
                scheduleLanguageLoadingIfPending(loaderToken)
            },
            onSwitched = { scheduleStripRefresh() },
            onSelectOption = { chosen, options ->
                val switcher = languageSwitcher
                if (switcher == null) PairOutcome.Passthrough
                else {
                    val liveHostLang = liveHostLanguage(switcher)
                    val currentEntry = switcher.currentEntry()
                    val tx = fastPair.planPopupSelect(enabled, liveHostLang, chosen, options, currentEntry)
                    executePairTransaction(tx, switcher, showLoader = true, liveHostLang = liveHostLang)
                }
            },
            loaderGate = switchLoaderGate,
        ).also { languagePopup = it }
    }

    private fun createSessionFor(
        ime: Any,
        access: Access,
        managerField: Field,
        suggestionsAllowed: Boolean,
        learningAllowed: Boolean,
    ): ComposerSession {
        var created: ComposerSession? = null
        created = ComposerSession(
            ime = ime,
            manager = requireNotNull(managerField.get(ime)),
            access = access,
            suggestionsAllowed = suggestionsAllowed,
            learningAllowed = learningAllowed,
            onStateChange = { created?.let(::onComposerStateChanged) },
            onWordCommitted = { prev, word ->
                lastCommittedWord = word
                if (learningAllowed && prev.isNotEmpty() && word.isNotEmpty()) {
                    predictor?.recordPair(prev, word)
                }
            },
            onSpaceCommitted = { scheduleDeferredStripSync(triggerHostNextWord = true) },
            onBoundaryReset = { lastCommittedWord = "" },
            onSuggestionUndone = { prev ->
                lastCommittedWord = prev
            },
            onExternalContextChanged = {
                cancelDeferredStripSync()
                lastCommittedWord = ""
                autoCapBridge?.reset()
                nativeCandidates?.clear(ime)
            },
            onAutoCapSync = { before, caret ->
                syncAutoCapFor(ime, before, caret)
            },
        ) { callback ->
            GuardedHost(AndroidEditor(ime, callback, access))
        }
        return created
    }

    private fun cancelDeferredToggle() {
        toggleGuard.cancel()
        deferredToggleRunnable?.let { mainHandler?.removeCallbacks(it) }
        deferredToggleRunnable = null
    }

    /**
     * Classifies a host LatinIme.handle() event when no ComposerSession is active (English mode):
     * returns null for non-PRESS phases or Globe (-10011), true for non-inserting controls (Shift/Caps),
     * and false for real key presses.
     */
    private fun classifyHostKeyPress(event: Any?, access: Access?): Boolean? {
        if (event == null || access == null) return null
        return runCatching {
            val kind = access.field("eventKind").get(event)
            if (kind !== access.field("press").get(null)) return null
            val actions = access.field("actions").get(event) as? Array<*> ?: return false
            val action = actions.singleOrNull() ?: return false
            val code = access.field("code").getInt(action)
            if (code == GlobeThrottlePolicy.GLOBE_KEY_CODE) return null
            InputPolicy.isNonInsertingControl(code)
        }.getOrNull()
    }

    private fun performInstantPairToggle(toVi: Boolean, liveHostLang: String = lastLanguage) {
        val startNs = System.nanoTime()
        cancelDeferredToggle()
        if (lastLanguage.isEmpty() && liveHostLang == "en") {
            lastLanguage = "en"
        }
        val ime = activeImeRef?.get() ?: session?.ime
        val capturedEditor = liveEditorInfo()
        val capturedConn = runCatching { imsRef?.get()?.currentInputConnection }.getOrNull()
        val access = installedAccess
        val mgrField = managerFieldRef
        if (toVi) {
            cancelDeferredStripSync()
            if (ime != null) {
                nativeCandidates?.let { ensureEditorCandidateHooks(ime, it) }
                ensureEditorAutoCapHook(ime)
            }
            if (session == null && ime != null && capturedEditor != null && access != null && mgrField != null &&
                InputPolicy.supportsField(capturedEditor.inputType)) {
                val suggestionsAllowed = InputPolicy.supportsSuggestions(capturedEditor.inputType)
                val learningAllowed = InputPolicy.supportsLearning(capturedEditor.inputType, capturedEditor.imeOptions)
                session = createSessionFor(ime, access, mgrField, suggestionsAllowed, learningAllowed)
            }
            if (ime != null && session?.suggestionsAllowed == true) {
                nativeCandidates?.claimStripForWord(ime)
            }
            spacebarController?.applyLabelFast(isVirtualVi = true, fallbackRoot = lastInputViewRef?.get())
            val execBefore = session?.executions ?: 0
            val gen = toggleGuard.begin(toVi = true)
            val task = Runnable {
                deferredToggleRunnable = null
                val plan = toggleGuard.consume(gen, hadStrip = false, supportsSuggestions = false) ?: return@Runnable
                if (!enabled || !isVirtualViActive()) return@Runnable
                val curSession = session
                if (ime != null && activeImeRef?.get() !== ime && curSession?.ime !== ime) return@Runnable
                if (capturedEditor != null && liveEditorInfo() !== capturedEditor) return@Runnable
                val liveConn = runCatching { imsRef?.get()?.currentInputConnection }.getOrNull()
                if (capturedConn != null && liveConn !== capturedConn) return@Runnable
                val userTyped = curSession != null && curSession.executions != execBefore
                if (!userTyped && plan.finishComposing) {
                    runCatching { liveConn?.finishComposingText() }
                    if (plan.resetHostContext && ime != null) {
                        nativeCandidates?.resetHostInputContext(ime)
                    }
                }
                if (plan.refreshBeforeAndStrip) {
                    if (curSession != null && curSession.ime === ime) {
                        curSession.refreshBeforeFromEditor()
                    }
                    refreshStripNow(triggerHostNextWord = false)
                }
            }
            deferredToggleRunnable = task
            mainHandler?.post(task)
        } else {
            autoCapBridge?.reset()
            val hadStrip = if (session != null) {
                runCatching {
                    endSession(finish = true, finishForSwitch = true, clearStripSync = false)
                }.onFailure { failSession(it) }.getOrDefault(false)
            } else {
                nativeCandidates?.releaseOwnershipWithoutHostCall() ?: false
            }
            spacebarController?.applyLabelFast(isVirtualVi = false, fallbackRoot = lastInputViewRef?.get())
            val supportsSuggestions = capturedEditor != null && InputPolicy.supportsSuggestions(capturedEditor.inputType)
            val gen = toggleGuard.begin(toVi = false)
            val task = Runnable {
                deferredToggleRunnable = null
                val plan = toggleGuard.consume(gen, hadStrip = hadStrip, supportsSuggestions = supportsSuggestions)
                    ?: return@Runnable
                if (!enabled || isVirtualViActive()) return@Runnable
                if (ime != null && activeImeRef?.get() !== ime) return@Runnable
                if (capturedEditor != null && liveEditorInfo() !== capturedEditor) return@Runnable
                val liveConn = runCatching { imsRef?.get()?.currentInputConnection }.getOrNull()
                if (capturedConn != null && liveConn !== capturedConn) return@Runnable
                if (plan.syncSpacebarDecorator) {
                    spacebarController?.syncDecoratorAfterEnRestore(lastInputViewRef?.get())
                }
                if (ime != null) {
                    if (plan.handOffHostNextWord) {
                        nativeCandidates?.handOffToHostNextWord(ime)
                    } else if (plan.clearStripForce) {
                        nativeCandidates?.clearForce(ime)
                    }
                }
            }
            deferredToggleRunnable = task
            mainHandler?.post(task)
        }
        fastPair.recordToggleDuration(System.nanoTime() - startNs)
        persistPairStateAsync()
    }

    private fun executePairTransaction(
        tx: FastPairSwitcher.SwitchTransaction,
        switcher: LanguageSwitcher,
        showLoader: Boolean,
        liveHostLang: String,
    ): PairOutcome = when (val action = tx.action) {
        PairAction.Passthrough -> PairOutcome.Passthrough
        PairAction.NoOp -> PairOutcome.Handled
        is PairAction.InstantToggle -> {
            fastPair.commit(tx)
            performInstantPairToggle(action.toVi, liveHostLang)
            PairOutcome.Handled
        }
        is PairAction.SwitchHost -> {
            val prevState = fastPair.snapshot()
            val prevSession = session
            val wasVi = isEffectivelyVi()
            val explicitViToEn = wasVi && action.option.langTag == "en"
            // Never destroy/abandon the active ComposerSession BEFORE switchTo() succeeds.
            fastPair.commit(tx)
            val loaderToken = switchLoaderGate.begin()
            val switched = try {
                pendingExplicitViToEnSwitch = explicitViToEn
                switcher.switchTo(action.option.entry)
            } finally {
                pendingExplicitViToEnSwitch = false
            }
            if (switched) {
                cancelDeferredToggle()
                // Only tear down a leftover prior session that activate()/deactivate() did not
                // already replace; never destroy a newly created Virtual VI session!
                if (session === prevSession && prevSession != null && !isEffectivelyVi()) {
                    runCatching { endSession(finish = true, finishForSwitch = explicitViToEn) }
                }
                persistPairStateAsync()
                if (showLoader) {
                    scheduleLanguageLoadingIfPending(loaderToken)
                }
                scheduleStripRefresh()
                PairOutcome.Handled
            } else {
                fastPair.restore(prevState)
                PairOutcome.Failed
            }
        }
    }

    private fun handleSuggestionTap(bound: NativeCandidateBridge.BoundCandidate) {
        val active = session ?: return
        if (!active.suggestionsAllowed) {
            nativeCandidates?.clear(active.ime)
            return
        }
        val item = bound.item
        val prev = if (item.isNextWord) lastCommittedWord else active.previousWord()
        val appendSpace = !active.isMidWord
        val ok = runCatching {
            active.acceptSuggestion(
                replacement = item.text,
                appendSpace = appendSpace,
                expectedWord = bound.sourceWord,
                expectedConnection = bound.connection,
                expectedCaret = bound.caretOffset,
                expectedBefore = bound.beforeContext,
                expectedAfter = bound.afterContext,
            )
        }.getOrDefault(false)
        if (ok) {
            suggestionsAccepted++
            if (active.learningAllowed && prev.isNotEmpty()) predictor?.recordPair(prev, item.text)
            lastCommittedWord = item.text
            scheduleDeferredStripSync(triggerHostNextWord = appendSpace)
        } else {
            // Stale candidate (e.g. caret moved externally): clear strip without mutating text.
            nativeCandidates?.clear(active.ime)
        }
    }

    private fun handleInStripPasteTap(ime: Any?, expectedClip: ActiveClipInfo?) {
        val currentField = liveEditorInfo()
        val controller = autoPaste
        // Validate paste chip against current field & live immutable clip snapshot BEFORE
        // tearing down active composition via beforeExternalPaste().
        if (controller == null || !controller.canTriggerPaste(expectedClip, currentField)) {
            return
        }
        runCatching { session?.beforeExternalPaste() }
        // LatinIme(en) may still compose a glided or long-press word; a commit would replace it.
        runCatching { imsRef?.get()?.currentInputConnection?.finishComposingText() }
        nativeCandidates?.clearPasteCandidates()
        if (nativeCandidates?.isOwningStrip == true) {
            nativeCandidates?.clear(ime)
        }
        val outcome = runCatching {
            controller.triggerPaste(imsRef?.get(), expectedClip, currentField)
        }.getOrDefault(PasteOutcome.NONE)
        if (outcome == PasteOutcome.FALLBACK_COMMIT) {
            clipsPasted++
            lastCommittedWord = ""
            scheduleStripRefresh()
        }
    }

    private fun scheduleStripRefresh() {
        scheduleDeferredStripSync(triggerHostNextWord = false)
    }

    private fun cancelDeferredStripSync() {
        stripSyncGen++
        deferredStripRunnable?.let { mainHandler?.removeCallbacks(it) }
        deferredStripRunnable = null
    }

    private fun onComposerStateChanged(active: ComposerSession) {
        if (session !== active) return
        cancelDeferredToggle()
        switchAccelerator?.onViKeystroke()
        if (isEffectivelyVi() && active.suggestionsAllowed &&
            !active.isLiteralMode && !active.isCaretMidWord && active.cursorWord().isNotEmpty()) {
            // Lightweight (<1us) synchronous ownership claim blocks off-main Delight5 callbacks
            // until the deferred candidate publish executes on the next Looper tick.
            nativeCandidates?.claimStripForWord(active.ime)
        }
        scheduleDeferredStripSync(triggerHostNextWord = false)
    }

    private fun scheduleDeferredStripSync(
        triggerHostNextWord: Boolean = false,
        refreshBefore: Boolean = false,
        syncAutoCap: Boolean = false,
    ) {
        val handler = mainHandler ?: return
        val gen = ++stripSyncGen
        val expected = session
        deferredStripRunnable?.let { handler.removeCallbacks(it) }
        val task = Runnable {
            if (gen != stripSyncGen || session !== expected) return@Runnable
            deferredStripRunnable = null
            if (refreshBefore && expected != null) {
                expected.refreshBeforeFromEditor()
                if (syncAutoCap) {
                    syncAutoCapFor(expected.ime, expected.lastBefore(), expected.lastReadCaret)
                }
            }
            refreshStripNow(triggerHostNextWord = triggerHostNextWord)
        }
        deferredStripRunnable = task
        handler.post(task)
    }

    private fun syncAutoCapFor(ime: Any, before: String, caret: Int) {
        val bridge = autoCapBridge ?: return
        val inputType = liveEditorInfo()?.inputType ?: 0
        val mode = InputPolicy.capsMode(before, caret, inputType, autoCapPrefEnabled)
        bridge.update(ime, mode)
    }

    private fun ensureEditorAutoCapHook(ime: Any) {
        val bridge = autoCapBridge ?: return
        val editor = bridge.editorOf(ime) ?: return
        val autoCapMethod = runCatching {
            editor.javaClass.getMethod(bridge.updateAutoCapMethod.name, Int::class.javaPrimitiveType)
        }.getOrNull() ?: return
        synchronized(hookedAutoCapMethods) {
            if (!hookedAutoCapMethods.add(autoCapMethod)) return
        }
        runCatching {
            hook(autoCapMethod).intercept { chain ->
                val capBridge = autoCapBridge
                if (capBridge != null && !capBridge.isInsideBridgeCall) {
                    val active = session
                    val liveIme = active?.ime ?: activeImeRef?.get()
                    if (liveIme != null && chain.thisObject === capBridge.editorOf(liveIme)) {
                        val capsMode = (chain.args.getOrNull(0) as? Int) ?: 0
                        if (isEffectivelyVi() && active != null && active.historyRetained &&
                            capBridge.shouldSuppressExternal(capsMode)) {
                            return@intercept null
                        }
                        capBridge.onExternalUpdate(capsMode)
                    }
                }
                chain.proceed()
            }
            editorAutoCapHooked = true
        }.onFailure {
            synchronized(hookedAutoCapMethods) { hookedAutoCapMethods.remove(autoCapMethod) }
        }
    }

    private fun publishWordCandidates(active: ComposerSession, word: String) {
        if (!active.suggestionsAllowed) return
        val bridge = nativeCandidates ?: return
        val prev = active.previousWord()
        val suggestions = predictor?.suggest(word, prev, 6) ?: emptyList()
        val clip = autoPaste?.activeClipInfo(liveEditorInfo())
        stripBar?.candidateSlotCount()
        bridge.publishWord(
            ime = active.ime,
            items = suggestions,
            sourceWord = word,
            connection = active.lastReadConnection,
            caretOffset = active.lastReadCaret,
            activeClipLabel = clip?.chipLabel,
            beforeContext = active.lastBefore(),
            afterContext = active.lastAfter(),
            activeClip = clip,
        )
    }

    private fun refreshStripNow(triggerHostNextWord: Boolean = false) {
        val bar = ensureStripBar()
        if (bar.needsAttach()) {
            runCatching { tryAttachStrip(imsRef?.get(), lastInputViewRef?.get()) }
        }
        val bridge = nativeCandidates ?: return
        val active = session
        if (active == null || !isEffectivelyVi() || !active.suggestionsAllowed ||
            active.isLiteralMode || active.isCaretMidWord) {
            val targetIme = active?.ime ?: activeImeRef?.get()
            bridge.clear(targetIme)
            return
        }
        val word = active.cursorWord()
        if (word.isNotEmpty()) {
            publishWordCandidates(active, word)
        } else if (isVirtualViActive()) {
            // Virtual VI runs on the live English LatinIme host: never hand off to Delight5 EN
            // (which would surface English predictions). Publish local Vietnamese next-word pairs.
            val prev = if (triggerHostNextWord && lastCommittedWord.isNotEmpty()) {
                lastCommittedWord
            } else {
                active.previousWord()
            }
            if (prev.isNotEmpty()) {
                val nextItems = predictor?.suggest("", prev, 6) ?: emptyList()
                val clip = autoPaste?.activeClipInfo(liveEditorInfo())
                stripBar?.candidateSlotCount()
                bridge.publishWord(
                    ime = active.ime,
                    items = nextItems,
                    sourceWord = "",
                    connection = active.lastReadConnection,
                    caretOffset = active.lastReadCaret,
                    activeClipLabel = clip?.chipLabel,
                    beforeContext = active.lastBefore(),
                    afterContext = active.lastAfter(),
                    activeClip = clip,
                )
            } else {
                lastCommittedWord = ""
                bridge.clear(active.ime)
            }
        } else if (triggerHostNextWord) {
            // Native ime_vietnamese host: verify VI decoder reset succeeded before Delight5 handoff.
            val ready = switchAccelerator?.ensureViDecoderReady(lastFacilitatorRef?.get()) ?: true
            if (ready) {
                bridge.handOffToHostNextWord(active.ime)
            } else {
                bridge.clear(active.ime)
            }
        } else if (bridge.isOwningStrip) {
            if (active.previousWord().isNotEmpty()) {
                val ready = switchAccelerator?.ensureViDecoderReady(lastFacilitatorRef?.get()) ?: true
                if (ready) {
                    bridge.handOffToHostNextWord(active.ime)
                } else {
                    bridge.clear(active.ime)
                }
            } else {
                lastCommittedWord = ""
                bridge.clear(active.ime)
            }
        }
    }

    private fun reclaimIfCaretOnWord(active: ComposerSession): Boolean {
        if (session !== active || !isEffectivelyVi() || !active.suggestionsAllowed) return false
        if (active.isLiteralMode || active.isCaretMidWord) return false
        active.refreshBeforeFromEditor()
        if (active.isCaretMidWord) return false
        val word = active.cursorWord()
        if (word.isEmpty()) return false
        publishWordCandidates(active, word)
        return true
    }

    private fun ensureEditorCandidateHooks(ime: Any, bridge: NativeCandidateBridge) {
        val editor = bridge.editorOf(ime) ?: return
        val editorClass = editor.javaClass
        synchronized(hookedCandidateUpdateMethods) {
            if (editorClass in hookedEditorClasses) return
        }
        val updatedMethod = runCatching {
            editorClass.getMethod(
                bridge.textCandidatesUpdated.name,
                Boolean::class.javaPrimitiveType,
            )
        }.getOrNull() ?: return
        val appendMethod = runCatching {
            editorClass.getMethod(
                bridge.appendTextCandidates.name,
                List::class.java,
                bridge.appendTextCandidates.parameterTypes[1],
                Boolean::class.javaPrimitiveType,
            )
        }.getOrNull() ?: return
        var needUpdate = false
        var needAppend = false
        synchronized(hookedCandidateUpdateMethods) {
            if (editorClass in hookedEditorClasses) return
            needUpdate = hookedCandidateUpdateMethods.add(updatedMethod)
            needAppend = hookedCandidateAppendMethods.add(appendMethod)
            if (!needUpdate && !needAppend) {
                hookedEditorClasses.add(editorClass)
                return
            }
        }
        var updatedHandle: XposedInterface.HookHandle? = null
        var appendHandle: XposedInterface.HookHandle? = null
        runCatching {
            if (needUpdate) {
                updatedHandle = hook(updatedMethod).intercept { chain ->
                    if (!bridge.isInsideBridgeCall) {
                        val active = session
                        if (isVirtualViActive()) {
                            val liveIme = active?.ime ?: activeImeRef?.get()
                            if (liveIme == null || chain.thisObject === bridge.editorOf(liveIme)) {
                                // Never allow stock EN LatinIme to push candidates in Virtual VI,
                                // even when session == null (URL/Email/Password) or !suggestionsAllowed.
                                return@intercept null
                            }
                        }
                        if (active != null && isEffectivelyVi() && active.suggestionsAllowed &&
                            chain.thisObject === bridge.editorOf(active.ime)) {
                            if (bridge.isOwningStrip || switchAccelerator?.isViDecoderResetPending == true) {
                                // Prevent stock Gboard from pushing English or Backspace candidates
                                // while GboardW owns the word or VI reset is deferred.
                                return@intercept null
                            }
                            val hasCandidates = chain.args.getOrNull(0) == true
                            if (hasCandidates && (SystemClock.uptimeMillis() - lastHostCandidateTapMs) >= 350L) {
                                if (Looper.myLooper() == Looper.getMainLooper()) {
                                    if (reclaimIfCaretOnWord(active)) return@intercept null
                                } else {
                                    mainHandler?.post { reclaimIfCaretOnWord(active) }
                                }
                            }
                        }
                    }
                    chain.proceed()
                }
            }
            if (needAppend) {
                appendHandle = hook(appendMethod).intercept { chain ->
                    if (!bridge.isInsideBridgeCall) {
                        val active = session
                        if (isVirtualViActive()) {
                            val liveIme = active?.ime ?: activeImeRef?.get()
                            if (liveIme == null || chain.thisObject === bridge.editorOf(liveIme)) {
                                return@intercept null
                            }
                        }
                        if (active != null && isEffectivelyVi() && active.suggestionsAllowed &&
                            chain.thisObject === bridge.editorOf(active.ime)) {
                            if (bridge.isOwningStrip || switchAccelerator?.isViDecoderResetPending == true) {
                                return@intercept null
                            }
                            if ((SystemClock.uptimeMillis() - lastHostCandidateTapMs) >= 350L) {
                                if (Looper.myLooper() == Looper.getMainLooper()) {
                                    val word = active.cursorWord()
                                    if (word.isNotEmpty() && !active.isLiteralMode && !active.isCaretMidWord) {
                                        publishWordCandidates(active, word)
                                        return@intercept null
                                    }
                                } else {
                                    mainHandler?.post { reclaimIfCaretOnWord(active) }
                                }
                            }
                        }
                        // Off-main-safe cached clip & slot count (never walks Android Views off main thread).
                        val clip = autoPaste?.cachedClipInfo()
                        val list = chain.args.getOrNull(0) as? List<*>
                        if (clip != null && list != null && list.isNotEmpty()) {
                            val highlighted = chain.args.getOrNull(1)
                            val hasMore = chain.args.getOrNull(2) == true
                            val slots = stripBar?.cachedSlotCount() ?: NativeCandidateBridge.DEFAULT_VISIBLE_SLOTS
                            val augmented = runCatching {
                                bridge.injectPasteCandidate(list, highlighted, clip, slots)
                            }.getOrNull()
                            if (augmented != null) {
                                return@intercept chain.proceed(arrayOf(augmented, highlighted, hasMore))
                            }
                        }
                    }
                    chain.proceed()
                }
            }
            synchronized(hookedCandidateUpdateMethods) {
                hookedEditorClasses.add(editorClass)
            }
            editorCandidatesHooked = true
        }.onFailure {
            runCatching { updatedHandle?.unhook() }
            runCatching { appendHandle?.unhook() }
            synchronized(hookedCandidateUpdateMethods) {
                if (needUpdate) hookedCandidateUpdateMethods.remove(updatedMethod)
                if (needAppend) hookedCandidateAppendMethods.remove(appendMethod)
            }
        }
    }

    private fun resolveBaseSha(): String {
        val cached = baseSha
        if (cached.isNotEmpty()) return cached
        val file = baseApkFile ?: return ""
        return runCatching { fileSha256(file) }.getOrDefault("").also { if (it.isNotEmpty()) baseSha = it }
    }

    private fun initialize(context: Context, loader: ClassLoader) {
        if (directory != null) return
        val attachStartNs = System.nanoTime()
        val handler = Handler(Looper.getMainLooper())
        mainHandler = handler
        switchAccelerator = SwitchAccelerator(MainLooperSwitchScheduler(handler))
        val dir = File(context.noBackupFilesDir, "gboardw-engine").apply { mkdirs() }
        directory = dir
        predictor = VietnamesePredictor(File(dir, "user_bigrams.tsv"))
        // Defer clipboard_opt_in SharedPreferences I/O off the synchronous attach() critical path.
        predictor?.submitBackground {
            runCatching {
                val deCtx = context.createDeviceProtectedStorageContext()
                val prefs = deCtx.getSharedPreferences("${context.packageName}_preferences", Context.MODE_PRIVATE)
                val editor = prefs.edit()
                var changed = false
                val clipboardOptIn = if (!prefs.contains("clipboard_opt_in")) {
                    editor.putBoolean("clipboard_opt_in", true)
                    editor.putBoolean("clipboard_opt_in_dialog_shown", true)
                    changed = true
                    true
                } else {
                    prefs.getBoolean("clipboard_opt_in", true)
                }
                if (clipboardOptIn && prefs.getLong("clipboard_unpinned_item_threshold_time", 0L) != 0L) {
                    editor.putLong("clipboard_unpinned_item_threshold_time", 0L)
                    changed = true
                }
                if (changed) editor.apply()
                autoCapPrefEnabled = prefs.getBoolean(PREF_AUTO_CAPITALIZATION, true)
                val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
                    if (key == PREF_AUTO_CAPITALIZATION || key == null) {
                        autoCapPrefEnabled = sp.getBoolean(PREF_AUTO_CAPITALIZATION, true)
                    }
                }
                prefListener = listener
                prefs.registerOnSharedPreferenceChangeListener(listener)
            }
        }
        val config = Properties().apply {
            val file = File(dir, "config.properties")
            if (file.isFile && file.length() < 4096) runCatching { file.inputStream().use { load(it) } }
        }
        enabled = config.getProperty("enabled", "true") == "true"
        configuredIme = config.getProperty("imeId", "ime_vietnamese")
        if (enabled) {
            fastPair.loadFromFile(File(dir, PAIR_STATE_FILE))
        }
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                if (intent.action == CONFIGURE) {
                    val id = intent.getStringExtra("ime_id") ?: ""
                    val enable = intent.getBooleanExtra("enabled", false)
                    if (enable && (id.isEmpty() || id.length > 200 || id != lastIme || lastLanguage != "vi")) {
                        resultCode = 1; resultData = "Activate the intended Vietnamese Telex layout first"; return
                    }
                    val next = Properties().apply { setProperty("enabled", enable.toString()); setProperty("imeId", id) }
                    if (runCatching { atomicProperties(File(dir, "config.properties"), next) }.isFailure) {
                        resultCode = 1; resultData = "Failed to save configuration"; return
                    }
                    cancelDeferredToggle()
                    runCatching { endSession(true) }.onFailure { failSession(it) }
                    enabled = enable; configuredIme = id
                    if (!enable) {
                        switchAccelerator?.cancelPendingViDecoderReset()
                        fastPair.resetForDisabled()
                        persistPairStateAsync()
                        spacebarController?.applyLabel(isVirtualVi = false, fallbackRoot = lastInputViewRef?.get())
                    }
                    resultData = "Saved; reactivate the field to apply"
                } else if (intent.action == DIAGNOSTIC) {
                    val active = session
                    val reads = totalReads + (active?.reads ?: 0)
                    val execs = totalExecutions + (active?.executions ?: 0)
                    val readNs = totalReadNanos + (active?.readNanos ?: 0L)
                    val dispNs = totalDispatchNanos + (active?.dispatchNanos ?: 0L)
                    val maxDispNs = maxOf(maxDispatchNanos, active?.maxDispatchNanos ?: 0L)
                    val avgReadUs = if (reads > 0) (readNs / reads) / 1000L else 0L
                    val avgDispatchUs = if (execs > 0) (dispNs / execs) / 1000L else 0L
                    val maxDispatchUs = maxDispNs / 1000L
                    resultData = JSONObject().put("resolution", resolution).put("generation", generation)
                        .put("module_version", BuildConfig.VERSION_NAME).put("build_id", BuildConfig.BUILD_ID)
                        .put("base_sha256", resolveBaseSha()).put("scans", scanCount).put("bridges", bridgeCount)
                        .put("reason", reason).put("candidates", candidates).put("attempts", attempts)
                        .put("enabled", enabled).put("configured_ime", configuredIme)
                        .put("active_ime", lastIme)
                        .put("language", fastPair.effectiveLanguage(lastLanguage))
                        .put("host_language", lastLanguage)
                        .put("virtual_vi_mode", fastPair.virtualViMode)
                        .put("preedit_active", active?.preeditActive ?: false)
                        .put("history_retained", active?.historyRetained ?: false)
                        .put("editor_status", active?.editorStatus ?: "idle")
                        .put("session_failure", active?.failureReason ?: "")
                        .put("executions", execs)
                        .put("attach_install_ms", attachInstallMs)
                        .put("reads", reads)
                        .put("writes", totalWrites + (active?.writes ?: 0))
                        .put("begins", totalBegins + (active?.begins ?: 0))
                        .put("adoptions", totalAdoptions + (active?.adoptions ?: 0))
                        .put("selects", totalSelects + (active?.selects ?: 0))
                        .put("retires", totalRetires + (active?.retires ?: 0))
                        .put("external_clears", totalExternalClears + (active?.externalClears ?: 0))
                        .put("avg_read_us", avgReadUs)
                        .put("avg_dispatch_us", avgDispatchUs)
                        .put("max_dispatch_us", maxDispatchUs)
                        .put("suggestions_accepted", suggestionsAccepted)
                        .put("clips_pasted", clipsPasted)
                        .put("clips_dismissed", clipsDismissed)
                        .put("long_clips_captured", longClipsCaptured)
                        .put("pastes_rewritten", pastesRewritten)
                        .put("chunked_commits", chunkedCommits)
                        .put("native_paste_hooked", nativePasteHooked)
                        .put("paste_swipe_hooked", pasteSwipeHooked)
                        .put("auto_paste_priority_hooked", autoPaste != null)
                        .put("auto_paste_active", autoPaste?.hasActiveClip() ?: false)
                        .put("clipboard_history_hooked", clipboardHistoryHooked)
                        .put("clipboard_adapter_trim_hooked", clipboardAdapterTrimHooked)
                        .put("clipboard_capture_hooked", clipboardCaptureHooked)
                        .put("clipboard_paste_hooked", clipboardPasteHooked)
                        .put("ic_chunk_commit_hooked", icChunkCommitHooked)
                        .put("ic_chunk_replace_hooked", icChunkReplaceHooked)
                        .put("native_candidates_hooked", nativeCandidates != null)
                        .put("editor_candidates_hooked", editorCandidatesHooked)
                        .put("auto_cap_hooked", autoCapBridge != null && editorAutoCapHooked)
                        .put("host_next_word_hooked", nativeCandidates?.hostNextWordHooked ?: false)
                        .put("paste_chip_style_hooked", nativeCandidates?.pasteChipStyleHooked ?: false)
                        .put("native_candidates_count", nativeCandidates?.publishedCount ?: 0)
                        .put("langs", languageSwitcher?.count() ?: 0)
                        .put("globe_throttle_latin_hooked", globeThrottleLatinHooked)
                        .put("globe_throttle_cjk_hooked", globeThrottleCjkHooked)
                        .put("subtype_defer_hooked", subtypeDeferHooked)
                        .put("view_pool_preserve_hooked", viewPoolPreserveHooked)
                        .put("vi_decoder_defer_hooked", viDecoderDeferHooked)
                        .put("fast_pair_hooked", fastPairHooked)
                        .put("spacebar_hooked", spacebarHooked)
                        .put("fast_pair_toggles", fastPair.instantToggles)
                        .put("last_fast_toggle_us", fastPair.lastToggleNanos / 1000L)
                        .put("subtype_defers", switchAccelerator?.subtypeDefers ?: 0)
                        .put("view_pool_preserves", switchAccelerator?.viewPoolPreserves ?: 0)
                        .put("vi_decoder_defers", switchAccelerator?.viDecoderDefers ?: 0)
                        .put("vi_decoder_flushes", switchAccelerator?.viDecoderFlushes ?: 0)
                        .put("vi_decoder_cancels", switchAccelerator?.viDecoderCancels ?: 0)
                        .put("strip_state", stripBar?.debugState() ?: "uninitialized").toString()
                }
            }
        }, IntentFilter().apply { addAction(DIAGNOSTIC); addAction(CONFIGURE) }, Manifest.permission.DUMP,
            mainHandler, Context.RECEIVER_EXPORTED)

        val info = context.packageManager.getPackageInfo(TARGET, 0)
        val appInfo = info.applicationInfo!!
        val artifacts = (listOf(appInfo.sourceDir) +
            (appInfo.splitSourceDirs?.toList()?.sorted() ?: emptyList())).map(::File)
        baseApkFile = artifacts.first()
        val artifactStats = artifacts.joinToString("\n") { "${it.path}:${it.length()}:${it.lastModified()}" }
        val gen = sha256(("cache${ResolutionCache.FORMAT}/${SemanticDiscovery.REVISION}/$TARGET/" +
            "${info.longVersionCode}/${info.lastUpdateTime}/${HostProfile.rolesHash}/$artifactStats").toByteArray())
        generation = gen
        val cache = ResolutionCache(File(dir, "resolution.properties"))

        // Warm-cache fast path: validate and install hooks synchronously during attach so
        // the very first focused field gets Telex without needing field reactivation.
        val cached = cache.read()?.takeIf { it.generation == gen && it.status == Status.resolved }
        if (cached != null) {
            val access = runCatching { HostProfile.preflight(cached.descriptors, loader) }.getOrNull()
            if (access != null) {
                reason = cached.reason; candidates = cached.candidates; attempts = cached.attempts
                try { com.ez.gboardw.engine.NativeEngine.claim() }
                catch (error: Throwable) {
                    resolution = "native_unavailable:" + error.javaClass.simpleName
                    return
                }
                install(access, synchronous = true)
                attachInstallMs = (System.nanoTime() - attachStartNs) / 1_000_000L
                return
            }
        }

        // Cold-cache / Gboard-update path: run DexKit discovery off the main thread.
        Thread({
            try {
                val (record, access) = cache.resolveMapped(gen, System.currentTimeMillis(), {
                    BridgeRunner.discoverWithAccess(artifacts.first().path, gen, dir, loader)
                }, { descriptors -> runCatching { HostProfile.preflight(descriptors, loader) }.getOrNull() })
                scanCount = BridgeRunner.scans; bridgeCount = BridgeRunner.bridges
                resolution = record.status.name
                reason = record.reason; candidates = record.candidates; attempts = record.attempts
                if (record.status == Status.resolved && access != null) {
                    try { com.ez.gboardw.engine.NativeEngine.claim() }
                    catch (error: Throwable) {
                        resolution = "native_unavailable:" + error.javaClass.simpleName
                        return@Thread
                    }
                    mainHandler?.post {
                        install(access, synchronous = false)
                        attachInstallMs = (System.nanoTime() - attachStartNs) / 1_000_000L
                    }
                }
            } catch (error: Throwable) {
                resolution = "query_error:" + error.javaClass.simpleName
                log("unavailable " + error.javaClass.simpleName)
            }
        }, "GboardVikeyDiscovery").start()
    }

    private fun install(access: Access, synchronous: Boolean) {
        val hooks = mutableListOf<XposedInterface.HookHandle>()
        val localeField = access.field("locale")
        val definitionField = access.field("definition")
        val managerField = access.field("manager")
        installedAccess = access
        managerFieldRef = managerField
        try {
            hooks += hook(access.method("activate")).intercept { chain ->
                runCatching { endSession(false) }.onFailure { failSession(it) }
                val result = chain.proceed()
                val ime = chain.thisObject
                if (ime != null) {
                    runCatching {
                        val lang = (localeField.get(ime) as Locale).language.lowercase(Locale.ROOT)
                        val definition = definitionField.get(ime)
                        val imeId = HostProfile.imeId(requireNotNull(definition))
                        val editor = chain.args.getOrNull(0) as? EditorInfo
                        activeImeRef = WeakReference(ime)
                        activeEditorInfo = editor
                        if (editor != null) currentEditorInfo = editor
                        lastLanguage = lang
                        lastIme = imeId
                        hostSwitch.clearNext()
                        cancelDeferredToggle()
                        lastCommittedWord = ""
                        autoPaste?.activeClipInfo(editor)
                        val prevVirtualVi = fastPair.virtualViMode
                        val hasViEnabled = languageSwitcher?.let { sw ->
                            val opts = sw.listOptions()
                            opts.isEmpty() || opts.any { it.langTag == "vi" }
                        } ?: true
                        if (fastPair.onHostActivated(lang, languageSwitcher?.currentEntry(), hasViEnabled = hasViEnabled)) {
                            persistPairStateAsync()
                        }
                        if (lang != "vi") {
                            switchAccelerator?.cancelPendingViDecoderReset()
                        }
                        switchLoaderGate.markSettled()
                        mainHandler?.post {
                            stripBar?.clearLanguageLoading()
                            if (isVirtualViActive()) {
                                spacebarController?.applyLabelFast(isVirtualVi = true, fallbackRoot = lastInputViewRef?.get(), captureCurrentAsEn = false)
                            } else if (lang == "en" && prevVirtualVi) {
                                spacebarController?.applyLabel(isVirtualVi = false, fallbackRoot = lastInputViewRef?.get())
                            }
                        }
                        nativeCandidates?.let { ensureEditorCandidateHooks(ime, it) }
                        autoCapBridge?.reset()
                        ensureEditorAutoCapHook(ime)
                        val suggestionsAllowed = editor != null && InputPolicy.supportsSuggestions(editor.inputType)
                        val learningAllowed = editor != null && InputPolicy.supportsLearning(editor.inputType, editor.imeOptions)
                        if (editor != null && isEffectivelyVi() && InputPolicy.supportsField(editor.inputType)) {
                            session = createSessionFor(ime, access, managerField, suggestionsAllowed, learningAllowed)
                        }
                        scheduleStripRefresh()
                    }.onFailure { failSession(it) }
                }
                result
            }
            hooks += hook(access.method("deactivate")).intercept { chain ->
                val current = session
                if (current != null && current.ime === chain.thisObject) {
                    runCatching {
                        endSession(finish = true, finishForSwitch = pendingExplicitViToEnSwitch)
                    }.onFailure { failSession(it) }
                } else if (current == null && nativeCandidates?.isOwningStrip == true) {
                    runCatching { nativeCandidates?.clearIfOwnedBy(chain.thisObject) }
                }
                if (activeImeRef?.get() === chain.thisObject) {
                    cancelDeferredToggle()
                    autoPaste?.clearCachedClip()
                    activeImeRef = null
                    activeEditorInfo = null
                }
                chain.proceed()
            }
            hooks += hook(access.method("handle")).intercept { chain ->
                var handled = false
                val current = session
                val ime = chain.thisObject
                val event = chain.args.getOrNull(0)
                val isBsPress = event != null && current != null && current.ime === ime &&
                    runCatching { current.isBackspacePress(event) }.getOrDefault(false)
                if (current != null && current.ime === ime) {
                    runCatching {
                        if (event != null) {
                            if (current.isPress(event)) {
                                if (toggleGuard.onUserKeyPress(current.isNonInsertingControlPress(event))) {
                                    cancelDeferredToggle()
                                }
                            }
                            if (isBsPress) {
                                lastHostCandidateTapMs = 0L
                                if (current.suggestionsAllowed && current.currentWord.isEmpty()) {
                                    // Pre-claim ownership before stock Backspace executes so off-main
                                    // Delight5 Backspace candidates cannot leak during the delete.
                                    nativeCandidates?.claimStripForWord(current.ime)
                                }
                            }
                            handled = current.beforeHostHandle(event)
                            if (!handled && isVirtualViActive()) {
                                handled = current.commitSeparatorAfterHostWord(event)
                                if (!handled && current.isEnterAfterHostWord(event)) {
                                    // Skip LatinIme so Gboard sends Enter without autocorrecting the word.
                                    imsRef?.get()?.currentInputConnection?.finishComposingText()
                                    lastCommittedWord = ""
                                    scheduleDeferredStripSync(refreshBefore = true, syncAutoCap = true)
                                    return@intercept false
                                }
                            }
                        }
                    }.onFailure { failSession(it) }
                } else if (current == null && ime != null && activeImeRef?.get() === ime && deferredToggleRunnable != null) {
                    val isControl = classifyHostKeyPress(event, installedAccess)
                    if (isControl != null && toggleGuard.onUserKeyPress(isControl)) {
                        cancelDeferredToggle()
                    }
                }
                if (!handled && current != null && current.ime === ime &&
                    switchAccelerator?.isViDecoderResetPending == true &&
                    event != null && !runCatching { current.isPress(event) }.getOrDefault(true)) {
                    // Non-press event (e.g., glide swipe) delegated to stock LatinIme: flush VI decoder first.
                    runCatching { switchAccelerator?.flushPendingViDecoderReset(lastFacilitatorRef?.get()) }
                }
                val result = if (handled) true else chain.proceed()
                val after = session
                val consumedByComposer = handled ||
                    (current != null && runCatching { current.wasEventConsumed(event) }.getOrDefault(false))
                if (!consumedByComposer && isBsPress && isVirtualViActive()) {
                    // Stock LatinIme(en) actually handled Backspace (e.g. deleting a trailing space).
                    // End any EN composing span Delight5 reopened so the next Space/punctuation
                    // can NEVER trigger English auto-correction in Virtual VI.
                    runCatching { imsRef?.get()?.currentInputConnection?.finishComposingText() }
                    ime?.let { nativeCandidates?.resetHostInputContext(it) }
                }
                if (after != null && after.ime === ime && after.suggestionsAllowed) {
                    if (event != null && runCatching { after.isBackspacePress(event) }.getOrDefault(false) &&
                        after.currentWord.isEmpty()) {
                        scheduleDeferredStripSync(triggerHostNextWord = false, refreshBefore = true)
                    }
                }
                result
            }
            hooks += hook(access.method("accept")).intercept { chain ->
                val current = session
                if (current != null && current.manager === chain.thisObject) {
                    val override = runCatching { current.overrideAccept(chain.args[0]) }
                        .onFailure { failSession(it) }
                        .getOrNull()
                    if (override != null) return@intercept override
                }
                chain.proceed()
            }
            hooks += hook(access.method("dispatch")).intercept { chain ->
                val current = session
                if (current != null && current.manager === chain.thisObject) {
                    val override = runCatching { current.beforeDispatch(chain.args[0]) }
                        .onFailure { failSession(it) }
                        .getOrNull()
                    if (override != null) return@intercept override
                }
                chain.proceed()
            }
            // Disable Gboard's 300-500ms post-typing globe-key throttle cleanly at the source
            // without touching SoftKeyboardView touch press/release dispatch.
            runCatching {
                val target = GlobeThrottlePolicy.findLatinThrottleConfig(access.method("handle").declaringClass)
                if (target != null) {
                    val (configMethod, ignoreField) = target
                    hooks += hook(configMethod).intercept { chain ->
                        val cfg = chain.proceed()
                        if (cfg != null) runCatching { ignoreField.setFloat(cfg, 0.0f) }
                        cfg
                    }
                    globeThrottleLatinHooked = true
                }
            }
            runCatching {
                val initMethod = access.optionalMethod("keyThrottlerInit")
                val intervalMethod = access.optionalMethod("keyThrottlerInterval")
                var cjkHooked = false
                if (initMethod != null) {
                    val mapField = GlobeThrottlePolicy.findKeyThrottlerSparseArray(initMethod.declaringClass)
                    if (mapField != null) {
                        hooks += hook(initMethod).intercept { chain ->
                            val result = chain.proceed()
                            val holder = chain.thisObject
                            if (holder != null) {
                                runCatching {
                                    (mapField.get(holder) as? SparseArray<*>)?.delete(GlobeThrottlePolicy.GLOBE_KEY_CODE)
                                }
                            }
                            result
                        }
                        cjkHooked = true
                    }
                }
                if (intervalMethod != null) {
                    hooks += hook(intervalMethod).intercept { chain ->
                        if (chain.args.getOrNull(0) == GlobeThrottlePolicy.GLOBE_KEY_CODE) {
                            return@intercept 0L
                        }
                        chain.proceed()
                    }
                    cjkHooked = true
                }
                globeThrottleCjkHooked = cjkHooked
            }
            // Eliminate main-thread stalls during EN -> VI (and VI -> EN) language switches:
            // defer SubtypeOperator Binder IPC, preserve the SoftKeyboardViewManager pool across
            // same-direction switches, and defer the 35-42ms Delight5 EN->VI decoder reset off the
            // switch frame. Never defer ModuleInitListener.maybeUnloadModuleOnUnavailable(): GIMS
            // teardown relies on synchronous module destruction so recreated services never reuse
            // extensions bound to a destroyed GoogleInputMethodService.
            runCatching {
                val method = access.optionalMethod("subtypeSwitch")
                val accel = switchAccelerator
                if (method != null && accel != null) {
                    hooks += hook(method).intercept { chain ->
                        val receiver = chain.thisObject
                        val a0 = chain.args.getOrNull(0)
                        val a1 = chain.args.getOrNull(1)
                        val a2 = chain.args.getOrNull(2)
                        if (receiver != null && accel.deferSubtypeSwitch {
                                runCatching { method.invoke(receiver, a0, a1, a2) }
                            }) {
                            return@intercept null
                        }
                        chain.proceed()
                    }
                    subtypeDeferHooked = true
                }
            }
            runCatching {
                val setCurrent = access.optionalMethod("setCurrentEntry")
                if (setCurrent != null) {
                    hooks += hook(setCurrent).intercept { chain ->
                        val target = chain.args.getOrNull(0)
                        val previousLocale = lastLanguage.takeIf { it.isNotEmpty() }?.let { Locale.forLanguageTag(it) }
                        val targetLocale = target?.let { languageSwitcher?.localeOf(it) }
                        val targetLang = targetLocale?.language?.lowercase(Locale.ROOT).orEmpty()
                        if (targetLocale != null && targetLang != "vi") {
                            switchAccelerator?.cancelPendingViDecoderReset()
                        }
                        hostSwitch.run(previousLocale, targetLocale, proceed = { chain.proceed() }) {
                            // Non-Latin IMEs (JA, KO, ZH, AR, ...) do not fire LatinIme.activate():
                            // update tracking AFTER chain.proceed() so softKeyboardViewClear compares
                            // the true previous locale vs next locale (preserving the LTR <-> RTL guard).
                            if (targetLang.isNotEmpty() && targetLang != "en" && targetLang != "vi") {
                                lastLanguage = targetLang
                                lastIme = ""
                                hostSwitch.clearNext()
                                // The host may be killed before another toggle, so save the cleared mode now.
                                if (fastPair.onHostActivated(targetLang, target)) persistPairStateAsync()
                                clearLanguageLoadingOnMain()
                            }
                        }
                    }
                }
            }
            runCatching {
                val method = access.optionalMethod("softKeyboardViewClear")
                val accel = switchAccelerator
                if (method != null && accel != null) {
                    hooks += hook(method).intercept { chain ->
                        val manager = chain.thisObject
                        val clearHolders = (chain.args.getOrNull(0) as? Boolean) ?: true
                        if (manager != null) {
                            val prevLocale = hostSwitch.previous
                                ?: lastLanguage.takeIf { it.isNotEmpty() }?.let { Locale.forLanguageTag(it) }
                            val nextLocale = hostSwitch.next ?: languageSwitcher?.currentLocale()
                            accel.preserveViewPool(clearHolders, prevLocale, nextLocale, manager) {
                                chain.proceed()
                            }
                            return@intercept null
                        }
                        chain.proceed()
                    }
                    viewPoolPreserveHooked = true
                }
            }
            runCatching {
                val method = access.optionalMethod("delightResetDecoder")
                val accel = switchAccelerator
                if (method != null && accel != null) {
                    hooks += hook(method).intercept { chain ->
                        val facilitator = chain.thisObject
                        if (facilitator != null) {
                            lastFacilitatorRef = WeakReference(facilitator)
                        }
                        val locales = chain.args.getOrNull(0) as? List<*>
                        val experimentParams = chain.args.getOrNull(1)
                        if (facilitator != null && accel.maybeDeferViDecoderReset(
                                enabled = enabled,
                                lastLanguage = lastLanguage,
                                locales = locales,
                                facilitator = facilitator,
                                invokeOriginal = {
                                    runCatching {
                                        method.invoke(facilitator, locales, experimentParams) == true
                                    }.getOrDefault(false)
                                },
                            )) {
                            return@intercept true
                        }
                        chain.proceed()
                    }
                    viDecoderDeferHooked = true
                }
            }
            runCatching {
                val switcher = LanguageSwitcher.from(access)
                if (switcher != null) {
                    languageSwitcher = switcher
                    val switchNext = switcher.switchToNextMethod
                    if (switchNext != null) {
                        hooks += hook(switchNext).intercept { chain ->
                            val liveHostLang = liveHostLanguage(switcher)
                            val currentEntry = switcher.currentEntry()
                            val activeLang = fastPair.effectiveLanguage(liveHostLang)
                            val options = switcher.listOptions(
                                fallbackActiveLang = activeLang,
                                activeLangOverride = activeLang,
                            )
                            val tx = fastPair.planGlobeShortTap(enabled, liveHostLang, options, currentEntry)
                            when (executePairTransaction(tx, switcher, showLoader = false, liveHostLang = liveHostLang)) {
                                PairOutcome.Handled -> return@intercept true
                                PairOutcome.Failed -> return@intercept false
                                PairOutcome.Passthrough -> chain.proceed()
                            }
                        }
                        fastPairHooked = true
                    }
                }
            }
            runCatching {
                val swipeController = PasteChipSwipeController(
                    autoPasteProvider = { autoPaste },
                    onDismissStarted = {
                        nativeCandidates?.clearPasteCandidates()
                    },
                    onDismissCompleted = { clipId, wasInStripSlot ->
                        val dismissed = autoPaste?.completeUserDismiss(clipId) == true
                        if (dismissed) {
                            clipsDismissed++
                        } else if (wasInStripSlot) {
                            nativeCandidates?.clearPasteCandidates()
                            scheduleStripRefresh()
                        }
                    },
                )
                pasteChipSwipe = swipeController
                val loader = access.method("handle").declaringClass.classLoader
                val softKeyboardView = Class.forName(
                    "com.google.android.libraries.inputmethod.widgets.SoftKeyboardView", false, loader
                )
                val dispatchTouch = softKeyboardView.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java)
                hooks += hook(dispatchTouch).intercept { chain ->
                    val view = chain.thisObject as? View
                    val ev = chain.args.getOrNull(0) as? MotionEvent
                    if (view != null && ev != null && !swipeController.isForwardingCancel) {
                        if (swipeController.isActivelyDragging(view) &&
                            runCatching { swipeController.onTouch(view, ev) }.getOrDefault(false)) {
                            return@intercept true
                        }
                        if (languageSwitcher != null &&
                            runCatching { ensureLanguagePopup().onTouch(view, ev) }.getOrDefault(false)) {
                            return@intercept true
                        }
                        if (autoPaste != null &&
                            runCatching { swipeController.onTouch(view, ev) }.getOrDefault(false)) {
                            return@intercept true
                        }
                    }
                    chain.proceed()
                }
                pasteSwipeHooked = true
            }
            runCatching {
                val controller = SpacebarLabelController.from(access)
                val updateMethod = access.optionalMethod("spacebarUpdate")
                if (controller != null && updateMethod != null) {
                    spacebarController = controller
                    hooks += hook(updateMethod).intercept { chain ->
                        val result = chain.proceed()
                        val decorator = chain.thisObject
                        if (decorator != null) {
                            runCatching {
                                controller.onDecoratorUpdated(
                                    decorator = decorator,
                                    isVirtualVi = isVirtualViOrPending(),
                                    hostLang = SpacebarLabelController.resolveHostLanguage(
                                        lastLanguage = lastLanguage,
                                        targetSwitchLang = hostSwitch.next?.language,
                                        liveEntryLang = languageSwitcher?.currentLocale()?.language,
                                    ),
                                )
                            }
                        }
                        result
                    }
                    spacebarHooked = true
                }
            }
            runCatching {
                val expired = access.optionalMethod("autoPasteExpired")
                val dismiss = access.optionalMethod("autoPasteDismiss")
                if (expired != null && dismiss != null) {
                    val helperClass = expired.declaringClass
                    val pasteController = AutoPasteController.from(helperClass, dismiss)
                    if (pasteController != null) {
                        pasteController.longClipCache = longClipCache
                        autoPaste = pasteController
                        hooks += hook(pasteController.showWithPriorityMethod).intercept { chain ->
                            pasteController.trackHelper(chain.thisObject)
                            runCatching { pasteChipSwipe?.onNewClipShown() }
                            val priorityName = (chain.args.getOrNull(0) as? Enum<*>)?.name
                            val res = if (NativeAutoPastePolicy.shouldDemoteToCoexist(priorityName)) {
                                chain.proceed(arrayOf(pasteController.preemptive, chain.args[1]))
                            } else {
                                chain.proceed()
                            }
                            pasteController.activeClipInfo(liveEditorInfo())
                            if (session != null && nativeCandidates?.isOwningStrip == true) {
                                scheduleStripRefresh()
                            }
                            res
                        }
                    }
                    hooks += hook(expired).intercept { chain ->
                        // Keep non-sensitive paste chips alive beyond the 2-minute stock timeout;
                        // let sensitive (password manager) clips expire on stock Gboard's timer.
                        val items = chain.args.getOrNull(0) as? List<*>
                        if (autoPaste?.containsSensitiveClip(items) == true) {
                            chain.proceed()
                        } else {
                            false
                        }
                    }
                    hooks += hook(dismiss).intercept { chain ->
                        autoPaste?.trackHelper(chain.thisObject)
                        val code = chain.args.getOrNull(0) as? Int
                        val sensitive = autoPaste?.isActiveClipSensitive() == true
                        if (code != null && NativeAutoPastePolicy.shouldSuppressDismiss(code, isSensitive = sensitive)) {
                            return@intercept null
                        }
                        val res = chain.proceed()
                        autoPaste?.clearCachedClip()
                        nativeCandidates?.clearPasteCandidates()
                        scheduleStripRefresh()
                        res
                    }
                    // Rewire native image (3-arg) & text (4-arg) paste chip clicks so active VN preedit
                    // finishes cleanly first and normal suggestions resume after paste (Fcitx5-style).
                    helperClass.declaredMethods.filter {
                        !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                            (it.parameterCount == 3 || it.parameterCount == 4) &&
                            it.parameterTypes[0] == View::class.java
                    }.forEach { clickMethod ->
                        hooks += hook(clickMethod).intercept { chain ->
                            runCatching { session?.beforeExternalPaste() }
                            clipsPasted++
                            lastCommittedWord = ""
                            val res = chain.proceed()
                            scheduleStripRefresh()
                            res
                        }
                    }
                    nativePasteHooked = true
                }
            }
            runCatching {
                val timeLimit = access.optionalMethod("clipboardTimeLimit")
                if (timeLimit != null) {
                    hooks += hook(timeLimit).intercept {
                        ClipboardHistoryPolicy.RETENTION_MS
                    }
                    val historyBridge = ClipboardHistoryBridge.from(timeLimit.declaringClass)
                    if (historyBridge != null) {
                        hooks += hook(historyBridge.loadItemsMethod).intercept { chain ->
                            val ctx = chain.args.getOrNull(0) as? Context
                            val includeHeaders = (chain.args.getOrNull(1) as? Boolean) ?: true
                            if (ctx != null) {
                                historyBridge.loadPersistentHistory(ctx, includeHeaders)?.let {
                                    return@intercept it
                                }
                            }
                            chain.proceed()
                        }
                        clipboardHistoryHooked = true
                    }
                }
                val adapterTrim = access.optionalMethod("clipboardAdapterTrim")
                if (adapterTrim != null) {
                    hooks += hook(adapterTrim).intercept { null }
                    clipboardAdapterTrimHooked = true
                }
            }
            runCatching {
                val itemFromClip = access.optionalMethod("clipboardItemFromClip")
                if (itemFromClip != null) {
                    val captureController = ClipboardCaptureController.from(
                        itemFromClip.returnType,
                        longClipCache,
                        itemFromClip.declaringClass,
                    )
                    if (captureController != null) {
                        hooks += hook(itemFromClip).intercept { chain ->
                            if (captureController.shouldBlockCapture(
                                    chain.thisObject,
                                    currentEditorInfo,
                                    activeEditorInfo,
                                    runCatching { imsRef?.get()?.currentInputEditorInfo }.getOrNull(),
                                )) {
                                autoPaste?.clearCachedClip()
                                return@intercept null
                            }
                            val item = chain.proceed()
                            val clipData = chain.args.getOrNull(1) as? ClipData
                            val clipDesc = chain.args.getOrNull(2) as? ClipDescription
                            if (runCatching { captureController.restoreFullText(item, clipData, clipDesc) }.getOrDefault(false)) {
                                longClipsCaptured++
                            }
                            item
                        }
                        val entityExtract = access.optionalMethod("clipboardEntityExtract")
                        if (entityExtract != null) {
                            hooks += hook(entityExtract).intercept { chain ->
                                val item = chain.args.getOrNull(0)
                                if (runCatching { captureController.shouldSkipEntityExtraction(item) }.getOrDefault(false)) {
                                    return@intercept null
                                }
                                chain.proceed()
                            }
                        }
                        clipboardCaptureHooked = true
                    }
                }
                val pasteMethod = access.optionalMethod("clipboardPasteText")
                val pasteRewriter = ClipboardPasteRewriter.from(access)
                if (pasteMethod != null && pasteRewriter != null) {
                    hooks += hook(pasteMethod).intercept { chain ->
                        runCatching { session?.beforeExternalPaste() }
                        lastCommittedWord = ""
                        @Suppress("UNCHECKED_CAST")
                        val origConsumer = chain.args.getOrNull(1) as? Consumer<Any>
                        val rawText = chain.args.getOrNull(3) as? String
                        val resolved = rawText?.let(longClipCache::resolve)
                        val result = if (origConsumer != null) {
                            val wrapped = pasteRewriter.wrapConsumer(origConsumer, resolved) {
                                pastesRewritten++
                            }
                            val nextArgs = chain.args.toTypedArray()
                            nextArgs[1] = wrapped
                            if (resolved != null && resolved !== rawText) {
                                nextArgs[3] = resolved
                            }
                            chain.proceed(nextArgs)
                        } else {
                            chain.proceed()
                        }
                        scheduleStripRefresh()
                        result
                    }
                    clipboardPasteHooked = true
                }
                val icWrapperReplace = access.optionalMethod("icWrapperReplace")
                val chunkBridge = ChunkedInputConnectionBridge.from(access)
                if (icWrapperReplace != null && chunkBridge != null) {
                    hooks += hook(icWrapperReplace).intercept { chain ->
                        val wrapper = chain.thisObject
                        val text = chain.args.getOrNull(2) as? CharSequence
                        if (wrapper != null && text != null && text.length > ClipboardTextSafety.PASTE_CHUNK_CHARS) {
                            chunkedCommits++
                            val before = chain.args[0]
                            val after = chain.args[1]
                            return@intercept chunkBridge.replaceTextChunked(wrapper, text) { firstChunk ->
                                chain.proceed(arrayOf(before, after, firstChunk, false, false))
                            }
                        }
                        chain.proceed()
                    }
                    icChunkReplaceHooked = true
                }
                val icCommit = access.optionalMethod("icCommitText")
                if (icCommit != null) {
                    hooks += hook(icCommit).intercept { chain ->
                        val ic = chain.args.getOrNull(0) as? InputConnection
                        val text = chain.args.getOrNull(1) as? CharSequence
                        val pos = chain.args.getOrNull(2) as? Int ?: 1
                        if (ic != null && text != null && text.length > ClipboardTextSafety.PASTE_CHUNK_CHARS && pos == 1) {
                            chunkedCommits++
                            val handler = mainHandler
                            val deferredAsync = java.util.concurrent.Executor { task ->
                                // Wait for ClipboardUtils.d's trailing -10090 endBatchEdit on the main
                                // thread before streaming background windows so batch edits never overlap.
                                if (handler != null && Looper.myLooper() == Looper.getMainLooper()) {
                                    handler.post { ClipboardTextSafety.pasteExecutor.execute(task) }
                                } else {
                                    ClipboardTextSafety.pasteExecutor.execute(task)
                                }
                            }
                            val capturedEditor = liveEditorInfo()
                            ClipboardTextSafety.commitTextChunked(
                                ic = ic,
                                text = text,
                                asyncExecutor = deferredAsync,
                                isStillActive = {
                                    ClipboardTextSafety.isConnectionStillActive(
                                        ims = imsRef?.get(),
                                        expectedIc = ic,
                                        expectedEditor = capturedEditor,
                                        liveEditor = ::liveEditorInfo,
                                    )
                                },
                            )
                            return@intercept null
                        }
                        chain.proceed()
                    }
                    icChunkCommitHooked = true
                }
            }
            runCatching {
                autoCapBridge = AutoCapBridge.from(access)
            }
            runCatching {
                val bridge = NativeCandidateBridge.from(access)
                if (bridge != null) {
                    nativeCandidates = bridge
                    hooks += hook(bridge.requestCandidatesMethod).intercept { chain ->
                        val active = session
                        val ime = chain.thisObject
                        if (active != null && active.ime === ime && active.suggestionsAllowed) {
                            val maxCount = (chain.args.getOrNull(0) as? Int) ?: 6
                            val activeClip = if (Looper.myLooper() == Looper.getMainLooper()) {
                                autoPaste?.activeClipInfo(liveEditorInfo())
                            } else {
                                autoPaste?.cachedClipInfo()
                            }
                            val slots = if (Looper.myLooper() == Looper.getMainLooper()) {
                                stripBar?.candidateSlotCount() ?: NativeCandidateBridge.DEFAULT_VISIBLE_SLOTS
                            } else {
                                stripBar?.cachedSlotCount() ?: NativeCandidateBridge.DEFAULT_VISIBLE_SLOTS
                            }
                            if (runCatching {
                                    bridge.handleRequestCandidates(ime, maxCount, activeClip, slots)
                                }.getOrDefault(false)) {
                                return@intercept null
                            }
                        }
                        if (isVirtualViActive()) {
                            // Never allow Delight5 EN to answer requestCandidates in Virtual VI.
                            return@intercept null
                        }
                        chain.proceed()
                    }
                    bridge.selectCandidateMethods.forEach { selectMethod ->
                        hooks += hook(selectMethod).intercept { chain ->
                            val tapped = chain.args.getOrNull(0)
                            val pasteClip = bridge.lookupPasteSelection(tapped)
                            if (pasteClip != null) {
                                if (chain.args.getOrNull(1) == true) {
                                    handleInStripPasteTap(chain.thisObject, pasteClip)
                                }
                                return@intercept null
                            }
                            if (bridge.isSyntheticPasteCandidate(tapped)) {
                                // Fallback chip barrier: never commit a stale synthetic paste chip's text.
                                return@intercept null
                            }
                            val active = session
                            if (active != null && active.ime === chain.thisObject && active.suggestionsAllowed) {
                                val bound = bridge.lookupSelection(tapped)
                                if (bound == null) {
                                    if (isVirtualViActive()) {
                                        // Never commit unknown stock EN candidates in Virtual VI.
                                        return@intercept null
                                    }
                                    // Native VI host: user tapped a stock Gboard candidate (Delight5 next-word).
                                    if (chain.args.getOrNull(1) == true) {
                                        lastHostCandidateTapMs = SystemClock.uptimeMillis()
                                    }
                                    return@intercept chain.proceed()
                                }
                                if (chain.args.getOrNull(1) == true) {
                                    runCatching { handleSuggestionTap(bound) }
                                }
                                return@intercept null
                            }
                            if (isVirtualViActive()) {
                                return@intercept null
                            }
                            chain.proceed()
                        }
                    }
                }
            }
            resolution = if (synchronous) "installed" else "installed_reactivate_field"
            log("hooks installed ($resolution); configured=$enabled")
        } catch (error: Throwable) {
            hooks.forEach { runCatching { it.unhook() } }
            installedAccess = null
            managerFieldRef = null
            languageSwitcher = null
            spacebarController = null
            autoPaste = null
            pasteChipSwipe = null
            autoCapBridge = null
            nativeCandidates = null
            globeThrottleLatinHooked = false
            globeThrottleCjkHooked = false
            subtypeDeferHooked = false
            viewPoolPreserveHooked = false
            viDecoderDeferHooked = false
            fastPairHooked = false
            spacebarHooked = false
            nativePasteHooked = false
            pasteSwipeHooked = false
            clipboardHistoryHooked = false
            clipboardAdapterTrimHooked = false
            clipboardCaptureHooked = false
            clipboardPasteHooked = false
            icChunkReplaceHooked = false
            icChunkCommitHooked = false
            resolution = "installation_rejected:" + error.javaClass.simpleName
            log(resolution)
        }
    }

    private fun endSession(
        finish: Boolean,
        finishForSwitch: Boolean = false,
        clearStripSync: Boolean = true,
    ): Boolean {
        cancelDeferredStripSync()
        val current = session ?: return false
        session = null
        totalExecutions += current.executions
        totalReads += current.reads
        totalWrites += current.writes
        totalBegins += current.begins
        totalAdoptions += current.adoptions
        totalSelects += current.selects
        totalRetires += current.retires
        totalExternalClears += current.externalClears
        totalReadNanos += current.readNanos
        totalDispatchNanos += current.dispatchNanos
        if (current.maxDispatchNanos > maxDispatchNanos) maxDispatchNanos = current.maxDispatchNanos
        var hadStrip = false
        try {
            if (finishForSwitch) current.finishForLanguageSwitch()
            else if (finish) current.finish()
        } finally {
            current.abandon()
            lastCommittedWord = ""
            autoCapBridge?.reset()
            if (clearStripSync) {
                nativeCandidates?.clear(current.ime)
            } else {
                hadStrip = nativeCandidates?.releaseOwnershipWithoutHostCall() ?: false
            }
            predictor?.flushAsync()
            if (clearStripSync) {
                scheduleStripRefresh()
            }
        }
        return hadStrip
    }

    private fun failSession(error: Throwable) {
        runCatching { endSession(false) }
        log("session unavailable " + error.javaClass.simpleName)
    }
    private fun log(value: String) = log(Log.INFO, LOG_TAG, value)

    companion object {
        const val LOG_TAG = "GboardW"
        const val TARGET = "com.google.android.inputmethod.latin"
        const val DIAGNOSTIC = "com.ez.gboardw.DIAGNOSTIC"
        const val CONFIGURE = "com.ez.gboardw.CONFIGURE"
        private const val PAIR_STATE_FILE = "pair_state.properties"
        private const val PREF_AUTO_CAPITALIZATION = "enable_auto_capitalization"
    }
}

/**
 * Semantic reflection probes for Gboard's two globe-key (-10011) post-typing throttles:
 * 1. LatinIme's static 0-arg Delight5 decoder-config builder (globe_key_ignore_time_interval, default 500f).
 * 2. KeyThrottlerModule's SparseArray<Flag> map (globe_key_ignore_time_interval_for_cjk, key -10011).
 */
internal object GlobeThrottlePolicy {
    const val GLOBE_KEY_CODE = -10011
    private const val DEFAULT_GLOBE_IGNORE_MS = 500.0f

    fun findLatinThrottleConfig(latinClass: Class<*>): Pair<Method, Field>? {
        for (method in latinClass.declaredMethods) {
            if (!Modifier.isStatic(method.modifiers) || method.parameterCount != 0) continue
            val ret = method.returnType
            if (ret.isPrimitive || ret == Void.TYPE || ret == String::class.java) continue
            val defaultField = ret.declaredFields.singleOrNull {
                Modifier.isStatic(it.modifiers) && it.type == ret
            } ?: continue
            defaultField.isAccessible = true
            val defaultInstance = runCatching { defaultField.get(null) }.getOrNull() ?: continue
            val matches = ret.declaredFields.filter { f ->
                !Modifier.isStatic(f.modifiers) && f.type == Float::class.javaPrimitiveType && runCatching {
                    f.isAccessible = true
                    f.getFloat(defaultInstance) == DEFAULT_GLOBE_IGNORE_MS
                }.getOrDefault(false)
            }
            if (matches.size == 1) {
                method.isAccessible = true
                return method to matches.single()
            }
        }
        return null
    }

    fun findKeyThrottlerSparseArray(throttlerClass: Class<*>): Field? =
        throttlerClass.declaredFields.singleOrNull {
            !Modifier.isStatic(it.modifiers) && it.type == SparseArray::class.java
        }?.apply { isAccessible = true }
}
