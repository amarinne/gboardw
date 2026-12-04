package com.ez.gboardw.hook

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale

internal data class LanguageOption(
    val entry: Any,
    val code: String,
    val sublabel: String,
    val isActive: Boolean,
)

/**
 * Reflection bridge to Gboard's InputMethodEntryManager discovered semantically by DexKit.
 * Lists all enabled Gboard languages and switches directly to any target language in one hop
 * without stepping through intermediate CJK engines or opening Android's system IME dialog.
 */
internal class LanguageSwitcher private constructor(
    private val setCurrentEntry: Method,
    private val enabledEntriesMethod: Method,
    private val singletonField: Field,
    private val currentEntryField: Field,
    private val localeMethod: Method,
    private val switchReason: Any,
) {
    fun listOptions(): List<LanguageOption> {
        val manager = runCatching { singletonField.get(null) }.getOrNull() ?: return emptyList()
        val current = runCatching { currentEntryField.get(manager) }.getOrNull()
        val rawList = runCatching { enabledEntriesMethod.invoke(null) as? List<*> }.getOrNull() ?: return emptyList()
        val entries = rawList.filterNotNull()
        if (entries.isEmpty()) return emptyList()
        val locales = entries.map { entry ->
            runCatching { localeMethod.invoke(entry) as? Locale }.getOrNull() ?: Locale.ROOT
        }
        val langCounts = HashMap<String, Int>()
        locales.forEach { loc ->
            val key = loc.language.lowercase(Locale.ROOT)
            langCounts[key] = (langCounts[key] ?: 0) + 1
        }
        return entries.mapIndexed { idx, entry ->
            val loc = locales[idx]
            val duplicateLang = (langCounts[loc.language.lowercase(Locale.ROOT)] ?: 0) > 1
            val (code, sub) = formatLabel(loc, duplicateLang)
            LanguageOption(
                entry = entry,
                code = code,
                sublabel = sub,
                isActive = entry == current,
            )
        }
    }

    fun switchTo(entry: Any): Boolean {
        val manager = runCatching { singletonField.get(null) }.getOrNull() ?: return false
        return runCatching {
            setCurrentEntry.invoke(manager, entry, switchReason)
            true
        }.getOrDefault(false)
    }

    companion object {
        fun from(access: Access): LanguageSwitcher? {
            val setCurrent = access.optionalMethod("setCurrentEntry") ?: return null
            val enabledEntries = access.optionalMethod("enabledEntries") ?: return null
            return runCatching {
                val managerClass = setCurrent.declaringClass
                val entryType = setCurrent.parameterTypes[0]
                val reasonType = setCurrent.parameterTypes[1]
                val singleton = managerClass.declaredFields.single {
                    Modifier.isStatic(it.modifiers) && it.type == managerClass
                }.apply { isAccessible = true }
                val current = managerClass.declaredFields.single {
                    !Modifier.isStatic(it.modifiers) && it.type == entryType
                }.apply { isAccessible = true }
                val localeMethod = entryType.declaredMethods.single {
                    !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && it.returnType == Locale::class.java
                }.apply { isAccessible = true }
                val constants = reasonType.enumConstants ?: return null
                val reason = constants.firstOrNull { (it as Enum<*>).name == "LANGUAGE_PICKER" }
                    ?: constants.firstOrNull { (it as Enum<*>).name == "GLOBE_KEY" }
                    ?: constants.firstOrNull()
                    ?: return null
                LanguageSwitcher(setCurrent, enabledEntries, singleton, current, localeMethod, reason)
            }.getOrNull()
        }

        internal fun formatLabel(locale: Locale, duplicateLang: Boolean): Pair<String, String> {
            val lang = locale.language.lowercase(Locale.ROOT)
            val country = locale.country.uppercase(Locale.ROOT)
            val code = when {
                lang.isNotEmpty() -> lang.uppercase(Locale.ROOT).take(3)
                else -> "?"
            }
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
