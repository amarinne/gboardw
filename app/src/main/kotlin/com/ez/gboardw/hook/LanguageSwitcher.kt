package com.ez.gboardw.hook

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale

internal data class LanguageOption(
    val entry: Any,
    val code: String,
    val sublabel: String,
    val langTag: String,
    val isActive: Boolean,
)

/**
 * Reflection bridge to Gboard's InputMethodEntryManager discovered semantically by DexKit.
 * Caches the parsed enabled language entries and only refreshes when Gboard's immutable
 * enabled-entries list actually changes (when the user adds, removes, or reorders languages).
 */
internal class LanguageSwitcher internal constructor(
    private val setCurrentEntry: (Any, Any, Any) -> Unit,
    private val fetchEnabledEntries: () -> List<*>?,
    private val fetchManager: () -> Any?,
    private val fetchCurrentEntry: (Any) -> Any?,
    private val fetchLocale: (Any) -> Locale,
    private val switchReason: Any,
    val switchToNextMethod: Method? = null,
) {
    private data class CachedEntry(
        val entry: Any,
        val code: String,
        val sublabel: String,
        val langTag: String,
    )

    private data class CacheSnapshot(
        val rawRef: Any?,
        val list: List<CachedEntry>,
    )

    private val cacheLock = Any()
    @Volatile private var cacheSnapshot = CacheSnapshot(null, emptyList())
    @Volatile private var cacheRebuilds = 0

    internal val rebuildCount: Int get() = cacheRebuilds

    fun warmCache() {
        ensureCache()
    }

    fun count(): Int = ensureCache().size

    fun localeOf(entry: Any): Locale? =
        runCatching { fetchLocale(entry) }.getOrNull()

    fun currentEntry(): Any? {
        val manager = fetchManager() ?: return null
        return runCatching { fetchCurrentEntry(manager) }.getOrNull()
    }

    fun currentLocale(): Locale? {
        val current = currentEntry() ?: return null
        return runCatching { fetchLocale(current) }.getOrNull()
    }

    fun listOptions(fallbackActiveLang: String = "", activeLangOverride: String? = null): List<LanguageOption> {
        val base = ensureCache()
        if (base.isEmpty()) return emptyList()
        val override = activeLangOverride?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val current = currentEntry()
        val currentItem = if (current != null) base.firstOrNull { it.entry == current } else null
        val useDirect = currentItem != null && (override == null || currentItem.langTag == override)
        val fallback = override ?: fallbackActiveLang.lowercase(Locale.ROOT)
        val fallbackIdx = if (!useDirect && fallback.isNotEmpty()) {
            base.indexOfFirst { it.langTag == fallback }
        } else -1
        return base.mapIndexed { idx, item ->
            val active = if (useDirect) {
                item.entry == current
            } else {
                idx == fallbackIdx
            }
            LanguageOption(
                entry = item.entry,
                code = item.code,
                sublabel = item.sublabel,
                langTag = item.langTag,
                isActive = active,
            )
        }
    }

    fun switchTo(entry: Any): Boolean {
        val manager = fetchManager() ?: return false
        return runCatching {
            setCurrentEntry(manager, entry, switchReason)
            true
        }.getOrDefault(false)
    }

    private fun ensureCache(): List<CachedEntry> {
        val currentSnap = cacheSnapshot
        val raw = runCatching { fetchEnabledEntries() }.getOrNull() ?: return currentSnap.list
        // Fast O(1) identity check: Gboard's enabled entries list is an ImmutableList replaced
        // only when the user adds, removes, or reorders languages in settings.
        if (raw === currentSnap.rawRef) return currentSnap.list
        synchronized(cacheLock) {
            val lockedSnap = cacheSnapshot
            if (raw === lockedSnap.rawRef) return lockedSnap.list
            val entries = raw.filterNotNull()
            if (entries.isEmpty()) {
                cacheSnapshot = CacheSnapshot(raw, emptyList())
                return emptyList()
            }
            // Secondary content equality check in case a defensive copy was returned with identical entries.
            val prev = lockedSnap.list
            if (prev.size == entries.size && entries.indices.all { prev[it].entry == entries[it] }) {
                cacheSnapshot = CacheSnapshot(raw, prev)
                return prev
            }
            val locales = entries.map { entry ->
                runCatching { fetchLocale(entry) }.getOrDefault(Locale.ROOT)
            }
            val langCounts = HashMap<String, Int>()
            locales.forEach { loc ->
                val key = loc.language.lowercase(Locale.ROOT)
                langCounts[key] = (langCounts[key] ?: 0) + 1
            }
            val built = entries.mapIndexed { idx, entry ->
                val loc = locales[idx]
                val langKey = loc.language.lowercase(Locale.ROOT)
                val duplicateLang = (langCounts[langKey] ?: 0) > 1
                val (code, sub) = formatLabel(loc, duplicateLang)
                CachedEntry(entry = entry, code = code, sublabel = sub, langTag = langKey)
            }
            cacheSnapshot = CacheSnapshot(raw, built)
            cacheRebuilds++
            return built
        }
    }

    companion object {
        fun from(access: Access): LanguageSwitcher? {
            val setCurrent = access.optionalMethod("setCurrentEntry") ?: return null
            val enabledEntries = access.optionalMethod("enabledEntries") ?: return null
            return runCatching {
                val managerClass = setCurrent.declaringClass
                val entryType = setCurrent.parameterTypes[0]
                val reasonType = setCurrent.parameterTypes[1]
                val singleton: Field = managerClass.declaredFields.single {
                    Modifier.isStatic(it.modifiers) && it.type == managerClass
                }.apply { isAccessible = true }
                val current: Field = managerClass.declaredFields.single {
                    !Modifier.isStatic(it.modifiers) && it.type == entryType
                }.apply { isAccessible = true }
                val localeMethod: Method = entryType.declaredMethods.single {
                    !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && it.returnType == Locale::class.java
                }.apply { isAccessible = true }
                val switchNext = managerClass.declaredMethods.singleOrNull {
                    !Modifier.isStatic(it.modifiers) &&
                        it.returnType == Boolean::class.javaPrimitiveType &&
                        it.parameterCount == 2 &&
                        it.parameterTypes[0] == Boolean::class.javaPrimitiveType &&
                        it.parameterTypes[1] == reasonType
                }?.apply { isAccessible = true }
                val constants = reasonType.enumConstants ?: return null
                val reason = constants.firstOrNull { (it as Enum<*>).name == "LANGUAGE_PICKER" }
                    ?: constants.firstOrNull { (it as Enum<*>).name == "GLOBE_KEY" }
                    ?: constants.firstOrNull()
                    ?: return null
                LanguageSwitcher(
                    setCurrentEntry = { mgr, entry, r -> setCurrent.invoke(mgr, entry, r) },
                    fetchEnabledEntries = { enabledEntries.invoke(null) as? List<*> },
                    fetchManager = { singleton.get(null) },
                    fetchCurrentEntry = { mgr -> current.get(mgr) },
                    fetchLocale = { entry -> (localeMethod.invoke(entry) as? Locale) ?: Locale.ROOT },
                    switchReason = reason,
                    switchToNextMethod = switchNext,
                )
            }.getOrNull()
        }

        internal fun formatLabel(locale: Locale, duplicateLang: Boolean): Pair<String, String> {
            val lang = locale.language.lowercase(Locale.ROOT)
            val country = locale.country.uppercase(Locale.ROOT)
            val code = if (lang.isNotEmpty()) lang.uppercase(Locale.ROOT).take(3) else "?"
            val sub = when {
                duplicateLang && country.isNotEmpty() -> country
                lang == "vi" -> "Việt"
                lang == "en" -> if (country.isNotEmpty()) country else "Eng"
                lang == "ja" -> "日本"
                lang == "ko" -> "한국"
                lang == "zh" -> if (country == "TW" || country == "HK") "繁體" else "中文"
                lang == "ru" -> "Рус"
                lang == "fr" -> "Fra"
                lang == "de" -> "Deu"
                lang == "es" -> "Esp"
                country.isNotEmpty() -> country
                else -> locale.getDisplayLanguage(locale).take(4)
            }
            return code to sub
        }
    }
}
