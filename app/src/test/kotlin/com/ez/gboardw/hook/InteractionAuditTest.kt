package com.ez.gboardw.hook

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.util.Random

/** Sequence exploration on UxAuditTest's real session/editor/JNI fixture. No Android UI claims. */
class InteractionAuditTest {
    private val left = "prefix 🙂 "
    private val right = " 👩‍💻, suffix"
    private val seeds = listOf("caf", "buwosng", "more", "safe", "Thuowr", "100W", "5trawm",
        "ddawcs", "booj source vaay", "hello world xin chaof safe", "🙂caf🙂")
    private data class Event(val name: String, val value: String = "") {
        override fun toString() = if (value.isEmpty()) name else "$name(${value.map { if(it=='\b') "<BS>" else if(it=='\n') "<ENTER>" else if(it=='\t') "<TAB>" else it.toString() }.joinToString("")})"
    }
    private val alphabet = listOf(Event("key","a"),Event("key","f"),Event("key","s"),Event("key","\b"),
        Event("hold-delete"),Event("key"," "),Event("key","."),Event("enter"),Event("tab"),
        Event("cursor-"),Event("cursor+"),Event("selection-replace"),Event("span-end"),
        Event("external-announced"),Event("external-silent"),Event("external-late"),Event("notify-late"),
        Event("restart-globe"),Event("restart-spacebar"),Event("restart-menu"),Event("shift","59"),
        Event("shift","60"),Event("shift","115"),Event("slide","1"),Event("slide","@"),
        Event("long-press","é"),Event("paste","ca"),Event("candidate","ca"),
        Event("other-owner"),Event("owner-return"),Event("field"),Event("protected-field"),
        Event("write-failure"),Event("retired-probe"))
    private fun seedEvents(s: String): List<Event> {
        val out=mutableListOf<Event>(); var i=0
        while(i<s.length) { val n=Character.charCount(s.codePointAt(i)); val v=s.substring(i,i+n)
            out+=Event(if(n==1) "key" else "paste",v);i+=n }
        return out
    }
    private var segmentDriver:Driver?=null
    private var evaluatedEvents=0
    private var driverComparisons=0
    private data class Violation(val oracle: String,val expected: String,val actual: String,val at: Int)
    private data class Finding(val trace: List<Event>,val violation: Violation)
    private fun stockComposer(): FakeComposer = Proxy.newProxyInstance(FakeComposer::class.java.classLoader,
        arrayOf(FakeComposer::class.java)) { _,m,_ -> if(m.returnType==Boolean::class.javaPrimitiveType) false else null } as FakeComposer

    private inner class Run {
        init {
            // A real Enter drains native word-break flags between independent cases. Field/restart
            // events INSIDE a case deliberately receive no such reset (see the reset regression).
            val owner=com.ez.gboardw.engine.NativeEngine.claim()
            com.ez.gboardw.engine.NativeEngine.press(owner,'\n')
            com.ez.gboardw.engine.NativeEngine.reset(owner)
        }
        var f=UxAuditTest.Fixture()
        var protected=false
        var late=false
        var lastHandled:Boolean?=null
        val retired=mutableListOf<Pair<ComposerSession,UxAuditTest.Backend>>()
        val archived=mutableListOf<Pair<UxAuditTest.Backend,String>>()
        init { f.backend.replaceAll(left+right);f.backend.cursor=left.length;f.backend.end=left.length }
        fun text()=f.backend.text
        fun dispatch(kind:FakeKind,code:Int,payload:String?): Boolean = f.event(FakeEvent(kind,arrayOf(FakeAction(code,payload))))
        fun stock(value:String) { f.backend.stock(value) }
        fun notifyExternal() { f.manager.active?.context(FakeReason.EXTERNAL) }
        fun replaceToken(value:String):String {
            val b=f.backend; var start=minOf(b.cursor,b.end)
            while(start>left.length && (Character.isLetterOrDigit(b.text.codePointBefore(start)) || b.text[start-1]=='_'))
                start=b.text.offsetByCodePoints(start,-1)
            val expected=b.text.substring(0,start)+value+b.text.substring(maxOf(b.cursor,b.end))
            b.finish();b.write(start,maxOf(b.cursor,b.end),value);return expected
        }
        fun apply(e:Event): Pair<String,String>? {
            val b=f.backend;val before=b.text;val cur=b.cursor;val end=b.end
            lastHandled=null
            fun unchanged()=before to b.text
            fun insert(value:String)= (before.substring(0,minOf(cur,end))+value+before.substring(maxOf(cur,end))) to b.text
            when(e.name) {
                "key" -> { if(protected) { if(e.value=="\b") b.backspace() else stock(e.value) }
                    else lastHandled=f.key(e.value.single())
                    if(late) {notifyExternal();late=false} }
                "hold-delete" -> repeat(3) { if(b.cursor>left.length || b.cursor!=b.end) { if(protected) b.backspace() else f.key('\b')
                        invariant()?.let { return it } } }
                "span-end" -> {b.finish();return unchanged()}
                "shift" -> {if(!protected) {
                    // The host handles non-inserting controls before ordinary composer dispatch.
                    val frame=FakeEvent(FakeKind.PRESS,arrayOf(FakeAction(e.value.toInt(),null)))
                    assertFalse(f.session.beforeHostHandle(frame))
                };return unchanged()}
                "enter","tab" -> { val v=if(e.name=="enter") "\n" else "\t"
                    if(!protected) dispatch(FakeKind.PRESS,if(e.name=="enter") 66 else 61,v)
                    val finished=b.text;stock(v)
                    return (finished.substring(0,b.cursor-v.length)+v+finished.substring(b.cursor-v.length)) to b.text }
                "cursor-","cursor+" -> {b.finish()
                    val lo=left.length;val hi=b.text.length-right.length
                    b.cursor=if(e.name=="cursor-" && cur>lo) b.text.offsetByCodePoints(cur,-1)
                        else if(e.name=="cursor+" && cur<hi) b.text.offsetByCodePoints(cur,1) else cur
                    b.end=b.cursor;return unchanged()}
                "selection-replace" -> {
                    b.finish(); val hi=b.text.length-right.length
                    b.cursor=left.length;b.end=hi;notifyExternal();stock("ca")
                    return (left+"ca"+right) to b.text }
                "external-announced","external-silent","external-late","candidate" -> {
                    val expected=replaceToken("ca");if(e.name=="external-late") late=true
                    if(e.name=="external-announced" || e.name=="candidate") notifyExternal()
                    // The direct editor mutation itself must not invoke a second module write.
                    return expected to b.text }
                "notify-late" -> {notifyExternal();return unchanged()}
                "paste" -> {b.finish();stock(e.value);return insert(e.value)}
                "slide","long-press" -> {
                    if(!protected) dispatch(if(e.name=="slide") FakeKind.SLIDE_DOWN else FakeKind.LONG_PRESS,-10027,e.value)
                    val finished=b.text;val pos=b.cursor;stock(e.value)
                    return (finished.substring(0,pos)+e.value+finished.substring(pos)) to b.text }
                "restart-globe","restart-spacebar","restart-menu" -> {if(!protected) {
                    retired+=f.session to b;f.restart() };return null }
                "other-owner" -> {if(!protected) f.manager.active=stockComposer();return unchanged()}
                "owner-return" -> {if(!protected && !f.session.isOurs()) f.manager.active=null;return unchanged()}
                "field","protected-field" -> {
                    f.session.finish();f.session.abandon();f.manager.reset()
                    retired+=f.session to b;archived+=b to b.text
                    f=UxAuditTest.Fixture();f.backend.replaceAll(left+right);f.backend.cursor=left.length;f.backend.end=left.length
                    protected=e.name=="protected-field"
                    // Models EngineHook's supportsField activation boundary, not an Xposed callback.
                    if(protected) { assertFalse(InputPolicy.supportsField(0x81));f.session.abandon() }
                    return (left+right) to f.backend.text }
                "write-failure" -> {
                    if(!protected) {
                        var patched=false
                        b.onPatch={patched=true;throw IllegalStateException("injected-after-write")}
                        val handled=f.key('a');b.onPatch=null
                        if(patched && !handled) return "consumed" to "replayed"
                        if(patched && (f.session.historyRetained || f.session.preeditActive || f.session.isOurs()))
                            return "failed write retires history and owner" to "retained"
                    }
                }
                "retired-probe" -> {
                    for((old,backend) in retired) {
                        val oldText=backend.text;val writes=backend.writes
                        old.finish();old.abandon();(old.proxy as FakeComposer).reset()
                        (old.proxy as FakeComposer).event(FakeEvent(FakeKind.PRESS,arrayOf(FakeAction(29,"a"))))
                        if(backend.text!=oldText || backend.writes!=writes) return oldText to backend.text
                    };return unchanged() }
                else -> error(e.name)
            }
            return null
        }
        fun invariant(): Pair<String,String>? {
            val b=f.backend
            if('\u0000' in b.text) return "no NUL code point" to b.text
            if(!b.text.startsWith(left) || !b.text.endsWith(right)) return "intact neighbours" to b.text
            if(b.cursor !in left.length..b.text.length-right.length || b.end !in left.length..b.text.length-right.length)
                return "cursor inside editable range" to "${b.cursor}:${b.end}"
            if(protected && (b.reads!=0 || f.session.executions!=0)) return "no protected-field reads or executions" to "${b.reads}:${f.session.executions}"
            if(b.composing!=-1) return "no host composing span" to "${b.composing}"
            if(f.session.preeditActive && !f.session.historyRetained) return "pending implies history" to "false"
            if(f.session.isOurs() && (f.session.proxy as FakeComposer).pending()!=f.session.preeditActive)
                return "proxy pending agrees" to "false"
            for((old,text) in archived) if(old.text!=text) return text to old.text
            return null
        }
        fun close(): Pair<String,String>? {
            f.session.finish();val text=f.backend.text;val writes=f.backend.writes
            f.session.finish();f.session.abandon();f.manager.reset()
            return if(text!=f.backend.text || writes!=f.backend.writes) text to f.backend.text else null
        }
    }
    private fun reference(events:List<Event>,ignoreRestart:Boolean): List<String> {
        val r=Run();val snapshots=mutableListOf<String>()
        try {
            events.forEach {e ->
                if(e.name !in setOf("span-end","shift","retired-probe") && !(ignoreRestart && e.name.startsWith("restart-"))) {
                    if(e!=Event("key","\b") || r.f.backend.cursor!=left.length || r.f.backend.end!=left.length) r.apply(e)
                }
                r.invariant()
                snapshots+=r.text()
            }
            r.close()
        } finally {r.f.session.abandon()}
        return snapshots
    }
    private fun run(events:List<Event>,measure:Boolean=false): Violation? {
        val pure=events.all { it.name in setOf("key","span-end","shift") || it.name.startsWith("restart-") } &&
            events.any { it.name.startsWith("restart-") || it.name in setOf("span-end","shift") }
        val comparable=pure || events.any {it.name in setOf("span-end","shift")}
        val expected=if(comparable) reference(events,pure) else emptyList()
        val r=Run()
        var at=0
        val raw=StringBuilder();var continuous=true
        try {
            events.forEachIndexed { i,e ->
                at=i
                if(measure) evaluatedEvents++
                // Do not deliberately delete the immutable neighbour with a plain backspace.
                if(e==Event("key","\b") && r.f.backend.cursor==left.length && r.f.backend.end==left.length) return@forEachIndexed
                val change=r.apply(e)
                r.invariant()?.let {return Violation(if(it.first=="no NUL code point") "invalid-nul" else "state",it.first,it.second,i)}
                if(e.name=="key" && (r.lastHandled!=true || e.value=="\b")) continuous=false
                if(e.name=="key" && continuous) {
                    raw.append(e.value)
                    val expectedDriver=segmentDriver?.trace(raw.toString())?.lastOrNull()
                    val actual=r.text().removePrefix(left).removeSuffix(right)
                    if(measure && expectedDriver!=null) driverComparisons++
                    if(expectedDriver!=null && expectedDriver!=actual && raw.toString()!="100W")
                        return Violation("driver-parity",expectedDriver,actual,i)
                } else if(e.name !in setOf("span-end","shift")) continuous=false
                if(change!=null && change.first!=change.second) return Violation("event:${e.name}",change.first,change.second,i)
                if(comparable && expected[i]!=r.text()) return Violation("restart-equivalence",expected[i],r.text(),i)
            }
            r.close()?.let {return Violation("finalize",it.first,it.second,events.size)}
        } catch(e:Throwable) { if(e is DriverFailure) throw e;return Violation("exception:${e.javaClass.simpleName}","no exception",e.message.orEmpty(),at) }
        finally {r.f.session.abandon()}
        return null
    }

    /** Exact shortest failing subsequence, in event count. Greedy reduction only supplies an upper bound. */
    private fun minimize(events:List<Event>,oracle:String): Finding {
        fun fails(s:List<Event>)=run(s)?.takeIf {it.oracle==oracle}
        var bound=events
        var i=0
        while(i<bound.size) {val next=bound.toMutableList().also {it.removeAt(i)}
            if(fails(next)!=null) {bound=next;i=0} else i++ }
        // Enumerate every shorter subsequence of the ORIGINAL trace, including non-contiguous ones.
        for(size in 0..bound.size) {
            val chosen=mutableListOf<Event>()
            fun search(start:Int): Finding? {
                if(chosen.size==size) return fails(chosen)?.let {Finding(chosen.toList(),it)}
                val remaining=size-chosen.size
                for(j in start..events.size-remaining) {chosen+=events[j]
                    val result=search(j+1);chosen.removeAt(chosen.lastIndex);if(result!=null)return result}
                return null
            }
            search(0)?.let { return it }
        }
        error("non-reproducible failure oracle=$oracle events=$events bound=$bound rerun=${run(events)}")
    }
    private class DriverFailure(message:String):Error(message)
    private class Driver : AutoCloseable {
        private val executable=System.getProperty("java.library.path").split(File.pathSeparator).map {File(it,"driver")}.first {it.isFile}
        private val process=ProcessBuilder(executable.absolutePath).start()
        private val input=process.outputStream.bufferedWriter()
        private val output=process.inputStream.bufferedReader()
        private val cache=mutableMapOf<String,List<String>>()
        fun trace(keys:String):List<String> = cache.getOrPut(keys) {
            input.write("1\t1\t1\t|"+keys.map {if(it=='\b') '<' else it}.joinToString(""));input.newLine();input.flush()
            val json=output.readLine() ?: throw DriverFailure("Driver terminated for $keys: ${process.errorStream.bufferedReader().readText()}")
            val regex=Regex("\"text\":\"((?:[^\"\\\\]|\\\\.)*)\"")
            regex.findAll(json).map {match ->
                val raw=match.groupValues[1];val result=StringBuilder();var i=0
                while(i<raw.length) {
                    var c=raw[i++]
                    if(c=='\\') { c=raw[i++]
                        if(c=='u' && i+4<=raw.length) { result.append(raw.substring(i,i+4).toInt(16).toChar());i+=4 }
                        else result.append(when(c) {'n'->'\n';'r'->'\r';'t'->'\t';else->c}) }
                    else result.append(c)
                }
                result.toString()
            }.toList().drop(2).map {it.removePrefix("\n")} // Skip final text and the isolating Enter.
        }
        override fun close() {input.close();assertEquals("Driver exit",0,process.waitFor())}
    }
    @Test fun digitContextDoesNotLeakAcrossEngineClaims() {
        Run() // Establish a neutral independent case.
        val first=com.ez.gboardw.engine.NativeEngine.claim()
        com.ez.gboardw.engine.NativeEngine.press(first,'1')
        val next=com.ez.gboardw.engine.NativeEngine.claim()
        val actual=com.ez.gboardw.engine.NativeEngine.press(next,'W').text()
        assertEquals("Ư",actual) // A new engine claim starts a new session: no digit context survives.
        val clean=Run();clean.f.key('W');assertEquals(left+"Ư"+right,clean.text());clean.close()
        println("Digit leak check: claim → 1 → claim → W = $actual (fresh-session semantics)")
    }
    @Test fun continuousSegmentsMatchIndependentDriverAfterEveryKey() {
        val sequences=seeds.filter {it.all {c->c.code<128}} + List(1000) {i ->
            val random=Random(20261109L+i);List(1+random.nextInt(12)) {"abcduowfsrxjntme "[random.nextInt(17)]}.joinToString("")
        }
        var steps=0
        Driver().use {driver -> for(keys in sequences) {
            val expected=driver.trace(keys);assertEquals(keys,keys.length,expected.size)
            val f=Run().f
            keys.forEachIndexed {i,c ->
                f.key(c);steps++
                // B4 is an intentional adapter policy: the independent Driver still emits 100Ư.
                val text=if(keys=="100W" && i==3) "100W" else expected[i]
                assertEquals("Driver keys=$keys step=$i",text,f.backend.text.removePrefix(left).removeSuffix(right))
            }
            f.session.finish();f.session.abandon()
        } }
        println("Interaction Driver parity: ${sequences.size} continuous sequences, $steps per-key comparisons; B4 100W explicit adapter policy")
    }
    private fun quote(value:String):String = "\""+value.map {c -> when(c) {
        '\\'->"\\\\"; '"'->"\\\""; else->if(c.code<32) "\\u%04x".format(c.code) else c.toString()
    }}.joinToString("")+"\""
    private fun audit(name:String,traces:Sequence<List<Event>>,count:Int) {
        val findings=linkedMapOf<String,Finding>();var executed=0;var steps=0;var failing=0
        val coverage=mutableMapOf<String,Int>()
        Driver().use { driver -> segmentDriver=driver
        for(trace in traces) {
            executed++;steps+=trace.size;trace.forEach {coverage[it.name]=(coverage[it.name]?:0)+1}
            val violation=run(trace,true) ?: continue
            failing++
            val prefix=trace // Retain future marker events: they select the differential oracle.
            val minimized=minimize(prefix,violation.oracle)
            val key=minimized.trace.joinToString(" → ")+"|"+minimized.violation.oracle
            findings[key]=minimized
        }
        segmentDriver=null
        }
        val directory=File(System.getProperty("java.library.path").split(File.pathSeparator).first { File(it,"driver").isFile },"interactions").apply{mkdirs()}
        File(directory,"$name.json").writeText("{\"suite\":${quote(name)},\"sequences\":$executed,\"events\":$steps,\"seed\":20261109,\"failing_sequences\":$failing,\"evaluated_events\":$evaluatedEvents,\"driver_comparisons\":$driverComparisons,\"coverage\":{${coverage.entries.joinToString(","){quote(it.key)+":"+it.value}}},\"findings\":["+
            findings.values.joinToString(",") { "{\"oracle\":${quote(it.violation.oracle)},\"repro\":[${it.trace.joinToString(","){e->quote(e.toString())}}],\"expected\":${quote(it.violation.expected)},\"actual\":${quote(it.violation.actual)}}" }+"]}\n")
        println("Interaction audit $name: $executed sequences, $evaluatedEvents evaluated events, $driverComparisons Driver comparisons, $failing failing sequences, ${findings.size} minimized findings")
        assertEquals(count,executed)
        // Findings are characterized in a reviewed resource after discovery; unexplained outcomes fail the gate.
        val accepted=javaClass.getResourceAsStream("/interaction-findings-$name.json")?.bufferedReader()?.readText()
        val actual=File(directory,"$name.json").readText()
        assertEquals("Unfiled interaction findings: ${directory.absolutePath}/$name.json",accepted,actual)
    }
    @Test fun exhaustiveSeedBoundaryAlphabetInterleavings() {
        val traces=seeds.flatMap {seed -> val events=seedEvents(seed)
            (0..events.size).flatMap {boundary -> alphabet.map {event -> events.take(boundary)+event+events.drop(boundary)} } }
        audit("exhaustive",traces.asSequence(),traces.size)
    }
    @Test fun fixedSeedRandomizedFullAlphabetTenThousandSequences() {
        val random=Random(20261109L)
        val traces=sequence { repeat(10000) {
            val seed=seedEvents(seeds[random.nextInt(seeds.size)])
            val length=4+random.nextInt(9)
            yield(List(length) { if(random.nextBoolean()) seed[random.nextInt(seed.size)] else alphabet[random.nextInt(alphabet.size)] })
        } }
        audit("randomized",traces,10000)
    }
}
