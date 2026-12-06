package com.ez.gboardw.hook

import android.Manifest
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.SparseArray
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import com.ez.gboardw.engine.GuardedHost
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale
import java.util.Properties
import org.json.JSONObject

class EngineHook : IXposedHookLoadPackage {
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
    @Volatile private var nativePasteHooked = false
    @Volatile private var nativeCandidates: NativeCandidateBridge? = null
    @Volatile private var editorCandidatesHooked = false
    @Volatile private var globeThrottleLatinHooked = false
    @Volatile private var globeThrottleCjkHooked = false
    private val hookedEditorClasses = HashSet<Class<*>>()
    @Volatile private var lastHostCandidateTapMs = 0L
    private var directory: File? = null
    private var imsRef: WeakReference<InputMethodService>? = null
    private var lastInputViewRef: WeakReference<View>? = null
    private var predictor: VietnamesePredictor? = null
    private var mainHandler: Handler? = null
    private var stripBar: SuggestionStripBar? = null
    @Volatile private var languageSwitcher: LanguageSwitcher? = null
    private var languagePopup: LanguagePopupMenu? = null
    private var lastCommittedWord = ""
    private var stripSyncGen = 0L
    private var deferredStripRunnable: Runnable? = null

    override fun handleLoadPackage(p: XC_LoadPackage.LoadPackageParam) {
        if (p.packageName != TARGET || p.processName != TARGET) return
        XposedBridge.hookMethod(Application::class.java.getDeclaredMethod("attach", Context::class.java),
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val context = param.args[0] as Context
                    runCatching { initialize(context, p.classLoader) }.onFailure {
                        resolution = "initialization_failed:" + it.javaClass.simpleName
                        log(resolution)
                    }
                }
            })
        hookInputMethodServiceUi()
    }

    private fun hookInputMethodServiceUi() {
        runCatching {
            XposedBridge.hookMethod(
                InputMethodService::class.java.getDeclaredMethod("setInputView", View::class.java),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val ims = param.thisObject as? InputMethodService ?: return
                        val view = param.args[0] as? View ?: return
                        imsRef = WeakReference(ims)
                        lastInputViewRef = WeakReference(view)
                        runCatching {
                            tryAttachStrip(ims, view)
                            scheduleStripRefresh()
                        }
                    }
                }
            )
            XposedBridge.hookMethod(
                InputMethodService::class.java.getDeclaredMethod("onWindowShown"),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val ims = param.thisObject as? InputMethodService ?: return
                        imsRef = WeakReference(ims)
                        runCatching {
                            tryAttachStrip(ims, lastInputViewRef?.get())
                            scheduleStripRefresh()
                        }
                    }
                }
            )
            XposedBridge.hookMethod(
                InputMethodService::class.java.getDeclaredMethod(
                    "onStartInputView", EditorInfo::class.java, Boolean::class.javaPrimitiveType
                ),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val ims = param.thisObject as? InputMethodService ?: return
                        imsRef = WeakReference(ims)
                        runCatching {
                            tryAttachStrip(ims, lastInputViewRef?.get())
                            scheduleStripRefresh()
                        }
                    }
                }
            )
            XposedBridge.hookMethod(
                InputMethodService::class.java.getDeclaredMethod("onWindowHidden"),
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        runCatching { languagePopup?.dismiss() }
                    }
                }
            )
            XposedBridge.hookMethod(
                InputMethodService::class.java.getDeclaredMethod(
                    "onFinishInputView", Boolean::class.javaPrimitiveType
                ),
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        runCatching {
                            languagePopup?.dismiss()
                            lastCommittedWord = ""
                            predictor?.flushAsync()
                            scheduleStripRefresh()
                        }
                    }
                }
            )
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

    private fun ensureLanguagePopup(): LanguagePopupMenu {
        languagePopup?.let { return it }
        return LanguagePopupMenu(
            switcherProvider = { languageSwitcher },
            activeLanguageProvider = { lastLanguage },
            onSwitching = { option ->
                if (option.langTag != "vi") {
                    runCatching { endSession(true) }
                }
                mainHandler?.post {
                    runCatching {
                        tryAttachStrip(imsRef?.get(), lastInputViewRef?.get())
                        ensureStripBar().showLanguageLoading(delayMs = 90L)
                    }
                }
            },
            onSwitched = { scheduleStripRefresh() },
        ).also { languagePopup = it }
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
            )
        }.getOrDefault(false)
        if (ok) {
            suggestionsAccepted++
            if (prev.isNotEmpty()) predictor?.recordPair(prev, item.text)
            lastCommittedWord = item.text
            scheduleDeferredStripSync(triggerHostNextWord = appendSpace)
        } else {
            // Stale candidate (e.g. caret moved externally): clear strip without mutating text.
            nativeCandidates?.clear(active.ime)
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
        if (enabled && lastLanguage == "vi" && active.suggestionsAllowed &&
            !active.isLiteralMode && !active.isMidWord && active.cursorWord().isNotEmpty()) {
            // Lightweight (<1us) synchronous ownership claim blocks off-main Delight5 callbacks
            // until the deferred candidate publish executes on the next Looper tick.
            nativeCandidates?.claimStripForWord(active.ime)
        }
        scheduleDeferredStripSync(triggerHostNextWord = false)
    }

    private fun scheduleDeferredStripSync(
        triggerHostNextWord: Boolean = false,
        refreshBefore: Boolean = false,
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
            }
            refreshStripNow(triggerHostNextWord = triggerHostNextWord)
        }
        deferredStripRunnable = task
        handler.post(task)
    }

    private fun publishWordCandidates(active: ComposerSession, word: String) {
        if (!active.suggestionsAllowed) return
        val bridge = nativeCandidates ?: return
        val prev = active.previousWord()
        val suggestions = predictor?.suggest(word, prev, 6) ?: emptyList()
        bridge.publishWord(
            ime = active.ime,
            items = suggestions,
            sourceWord = word,
            connection = active.lastReadConnection,
            caretOffset = active.lastReadCaret,
        )
    }

    private fun refreshStripNow(triggerHostNextWord: Boolean = false) {
        val bar = ensureStripBar()
        if (bar.needsAttach()) {
            runCatching { tryAttachStrip(imsRef?.get(), lastInputViewRef?.get()) }
        }
        val bridge = nativeCandidates ?: return
        val active = session
        if (active == null || !enabled || lastLanguage != "vi" || !active.suggestionsAllowed ||
            active.isLiteralMode || active.isMidWord) {
            bridge.clear(active?.ime)
            return
        }
        val word = active.cursorWord()
        if (word.isNotEmpty()) {
            publishWordCandidates(active, word)
        } else if (triggerHostNextWord) {
            // Word finished with Space or candidate tap: hand strip back to Gboard's own
            // Delight5 Vietnamese neural engine for real next-word predictions.
            bridge.handOffToHostNextWord(active.ime)
        } else if (bridge.isOwningStrip) {
            // Caret no longer touches a word (e.g., deleted word back to empty or space):
            // if a preceding word exists across a space, let Gboard predict next words; else clear.
            if (active.previousWord().isNotEmpty()) {
                bridge.handOffToHostNextWord(active.ime)
            } else {
                lastCommittedWord = ""
                bridge.clear(active.ime)
            }
        }
    }

    private fun reclaimIfCaretOnWord(active: ComposerSession): Boolean {
        if (session !== active || !enabled || lastLanguage != "vi" || !active.suggestionsAllowed) return false
        if (active.isLiteralMode || active.isMidWord) return false
        active.refreshBeforeFromEditor()
        val word = active.cursorWord()
        if (word.isEmpty()) return false
        publishWordCandidates(active, word)
        return true
    }

    private fun ensureEditorCandidateHooks(ime: Any, bridge: NativeCandidateBridge) {
        val editor = bridge.editorOf(ime) ?: return
        val editorClass = editor.javaClass
        synchronized(hookedEditorClasses) {
            if (!hookedEditorClasses.add(editorClass)) return
        }
        runCatching {
            val updatedMethod = editorClass.getMethod(
                bridge.textCandidatesUpdated.name,
                Boolean::class.javaPrimitiveType,
            )
            XposedBridge.hookMethod(updatedMethod, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (bridge.isInsideBridgeCall) return
                    val active = session ?: return
                    if (!enabled || lastLanguage != "vi" || !active.suggestionsAllowed) return
                    if (param.thisObject !== bridge.editorOf(active.ime)) return
                    if (bridge.isOwningStrip) {
                        // Prevent stock Gboard from flashing the toolbar or pushing async
                        // Backspace candidates while GboardW owns the active Vietnamese word.
                        param.result = null
                        return
                    }
                    val hasCandidates = param.args.getOrNull(0) == true
                    if (hasCandidates && (SystemClock.uptimeMillis() - lastHostCandidateTapMs) >= 350L) {
                        if (Looper.myLooper() == Looper.getMainLooper()) {
                            if (reclaimIfCaretOnWord(active)) param.result = null
                        } else {
                            mainHandler?.post { reclaimIfCaretOnWord(active) }
                        }
                    }
                }
            })
            val appendMethod = editorClass.getMethod(
                bridge.appendTextCandidates.name,
                List::class.java,
                bridge.appendTextCandidates.parameterTypes[1],
                Boolean::class.javaPrimitiveType,
            )
            XposedBridge.hookMethod(appendMethod, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (bridge.isInsideBridgeCall) return
                    val active = session ?: return
                    if (!enabled || lastLanguage != "vi" || !active.suggestionsAllowed) return
                    if (param.thisObject !== bridge.editorOf(active.ime)) return
                    if (bridge.isOwningStrip) {
                        param.result = null
                        return
                    }
                    if ((SystemClock.uptimeMillis() - lastHostCandidateTapMs) >= 350L) {
                        if (Looper.myLooper() == Looper.getMainLooper()) {
                            val word = active.cursorWord()
                            if (word.isNotEmpty() && !active.isLiteralMode && !active.isMidWord) {
                                param.result = null
                                publishWordCandidates(active, word)
                            }
                        } else {
                            mainHandler?.post { reclaimIfCaretOnWord(active) }
                        }
                    }
                }
            })
            editorCandidatesHooked = true
        }
    }

    private fun prewarmNativeIndex() {
        Thread({
            runCatching { com.ez.gboardw.engine.NativeEngine.suggest("a", 1) }
        }, "GboardWIndexWarm").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }.start()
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
        mainHandler = Handler(Looper.getMainLooper())
        val dir = File(context.noBackupFilesDir, "gboardw-engine").apply { mkdirs() }
        directory = dir
        predictor = VietnamesePredictor(File(dir, "user_bigrams.tsv"))
        val config = Properties().apply {
            val file = File(dir, "config.properties")
            if (file.isFile && file.length() < 4096) runCatching { file.inputStream().use { load(it) } }
        }
        enabled = config.getProperty("enabled", "true") == "true"
        configuredIme = config.getProperty("imeId", "ime_vietnamese")
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                if (intent.action == CONFIGURE) {
                    val id = intent.getStringExtra("ime_id") ?: ""
                    val enable = intent.getBooleanExtra("enabled", false)
                    if (enable && (id.isEmpty() || id.length > 200 || id != lastIme || lastLanguage != "vi")) {
                        resultCode = 1; resultData = "Activate the intended Vietnamese Telex layout first"; return
                    }
                    runCatching { endSession(true) }.onFailure { failSession(it) }
                    enabled = enable; configuredIme = id
                    val next = Properties().apply { setProperty("enabled", enable.toString()); setProperty("imeId", id) }
                    atomicProperties(File(dir, "config.properties"), next)
                    resultData = "Saved; reactivate the field to apply"
                } else {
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
                        .put("active_ime", lastIme).put("language", lastLanguage)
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
                        .put("native_paste_hooked", nativePasteHooked)
                        .put("native_candidates_hooked", nativeCandidates != null)
                        .put("editor_candidates_hooked", editorCandidatesHooked)
                        .put("host_next_word_hooked", nativeCandidates?.hostNextWordHooked ?: false)
                        .put("native_candidates_count", nativeCandidates?.publishedCount ?: 0)
                        .put("langs", languageSwitcher?.count() ?: 0)
                        .put("globe_throttle_latin_hooked", globeThrottleLatinHooked)
                        .put("globe_throttle_cjk_hooked", globeThrottleCjkHooked)
                        .put("strip_state", stripBar?.debugState() ?: "uninitialized").toString()
                }
            }
        }, IntentFilter().apply { addAction(DIAGNOSTIC); addAction(CONFIGURE) }, Manifest.permission.DUMP,
            mainHandler, Context.RECEIVER_EXPORTED)

        val info = context.packageManager.getPackageInfo(TARGET, 0)
        val appInfo = info.applicationInfo!!
        val artifacts = (listOf(appInfo.sourceDir) +
            (appInfo.splitSourceDirs?.toList() ?: emptyList())).map(::File)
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
                prewarmNativeIndex()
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
                    prewarmNativeIndex()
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
        val hooks = mutableListOf<XC_MethodHook.Unhook>()
        val localeField = access.field("locale")
        val definitionField = access.field("definition")
        val managerField = access.field("manager")
        try {
            hooks += XposedBridge.hookMethod(access.method("activate"), object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching { endSession(false) }.onFailure { failSession(it) }
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.hasThrowable()) return
                    runCatching {
                        val lang = (localeField.get(param.thisObject) as Locale).language
                        val definition = definitionField.get(param.thisObject)
                        val imeId = HostProfile.imeId(requireNotNull(definition))
                        lastLanguage = lang
                        lastIme = imeId
                        lastCommittedWord = ""
                        mainHandler?.post { stripBar?.clearLanguageLoading() }
                        val editor = param.args[0] as EditorInfo
                        if (enabled && lang == "vi" && imeId == configuredIme && InputPolicy.supportsField(editor.inputType)) {
                            val suggestionsAllowed = InputPolicy.supportsSuggestions(editor.inputType)
                            if (suggestionsAllowed) {
                                nativeCandidates?.let { ensureEditorCandidateHooks(param.thisObject, it) }
                            }
                            var created: ComposerSession? = null
                            created = ComposerSession(
                                ime = param.thisObject,
                                manager = requireNotNull(managerField.get(param.thisObject)),
                                access = access,
                                suggestionsAllowed = suggestionsAllowed,
                                onStateChange = { created?.let(::onComposerStateChanged) },
                                onWordCommitted = { prev, word ->
                                    lastCommittedWord = word
                                    predictor?.recordPair(prev, word)
                                },
                                onSpaceCommitted = { scheduleDeferredStripSync(triggerHostNextWord = true) },
                                onSuggestionUndone = { prev ->
                                    lastCommittedWord = prev
                                },
                                onExternalContextChanged = {
                                    cancelDeferredStripSync()
                                    lastCommittedWord = ""
                                    nativeCandidates?.clear(param.thisObject)
                                },
                            ) { callback ->
                                GuardedHost(AndroidEditor(param.thisObject, callback, access))
                            }
                            session = created
                        }
                        scheduleStripRefresh()
                    }.onFailure { failSession(it) }
                }
            })
            hooks += XposedBridge.hookMethod(access.method("deactivate"), object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val current = session ?: return
                    if (current.ime !== param.thisObject) return
                    runCatching { endSession(true) }.onFailure { failSession(it) }
                }
            })
            hooks += XposedBridge.hookMethod(access.method("handle"), object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val current = session ?: return
                    if (current.ime !== param.thisObject) return
                    runCatching {
                        if (current.isBackspacePress(param.args[0])) {
                            lastHostCandidateTapMs = 0L
                            if (current.suggestionsAllowed && current.currentWord.isEmpty()) {
                                // Pre-claim ownership before stock Backspace executes so off-main
                                // Delight5 Backspace candidates cannot leak during the delete.
                                nativeCandidates?.claimStripForWord(current.ime)
                            }
                        }
                        if (current.beforeHostHandle(param.args[0])) param.result = true
                    }.onFailure { failSession(it) }
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    val current = session ?: return
                    if (current.ime !== param.thisObject || param.hasThrowable() || !current.suggestionsAllowed) return
                    if (runCatching { current.isBackspacePress(param.args[0]) }.getOrDefault(false) &&
                        current.currentWord.isEmpty()) {
                        scheduleDeferredStripSync(triggerHostNextWord = false, refreshBefore = true)
                    }
                }
            })
            hooks += XposedBridge.hookMethod(access.method("accept"), object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val current = session ?: return
                    if (current.manager !== param.thisObject) return
                    runCatching {
                        current.overrideAccept(param.args[0])?.let { param.result = it }
                    }.onFailure { failSession(it) }
                }
            })
            hooks += XposedBridge.hookMethod(access.method("dispatch"), object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val current = session ?: return
                    if (current.manager !== param.thisObject) return
                    runCatching {
                        current.beforeDispatch(param.args[0])?.let { param.result = it }
                    }.onFailure { failSession(it) }
                }
            })
            // Disable Gboard's 300-500ms post-typing globe-key throttle cleanly at the source
            // without touching SoftKeyboardView touch press/release dispatch.
            runCatching {
                val target = GlobeThrottlePolicy.findLatinThrottleConfig(access.method("handle").declaringClass)
                if (target != null) {
                    val (configMethod, ignoreField) = target
                    hooks += XposedBridge.hookMethod(configMethod, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val cfg = param.result ?: return
                            runCatching { ignoreField.setFloat(cfg, 0.0f) }
                        }
                    })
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
                        hooks += XposedBridge.hookMethod(initMethod, object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                val holder = param.thisObject ?: return
                                runCatching {
                                    (mapField.get(holder) as? SparseArray<*>)?.delete(GlobeThrottlePolicy.GLOBE_KEY_CODE)
                                }
                            }
                        })
                        cjkHooked = true
                    }
                }
                if (intervalMethod != null) {
                    hooks += XposedBridge.hookMethod(intervalMethod, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (param.args.getOrNull(0) == GlobeThrottlePolicy.GLOBE_KEY_CODE) {
                                param.result = 0L
                            }
                        }
                    })
                    cjkHooked = true
                }
                globeThrottleCjkHooked = cjkHooked
            }
            runCatching {
                val switcher = LanguageSwitcher.from(access)
                if (switcher != null) {
                    languageSwitcher = switcher
                    val loader = access.method("handle").declaringClass.classLoader
                    val softKeyboardView = Class.forName(
                        "com.google.android.libraries.inputmethod.widgets.SoftKeyboardView", false, loader
                    )
                    val dispatchTouch = softKeyboardView.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java)
                    hooks += XposedBridge.hookMethod(dispatchTouch, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val view = param.thisObject as? View ?: return
                            val ev = param.args[0] as? MotionEvent ?: return
                            if (runCatching { ensureLanguagePopup().onTouch(view, ev) }.getOrDefault(false)) {
                                param.result = true
                            }
                        }
                    })
                }
            }
            runCatching {
                val expired = access.optionalMethod("autoPasteExpired")
                val dismiss = access.optionalMethod("autoPasteDismiss")
                if (expired != null && dismiss != null) {
                    hooks += XposedBridge.hookMethod(expired, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            // Keep Gboard's native clipboard paste chip alive beyond the 2-minute stock timeout.
                            param.result = false
                        }
                    })
                    hooks += XposedBridge.hookMethod(dismiss, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val code = (param.args.getOrNull(0) as? Int) ?: return
                            if (NativeAutoPastePolicy.shouldSuppressDismiss(code)) {
                                param.result = null
                            }
                        }
                    })
                    // Rewire native text & image paste chip clicks so active VN preedit finishes cleanly first.
                    val helperClass = expired.declaringClass
                    helperClass.declaredMethods.filter {
                        !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                            it.parameterCount == 3 && it.parameterTypes[0] == View::class.java
                    }.forEach { clickMethod ->
                        hooks += XposedBridge.hookMethod(clickMethod, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                runCatching { session?.beforeExternalPaste() }
                                clipsPasted++
                                lastCommittedWord = ""
                                scheduleStripRefresh()
                            }
                        })
                    }
                    nativePasteHooked = true
                }
            }
            runCatching {
                val bridge = NativeCandidateBridge.from(access)
                if (bridge != null) {
                    nativeCandidates = bridge
                    hooks += XposedBridge.hookMethod(bridge.requestCandidatesMethod, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val active = session ?: return
                            if (active.ime !== param.thisObject || !active.suggestionsAllowed) return
                            val maxCount = (param.args.getOrNull(0) as? Int) ?: 6
                            if (runCatching { bridge.handleRequestCandidates(param.thisObject, maxCount) }.getOrDefault(false)) {
                                param.result = null
                            }
                        }
                    })
                    bridge.selectCandidateMethods.forEach { selectMethod ->
                        hooks += XposedBridge.hookMethod(selectMethod, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val active = session ?: return
                                if (active.ime !== param.thisObject || !active.suggestionsAllowed) return
                                val bound = bridge.lookupSelection(param.args.getOrNull(0))
                                if (bound == null) {
                                    // User tapped a stock Gboard candidate (e.g., Delight5 next-word prediction).
                                    if (param.args.getOrNull(1) == true) {
                                        lastHostCandidateTapMs = SystemClock.uptimeMillis()
                                    }
                                    return
                                }
                                param.result = null
                                if (param.args.getOrNull(1) == true) {
                                    runCatching { handleSuggestionTap(bound) }
                                }
                            }
                        })
                    }
                }
            }
            resolution = if (synchronous) "installed" else "installed_reactivate_field"
            log("hooks installed ($resolution); configured=$enabled")
        } catch (error: Throwable) {
            hooks.forEach { runCatching { it.unhook() } }
            resolution = "installation_rejected:" + error.javaClass.simpleName
            log(resolution)
        }
    }

    private fun endSession(finish: Boolean) {
        cancelDeferredStripSync()
        val current = session ?: return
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
        try { if (finish) current.finish() }
        finally {
            current.abandon()
            lastCommittedWord = ""
            nativeCandidates?.clear(current.ime)
            predictor?.flushAsync()
            scheduleStripRefresh()
        }
    }

    private fun failSession(error: Throwable) {
        runCatching { endSession(false) }
        log("session unavailable " + error.javaClass.simpleName)
    }
    private fun log(value: String) = XposedBridge.log("GboardW: $value")

    companion object {
        const val TARGET = "com.google.android.inputmethod.latin"
        const val DIAGNOSTIC = "com.ez.gboardw.DIAGNOSTIC"
        const val CONFIGURE = "com.ez.gboardw.CONFIGURE"
    }
}

/**
 * Gboard AutoPasteSuggestionHelper dismiss reason codes:
 * 0 = text chip clicked, 1 = image chip clicked, 9 = 2-minute timeout expired.
 * Suppressing these keeps Gboard's native paste chip persistent (Fcitx5-style) across
 * pastes and timeouts while still allowing explicit clip deletion/replacement (7, 10).
 */
internal object NativeAutoPastePolicy {
    fun shouldSuppressDismiss(reasonCode: Int): Boolean =
        reasonCode == 0 || reasonCode == 1 || reasonCode == 9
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
