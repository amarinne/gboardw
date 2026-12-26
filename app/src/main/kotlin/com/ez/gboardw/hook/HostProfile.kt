package com.ez.gboardw.hook

import java.lang.invoke.MethodType
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale

internal object HostProfile {
    val roles = setOf("handle", "managerReceiver", "activate", "deactivate", "manager", "locale",
        "definition", "accept", "dispatch", "select", "retire", "active", "callback", "begin", "compose",
        "commit", "clearSuggestions", "composerAccept", "composerDispatch", "composerReset", "composerContext",
        "composerPending", "composerOverride", "ownChange", "eventKind", "press", "actions", "modifiers",
        "physical", "code", "payload", "editor", "replaceText", "surroundingText", "snapshotBefore", "snapshotSelected",
        "snapshotAfter", "snapshotOffset")
    val optionalRoles = setOf(
        "setCurrentEntry", "enabledEntries", "autoPasteExpired", "autoPasteDismiss",
        "keyThrottlerInit", "keyThrottlerInterval",
        "clipboardTimeLimit", "clipboardAdapterTrim",
        "clipboardItemFromClip", "clipboardEntityExtract", "clipboardPasteText",
        "icCommitText", "icWrapperReplace", "icWrapperCommit",
        "subtypeSwitch", "softKeyboardViewClear", "delightResetDecoder",
        "spacebarUpdate",
    )
    private val fieldRoles = setOf(
        "manager", "locale", "definition", "active", "callback",
        "eventKind", "press", "actions", "modifiers", "code", "payload",
        "editor", "snapshotOffset",
    )
    private val staticMethodRoles = setOf(
        "ownChange", "enabledEntries", "autoPasteExpired",
        "clipboardTimeLimit", "clipboardPasteText", "icCommitText",
    )
    internal fun rolesHashFor(required: Set<String>, optional: Set<String>): String =
        sha256((required.sorted() + listOf("|") + optional.sorted()).joinToString(",").toByteArray())

    val rolesHash: String by lazy { rolesHashFor(roles, optionalRoles) }
    private val IME_ID_REGEX = Regex("(?:[,{]\\s*)stringId=([^,}]+)")

    fun preflight(descriptors: Map<String,String>, loader: ClassLoader): Access {
        require(descriptors.keys.containsAll(roles) && (descriptors.keys - roles).all { it in optionalRoles }) {
            "Incomplete descriptor group"
        }
        val methods = mutableMapOf<String,Method>()
        val fields = mutableMapOf<String,Field>()
        descriptors.forEach { (role, descriptor) ->
            val ownerEnd = descriptor.indexOf(";->")
            require(ownerEnd > 1 && descriptor.startsWith('L'))
            val owner = Class.forName(descriptor.substring(1, ownerEnd).replace('/', '.'), false, loader)
            val member = descriptor.substring(ownerEnd + 3)
            if ('(' in member) {
                require(role !in fieldRoles) { "Expected field descriptor for $role" }
                val open = member.indexOf('(')
                val type = MethodType.fromMethodDescriptorString(member.substring(open), loader)
                val method = owner.getDeclaredMethod(member.substring(0, open), *type.parameterArray())
                require(method.returnType == type.returnType())
                require(Modifier.isStatic(method.modifiers) == (role in staticMethodRoles))
                require(role == "managerReceiver" || !method.isBridge && !method.isSynthetic)
                method.isAccessible = true; methods[role] = method
            } else {
                require(role in fieldRoles) { "Expected method descriptor for $role" }
                val colon = member.indexOf(':')
                require(colon > 0)
                val type = MethodType.fromMethodDescriptorString("()" + member.substring(colon + 1), loader).returnType()
                val field = owner.getDeclaredField(member.substring(0, colon))
                require(field.type == type && Modifier.isStatic(field.modifiers) == (role == "press"))
                field.isAccessible = true; fields[role] = field
            }
        }
        val a = Access(methods, fields)
        validate(a)
        return a
    }

    internal fun validate(a: Access) {
        val latin = a.method("handle").declaringClass
        val manager = a.field("manager").type
        val composer = a.field("active").type
        val callback = a.field("callback").type
        val event = a.method("handle").parameterTypes.single()
        val reason = a.method("composerContext").parameterTypes.single()
        val action = a.field("actions").type.componentType
        val kind = a.field("eventKind").type
        val void = Void.TYPE; val bool = Boolean::class.javaPrimitiveType!!
        fun method(role: String, owner: Class<*>, result: Class<*>, vararg params: Class<*>) {
            val m = a.method(role)
            require(m.declaringClass == owner && m.returnType == result && m.parameterTypes.contentEquals(params)) { role }
        }
        fun field(role: String, owner: Class<*>, type: Class<*>) {
            require(a.field(role).declaringClass == owner && a.field(role).type == type) { role }
        }
        require(composer.isInterface && composer.declaredMethods.size == 6 && composer.isAssignableFrom(manager))
        require(callback.isInterface && callback.declaredMethods.size == 7 && callback.isAssignableFrom(manager))
        require(composer.declaredMethods.toSet() == listOf("composerAccept", "composerDispatch", "composerReset",
            "composerContext", "composerPending", "composerOverride").map(a::method).toSet())
        require(listOf("composerAccept", "composerDispatch", "composerOverride").map(a::method).distinct().size == 3)
        require(a.method("select") != a.method("retire"))
        require(a.method("compose") != a.method("commit") && a.method("begin") != a.method("clearSuggestions"))
        method("handle", latin, bool, event)
        method("deactivate", latin, void)
        val activate = a.method("activate")
        require(activate.declaringClass == latin && activate.returnType == void && activate.parameterCount == 3)
        require(activate.parameterTypes[0].name == "android.view.inputmethod.EditorInfo" && activate.parameterTypes[1] == bool)
        field("manager", latin, manager); field("locale", latin, Locale::class.java)
        require(a.field("definition").declaringClass.isAssignableFrom(latin))
        require(a.field("definition").type.name == "com.google.android.libraries.inputmethod.metadata.ImeDef")
        require(a.method("managerReceiver").returnType == void && a.method("managerReceiver").parameterCount == 1)
        require(a.method("managerReceiver").declaringClass.declaredFields.count { it.type == manager } == 1)
        field("active", manager, composer); field("callback", manager, callback)
        for (role in listOf("accept", "dispatch")) method(role, manager, bool, event)
        for (role in listOf("select", "retire")) method(role, manager, void, composer)
        for ((role, hostRole) in listOf("composerAccept" to "accept", "composerDispatch" to "dispatch")) {
            method(role, composer, bool, event)
            require(a.method(role).name == a.method(hostRole).name)
        }
        method("composerOverride", composer, bool, event)
        method("composerReset", composer, void); method("composerContext", composer, void, reason)
        method("composerPending", composer, bool)
        method("ownChange", reason, bool, reason)
        for (role in listOf("begin", "clearSuggestions")) method(role, callback, void)
        for (role in listOf("compose", "commit")) method(role, callback, void, String::class.java)
        val editor = a.field("editor")
        require(editor.declaringClass.isAssignableFrom(latin) && editor.type.isInterface)
        val replace = a.method("replaceText")
        require(replace.declaringClass.isInterface && replace.declaringClass.isAssignableFrom(editor.type)
            && replace.returnType == void && replace.parameterTypes.contentEquals(arrayOf(
                Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, CharSequence::class.java, bool, bool)))
        val surrounding = a.method("surroundingText")
        val snapshot = surrounding.returnType
        require(surrounding.declaringClass.isInterface && surrounding.declaringClass.isAssignableFrom(editor.type)
            && !snapshot.isPrimitive && surrounding.parameterTypes.contentEquals(arrayOf(
                Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)))
        for (role in listOf("snapshotBefore", "snapshotSelected", "snapshotAfter")) method(role, snapshot, CharSequence::class.java)
        require(listOf("snapshotBefore", "snapshotSelected", "snapshotAfter").map(a::method).distinct().size == 3)
        field("snapshotOffset", snapshot, Int::class.javaPrimitiveType!!)
        require(action != null && !action.isPrimitive && kind.isEnum)
        field("eventKind", event, kind); field("press", kind, kind)
        require((a.field("press").get(null) as Enum<*>).name == "PRESS")
        field("modifiers", event, Int::class.javaPrimitiveType!!)
        method("physical", event, bool)
        field("code", action, Int::class.javaPrimitiveType!!); field("payload", action, Any::class.java)
        validateOptional(a)
    }

    private fun validateOptional(a: Access) {
        val void = Void.TYPE
        val bool = Boolean::class.javaPrimitiveType!!
        val int = Int::class.javaPrimitiveType!!
        val long = Long::class.javaPrimitiveType!!
        a.optionalMethod("setCurrentEntry")?.let { m ->
            require(m.returnType == void && m.parameterCount == 2) { "setCurrentEntry" }
        }
        a.optionalMethod("enabledEntries")?.let { m ->
            require(m.parameterCount == 0 && List::class.java.isAssignableFrom(m.returnType)) { "enabledEntries" }
        }
        a.optionalMethod("autoPasteExpired")?.let { m ->
            require(m.returnType == bool && m.parameterCount == 1 && List::class.java.isAssignableFrom(m.parameterTypes[0])) { "autoPasteExpired" }
        }
        a.optionalMethod("autoPasteDismiss")?.let { m ->
            require(m.returnType == void && m.parameterCount == 1 && m.parameterTypes[0] == int) { "autoPasteDismiss" }
        }
        a.optionalMethod("keyThrottlerInit")?.let { m ->
            require(m.returnType == void && m.parameterCount == 0) { "keyThrottlerInit" }
        }
        a.optionalMethod("keyThrottlerInterval")?.let { m ->
            require(m.returnType == long && m.parameterCount == 1 && m.parameterTypes[0] == int) { "keyThrottlerInterval" }
        }
        a.optionalMethod("clipboardTimeLimit")?.let { m ->
            require(m.returnType == long && m.parameterCount == 1) { "clipboardTimeLimit" }
        }
        a.optionalMethod("clipboardAdapterTrim")?.let { m ->
            require(m.returnType == void && m.parameterCount == 0) { "clipboardAdapterTrim" }
        }
        a.optionalMethod("clipboardItemFromClip")?.let { m ->
            require(!m.returnType.isPrimitive && m.returnType != void && m.parameterCount == 4 &&
                m.parameterTypes[0].name == "android.content.Context" &&
                m.parameterTypes[1].name == "android.content.ClipData" &&
                m.parameterTypes[2].name == "android.content.ClipDescription" &&
                m.parameterTypes[3] == bool) { "clipboardItemFromClip" }
        }
        a.optionalMethod("clipboardEntityExtract")?.let { m ->
            require(!m.returnType.isPrimitive && m.returnType != void && m.parameterCount == 2) { "clipboardEntityExtract" }
        }
        a.optionalMethod("clipboardPasteText")?.let { m ->
            require(m.returnType == void && m.parameterCount == 6 &&
                m.parameterTypes[0].name == "android.content.Context" &&
                m.parameterTypes[1].name == "java.util.function.Consumer" &&
                m.parameterTypes[2].name == "android.view.inputmethod.EditorInfo" &&
                m.parameterTypes[3] == String::class.java &&
                m.parameterTypes[4] == String::class.java) { "clipboardPasteText" }
        }
        a.optionalMethod("icCommitText")?.let { m ->
            require(m.returnType == void && m.parameterCount == 3 &&
                m.parameterTypes[0].name == "android.view.inputmethod.InputConnection" &&
                m.parameterTypes[1] == CharSequence::class.java &&
                m.parameterTypes[2] == int) { "icCommitText" }
        }
        a.optionalMethod("icWrapperReplace")?.let { m ->
            require(m.returnType == bool && m.parameterTypes.contentEquals(arrayOf(
                int, int, CharSequence::class.java, bool, bool))) { "icWrapperReplace" }
        }
        a.optionalMethod("icWrapperCommit")?.let { m ->
            require(m.returnType == void && m.parameterTypes.contentEquals(arrayOf(
                CharSequence::class.java, int))) { "icWrapperCommit" }
        }
        a.optionalMethod("subtypeSwitch")?.let { m ->
            require(m.returnType == void && m.parameterCount == 3) { "subtypeSwitch" }
        }
        a.optionalMethod("softKeyboardViewClear")?.let { m ->
            require(m.returnType == void && m.parameterCount == 1 && m.parameterTypes[0] == bool) { "softKeyboardViewClear" }
        }
        a.optionalMethod("delightResetDecoder")?.let { m ->
            require(m.returnType == bool && m.parameterCount == 2 &&
                List::class.java.isAssignableFrom(m.parameterTypes[0])) { "delightResetDecoder" }
        }
        a.optionalMethod("spacebarUpdate")?.let { m ->
            require(m.returnType == void && m.parameterCount == 0) { "spacebarUpdate" }
        }
    }

    fun imeId(definition: Any): String {
        val text = definition.toString()
        require(text.length <= 16384)
        val matches = IME_ID_REGEX.findAll(text).toList()
        require(matches.size == 1)
        return matches.single().groupValues[1].trim().also { require(it.isNotEmpty() && it.length <= 200) }
    }
}

internal class Access(private val methods: Map<String,Method>, private val fields: Map<String,Field>) {
    fun method(role: String) = methods.getValue(role)
    fun optionalMethod(role: String): Method? = methods[role]
    fun field(role: String) = fields.getValue(role)
}

internal fun descriptor(type: Class<*>): String = if (type.isArray) type.name.replace('.', '/') else when(type) {
    Void.TYPE -> "V"; Boolean::class.javaPrimitiveType -> "Z"; Int::class.javaPrimitiveType -> "I"
    else -> if (type.isPrimitive) MethodType.methodType(type).toMethodDescriptorString().removePrefix("()") else "L${type.name.replace('.', '/')};"
}
internal fun descriptor(method: Method) = descriptor(method.declaringClass) + "->" + method.name +
    MethodType.methodType(method.returnType, method.parameterTypes.toList()).toMethodDescriptorString()
internal fun descriptor(field: Field) = descriptor(field.declaringClass) + "->" + field.name + ":" + descriptor(field.type)

internal class DiscoveryMiss(val status: Status, val role: String, val count: Int) : RuntimeException(role)
internal fun <T> unique(role: String, candidates: List<T>): T {
    if (candidates.size != 1) throw DiscoveryMiss(if (candidates.isEmpty()) Status.no_match else Status.ambiguous, role, candidates.size)
    return candidates.single()
}

/** DEX may name a superclass declaration while invokevirtual reaches the Latin override. */
internal fun virtualDeclarations(method: Method): List<Method> =
    generateSequence(method.declaringClass as Class<*>?) { it.superclass }.mapNotNull { owner ->
        runCatching { owner.getDeclaredMethod(method.name, *method.parameterTypes) }.getOrNull()
            ?.takeIf { it.returnType == method.returnType && !Modifier.isStatic(it.modifiers) }
    }.toList()
