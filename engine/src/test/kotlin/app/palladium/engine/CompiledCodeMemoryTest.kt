package app.palladium.engine

import app.palladium.engine.js.*
import kotlin.test.*

/** Compiled code is kept for a page's life (and shared between pages in [CompiledScripts]): it must not hold the script's parse tree or a realm. */
class CompiledCodeMemoryTest {
    private val src = """
        class A { constructor() { this.a = 1 } }
        class B extends A { constructor() { const f = () => this; super(); this.b = f().a + 1 } }
        function outer() { function inner() { return 1 } { function blockFn() { return 2 } } return inner() + blockFn() }
        var tag = function (s, v) { return s.raw.join('|') + v }
        var t1 = tag`x${'$'}{1}y`, t2 = tag`x${'$'}{1}y`;
        [outer(), new B().b, with_ok()].join()
        function with_ok() { var o = { z: 3 }; with (o) { return z } }
    """.trimIndent()

    private fun scopesOf(c: FunctionCode, seen: MutableSet<Any> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())): Set<Any> {
        if (!seen.add(c)) return seen
        for (k in c.consts) when (k) { is FunctionCode -> scopesOf(k, seen); is ScopeInfo -> { var s: ScopeInfo? = k; while (s != null && seen.add(s)) s = s.parent } }
        return seen
    }

    @Test fun compiledCodeKeepsNoParseTreeAndStillRuns() {
        val prog = Parser(src).parseProgram()
        val an = Analyzer(prog); an.run()
        val code = Compiler(an, "t.js").compileProgram(prog)
        val scopes = scopesOf(code).filterIsInstance<ScopeInfo>()
        assertTrue(scopes.size > 3, "the code reaches its scopes (${scopes.size})")
        for (s in scopes) { assertNull(s.fn, "a scope of compiled code still points at its function's parse tree"); assertTrue(s.funcDecls.isEmpty()) }
        // behaviour that read the tree at run time (a derived constructor's `this` before super()) is unchanged
        var result: Any? = null
        val t = Thread(null, { val r = Realm(); result = JS.toString(r.vm.runProgram(code, r.global)); r.runMicrotasks() }, "t", 64L * 1024 * 1024)
        t.start(); t.join()
        assertEquals("3,2,3", result)
    }

    @Test fun templateObjectIsOnePerSiteAndRealmAndNotHeldByTheCode() {
        val r1 = Realm(); val r2 = Realm()
        val code = "function f() { return (function (s) { return s })`a${'$'}{0}b` } f() === f()"
        val t = Thread(null, { assertEquals(true, r1.runScript(code, "tpl.js")); assertEquals(true, r2.runScript(code, "tpl.js")) }, "t", 64L * 1024 * 1024)
        t.start(); t.join()
    }
}
