package com.ez.gboardw.hook

import android.view.inputmethod.EditorInfo
import com.google.android.libraries.inputmethod.metadata.ImeDef
import java.lang.reflect.Method
import java.lang.reflect.Field
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

// Deliberately unrelated names reproduce connected host contracts after obfuscation changes.
enum class RReason { SELF, OTHER;
    companion object { @JvmStatic fun fromUs(value: RReason) = value == SELF }
}
interface RComposer {
    fun chooses(e: FakeEvent): Boolean
    fun consumes(e: FakeEvent): Boolean
    fun ends()
    fun moved(r: RReason)
    fun remains(): Boolean
    fun replaces(e: FakeEvent): Boolean
}
interface RCallback {
    fun opens(); fun closesSuggestions(); fun writes(s: String); fun inserts(s: String)
    fun emits(e: FakeEvent); fun retires(c: RComposer); fun forwards(e: FakeEvent): Boolean
}
open class RManager : RComposer, RCallback {
    @JvmField var selected: RComposer? = null
    @JvmField var sink: RCallback? = null
    override fun chooses(e: FakeEvent) = false
    override fun consumes(e: FakeEvent) = false
    override fun ends() {}
    override fun moved(r: RReason) {}
    override fun remains() = false
    override fun replaces(e: FakeEvent) = false
    override fun opens() {}; override fun closesSuggestions() {}
    override fun writes(s: String) {}; override fun inserts(s: String) {}
    override fun emits(e: FakeEvent) {}; override fun retires(c: RComposer) {}
    override fun forwards(e: FakeEvent) = false
    fun take(c: RComposer) {}
    fun release(c: RComposer) {}
}
class RReceiver { @JvmField var owner: RManager? = null; fun received(e: Any) {} }
class RSnapshot(@JvmField val offset: Int) {
    fun left(): CharSequence = ""; fun selection(): CharSequence = ""; fun right(): CharSequence = ""
}
interface REditor {
    fun region(before: Int, after: Int, text: CharSequence)
    fun finish()
    fun patch(before: Int, after: Int, text: CharSequence, a: Boolean, b: Boolean)
    fun erase(before: Int, after: Int)
    fun snapshot(before: Int, after: Int, flags: Int): RSnapshot
}
open class RBase { @JvmField var editor: REditor? = null; @JvmField var metadata = ImeDef(); open fun resetPath() {} }
class RLatin : RBase() {
    override fun resetPath() {}
    @JvmField var coordinator = RManager()
    @JvmField var language = Locale("vi")
    fun input(e: FakeEvent) = false
    fun entering(e: EditorInfo, b: Boolean, c: Any) {}
    fun leaving() {}
}
class HostProfileTest {
    private fun fixture(): Map<String,String> {
        val s = mutableMapOf<String,String>()
        fun m(role: String, cls: Class<*>, name: String, vararg args: Class<*>) { s[role] = descriptor(cls.getDeclaredMethod(name,*args)) }
        fun f(role: String, cls: Class<*>, name: String) { s[role] = descriptor(cls.getDeclaredField(name)) }
        val c=RComposer::class.java; val cb=RCallback::class.java; val manager=RManager::class.java
        val e=FakeEvent::class.java
        m("handle",RLatin::class.java,"input",e)
        m("activate",RLatin::class.java,"entering",EditorInfo::class.java,Boolean::class.javaPrimitiveType!!,Any::class.java)
        m("deactivate",RLatin::class.java,"leaving")
        m("managerReceiver",RReceiver::class.java,"received",Any::class.java)
        f("manager",RLatin::class.java,"coordinator"); f("locale",RLatin::class.java,"language"); f("definition",RBase::class.java,"metadata")
        f("active",manager,"selected"); f("callback",manager,"sink")
        for((role,name) in listOf("accept" to "chooses","dispatch" to "consumes")) m(role,manager,name,e)
        m("select",manager,"take",c); m("retire",manager,"release",c)
        for((role,name) in listOf("composerAccept" to "chooses","composerDispatch" to "consumes","composerOverride" to "replaces")) m(role,c,name,e)
        m("composerReset",c,"ends");m("composerPending",c,"remains");m("composerContext",c,"moved",RReason::class.java)
        m("ownChange",RReason::class.java,"fromUs",RReason::class.java)
        m("begin",cb,"opens");m("clearSuggestions",cb,"closesSuggestions")
        m("compose",cb,"writes",String::class.java);m("commit",cb,"inserts",String::class.java)
        f("actions",e,"actions");f("eventKind",e,"kind");f("modifiers",e,"modifiers")
        f("press",FakeKind::class.java,"PRESS");f("code",FakeAction::class.java,"code");f("payload",FakeAction::class.java,"payload")
        m("physical",e,"physical")
        f("editor",RBase::class.java,"editor")
        m("replaceText",REditor::class.java,"patch",Int::class.javaPrimitiveType!!,Int::class.javaPrimitiveType!!,
            CharSequence::class.java,Boolean::class.javaPrimitiveType!!,Boolean::class.javaPrimitiveType!!)
        m("surroundingText",REditor::class.java,"snapshot",Int::class.javaPrimitiveType!!,Int::class.javaPrimitiveType!!,Int::class.javaPrimitiveType!!)
        m("snapshotBefore",RSnapshot::class.java,"left"); m("snapshotSelected",RSnapshot::class.java,"selection")
        m("snapshotAfter",RSnapshot::class.java,"right"); f("snapshotOffset",RSnapshot::class.java,"offset")
        return s
    }
    private fun check(s: Map<String,String>) = HostProfile.preflight(s,javaClass.classLoader!!)
    private fun reject(s: Map<String,String>) { assertTrue(runCatching { check(s) }.isFailure) }
    @Test fun virtualCallCanNameTheSuperclassDeclaration() {
        val m=RLatin::class.java.getDeclaredMethod("resetPath")
        assertEquals(listOf(RLatin::class.java,RBase::class.java),virtualDeclarations(m).map { it.declaringClass })
    }
    @Test fun renamedConnectedContractPassesWithoutArtifactAllowlist() { check(fixture()) }
    @Test fun absentRolesRejectTheEntireGroup() { reject(fixture()-"commit") }
    @Test fun incorrectMemberTypeRejects() { reject(fixture()+ ("payload" to descriptor(FakeAction::class.java.getDeclaredField("code")))) }
    @Test fun individuallyValidButUnconnectedReceiverRejects() { reject(fixture()+ ("accept" to descriptor(FakeEvent::class.java.getDeclaredMethod("physical")))) }
    @Test fun callbackRoleAliasingRejects() { val s=fixture();reject(s+("commit" to s.getValue("compose"))) }
    @Test fun composerRoleAliasingRejects() { val s=fixture();reject(s+("composerOverride" to s.getValue("composerAccept"))) }
    @Test fun nonPressEnumConstantRejects() { reject(fixture()+("press" to descriptor(FakeKind::class.java.getDeclaredField("DOWN")))) }
    @Test fun missingAndAmbiguousCandidatesStayDistinct() {
        for((values,status) in listOf(emptyList<String>() to Status.no_match,listOf("one","two") to Status.ambiguous)) {
            try { unique("anchor",values);fail() } catch(e: DiscoveryMiss) { assertEquals(status,e.status);assertEquals(values.size,e.count) }
        }
        assertEquals("renamed",unique("anchor",listOf("renamed")))
    }
    @Test fun imeIdentityUsesSemanticLabelAndRejectsAmbiguity() {
        fun def(s: String) = object { override fun toString() = s }
        assertEquals("vi_telex",HostProfile.imeId(def("ImeDef{stringId=vi_telex, language=vi}")))
        for(s in listOf("ImeDef{language=vi}","ImeDef{stringId=a, stringId=b}","ImeDef{stringId=}")) assertTrue(runCatching { HostProfile.imeId(def(s)) }.isFailure)
    }
    @Test fun rolesHashChangesWhenOptionalRolesChange() {
        val base = HostProfile.rolesHashFor(HostProfile.roles, HostProfile.optionalRoles)
        assertEquals(base, HostProfile.rolesHash)
        val withExtraOptional = HostProfile.rolesHashFor(HostProfile.roles, HostProfile.optionalRoles + "futureHook")
        assertNotEquals(base, withExtraOptional)
        val withoutOptional = HostProfile.rolesHashFor(HostProfile.roles, HostProfile.optionalRoles - "spacebarUpdate")
        assertNotEquals(base, withoutOptional)
    }

    @Suppress("unused")
    private class OptionalShapes {
        fun spacebarOk() {}
        fun spacebarBad(x: Int) {}
        fun resetDecoderOk(locales: List<*>, params: Any?): Boolean = true
        fun resetDecoderBad(locales: String, params: Any?): Boolean = true
        companion object {
            @JvmStatic fun timeLimitOk(x: Any): Long = 0L
            @JvmStatic fun timeLimitBad(x: Any): Int = 0
        }
    }

    @Test fun optionalRoleShapeValidationAndKindMismatchesRejectCleanly() {
        val valid = fixture() + mapOf(
            "spacebarUpdate" to descriptor(OptionalShapes::class.java.getDeclaredMethod("spacebarOk")),
            "clipboardTimeLimit" to descriptor(OptionalShapes::class.java.getDeclaredMethod("timeLimitOk", Any::class.java)),
            "delightResetDecoder" to descriptor(OptionalShapes::class.java.getDeclaredMethod("resetDecoderOk", List::class.java, Any::class.java)),
        )
        check(valid)

        reject(fixture() + ("spacebarUpdate" to descriptor(OptionalShapes::class.java.getDeclaredMethod("spacebarBad", Int::class.javaPrimitiveType!!))))
        reject(fixture() + ("clipboardTimeLimit" to descriptor(OptionalShapes::class.java.getDeclaredMethod("timeLimitBad", Any::class.java))))
        reject(fixture() + ("delightResetDecoder" to descriptor(OptionalShapes::class.java.getDeclaredMethod("resetDecoderBad", String::class.java, Any::class.java))))

        // Method descriptor for field role and field descriptor for method role must throw IllegalArgumentException.
        val methodForField = fixture() + ("manager" to fixture().getValue("handle"))
        val fieldForMethod = fixture() + ("handle" to fixture().getValue("manager"))
        assertTrue(runCatching { check(methodForField) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { check(fieldForMethod) }.exceptionOrNull() is IllegalArgumentException)
    }
}
