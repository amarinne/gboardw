@file:OptIn(org.luckypray.dexkit.annotations.DexKitExperimentalApi::class)
package com.ez.gboardw.hook

import java.io.File
import java.security.MessageDigest
import java.util.Properties
import org.luckypray.dexkit.DexKitCacheBridge

/** Direct DexKit references and native loading stay at this boundary. */
internal object BridgeRunner {
    var scans = 0; private set
    var bridges = 0; private set
    private var initialized = false

    @Synchronized
    fun discover(baseApk: String, generation: String, directory: File,
                 loader: ClassLoader): Record {
        if (!initialized) {
            DexKitCacheBridge.init(QueryCache(File(directory, "queries.properties")))
            DexKitCacheBridge.addListener(object : DexKitCacheBridge.CacheBridgeListener() {
                override fun onBridgeCreated(appTag: String) { bridges++ }
            })
            initialized = true
        }
        try { System.getProperty("gboardw.dexkit")?.let { System.load(it) } ?: System.loadLibrary("dexkit") }
        catch (_: Throwable) { return Record(generation, Status.query_error, reason = "native_unavailable") }
        val bridge = DexKitCacheBridge.create("gboardw-$generation", baseApk)
        scans++
        try {
            bridge.withBridge { native -> check(native.getDexNum() > 0) { "No DEX coverage" } }
            val descriptors = SemanticDiscovery(bridge, loader).discover()
            try { HostProfile.preflight(descriptors, loader) }
            catch (_: ReflectiveOperationException) { return Record(generation, Status.preflight_rejected, reason = "member_changed") }
            catch (_: IllegalArgumentException) { return Record(generation, Status.preflight_rejected, reason = "contract_changed") }
            return Record(generation, Status.resolved, descriptors = descriptors, reason = "semantic_discovery", candidates = descriptors.size)
        } catch (miss: DiscoveryMiss) {
            return Record(generation, miss.status, reason = "missing_" + miss.role.replace(Regex("[A-Z]")) { "_" + it.value.lowercase() }, candidates = miss.count)
        } catch (error: Throwable) {
            android.util.Log.e("GboardW", "discovery failed", error)
            return Record(generation, Status.query_error, reason = "query_failed")
        } finally {
            bridge.close()
            bridge.destroy()
        }
    }
}

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }

internal fun fileSha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(65536)
        while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private class QueryCache(private val file: File) : DexKitCacheBridge.Cache {
    private val data = Properties().apply {
        if (file.isFile && file.length() <= 131072) runCatching { file.inputStream().use { load(it) } }
    }
    @Synchronized override fun getString(key: String, default: String?) = data.getProperty(key, default)
    @Synchronized override fun putString(key: String, value: String) { data[key] = value; save() }
    @Synchronized override fun getStringList(key: String, default: List<String>?): List<String>? =
        data.getProperty(key)?.split('\n')?.filter { it.isNotEmpty() } ?: default
    @Synchronized override fun putStringList(key: String, value: List<String>) { data[key] = value.joinToString("\n"); save() }
    @Synchronized override fun remove(key: String) { data.remove(key); save() }
    @Synchronized override fun getAllKeys(): Collection<String> = data.stringPropertyNames().toList()
    @Synchronized override fun clearAll() { data.clear(); save() }
    private fun save() {
        if (data.size > 128) data.clear() // Derived data only; the complete family cache is separate.
        atomicProperties(file, data)
    }
}
