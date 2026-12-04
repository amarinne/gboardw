package com.ez.gboardw.hook

import dalvik.system.PathClassLoader
import java.io.File
import org.json.JSONObject

object ResolverCli {
    @JvmStatic fun main(args: Array<String>) {
        require(args.size == 3) { "ResolverCli <apk> <disposable-cache-directory> <dexkit-library>" }
        val apk = File(args[0]); val directory = File(args[1]).apply { mkdirs() }
        val loader = PathClassLoader(apk.path, ResolverCli::class.java.classLoader)
        System.setProperty("gboardw.dexkit", args[2])
        val apkSha = fileSha256(apk)
        val generation = sha256((apkSha + HostProfile.rolesHash + "cache${ResolutionCache.FORMAT}/${SemanticDiscovery.REVISION}").toByteArray())
        val (record, _) = ResolutionCache(File(directory,"resolution.properties")).resolveMapped(generation, System.currentTimeMillis(), {
            BridgeRunner.discoverWithAccess(apk.path, generation, directory, loader)
        }, { runCatching { HostProfile.preflight(it, loader) }.getOrNull() })
        println(JSONObject().put("artifact_sha256", apkSha).put("status", record.status.name)
            .put("module_version",BuildConfig.VERSION_NAME).put("build_id",BuildConfig.BUILD_ID)
            .put("reason",record.reason).put("candidates",record.candidates).put("attempts",record.attempts)
            .put("scans",BridgeRunner.scans).put("bridges",BridgeRunner.bridges)
            .put("symbols",JSONObject(record.descriptors)).toString())
        kotlin.system.exitProcess(if (record.status == Status.resolved) 0 else 2)
    }
}
