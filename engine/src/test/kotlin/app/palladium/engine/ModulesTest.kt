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

    @Test fun modulesWithAGraphOrTopLevelAwaitAreRecognisedAtParseTime() = onBigStack {
        val r = Realm()
        fun need(src: String) = r.parseModule(src, "m.js").info.needsGraph
        assertEquals("static import", need("import x from './x.js'; x()"))
        assertEquals("static import", need("import './side.js'"))
        assertEquals("static import", need("import * as ns from 'a'; import { b as c } from 'b'"))
        assertEquals("re-export", need("export * from './x.js'"))
        assertEquals("re-export", need("export { a } from './x.js'"))
        assertEquals("top-level await", need("await fetch('x')"))
        assertEquals("top-level await", need("for await (const x of y) {}"))
        assertEquals("top-level await", need("if (a) { const v = await b }"))
        // none of these is a static import or a top-level await
        assertNull(need("export const a = 1; export function f() {} export default class {}"))
        assertNull(need("const f = async () => { await 1 }; async function g() { await 2 } class C { async m() { await 3 } }; (async x => await x)(1)"))
        assertNull(need("import('./x.js'); console.log(import.meta.url); export { f as g }; function f() {}"))
        assertNull(need("const o = { async *g() { for await (const x of []) {} } }; class K { static { } }"))
        assertEquals(listOf("./a.js", "./b.js"), r.parseModule("import a from './a.js'; import './a.js'; export * from './b.js'", "m.js").info.requests)
    }

    @Test fun exportsAreRecordedWithTheirBindings() = onBigStack {
        val r = Realm()
        val info = r.parseModule("export const a = 1, { b, c: [d] } = {}; export let l; export function f() {} export class K {} const z = 1; export { z as renamed, f as again }; export default 42", "m.js").info
        assertEquals(mapOf("a" to "a", "b" to "b", "d" to "d", "l" to "l", "f" to "f", "K" to "K", "renamed" to "z", "again" to "f", "default" to "*default*"), info.exports)
        assertEquals("f", r.parseModule("export default function f() {}", "m.js").info.exports["default"])
    }

    @Test fun aModuleIsEvaluatedOnceAndRemembersAnError() = onBigStack {
        val out = ArrayList<String>()
        val r = realm(out)
        val rec = r.runModule("globalThis.n = (globalThis.n || 0) + 1", "n.js", "https://example.test/n.js")!!
        r.evaluateModule(rec); r.evaluateModule(rec)
        assertEquals("evaluated", rec.status)
        assertEquals(1.0, r.global.get("n", r.global))
        assertSame(rec, r.moduleMap["https://example.test/n.js"])
        val bad = r.runModule("throw new RangeError('boom')", "bad.js")!!
        assertEquals("errored", bad.status)
        assertTrue(out.single().startsWith("Uncaught RangeError: boom"), out.toString())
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
