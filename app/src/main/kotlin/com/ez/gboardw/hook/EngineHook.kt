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
    private var session: ComposerSession? = null
    private var enabled = false
    private var configuredIme = ""
    private var lastIme = ""
    private var lastLanguage = ""
    @Volatile private var resolution = "starting"
    @Volatile private var generation = ""
    @Volatile private var baseSha = ""
    @Volatile private var scanCount = 0
    @Volatile private var bridgeCount = 0
    @Volatile private var reason = ""
    @Volatile private var candidates = 0
    @Volatile private var attempts = 0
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

    private fun initialize(context: Context, loader: ClassLoader) {
        if (directory != null) return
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
                    resultData = JSONObject().put("resolution", resolution).put("generation", generation)
                        .put("module_version", BuildConfig.VERSION_NAME).put("build_id", BuildConfig.BUILD_ID)
                        .put("base_sha256", baseSha).put("scans", scanCount).put("bridges", bridgeCount)
                        .put("reason", reason).put("candidates", candidates).put("attempts", attempts)
                        .put("enabled", enabled).put("configured_ime", configuredIme)
                        .put("active_ime", lastIme).put("language", lastLanguage)
                        .put("preedit_active", session?.preeditActive ?: false)
                        .put("history_retained", session?.historyRetained ?: false)
                        .put("editor_status", session?.editorStatus ?: "idle")
                        .put("session_failure", session?.failureReason ?: "")
                        .put("executions", session?.executions ?: 0).toString()
                }
            }
        }, IntentFilter().apply { addAction(DIAGNOSTIC); addAction(CONFIGURE) }, Manifest.permission.DUMP,
            Handler(Looper.getMainLooper()), Context.RECEIVER_EXPORTED)

        Thread({
            try {
                val info = context.packageManager.getPackageInfo(TARGET, 0)
                val artifacts = (listOf(info.applicationInfo!!.sourceDir) +
                    (info.applicationInfo!!.splitSourceDirs?.toList() ?: emptyList())).map(::File)
                baseSha = fileSha256(artifacts.first())
                val identity = artifacts.joinToString("\n") { it.path + ":" + fileSha256(it) }
                generation = sha256(("cache${ResolutionCache.FORMAT}/${SemanticDiscovery.REVISION}/" + TARGET + "/" + info.longVersionCode + "/" +
                    info.lastUpdateTime + "/" + identity + "/" + BuildConfig.BUILD_ID).toByteArray())
                val cache = ResolutionCache(File(dir, "resolution.properties"))
                val record = cache.resolve(generation, System.currentTimeMillis(), {
                    BridgeRunner.discover(artifacts.first().path, generation, dir, loader)
                }, { descriptors -> runCatching { HostProfile.preflight(descriptors, loader) }.isSuccess })
                scanCount = BridgeRunner.scans; bridgeCount = BridgeRunner.bridges
                resolution = record.status.name
                reason = record.reason; candidates = record.candidates; attempts = record.attempts
                if (record.status == Status.resolved) {
                    val access = HostProfile.preflight(record.descriptors, loader)
                    try { com.ez.gboardw.engine.NativeEngine.claim() }
                    catch (error: Throwable) {
                        resolution = "native_unavailable:" + error.javaClass.simpleName
                        return@Thread
                    }
                    Handler(Looper.getMainLooper()).post { install(access) }
                }
            } catch (error: Throwable) {
                resolution = "query_error:" + error.javaClass.simpleName
                log("unavailable " + error.javaClass.simpleName)
            }
        }, "GboardVikeyDiscovery").start()
    }

    private fun install(access: Access) {
        val hooks = mutableListOf<XC_MethodHook.Unhook>()
        try {
            hooks += XposedBridge.hookMethod(access.method("activate"), object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching { endSession(false) }.onFailure { failSession(it) }
                }
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.hasThrowable()) return
                    runCatching {
                        lastLanguage = (access.field("locale").get(param.thisObject) as Locale).language
                        val definition = access.field("definition").get(param.thisObject)
                        lastIme = HostProfile.imeId(requireNotNull(definition))
                        val editor = param.args[0] as EditorInfo
                        if (enabled && lastLanguage == "vi" && lastIme == configuredIme && InputPolicy.supportsField(editor.inputType)) {
                            session = ComposerSession(param.thisObject, requireNotNull(access.field("manager").get(param.thisObject)), access) { callback ->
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
            resolution = "installed_reactivate_field"
            log("hooks installed; configured=" + enabled)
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
