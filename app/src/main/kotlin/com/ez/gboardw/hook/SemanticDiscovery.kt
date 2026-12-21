@file:OptIn(org.luckypray.dexkit.annotations.DexKitExperimentalApi::class)
package com.ez.gboardw.hook

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale
import java.util.function.Consumer
import org.luckypray.dexkit.DexKitCacheBridge
import org.luckypray.dexkit.query.matchers.MethodMatcher

internal class SemanticDiscovery(private val bridge: DexKitCacheBridge.RecyclableBridge, private val loader: ClassLoader) {
    companion object { const val REVISION = "semantic14" }

    private val start = System.nanoTime()
    private var queries = 0
    private val symbols = linkedMapOf<String, String>()
    private val bool = Boolean::class.javaPrimitiveType!!
    private val void = Void.TYPE
    private fun query(key: String, matcher: MethodMatcher): List<Method> {
        check(++queries <= 48 && System.nanoTime() - start < 20_000_000_000L) { "budget_exhausted" }
        val matches = bridge.getMethodsOrEmpty("$REVISION-$key") { query -> query.matcher(matcher) }
        check(matches.size <= 32) { "candidate_budget" }
        return matches.map { it.getMethodInstance(loader) }
    }
    private fun one(role: String, matcher: MethodMatcher): Method = unique(role, query(role,matcher))
    private fun shape(owner: Class<*>, result: Class<*>, vararg params: Class<*>) = owner.declaredMethods.filter {
        !Modifier.isStatic(it.modifiers) && it.returnType == result && it.parameterTypes.contentEquals(params)
    }
    private fun fields(owner: Class<*>) = owner.declaredFields.filter { !Modifier.isStatic(it.modifiers) }
    private fun put(role: String, method: Method): Method { symbols[role] = descriptor(method); return method }
    private fun put(role: String, field: Field): Field { symbols[role] = descriptor(field); return field }
    private fun same(owner: Class<*>, method: Method) = owner.getDeclaredMethod(method.name, *method.parameterTypes)
    private fun calls(caller: Method, callee: Method) = query("edge-${descriptor(caller)}-${descriptor(callee)}",
        MethodMatcher.create(caller).addInvoke(descriptor(callee))).size == 1
    private fun reads(method: Method): List<Field> {
        var result = emptyList<Field>()
        bridge.withBridge { native ->
        // Materialize only one already selected method. Never extract broad invoke lists.
        result = native.findMethod(org.luckypray.dexkit.query.FindMethod.create().matcher(MethodMatcher.create(method)))
            .single().usingFields.map { it.field.getFieldInstance(loader) }.distinct()
        }
        return result
    }

    fun discover(): Map<String,String> {
        val handle = put("handle", one("handle", MethodMatcher.create().usingEqStrings("LatinIme.handle").returnType(bool).paramCount(1)))
        val latin = handle.declaringClass
        val event = handle.parameterTypes.single()
        put("activate",one("activate", MethodMatcher.create().declaredClass(latin).usingEqStrings("LatinIme.onActivate").returnType(void).paramCount(3)))
        put("deactivate",one("deactivate", MethodMatcher.create().declaredClass(latin).usingEqStrings("onDeactivate()").returnType(void).paramCount(0)))
        val receiver = put("managerReceiver",one("managerReceiver",MethodMatcher.create().usingEqStrings("ComposingTextEditorManager\$1.onReceive").returnType(void).paramCount(1)))
        val managerField = put("manager",unique("manager",fields(latin).filter { f ->
            fields(receiver.declaringClass).any { it.type == f.type } && f.type.interfaces.any { i ->
                i.declaredMethods.size == 6 && shape(i,bool,event).size == 3
            }
        }))
        val manager = managerField.type
        val composer = unique("composer_type",manager.interfaces.filter { it.declaredMethods.size == 6 && shape(it,bool,event).size == 3 })
        val callback = unique("callback_type",manager.interfaces.filter { it.declaredMethods.size == 7 && shape(it,void,String::class.java).size == 2 })
        val active = put("active",unique("active",fields(manager).filter { it.type == composer }))
        put("callback",unique("callback",fields(manager).filter { it.type == callback }))
        put("locale",unique("locale",fields(latin).filter { it.type == Locale::class.java }))
        val inherited = generateSequence(latin as Class<*>?) { it.superclass }.flatMap { fields(it).asSequence() }.toList()
        put("definition",unique("definition",inherited.filter { it.type.name == "com.google.android.libraries.inputmethod.metadata.ImeDef" }))
        val dispatch = put("dispatch",one("dispatch",MethodMatcher.create().declaredClass(manager).returnType(bool).paramTypes(event)
            .addInvoke("Ljava/lang/Object;->getClass()Ljava/lang/Class;").addInvoke("Ljava/lang/Object;->equals(Ljava/lang/Object;)Z")))
        put("composerDispatch",same(composer,dispatch))
        val accept = put("accept",unique("accept",query("accept",MethodMatcher.create().declaredClass(manager).returnType(bool).paramTypes(event)
            .addUsingField(descriptor(active))).filter { it.name != dispatch.name && shape(composer,bool,event).any { c -> c.name == it.name } }))
        put("composerAccept",same(composer,accept))
        put("composerOverride",unique("composer_override",shape(composer,bool,event).filter { it.name != dispatch.name && it.name != accept.name }))
        val reset = put("composerReset",unique("composer_reset",shape(composer,void)))
        val context = put("composerContext",unique("composer_context",composer.declaredMethods.filter { it.returnType == void && it.parameterCount == 1 }))
        put("composerPending",unique("composer_pending",shape(composer,bool)))
        // Identify lifecycle call edges, independent of Boolean.valueOf versus TRUE/FALSE compiler output.
        val transitions = query("transitions",MethodMatcher.create().declaredClass(manager).returnType(void).paramTypes(composer)
            .usingNumbers(listOf(-10213)).addUsingField(descriptor(active)))
        val retiredCallback = unique("retired_callback",shape(callback,void,composer))
        put("select",unique("select",transitions.filter { calls(it,context) }))
        put("retire",unique("retire",transitions.filter { calls(it,retiredCallback) }))
        val dead = unique("dead_key",query("dead_key",MethodMatcher.create().returnType(bool).paramTypes(event)
            .addInvoke("Landroid/view/KeyCharacterMap;->getDeadChar(II)I").usingNumbers(listOf(28672))).filter { composer.isAssignableFrom(it.declaringClass) && it.name == dispatch.name })
        val deadReset = same(dead.declaringClass,reset)
        val stringCallbacks = shape(callback,void,String::class.java)
        val compose = put("compose",unique("compose",stringCallbacks.filter { calls(deadReset,it) }))
        put("commit",unique("commit",stringCallbacks.filter { it != compose }))
        val zeroCallbacks = shape(callback,void)
        // Begin calls a Latin reset method that forwards to manager's composer reset.
        val managerReset = same(manager,reset)
        val latinResets = query("latin_reset",MethodMatcher.create().declaredClass(latin).returnType(void).paramCount(0).addInvoke(descriptor(managerReset))).flatMap(::virtualDeclarations).distinct()
        val beginImpl = unique("begin_impl",latinResets.flatMap { resetMethod -> query("begin_impl-${descriptor(resetMethod)}",MethodMatcher.create().returnType(void).paramCount(0).addInvoke(descriptor(resetMethod))) }.distinct()
            .filter { callback.isAssignableFrom(it.declaringClass) && fields(it.declaringClass).count { f -> f.type == latin } == 1 && zeroCallbacks.any { c -> c.name == it.name } })
        val begin = put("begin",same(callback,beginImpl))
        put("clearSuggestions",unique("clearSuggestions",zeroCallbacks.filter { it != begin }))
        val composeImpl = same(beginImpl.declaringClass, compose)
        val editor = put("editor", unique("editor", reads(composeImpl).filter {
            it.declaringClass.isAssignableFrom(latin) && it.type.isInterface
        }))
        val replaceParams = arrayOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
            CharSequence::class.java, bool, bool)
        val replace = unique("replaceText", editor.type.methods.filter {
            it.returnType == void && it.parameterTypes.contentEquals(replaceParams)
        })
        val wrapperReplace = one("wrapper_replace", MethodMatcher.create().usingEqStrings("InputConnectionWrapper.replaceText")
            .returnType(bool).paramTypes(*replaceParams))
        put("icWrapperReplace", wrapperReplace)
        val wrapperContract = unique("wrapper_contract", wrapperReplace.declaringClass.interfaces.flatMap { it.methods.toList() }
            .filter { it.name == wrapperReplace.name && it.returnType == bool && it.parameterTypes.contentEquals(replaceParams) })
        val forward = one("replace_forward", MethodMatcher.create().returnType(void).paramTypes(*replaceParams)
            .addInvoke(descriptor(wrapperContract)))
        unique("replace_implementation", query("replace_implementation", MethodMatcher.create().returnType(void)
            .paramTypes(*replaceParams).addInvoke(descriptor(forward))).filter {
                editor.type.isAssignableFrom(it.declaringClass) && it.name == replace.name
            })
        put("replaceText", replace)
        val int = Int::class.javaPrimitiveType!!
        val wrapperSurrounding = one("wrapper_surrounding", MethodMatcher.create()
            .usingEqStrings("InputConnectionWrapper.getSurroundingText").paramTypes(int, int, int))
        val snapshot = wrapperSurrounding.returnType
        val surrounding = put("surroundingText", unique("surroundingText", editor.type.methods.filter {
            it.returnType == snapshot && it.parameterTypes.contentEquals(arrayOf(int, int, int))
        }))
        val readContract = unique("read_contract", wrapperSurrounding.declaringClass.interfaces.flatMap { it.methods.toList() }
            .filter { it.name == wrapperSurrounding.name && it.returnType == snapshot && it.parameterTypes.contentEquals(arrayOf(int, int, int)) })
        unique("read_implementation", query("read_implementation", MethodMatcher.create().returnType(snapshot)
            .paramTypes(int, int, int).addInvoke(descriptor(readContract))).filter {
                editor.type.isAssignableFrom(it.declaringClass) && it.name == surrounding.name
            })
        val slice = "Ljava/lang/CharSequence;->subSequence(II)Ljava/lang/CharSequence;"
        val length = "Ljava/lang/CharSequence;->length()I"
        val before = put("snapshotBefore", one("snapshot_before", MethodMatcher.create().declaredClass(snapshot)
            .returnType(CharSequence::class.java).paramCount(0).usingNumbers(listOf(0)).addInvoke(slice)))
        val after = put("snapshotAfter", one("snapshot_after", MethodMatcher.create().declaredClass(snapshot)
            .returnType(CharSequence::class.java).paramCount(0).addInvoke(slice).addInvoke(length)))
        val selected = put("snapshotSelected", unique("snapshotSelected", shape(snapshot, CharSequence::class.java)
            .filter { it != before && it != after }))
        val indices = (reads(before) + reads(after) + reads(selected)).toSet()
        put("snapshotOffset", unique("snapshotOffset", fields(snapshot).filter { it.type == int && it !in indices }))
        val reason = context.parameterTypes.single()
        val deadContext = same(dead.declaringClass,context)
        put("ownChange",unique("ownChange",reason.declaredMethods.filter {
            Modifier.isStatic(it.modifiers) && it.returnType == bool && it.parameterTypes.contentEquals(arrayOf(reason)) && calls(deadContext,it)
        }))
        val codeGetter = unique("code_getter",shape(event,Int::class.javaPrimitiveType!!))
        val codeFields = reads(codeGetter)
        val actions = put("actions",unique("actions",codeFields.filter { it.declaringClass == event && it.type.isArray && !it.type.componentType.isPrimitive }))
        val action = actions.type.componentType
        put("code",unique("code",codeFields.filter { it.declaringClass == action && it.type == Int::class.javaPrimitiveType }))
        val deadFields = reads(dead)
        put("payload",unique("payload",deadFields.filter { it.declaringClass == action && it.type == Any::class.java }))
        put("modifiers",unique("modifiers",deadFields.filter { it.declaringClass == event && it.type == Int::class.javaPrimitiveType }))
        val kind = put("eventKind",unique("eventKind",deadFields.filter { it.declaringClass == event && it.type.isEnum }))
        val press = unique("press",kind.type.declaredFields.filter { it.isEnumConstant && (it.get(null) as Enum<*>).name == "PRESS" })
        put("press",press)
        require(deadFields.contains(press))
        put("physical",one("physical",MethodMatcher.create().declaredClass(event).returnType(bool).paramCount(0).usingNumbers(listOf(7,9))))
        // Optional quick language switcher roles (gracefully skipped if host layout changes).
        runCatching {
            val setCurrent = one("setCurrentEntry", MethodMatcher.create()
                .usingEqStrings("setCurrentInputMethodEntry is called before initialized")
                .returnType(void).paramCount(2))
            var invoked = emptyList<Method>()
            bridge.withBridge { native ->
                invoked = native.findMethod(org.luckypray.dexkit.query.FindMethod.create()
                    .matcher(MethodMatcher.create(setCurrent)))
                    .single().invokes.mapNotNull { runCatching { it.getMethodInstance(loader) }.getOrNull() }
            }
            val enabled = unique("enabledEntries", invoked.filter {
                Modifier.isStatic(it.modifiers) && it.parameterCount == 0 &&
                    List::class.java.isAssignableFrom(it.returnType)
            }.distinct())
            put("setCurrentEntry", setCurrent)
            put("enabledEntries", enabled)
        }
        // Optional native AutoPasteSuggestionHelper roles for rewiring Gboard's native paste chip.
        runCatching {
            val helperToString = one("autoPasteToString", MethodMatcher.create()
                .usingEqStrings("AutoPasteSuggestionHelper{ clipItems = ")
                .returnType(String::class.java).paramCount(0))
            val helper = helperToString.declaringClass
            val expired = unique("autoPasteExpired", helper.declaredMethods.filter {
                Modifier.isStatic(it.modifiers) && it.returnType == bool &&
                    it.parameterCount == 1 && List::class.java.isAssignableFrom(it.parameterTypes[0])
            })
            val dismiss = unique("autoPasteDismiss", helper.declaredMethods.filter {
                !Modifier.isStatic(it.modifiers) && it.returnType == void &&
                    it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
            })
            put("autoPasteExpired", expired)
            put("autoPasteDismiss", dismiss)
        }
        // Optional KeyThrottlerModule roles to disable the 300ms globe-key throttle at the source.
        runCatching {
            val dumpTag = one("keyThrottlerTag", MethodMatcher.create()
                .usingEqStrings("KeyThrottlerModule")
                .returnType(String::class.java).paramCount(0))
            val throttler = dumpTag.declaringClass
            val init = one("keyThrottlerInit", MethodMatcher.create()
                .declaredClass(throttler).returnType(void).paramCount(0)
                .usingNumbers(listOf(-10011, -10058)))
            val interval = unique("keyThrottlerInterval", throttler.declaredMethods.filter {
                !Modifier.isStatic(it.modifiers) && it.returnType == Long::class.javaPrimitiveType &&
                    it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
            })
            put("keyThrottlerInit", init)
            put("keyThrottlerInterval", interval)
        }
        // Optional persistent clipboard history roles (disable 1-hour expiry and 5-item cap).
        runCatching {
            val timeLimit = one("clipboardTimeLimit", MethodMatcher.create()
                .usingEqStrings("Failed to parse retention hours")
                .returnType(Long::class.javaPrimitiveType!!).paramCount(1))
            put("clipboardTimeLimit", timeLimit)
        }
        runCatching {
            val adapterAnchor = one("clipboardAdapterAnchor", MethodMatcher.create()
                .usingEqStrings(
                    "com/google/android/apps/inputmethod/libs/clipboard/ClipboardAdapter",
                    "Incompatible type for view holder.",
                ))
            val adapterTrim = one("clipboardAdapterTrim", MethodMatcher.create()
                .declaredClass(adapterAnchor.declaringClass)
                .returnType(void).paramCount(0)
                .usingNumbers(listOf(100, 5)))
            put("clipboardAdapterTrim", adapterTrim)
        }
        // Optional long-text & verbatim-symbol clipboard capture/paste/chunking roles.
        runCatching {
            val handlerAnchor = one("clipboardHandlerAnchor", MethodMatcher.create()
                .usingEqStrings("clipboard_primary_uri")
                .returnType(String::class.java).paramCount(0))
            val handlerClass = handlerAnchor.declaringClass
            val itemFromClip = unique("clipboardItemFromClip", handlerClass.declaredMethods.filter {
                !Modifier.isStatic(it.modifiers) && !it.returnType.isPrimitive && it.returnType != void &&
                    it.parameterCount == 4 &&
                    it.parameterTypes[0] == Context::class.java &&
                    it.parameterTypes[1] == ClipData::class.java &&
                    it.parameterTypes[2] == ClipDescription::class.java &&
                    it.parameterTypes[3] == bool
            })
            put("clipboardItemFromClip", itemFromClip)
            val itemClass = itemFromClip.returnType
            val entityExtract = handlerClass.declaredMethods.singleOrNull {
                !Modifier.isStatic(it.modifiers) && !it.returnType.isPrimitive && it.returnType != void &&
                    it.parameterCount == 2 && it.parameterTypes[0] == itemClass
            }
            if (entityExtract != null) {
                put("clipboardEntityExtract", entityExtract)
            }
        }
        runCatching {
            val utilsAnchor = one("clipboardUtilsAnchor", MethodMatcher.create()
                .usingEqStrings("Displayed a banner to let users know that the current application does not support pasting images."))
            val pasteText = unique("clipboardPasteText", utilsAnchor.declaringClass.declaredMethods.filter {
                Modifier.isStatic(it.modifiers) && it.returnType == void && it.parameterCount == 6 &&
                    it.parameterTypes[0] == Context::class.java &&
                    it.parameterTypes[1] == Consumer::class.java &&
                    it.parameterTypes[2] == EditorInfo::class.java &&
                    it.parameterTypes[3] == String::class.java &&
                    it.parameterTypes[4] == String::class.java
            })
            put("clipboardPasteText", pasteText)
        }
        runCatching {
            val icCommit = one("icCommitText", MethodMatcher.create()
                .usingEqStrings("InputConnectionUtil.commitText")
                .returnType(void).paramTypes(InputConnection::class.java, CharSequence::class.java, int))
            if (Modifier.isStatic(icCommit.modifiers)) {
                put("icCommitText", icCommit)
            }
        }
        runCatching {
            val wrapperCommit = one("icWrapperCommit", MethodMatcher.create()
                .declaredClass(wrapperReplace.declaringClass)
                .usingEqStrings("InputConnectionWrapper.commitText")
                .returnType(void).paramTypes(CharSequence::class.java, int))
            put("icWrapperCommit", wrapperCommit)
        }
        // Optional language-switch accelerator roles (all gracefully skipped if host layout changes).
        runCatching {
            val subtypeSwitch = one("subtypeSwitch", MethodMatcher.create()
                .usingEqStrings("IMS.switchInputMethod() failed!")
                .returnType(void).paramCount(3))
            put("subtypeSwitch", subtypeSwitch)
        }
        runCatching {
            val viewMgrTag = one("softKeyboardViewTag", MethodMatcher.create()
                .usingEqStrings("SoftKeyboardViewManager")
                .returnType(String::class.java).paramCount(0))
            val viewMgrClear = unique("softKeyboardViewClear", viewMgrTag.declaringClass.declaredMethods.filter {
                !Modifier.isStatic(it.modifiers) && it.returnType == void &&
                    it.parameterCount == 1 && it.parameterTypes[0] == bool
            })
            put("softKeyboardViewClear", viewMgrClear)
        }
        runCatching {
            val resetDecoder = one("delightResetDecoder", MethodMatcher.create()
                .usingEqStrings("resetDecoder() : Locale = %s")
                .returnType(bool).paramCount(2))
            if (List::class.java.isAssignableFrom(resetDecoder.parameterTypes[0])) {
                put("delightResetDecoder", resetDecoder)
            }
        }
        runCatching {
            val spacebarHelper = one("spacebarDecorator", MethodMatcher.create()
                .usingEqStrings("Wrong length of localized_customized_locale_names!"))
            val decClass = spacebarHelper.declaringClass
            val softKeyViewClass = Class.forName(
                "com.google.android.libraries.inputmethod.widgets.SoftKeyView", false, loader,
            )
            val setLabel = unique("softKeySetLabel", softKeyViewClass.declaredMethods.filter {
                !Modifier.isStatic(it.modifiers) && it.returnType == void &&
                    it.parameterCount == 2 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[1] == CharSequence::class.java
            })
            val update = unique("spacebarUpdate", decClass.declaredMethods.filter {
                !Modifier.isStatic(it.modifiers) && it.returnType == void && it.parameterCount == 0 &&
                    calls(it, setLabel)
            })
            put("spacebarUpdate", update)
        }
        return symbols.toMap()
    }
}
