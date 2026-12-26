@file:OptIn(org.luckypray.dexkit.annotations.DexKitExperimentalApi::class)
package com.ez.gboardw.hook

import java.io.File
import java.util.Properties
import org.luckypray.dexkit.DexKitCacheBridge

internal object BridgeRunner {
    @Volatile var scans = 0; private set
    @Volatile var bridges = 0; private set
    private var queryCache: QueryCache? = null

    @Synchronized
    fun discover(baseApk: String, generation: String, directory: File,
                 loader: ClassLoader): Record =
        discoverWithAccess(baseApk, generation, directory, loader).first

    @Synchronized
    fun discoverWithAccess(baseApk: String, generation: String, directory: File,
                           loader: ClassLoader): Pair<Record, Access?> {
        if (queryCache == null) {
            val cache = QueryCache(File(directory, "queries.properties"))
            queryCache = cache
            DexKitCacheBridge.init(cache)
            DexKitCacheBridge.addListener(object : DexKitCacheBridge.CacheBridgeListener() {
                override fun onBridgeCreated(appTag: String) { bridges++ }
            })
        }
        try { System.getProperty("gboardw.dexkit")?.let { System.load(it) } ?: System.loadLibrary("dexkit") }
        catch (_: Throwable) { return Record(generation, Status.query_error, reason = "native_unavailable") to null }
        val bridge = DexKitCacheBridge.create("gboardw-$generation", baseApk)
        scans++
        try {
            bridge.withBridge { native ->
                native.setThreadNum(2)
                check(native.getDexNum() > 0) { "No DEX coverage" }
            }
            val descriptors = SemanticDiscovery(bridge, loader).discover()
            val access = try { HostProfile.preflight(descriptors, loader) }
            catch (_: ReflectiveOperationException) { return Record(generation, Status.preflight_rejected, reason = "member_changed") to null }
            catch (_: LinkageError) { return Record(generation, Status.preflight_rejected, reason = "member_changed") to null }
            catch (_: TypeNotPresentException) { return Record(generation, Status.preflight_rejected, reason = "member_changed") to null }
            catch (_: IllegalArgumentException) { return Record(generation, Status.preflight_rejected, reason = "contract_changed") to null }
            catch (_: NoSuchElementException) { return Record(generation, Status.preflight_rejected, reason = "contract_changed") to null }
            return Record(generation, Status.resolved, descriptors = descriptors, reason = "semantic_discovery", candidates = descriptors.size) to access
        } catch (miss: DiscoveryMiss) {
            return Record(generation, miss.status, reason = "missing_" + miss.role.replace(Regex("[A-Z]")) { "_" + it.value.lowercase() }, candidates = miss.count) to null
        } catch (error: Throwable) {
            android.util.Log.e("GboardW", "discovery failed", error)
            return Record(generation, Status.query_error, reason = "query_failed") to null
        } finally {
            runCatching { queryCache?.flush() }
            runCatching { bridge.close() }
            runCatching { bridge.destroy() }
        }
    }
}

private class QueryCache(private val file: File) : DexKitCacheBridge.Cache {
    private val data = Properties().apply {
        if (file.isFile && file.length() <= 131072) runCatching { file.inputStream().use { load(it) } }
    }
    private var dirty = false
    @Synchronized override fun getString(key: String, default: String?) = data.getProperty(key, default)
    @Synchronized override fun putString(key: String, value: String) { data[key] = value; dirty = true }
    @Synchronized override fun getStringList(key: String, default: List<String>?): List<String>? =
        data.getProperty(key)?.split('\n')?.filter { it.isNotEmpty() } ?: default
    @Synchronized override fun putStringList(key: String, value: List<String>) { data[key] = value.joinToString("\n"); dirty = true }
    @Synchronized override fun remove(key: String) { if (data.remove(key) != null) dirty = true }
    @Synchronized override fun getAllKeys(): Collection<String> = data.stringPropertyNames().toList()
    @Synchronized override fun clearAll() { if (data.isNotEmpty()) { data.clear(); dirty = true } }
    @Synchronized fun flush() {
        if (!dirty) return
        if (data.size > 128) data.clear() // Derived data only; the complete family cache is separate.
        atomicProperties(file, data)
        dirty = false
    }
}
