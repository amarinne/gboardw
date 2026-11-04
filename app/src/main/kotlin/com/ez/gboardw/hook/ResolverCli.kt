package com.ez.gboardw.hook

import dalvik.system.PathClassLoader
import java.io.File
import org.json.JSONObject

/** Headless APK replay uses the production resolver and preflight, without typing or installing hooks. */
object ResolverCli {
    @JvmStatic fun main(args: Array<String>) {
        require(args.size == 3) { "ResolverCli <apk> <disposable-cache-directory> <dexkit-library>" }
        val apk = File(args[0]); val directory = File(args[1]).apply { mkdirs() }
        val loader = PathClassLoader(apk.path, ResolverCli::class.java.classLoader)
        System.setProperty("gboardw.dexkit", args[2])
        val generation = sha256((fileSha256(apk) + BuildConfig.BUILD_ID + "semantic3").toByteArray())
        val record = ResolutionCache(File(directory,"resolution.properties")).resolve(generation,System.currentTimeMillis(), {
            BridgeRunner.discover(apk.path,generation,directory,loader)
        }, { runCatching { HostProfile.preflight(it,loader) }.isSuccess })
        println(JSONObject().put("artifact_sha256",fileSha256(apk)).put("status",record.status.name)
            .put("module_version",BuildConfig.VERSION_NAME).put("build_id",BuildConfig.BUILD_ID)
            .put("reason",record.reason).put("candidates",record.candidates).put("attempts",record.attempts)
            .put("scans",BridgeRunner.scans).put("bridges",BridgeRunner.bridges)
            .put("symbols",JSONObject(record.descriptors)).toString())
        kotlin.system.exitProcess(if (record.status == Status.resolved) 0 else 2)
    }
}
