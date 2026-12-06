package app.palladium.engine

import app.palladium.engine.js.*
import kotlin.test.*

/** The module goal in the engine: scope, strictness, `this`, `import.meta`, exports, what needs a module graph. Page-level ordering is in [ModuleScriptsTest]. */
class ModulesTest {
    private fun resource(name: String): String = ModulesTest::class.java.getResource("/js/$name")!!.readText()

    private fun <T> onBigStack(body: () -> T): T {
        var out: Result<T>? = null
        val t = Thread(null, { out = runCatching(body) }, "js-test", 256L * 1024 * 1024)
        t.start(); t.join()
        return out!!.getOrThrow()
    }
    private fun realm(out: MutableList<String>) = Realm().also { JsShell.installConsole(it) { s -> out.add(s) }; it.errorReporter = { v -> out.add("Uncaught " + JsShell.inspect(v, 0)) } }

    /** modules.mjs run as a module prints what Node 22 printed for the same file (modules.expected, made with `node modules.mjs`). */
    @Test fun moduleScopeStrictnessAndThisMatchNode() = onBigStack {
        val out = ArrayList<String>()
        val r = realm(out)
        r.runModule(resource("modules.mjs"), "https://example.test/modules.mjs")
        assertEquals(resource("modules.expected").trimEnd().lines(), out)
    }

    @Test fun declarationsStayInTheModuleAndGlobalsAreShared() = onBigStack {
        val out = ArrayList<String>()
        val r = realm(out)
        r.runScript("var scriptVar = 's'; let scriptLet = 'l'")
        r.runModule("var a = 1; let b = 2; function f() {} globalThis.fromA = 'A'; out.push(typeof scriptVar + typeof scriptLet)", "a.js")
        r.runModule("console.log(typeof a, typeof b, typeof f, fromA, scriptVar, scriptLet); var a = 'mine'; console.log(a)", "b.js")
        r.runScript("console.log(typeof a, typeof b, typeof f, 'a' in globalThis)")
        assertEquals(listOf("Uncaught ReferenceError: out is not defined", "undefined undefined undefined A s l", "mine", "undefined undefined undefined false"), out.map { it.lines().first() })
    }

    @Test fun importMetaIsOneObjectPerModuleWithItsUrl() = onBigStack {
        val out = ArrayList<String>()
        val r = realm(out)
        r.runModule("console.log(import.meta.url, import.meta === import.meta); globalThis.m1 = import.meta", "m1.js", "https://example.test/m1.js")
        r.runModule("console.log(import.meta.url, import.meta === m1)", "inline-module#1", "https://example.test/page")
        assertEquals(listOf("https://example.test/m1.js true", "https://example.test/page false"), out)
    }

    @Test fun importCallRejectsWithATypeErrorWithoutAHost() = onBigStack {
        val out = ArrayList<String>()
        val r = realm(out)
        r.runModule("import('./x.js').catch(e => console.log(e.name + ': ' + e.message))", "m.js")
        assertEquals(listOf("TypeError: dynamic import is not supported"), out)
    }

    @Test fun theGraphAndTopLevelAwaitAreRecordedAtParseTime() = onBigStack {
        val r = Realm()
        fun info(src: String) = r.parseModule(src, "m.js").info
        assertEquals(listOf("./x.js"), info("import x from './x.js'; x()").requests)
        assertEquals(listOf("./side.js"), info("import './side.js'").requests)
        assertEquals(listOf("a", "b"), info("import * as ns from 'a'; import { b as c } from 'b'").requests)
        assertEquals(listOf(0), info("export * from './x.js'").starExports)
        assertEquals(listOf("a"), info("export { a } from './x.js'").indirectExports.map { it.exportName })
        assertTrue(info("await fetch('x')").topLevelAwait)
        assertTrue(info("for await (const x of y) {}").topLevelAwait)
        assertTrue(info("if (a) { const v = await b }").topLevelAwait)
        assertFalse(info("export const a = 1; export function f() {} export default class {}").topLevelAwait)
        assertFalse(info("const f = async () => { await 1 }; async function g() { await 2 } class C { async m() { await 3 } }; (async x => await x)(1)").topLevelAwait)
        assertFalse(info("const o = { async *g() { for await (const x of []) {} } }; class K { static { } }").topLevelAwait)
        assertEquals(emptyList(), info("import('./x.js'); console.log(import.meta.url); export { f as g }; function f() {}").requests)
        assertEquals(listOf("./a.js", "./b.js"), info("import a from './a.js'; import './a.js'; export * from './b.js'").requests)
        assertEquals("json", info("import d from './d.json' with { type: 'json' }").unsupported)
    }

    @Test fun earlyErrorsOfModules() = onBigStack {
        val r = Realm()
        fun bad(src: String, msg: String) { val e = assertFailsWith<JSException>(src) { r.parseModule(src, "m.js") }; assertTrue(JSException.describe(e.value).contains(msg), "$src: ${JSException.describe(e.value)}") }
        bad("export const a = 1; export { a }", "Duplicate export of 'a'")
        bad("export { nothere }", "Export 'nothere' is not defined in module")
        bad("import { a } from 'x'; let a = 1", "has already been declared")
        bad("import { a } from 'x'; import { a } from 'y'", "has already been declared")
        bad("{ import a from 'x' }", "Unexpected")
        bad("function f() { export const a = 1 }", "Unexpected")
        bad("import { default } from 'x'", "Unexpected")
        bad("export { default }", "Unexpected")
        bad("export { 'a' }", "Unexpected")
        bad("import { 'a-b' } from 'x'", "Unexpected")
        bad("export default 1; export default 2", "Duplicate export of 'default'")
        assertFailsWith<JSException> { r.runScript("import.meta") .let { }; r.evalScript("import.meta") }
    }

    @Test fun exportsAreRecordedWithTheirBindings() = onBigStack {
        val r = Realm()
        val info = r.parseModule("export const a = 1, { b, c: [d] } = {}; export let l; export function f() {} export class K {} const z = 1; export { z as renamed, f as again }; export default 42", "m.js").info
        assertEquals(mapOf("a" to "a", "b" to "b", "d" to "d", "l" to "l", "f" to "f", "K" to "K", "renamed" to "z", "again" to "f", "default" to "*default*"), info.exports)
        // a re-exported import is an indirect export
        val i2 = r.parseModule("import { q as r1 } from 'x'; import * as nsx from 'y'; export { r1 as out, nsx }", "m.js").info
        assertEquals(listOf("out"), i2.indirectExports.map { it.exportName }); assertEquals(mapOf("nsx" to "nsx"), i2.exports)
        assertEquals("f", r.parseModule("export default function f() {}", "m.js").info.exports["default"])
    }

    @Test fun aModuleIsEvaluatedOnceAndRemembersAnError() = onBigStack {
        val out = ArrayList<String>()
        val r = realm(out)
        val rec = r.runModule("globalThis.n = (globalThis.n || 0) + 1", "n.js", "https://example.test/n.js")!!
        r.evaluateModule(rec); r.evaluateModule(rec)
        assertEquals(ModuleRecord.EVALUATED, rec.status)
        assertEquals(1.0, r.global.get("n", r.global))
        assertSame(rec, r.moduleMap["https://example.test/n.js"])
        val bad = r.runModule("throw new RangeError('boom')", "bad.js")!!
        assertTrue(bad.hasError)
        assertTrue(out.single().startsWith("Uncaught RangeError: boom"), out.toString())
        // an import nobody loaded is an error at link time
        assertFailsWith<JSException> { r.evaluateModule(r.parseModule("import x from 'y'", "g.js")) }
        // inline modules are not in the module map (their URL is the document's)
        r.runModule("1", "inline-module#1", "https://example.test/page", inline = true)
        assertNull(r.moduleMap["https://example.test/page"])
    }

    @Test fun syntaxErrorsAreJsErrorsAndTheEnvironmentIsNotTheGlobalObject() = onBigStack {
        val out = ArrayList<String>()
        val r = realm(out)
        val e = assertFailsWith<JSException> { r.parseModule("let x = ;", "bad.js") }
        assertEquals("SyntaxError", JSException.describe(e.value).substringBefore(':'))
        // `with` is an error in strict code: a module is always strict
        assertFailsWith<JSException> { r.parseModule("with ({}) {}", "w.js") }
        val rec = r.runModule("var v = 1; let l = 2", "env.js")!!
        assertEquals(2, rec.environment!!.slots.size)
        assertNull(r.global.getOwnProperty("v"))
    }

    /** The compiled-code cache keeps modules and scripts of the same name and source apart (different scope and strictness). */
    @Test fun cacheKeepsModuleAndScriptCompilationsApart() = onBigStack {
        val src = "var leak = 'x'; var self = this === undefined;\n" + "// padding\n".repeat(500)
        assertTrue(src.length > CompiledScripts.MIN_CHARS)
        val out = ArrayList<String>()
        for (order in 0..1) {
            val r = realm(out)
            if (order == 0) { r.runScript(src, "same.js"); r.runModule(src, "same.js") } else { r.runModule(src, "same.js"); r.runScript(src, "same.js") }
            // the script leaked onto the global object, the module did not, in either order
            assertEquals("x", r.global.get("leak", r.global), "order $order")
            assertEquals(false, r.global.get("self", r.global), "order $order: the script's this is the global object")
        }
        val r = realm(out)
        r.runModule(src, "same.js")
        assertEquals(Undefined, r.global.get("leak", r.global))
    }
}
