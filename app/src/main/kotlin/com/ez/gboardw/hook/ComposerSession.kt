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
    /** Terminal: once finished/abandoned, stale host calls must never create a composer. */
    private var closed = false
    var failureReason = ""; private set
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
            method == access.method("composerReset") -> { if (depth == 0) guarded { composer?.preserveWord() }; null }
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
            fail(error)
            if (method.returnType == Boolean::class.javaPrimitiveType) false else null
        }
    }

    fun isPress(event: Any): Boolean = access.field("eventKind").get(event) === access.field("press").get(null)
    fun isOurs(): Boolean = access.field("active").get(manager) === proxy
    fun maySelect(): Boolean = access.field("active").get(manager) == null
    /**
     * What one host key event means for this module. Classified once here and
     * reused by the early handle, accept and dispatch routes so they cannot
     * disagree about an event.
     */
    private enum class Decision { INSERTING, SEPARATOR, NON_INSERTING, HOST_INSERTION, BOUNDARY }
    private fun isInsert(decision: Decision): Boolean =
        decision == Decision.INSERTING || decision == Decision.SEPARATOR
    private fun isStockInsertion(event: Any): Boolean =
        (access.field("eventKind").get(event) as Enum<*>).name == "SLIDE_DOWN" &&
            access.method("physical").invoke(event) != true
    private fun decide(event: Any): Decision {
        if (!isPress(event)) return if (isStockInsertion(event)) Decision.HOST_INSERTION else Decision.NON_INSERTING
        val key = decode(event)
        if (key != null) return if (key == '\b' || WordComposer.isWordKey(key)) Decision.INSERTING else Decision.SEPARATOR
        return if (isNonInsertingControl(event)) Decision.NON_INSERTING else Decision.BOUNDARY
    }
    fun beforeHostHandle(event: Any): Boolean {
        if (closed || depth != 0 || composer?.hasHistory() != true || !(isOurs() || maySelect())) return false
        return when (decide(event)) {
            // Swipe-down alternates go through Gboard's decoder, which can replace preedit.
            Decision.HOST_INSERTION -> guarded {
                val failed = composer!!.handoffInsertion() == WordComposer.Result.FAILED
                if (isOurs()) access.method("retire").invoke(manager, proxy)
                failed
            }
            // LatinIme handles unsupported actions before it reaches its composer manager.
            Decision.BOUNDARY -> guarded {
                val failed = composer!!.finishWord() == WordComposer.Result.FAILED
                if (isOurs()) access.method("retire").invoke(manager, proxy)
                failed
            }
            // Commit separators before LatinIme can replace the active composing region.
            Decision.SEPARATOR -> dispatch(event)
            // Word keys and Backspace belong to the composer dispatch; phases and
            // modifier controls insert nothing and must not finalize the word.
            else -> false
        }
    }
    fun overrideAccept(event: Any): Boolean? = when {
        isInsert(decide(event)) && (isOurs() || maySelect()) && interested(event) -> true
        isOurs() && !isPress(event) -> false
        else -> null
    }
    fun beforeDispatch(event: Any): Boolean? {
        if (isOurs() && !isPress(event)) return false
        if (maySelect() && interested(event)) {
            // Match the stock manager: the begin callback resets the manager, so
            // process the first event before selecting this composer.
            return dispatch(event)
        }
        return null
    }
    fun interested(event: Any): Boolean {
        if (closed || unavailable || depth != 0 || !isPress(event)) return false
        val key = decode(event)
        if (key != null && (isOurs() || maySelect())) ensureComposer()
        return composer?.hasHistory() == true || key != null &&
            (composer?.wantsKey(key) ?: (key in 'a'..'z' || key in 'A'..'Z'))
    }

    private fun select() { guarded { access.method("select").invoke(manager, proxy) } }

    private fun dispatch(event: Any): Boolean = guarded {
        if (closed || !isPress(event)) return@guarded false
        when (decide(event)) {
            Decision.INSERTING, Decision.SEPARATOR -> {
                val key = decode(event) ?: return@guarded false
                ensureComposer()
                val handled = composer!!.type(key)
                if (handled) {
                    executions++
                    try {
                        if (composer!!.hasHistory() && maySelect()) select()
                        else if (!composer!!.hasHistory() && isOurs()) access.method("retire").invoke(manager, proxy)
                    } catch (error: Throwable) {
                        runCatching { composer?.close() }
                        fail(error)
                    }
                } else if (composer?.hasHistory() != true && isOurs()) {
                    runCatching { access.method("retire").invoke(manager, proxy) }
                }
                handled
            }
            // A press action we do not type ends the word. FAILED may have left a
            // partial write, so the action is consumed instead of reaching stock.
            Decision.BOUNDARY -> composer?.finishWord() == WordComposer.Result.FAILED
            else -> false
        }
    }

    private fun ensureComposer() {
        if (closed || composer != null) return
        host = hostFactory(CallbackHost(callback, access.method("begin"), access.method("compose"), access.method("commit")))
        composer = WordComposer(host)
    }

    private fun isNonInsertingControl(event: Any): Boolean {
        val actions = access.field("actions").get(event) as? Array<*> ?: return false
        if (actions.size != 1) return false
        val action = actions.single() ?: return false
        return InputPolicy.isNonInsertingControl(access.field("code").getInt(action))
    }

    private fun decode(event: Any): Char? {
        val actions = access.field("actions").get(event) as? Array<*> ?: return null
        return InputPolicy.key(access.method("physical").invoke(event) == true,
            access.field("modifiers").getInt(event), actions.map { action ->
                if (action == null) return null
                access.field("code").getInt(action) to access.field("payload").get(action)
            })
    }

    fun finish() { closed = true; guarded {
        if (isOurs() || maySelect()) composer?.close() else composer?.abandon()
        // Stock deactivation must not process the same composing state through our proxy again.
        if (isOurs()) access.method("retire").invoke(manager, proxy)
    } }
    fun abandon() {
        closed = true
        try { composer?.abandon() }
        finally { if (isOurs()) access.field("active").set(manager, null) }
    }

    private fun fail(error: Throwable) {
        unavailable = true
        failureReason = error.javaClass.simpleName
        runCatching { abandon() }
    }

    private inline fun <T> guarded(block: () -> T): T {
        depth++
        try { return block() } finally { depth-- }
    }
}
