package com.ez.gboardw.hook

import android.Manifest
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import com.ez.gboardw.engine.GuardedHost
import android.os.Looper
import android.view.inputmethod.EditorInfo
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File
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
    private var directory: File? = null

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
        val dir = File(context.noBackupFilesDir, "gboardw-engine").apply { mkdirs() }
        directory = dir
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
                    val reads = active?.reads ?: 0
                    val execs = active?.executions ?: 0
                    val avgReadUs = if (reads > 0) (active!!.readNanos / reads) / 1000L else 0L
                    val avgDispatchUs = if (execs > 0) (active!!.dispatchNanos / execs) / 1000L else 0L
                    val maxDispatchUs = (active?.maxDispatchNanos ?: 0L) / 1000L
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
                        .put("writes", active?.writes ?: 0)
                        .put("begins", active?.begins ?: 0)
                        .put("adoptions", active?.adoptions ?: 0)
                        .put("selects", active?.selects ?: 0)
                        .put("retires", active?.retires ?: 0)
                        .put("external_clears", active?.externalClears ?: 0)
                        .put("avg_read_us", avgReadUs)
                        .put("avg_dispatch_us", avgDispatchUs)
                        .put("max_dispatch_us", maxDispatchUs).toString()
                }
            }
        }, IntentFilter().apply { addAction(DIAGNOSTIC); addAction(CONFIGURE) }, Manifest.permission.DUMP,
            Handler(Looper.getMainLooper()), Context.RECEIVER_EXPORTED)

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
                    Handler(Looper.getMainLooper()).post {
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
                        val editor = param.args[0] as EditorInfo
                        if (enabled && lang == "vi" && imeId == configuredIme && InputPolicy.supportsField(editor.inputType)) {
                            session = ComposerSession(param.thisObject, requireNotNull(managerField.get(param.thisObject)), access) { callback ->
                                GuardedHost(AndroidEditor(param.thisObject, callback, access))
                            }
                        }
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
                        if (current.beforeHostHandle(param.args[0])) param.result = true
                    }.onFailure { failSession(it) }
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
            resolution = if (synchronous) "installed" else "installed_reactivate_field"
            log("hooks installed (${resolution}); configured=$enabled")
        } catch (error: Throwable) {
            hooks.forEach { runCatching { it.unhook() } }
            resolution = "installation_rejected:" + error.javaClass.simpleName
            log(resolution)
        }
    }

    private fun endSession(finish: Boolean) {
        val current = session ?: return
        session = null
        try { if (finish) current.finish() }
        finally { current.abandon() }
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
