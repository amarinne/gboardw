package com.ez.gboardw.hook

import org.junit.Assert.*
import org.junit.Test
import com.ez.gboardw.engine.GuardedHost

enum class FakeKind { PRESS, DOWN, UP, LONG_PRESS, SLIDE_DOWN }
enum class FakeReason { SELF, EXTERNAL }
class FakeAction(@JvmField val code: Int, @JvmField val payload: Any?)
class FakeEvent(@JvmField val kind: FakeKind, @JvmField val actions: Array<FakeAction>,
                @JvmField val modifiers: Int = 0) { fun physical() = false }
interface FakeComposer {
    fun accepts(event: FakeEvent): Boolean
    fun event(event: FakeEvent): Boolean
    fun reset()
    fun context(reason: FakeReason)
    fun pending(): Boolean
    fun overrides(event: FakeEvent): Boolean
}
class FakeCallback : GuardedHost.Editor {
    val connection = Any()
    override fun read() = GuardedHost.Snapshot(connection,text().length,text().length,text(),"")
    override fun replace(before: Int, value: String) { check(pending.isEmpty()); committed = committed.dropLast(before) + value; writes++ }
    override fun compose(value: String) = replace(value)
    override fun commit(value: String) = insert(value)
    var committed = ""; var pending = ""; var writes = 0; var clears = 0
    var afterCompose: (() -> Unit)? = null
    var afterBegin: (() -> Unit)? = null
    override fun begin() { afterBegin?.invoke() }
    fun replace(text: String) { pending = text; writes++; afterCompose?.invoke() }
    fun insert(text: String) { committed += text; pending = ""; writes++ }
    fun clear() { clears++ }
    fun text() = committed + pending
}
class FakeManager {
    @JvmField var active: FakeComposer? = null
    @JvmField val callback = FakeCallback()
    var retired = 0
    fun select(composer: FakeComposer) { active = composer }
    fun retire(composer: FakeComposer) { if (active === composer) active = null; retired++ }
    fun resetAll() { val previous = active; if(previous != null) { previous.reset(); retire(previous) } }
}
object FakeReasons { @JvmStatic fun own(reason: FakeReason) = reason == FakeReason.SELF }

class ComposerSessionTest {
    private fun fixture(): Pair<ComposerSession,FakeManager> {
        val methods = mapOf(
            "composerAccept" to FakeComposer::class.java.getMethod("accepts",FakeEvent::class.java),
            "composerDispatch" to FakeComposer::class.java.getMethod("event",FakeEvent::class.java),
            "composerReset" to FakeComposer::class.java.getMethod("reset"),
            "composerContext" to FakeComposer::class.java.getMethod("context",FakeReason::class.java),
            "composerPending" to FakeComposer::class.java.getMethod("pending"),
            "composerOverride" to FakeComposer::class.java.getMethod("overrides",FakeEvent::class.java),
            "ownChange" to FakeReasons::class.java.getMethod("own",FakeReason::class.java),
            "physical" to FakeEvent::class.java.getMethod("physical"),
            "select" to FakeManager::class.java.getMethod("select",FakeComposer::class.java),
            "retire" to FakeManager::class.java.getMethod("retire",FakeComposer::class.java),
            "begin" to FakeCallback::class.java.getMethod("begin"),
            "compose" to FakeCallback::class.java.getMethod("replace",String::class.java),
            "commit" to FakeCallback::class.java.getMethod("insert",String::class.java),
            "clearSuggestions" to FakeCallback::class.java.getMethod("clear"),
        )
        val fields = mapOf(
            "active" to FakeManager::class.java.getField("active"),
            "callback" to FakeManager::class.java.getField("callback"),
            "eventKind" to FakeEvent::class.java.getField("kind"),
            "press" to FakeKind::class.java.getField("PRESS"),
            "actions" to FakeEvent::class.java.getField("actions"),
            "modifiers" to FakeEvent::class.java.getField("modifiers"),
            "code" to FakeAction::class.java.getField("code"),
            "payload" to FakeAction::class.java.getField("payload"),
        )
        val manager = FakeManager()
        manager.callback.afterBegin = { manager.resetAll() }
        return ComposerSession(Any(),manager,Access(methods,fields)) { callbacks ->
            GuardedHost(object : GuardedHost.Editor by manager.callback {
                override fun begin() = callbacks.begin()
                override fun compose(value: String) = callbacks.compose(value)
                override fun commit(value: String) = callbacks.commit(value)
            })
        } to manager
    }
    private fun key(c: Char,kind: FakeKind = FakeKind.PRESS) = FakeEvent(kind,arrayOf(FakeAction(if(c=='\b') 67 else 29,c.toString())))
    private fun dispatch(session: ComposerSession, manager: FakeManager, event: FakeEvent): Boolean {
        session.beforeDispatch(event)?.let { return it }
        val composer = manager.active ?: return false
        val result = composer.event(event)
        if (!result) manager.retire(composer)
        return result
    }
    @Test fun pressEventsUseRealEngineThroughTheSelectedProxyAndClearSuggestions() {
        val (session,manager) = fixture()
        for (c in "buwosng ") {
            assertEquals(true,session.overrideAccept(key(c)))
            assertTrue(dispatch(session,manager,key(c)))
        }
        assertEquals("bướng ",manager.callback.text())
        assertEquals(8,manager.callback.clears)
        assertEquals(8,session.executions)
    }
    @Test fun downAndUpEventsDoNotTypeOrRetirePendingComposition() {
        val (session,manager) = fixture()
        dispatch(session,manager,key('a'))
        for (kind in listOf(FakeKind.DOWN,FakeKind.UP)) {
            assertFalse(dispatch(session,manager,key('a',kind)))
            assertTrue(session.isOurs())
        }
        dispatch(session,manager,key('s'))
        assertEquals("á",manager.callback.text()); assertEquals(2,manager.callback.writes)
    }
    @Test fun ownUpdateEchoKeepsCompositionButExternalMoveDropsEngineHistory() {
        val (session,manager) = fixture()
        manager.callback.afterCompose = { manager.active?.context(FakeReason.SELF) }
        for (c in "buowsng") dispatch(session,manager,key(c))
        assertEquals("bướng",manager.callback.text())
        val writes = manager.callback.writes
        manager.active!!.context(FakeReason.EXTERNAL)
        assertEquals(writes,manager.callback.writes)
        assertNull(manager.active)
        manager.callback.committed += manager.callback.pending; manager.callback.pending = ""
        dispatch(session,manager,key('s'))
        assertEquals("bướngs",manager.callback.text())
    }
    @Test fun unsupportedPayloadCommitsAndPassesTheOriginalEventOnce() {
        val (session,manager) = fixture()
        for (c in "aa") dispatch(session,manager,key(c))
        val unsupported = FakeEvent(FakeKind.PRESS,arrayOf(FakeAction(-300,"🙂")))
        assertFalse(dispatch(session,manager,unsupported))
        assertEquals("â",manager.callback.committed); assertEquals("",manager.callback.pending)
        assertNull(manager.active)
    }
    @Test fun abandonDoesNotWriteIntoAnObsoleteField() {
        val (session,manager) = fixture()
        dispatch(session,manager,key('a'))
        session.abandon()
        assertEquals(1,manager.callback.writes); assertNull(manager.active)
    }
    @Test fun resetFinishesCurrentWordAndDoesNotEraseIt() {
        val (session,manager) = fixture()
        for (c in "aas") dispatch(session,manager,key(c))
        manager.active!!.reset()
        assertEquals("ấ",manager.callback.committed); assertEquals("",manager.callback.pending)
    }
    @Test fun aStockComposerKeepsOwnership() {
        val (session,manager) = fixture()
        val stock = java.lang.reflect.Proxy.newProxyInstance(FakeComposer::class.java.classLoader,
            arrayOf(FakeComposer::class.java)) { _, method, _ -> if(method.returnType == Boolean::class.javaPrimitiveType) false else null } as FakeComposer
        manager.active = stock
        assertNull(session.overrideAccept(key('a')))
        assertNull(session.beforeDispatch(key('a')))
        assertSame(stock,manager.active)
    }
    @Test fun wordsCommitAtTheirBoundariesWhileNativeHistorySurvives() {
        val (session,manager) = fixture()
        for (c in "aa aa ") assertTrue(dispatch(session,manager,key(c)))
        assertEquals("â â ",manager.callback.text())
        assertTrue(session.isOurs())
        assertEquals("â â ",manager.callback.committed)
        assertEquals("",manager.callback.pending)
        assertFalse((session.proxy as FakeComposer).pending())
        dispatch(session,manager,key('b'))
        assertEquals("â â ",manager.callback.committed)
        assertEquals("b",manager.callback.pending)
        session.finish()
        assertEquals("â â b",manager.callback.committed)
    }
    @Test fun actionsHandledBeforeManagerDispatchFlushWithoutBeingConsumed() {
        val (session,manager) = fixture()
        for (c in "aa") dispatch(session,manager,key(c))
        session.beforeHostHandle(FakeEvent(FakeKind.PRESS,arrayOf(FakeAction(66,"\n"))))
        assertEquals("â",manager.callback.committed)
        assertEquals("",manager.callback.pending)
        assertNull(manager.active)
    }
    @Test fun symbolsCommitBeforeLatinImeHandlesTheOriginalEvent() {
        for (symbol in "-+@# !?.,;:/") {
            val (session,manager) = fixture()
            for (c in "aa buowsng") assertTrue(dispatch(session,manager,key(c)))
            val executions = session.executions
            val consumed = session.beforeHostHandle(key(symbol))
            assertEquals("â bướng$symbol",manager.callback.committed)
            assertEquals("",manager.callback.pending)
            assertEquals(true,consumed)
            assertEquals(executions + 1,session.executions)
            assertTrue(session.historyRetained)
            assertTrue(session.isOurs())
            // The next word still starts its own composing region.
            assertTrue(dispatch(session,manager,key('a')))
            assertEquals("â bướng${symbol}a",manager.callback.text())
            assertEquals("a",manager.callback.pending)
        }
    }
    @Test fun earlySeparatorCommitKeepsBackspaceUndoAndTelexContinuation() {
        val (session,manager) = fixture()
        for (c in "booj source vaay") assertTrue(dispatch(session,manager,key(c)))
        assertTrue(session.beforeHostHandle(key(' ')))
        assertEquals("bộ source vây ",manager.callback.text())
        assertTrue(dispatch(session,manager,key('\b')))
        assertEquals("bộ source vaay",manager.callback.text())
        assertTrue(dispatch(session,manager,key('j')))
        assertTrue(session.beforeHostHandle(key(' ')))
        assertEquals("bộ source vậy ",manager.callback.committed)
        assertEquals("",manager.callback.pending)
    }
    @Test fun swipeDownCommitsTheWordBeforeStockInsertsTheSymbol() {
        for (symbol in "-+@#1_₫") {
            val (session,manager) = fixture()
            manager.callback.committed = "prefix 🙂 "
            for (c in "aa buowsng") assertTrue(dispatch(session,manager,key(c)))
            val swipe = FakeEvent(FakeKind.SLIDE_DOWN,arrayOf(FakeAction(-10027,symbol.toString())))
            assertFalse(session.beforeHostHandle(swipe))
            assertEquals("prefix 🙂 â bướng",manager.callback.committed)
            assertEquals("",manager.callback.pending)
            assertNull(manager.active)
            assertFalse(session.historyRetained)
            // Stock insertion replaces any remaining composing region.
            manager.callback.insert(symbol.toString())
            assertEquals("prefix 🙂 â bướng$symbol",manager.callback.text())
            for (c in "aas ") assertTrue(dispatch(session,manager,key(c)))
            assertEquals("prefix 🙂 â bướng${symbol}ấ ",manager.callback.text())
        }
    }
    @Test fun swipeDownDoesNotStartAnEmptySessionOrWriteThroughAnotherComposer() {
        val (session,manager) = fixture()
        val swipe = key('@',FakeKind.SLIDE_DOWN)
        assertFalse(session.beforeHostHandle(swipe))
        assertEquals(0,manager.callback.writes)
        for (c in "aa") assertTrue(dispatch(session,manager,key(c)))
        val stock = java.lang.reflect.Proxy.newProxyInstance(FakeComposer::class.java.classLoader,
            arrayOf(FakeComposer::class.java)) { _, method, _ -> if(method.returnType == Boolean::class.javaPrimitiveType) false else null } as FakeComposer
        manager.active = stock
        val writes = manager.callback.writes
        assertFalse(session.beforeHostHandle(swipe))
        assertEquals(writes,manager.callback.writes)
        assertEquals("â",manager.callback.pending)
        assertSame(stock,manager.active)
    }
    @Test fun earlyHandlingLeavesWordKeysPhasesAndOtherComposersAlone() {
        val (session,manager) = fixture()
        assertFalse(session.beforeHostHandle(key('-')))
        for (c in "aa") assertTrue(dispatch(session,manager,key(c)))
        val writes = manager.callback.writes
        for (c in "aA5_\b") assertFalse(session.beforeHostHandle(key(c)))
        for (kind in listOf(FakeKind.DOWN,FakeKind.UP,FakeKind.LONG_PRESS)) {
            assertFalse(session.beforeHostHandle(key('-',kind)))
        }
        val stock = java.lang.reflect.Proxy.newProxyInstance(FakeComposer::class.java.classLoader,
            arrayOf(FakeComposer::class.java)) { _, method, _ -> if(method.returnType == Boolean::class.javaPrimitiveType) false else null } as FakeComposer
        manager.active = stock
        assertFalse(session.beforeHostHandle(key('-')))
        assertSame(stock,manager.active)
        assertEquals(writes,manager.callback.writes)
        assertEquals("â",manager.callback.pending)
    }
    @Test fun delayedOwnContextEchoDoesNotDropTheRawKeys() {
        val (session,manager) = fixture()
        dispatch(session,manager,key('a'))
        manager.active!!.context(FakeReason.SELF)
        dispatch(session,manager,key('s'))
        assertEquals("á",manager.callback.text())
    }
    @Test fun contextRepairsEarlierWordsThroughTheSameSelectedProxy() {
        val (session,manager) = fixture()
        for (c in "this ") assertTrue(dispatch(session,manager,key(c)))
        assertEquals("thí ",manager.callback.text())
        manager.active!!.context(FakeReason.SELF)
        for (c in "makes sense ") assertTrue(dispatch(session,manager,key(c)))
        assertEquals("this makes sense ",manager.callback.text())
        assertTrue(session.isOurs())
    }
    @Test fun backspaceUndoesAnAutomaticFixAndResumesItsRawKeys() {
        val (session,manager) = fixture()
        for (c in "booj source vaay ") dispatch(session,manager,key(c))
        assertEquals("bộ source vây ",manager.callback.text())
        dispatch(session,manager,key('\b'))
        assertEquals("bộ source vaay",manager.callback.text())
        for (c in "j ") dispatch(session,manager,key(c))
        assertEquals("bộ source vậy ",manager.callback.text())
    }
    @Test fun punctuationAndEarlyEnterFinalizeSpellingWithoutSwallowingTheAction() {
        for (separator in listOf('!','?',';',':')) {
            val (session,manager) = fixture()
            for (c in "safe$separator") assertTrue(dispatch(session,manager,key(c)))
            assertEquals("safe$separator",manager.callback.text())
        }
        val (session,manager) = fixture()
        for (c in "safe") dispatch(session,manager,key(c))
        val enter = FakeEvent(FakeKind.PRESS,arrayOf(FakeAction(66,"\n")))
        session.beforeHostHandle(enter)
        assertEquals("safe",manager.callback.committed)
        assertEquals("",manager.callback.pending)
        assertFalse(dispatch(session,manager,enter))
        assertNull(manager.active)
    }
    @Test fun closingAFieldRestoresItsLastWordWithoutAddingASpace() {
        val (session,manager) = fixture()
        for (c in "safe") dispatch(session,manager,key(c))
        session.finish()
        assertEquals("safe",manager.callback.committed)
        assertEquals("",manager.callback.pending)
        val writes = manager.callback.writes
        session.finish()
        assertEquals(writes,manager.callback.writes)
    }
    @Test fun earlyEnterDropsRetainedHistoryEvenWhenThereIsNoPreedit() {
        val(session,manager)=fixture()
        for(c in "this ") assertTrue(dispatch(session,manager,key(c)))
        assertFalse(session.preeditActive);assertTrue(session.historyRetained)
        val enter=FakeEvent(FakeKind.PRESS,arrayOf(FakeAction(66,"\n")))
        session.beforeHostHandle(enter)
        assertFalse(session.historyRetained);assertFalse(dispatch(session,manager,enter))
        manager.callback.committed+="\n"
        for(c in "makes ") assertTrue(dispatch(session,manager,key(c)))
        assertTrue(manager.callback.text().startsWith("thí \n"))
    }
    @Test fun anExternalChangeDropsCommittedHistoryWithoutWriting() {
        val(session,manager)=fixture()
        for(c in "this ") assertTrue(dispatch(session,manager,key(c)))
        val writes=manager.callback.writes
        manager.active!!.context(FakeReason.EXTERNAL)
        assertEquals(writes,manager.callback.writes)
        assertFalse(session.historyRetained);assertNull(manager.active)
        assertFalse(dispatch(session,manager,key('\b')))
        assertEquals("thí ",manager.callback.text())
    }
    @Test fun longTokenHandoffObservesItsBoundaryBeforeStartingANewWord() {
        val (session,manager) = fixture()
        val keys = "b".repeat(520) + "aas office "
        for (c in keys) {
            if (!dispatch(session,manager,key(c))) manager.callback.committed += c
        }
        session.finish()
        assertEquals(keys,manager.callback.text())
    }
}
