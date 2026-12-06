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
    private val switchToNextEntry: ((Any, Boolean, Any) -> Boolean)? = null,
    private val fetchEnabledEntries: () -> List<*>?,
    private val fetchManager: () -> Any?,
    private val fetchCurrentEntry: (Any) -> Any?,
    private val fetchLocale: (Any) -> Locale,
    private val switchReason: Any,
    private val globeKeyReason: Any = switchReason,
) {
    private data class CachedEntry(
        val entry: Any,
        val code: String,
        val sublabel: String,
        val langTag: String,
    )

    @Volatile private var cachedRawRef: Any? = null
    @Volatile private var cachedList: List<CachedEntry> = emptyList()
    @Volatile private var cacheRebuilds = 0

    internal val rebuildCount: Int get() = cacheRebuilds

    fun warmCache() {
        ensureCache()
    }

    fun count(): Int = ensureCache().size

    fun listOptions(fallbackActiveLang: String = ""): List<LanguageOption> {
        val base = ensureCache()
        if (base.isEmpty()) return emptyList()
        val manager = fetchManager()
        val current = if (manager != null) runCatching { fetchCurrentEntry(manager) }.getOrNull() else null
        var matchedDirect = false
        if (current != null) {
            matchedDirect = base.any { it.entry == current }
        }
        val fallback = fallbackActiveLang.lowercase(Locale.ROOT)
        return base.map { item ->
            val active = if (matchedDirect) {
                item.entry == current
            } else {
                fallback.isNotEmpty() && item.langTag == fallback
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

    val canQuickSwitchNext: Boolean get() = switchToNextEntry != null

    fun switchToNext(): Boolean {
        val fn = switchToNextEntry ?: return false
        val manager = fetchManager() ?: return false
        return runCatching { fn(manager, false, globeKeyReason) }.getOrDefault(false)
    }

    fun switchTo(entry: Any): Boolean {
        val manager = fetchManager() ?: return false
        return runCatching {
            setCurrentEntry(manager, entry, switchReason)
            true
        }.getOrDefault(false)
    }

    private fun ensureCache(): List<CachedEntry> {
        val raw = runCatching { fetchEnabledEntries() }.getOrNull() ?: return cachedList
        // Fast O(1) identity check: Gboard's enabled entries list is an ImmutableList replaced
        // only when the user adds, removes, or reorders languages in settings.
        if (raw === cachedRawRef && cachedList.isNotEmpty()) return cachedList
        val entries = raw.filterNotNull()
        if (entries.isEmpty()) {
            cachedRawRef = raw
            cachedList = emptyList()
            return emptyList()
        }
        // Secondary content equality check in case a defensive copy was returned with identical entries.
        val prev = cachedList
        if (prev.size == entries.size && entries.indices.all { prev[it].entry == entries[it] }) {
            cachedRawRef = raw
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
        cachedList = built
        cachedRawRef = raw
        cacheRebuilds++
        return built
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
                val globeReason = constants.firstOrNull { (it as Enum<*>).name == "GLOBE_KEY" } ?: reason
                LanguageSwitcher(
                    setCurrentEntry = { mgr, entry, r -> setCurrent.invoke(mgr, entry, r) },
                    switchToNextEntry = switchNext?.let { m ->
                        { mgr, allowOtherImes, r -> m.invoke(mgr, allowOtherImes, r) == true }
                    },
                    fetchEnabledEntries = { enabledEntries.invoke(null) as? List<*> },
                    fetchManager = { singleton.get(null) },
                    fetchCurrentEntry = { mgr -> current.get(mgr) },
                    fetchLocale = { entry -> (localeMethod.invoke(entry) as? Locale) ?: Locale.ROOT },
                    switchReason = reason,
                    globeKeyReason = globeReason,
                ).apply { warmCache() }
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
