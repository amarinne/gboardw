package com.ez.gboardw.hook

import com.ez.gboardw.engine.GuardedHost
import com.ez.gboardw.engine.CallbackHost
import com.ez.gboardw.engine.WordComposer
import java.lang.reflect.Proxy

/** One active LatinIme field; all calls run on the host event thread. */
internal class ComposerSession(val ime: Any, val manager: Any, private val access: Access,
    private val hostFactory: (CallbackHost) -> WordComposer.Host) {
    private var composer: WordComposer? = null
    private var host: WordComposer.Host? = null
    val preeditActive get() = composer?.hasPending() == true
    val historyRetained get() = composer?.hasHistory() == true
    val editorStatus get() = (host as? GuardedHost)?.status() ?: "idle"
    private val callback = access.field("callback").get(manager)
    private val composerType = access.field("active").type
    private var depth = 0
    private var unavailable = false
    var executions = 0; private set
    val proxy: Any = Proxy.newProxyInstance(composerType.classLoader, arrayOf(composerType)) { receiver, method, args ->
        try { when {
            method.declaringClass == Any::class.java -> when (method.name) {
                "equals" -> receiver === args?.get(0)
                "hashCode" -> System.identityHashCode(receiver)
                else -> "PrivateVietnameseComposer"
            }
            method == access.method("composerAccept") -> interested(args!![0])
            method == access.method("composerDispatch") -> dispatch(args!![0])
            method == access.method("composerPending") -> composer?.hasPending() == true
            method == access.method("composerOverride") -> false
            method == access.method("composerReset") -> { if (depth == 0) guarded { composer?.finishWord() }; null }
            method == access.method("composerContext") -> {
                if (depth == 0 && access.method("ownChange").invoke(null, args!![0]) != true) {
                    composer?.externalContextChanged()
                    if (access.field("active").get(manager) === receiver) {
                        guarded { access.method("retire").invoke(manager, receiver) }
                    }
                }
                null
            }
            else -> error("Unqualified composer method")
        } } catch (error: Throwable) {
            unavailable = true
            runCatching { abandon() }
            if (method.returnType == Boolean::class.javaPrimitiveType) false else null
        }
    }

    fun isPress(event: Any): Boolean = access.field("eventKind").get(event) === access.field("press").get(null)
    fun isOurs(): Boolean = access.field("active").get(manager) === proxy
    fun maySelect(): Boolean = access.field("active").get(manager) == null
    fun beforeHostHandle(event: Any): Boolean {
        if (depth != 0 || composer?.hasHistory() != true) return false
        if (!isPress(event)) {
            // Swipe-down alternates go through Gboard's decoder, which can replace preedit.
            if ((access.field("eventKind").get(event) as Enum<*>).name == "SLIDE_DOWN" &&
                access.method("physical").invoke(event) != true && (isOurs() || maySelect())) {
                guarded {
                    composer!!.finishWord()
                    if (isOurs()) access.method("retire").invoke(manager, proxy)
                }
            }
            return false
        }
        val key = decode(event)
        if (key != null) {
            // Commit separators before LatinIme can replace the active composing region.
            return key != '\b' && !key.isLetterOrDigit() && key != '_' &&
                (isOurs() || maySelect()) && dispatch(event)
        }
        // LatinIme handles unsupported actions before it reaches its composer manager.
        guarded {
            composer!!.finishWord()
            if (isOurs()) access.method("retire").invoke(manager, proxy)
        }
        return false
    }
    fun overrideAccept(event: Any): Boolean? = when {
        (isOurs() || maySelect()) && interested(event) -> true
        isOurs() && !isPress(event) -> false
        else -> null
    }
    fun beforeDispatch(event: Any): Boolean? {
        if (isOurs() && !isPress(event)) return false
        if (maySelect() && interested(event)) {
            // Match the stock manager: the begin callback resets the manager, so
            // process the first event before selecting this composer.
            val handled = dispatch(event)
            if (handled && composer?.hasHistory() == true && maySelect()) select()
            return handled
        }
        return null
    }
    fun interested(event: Any): Boolean {
        if (unavailable || depth != 0 || !isPress(event)) return false
        val key = decode(event)
        return composer?.hasHistory() == true || key != null &&
            (composer?.wantsKey(key) ?: (key in 'a'..'z' || key in 'A'..'Z'))
    }

    fun select() { guarded { access.method("select").invoke(manager, proxy) } }

    private fun dispatch(event: Any): Boolean = guarded {
        if (!isPress(event)) return@guarded false
        val key = decode(event)
        if (key == null) { composer?.finishWord(); return@guarded false }
        if (composer == null) {
            host = hostFactory(CallbackHost(callback, access.method("begin"), access.method("compose"), access.method("commit")))
            composer = WordComposer(host)
        }
        val handled = composer!!.type(key)
        if (handled) {
            executions++
            runCatching { access.method("clearSuggestions").invoke(callback) }
            if (composer!!.hasHistory() && maySelect()) select()
            else if (!composer!!.hasHistory() && isOurs()) access.method("retire").invoke(manager, proxy)
        }
        handled
    }

    private fun decode(event: Any): Char? {
        val actions = access.field("actions").get(event) as? Array<*> ?: return null
        return InputPolicy.key(access.method("physical").invoke(event) == true,
            access.field("modifiers").getInt(event), actions.map { action ->
                if (action == null) return null
                access.field("code").getInt(action) to access.field("payload").get(action)
            })
    }

    fun finish() { guarded { composer?.close() } }
    fun abandon() {
        composer?.abandon()
        if (isOurs()) access.field("active").set(manager, null)
    }

    private inline fun <T> guarded(block: () -> T): T {
        depth++
        try { return block() } finally { depth-- }
    }
}
