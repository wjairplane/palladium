package app.palladium.engine

import app.palladium.engine.js.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What the compiler folds at compile time (the values themselves are checked against Node in constfold.js; this looks at the bytecode). */
class ConstFoldTest {
    private fun compile(src: String): FunctionCode {
        val prog = Parser(src).parseProgram()
        val an = Analyzer(prog); an.run()
        return Compiler(an, "t.js").compileProgram(prog)
    }
    private fun nested(code: FunctionCode, name: String): FunctionCode? {
        for (k in code.consts) if (k is FunctionCode) { if (k.name == name) return k; nested(k, name)?.let { return it } }
        return null
    }
    private fun fn(src: String, name: String = "f") = assertNotNull(nested(compile(src), name), "function $name not compiled")
    private fun words(c: FunctionCode, vararg ops: Int) = c.code.any { it in ops }

    @Test fun literalTreesBecomeOneConstant() {
        assertEquals(listOf(Op.PUSH_INT, 11, Op.RETURN), fn("function f(){ return 5 + 3 * 2 }").code.toList().take(3))
        assertEquals(listOf(Op.PUSH_INT, 7, Op.RETURN), fn("function f(){ return 893194727 ^ 893194720 }").code.toList().take(3))
        assertEquals(listOf(Op.PUSH_INT, -6, Op.RETURN), fn("function f(){ return ~5 }").code.toList().take(3))
        assertEquals(listOf(Op.PUSH_INT, 1, Op.RETURN), fn("function f(){ return 1 << 32 }").code.toList().take(3))
    }

    @Test fun resultsKeepTheirJsSemantics() {
        val c = fn("function f(){ return [-2147483648, 4294967295, 2147483648 | 0, -1 >>> 0] }")
        val nums = c.consts.filterIsInstance<Double>()
        assertTrue(-2147483648.0 in nums || c.consts.any { it is Array<*> }, "consts: ${c.consts.toList()}")
        // -0 must stay -0 (not PUSH_INT 0), NaN stays NaN
        val z = fn("function f(){ return 0 * -1 }")
        assertEquals(Op.PUSH_CONST, z.code[0]); val d = z.consts[z.code[1]] as Double; assertTrue(d == 0.0 && 1 / d < 0)
        val n = fn("function f(){ return 0 / 0 }")
        assertEquals(Op.PUSH_CONST, n.code[0]); assertTrue((n.consts[n.code[1]] as Double).isNaN())
    }

    @Test fun stringsFoldOnlyWithPlusAndStayShort() {
        assertEquals("a12", fn("function f(){ return 'a' + 1 + 2 }").let { it.consts[it.code[1]] })
        assertEquals("3a", fn("function f(){ return 1 + 2 + 'a' }").let { it.consts[it.code[1]] })
        // "5" - 1 is left to run (string to number coercion is not folded)
        assertTrue(words(fn("function f(){ return '5' - 1 }"), Op.SUB, Op.SUB_I))
        // a result over the limit is not built at compile time
        val long = "'" + "x".repeat(3000) + "' + '" + "y".repeat(3000) + "'"
        assertTrue(words(fn("function f(){ return $long }"), Op.ADD))
    }

    @Test fun functionLiteralLengthFolds() {
        assertEquals(listOf(Op.PUSH_INT, 1, Op.RETURN), fn("function f(){ return (a => a).length }").code.toList().take(3))
        assertEquals(listOf(Op.PUSH_INT, 1, Op.RETURN), fn("function f(){ return (function (a, b = 1, c) {}).length }").code.toList().take(3))
        assertEquals(listOf(Op.PUSH_INT, 3, Op.RETURN), fn("function f(){ return 'abc'.length }").code.toList().take(3))
        // the length of a variable is not known
        assertTrue(words(fn("function f(x){ return x.length }"), Op.GET_LENGTH))
    }

    @Test fun largeConstantsComeFromTheConstantTable() {
        // PUSH_INT of a number outside the shared boxes would allocate a Double on every run
        val c = fn("function f(){ return 893194719 }")
        assertEquals(Op.PUSH_CONST, c.code[0])
        // ... but an operator with such a constant on the right still takes it as an immediate
        val x = fn("function f(a){ return a ^ 893194719 }")
        assertTrue(words(x, Op.BXOR_I)); assertTrue(!words(x, Op.BXOR))
        assertTrue(words(fn("function f(a){ return a[893194719] }"), Op.GET_ELEM_I))
        assertEquals(Op.PUSH_INT, fn("function f(){ return 1000 }").code[0])
        assertEquals(Op.PUSH_CONST, fn("function f(){ return 1024 }").code[0])
    }
}
