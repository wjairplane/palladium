package app.palladium.engine

import kotlin.test.Test
import kotlin.test.assertEquals

/** Sloppy direct eval declares its `var`s in the caller's variable environment (BotGuard relies on it; expected values are Node 22's). */
class EvalVarTest {
    @Test fun varsOfADirectEvalAreVisibleToTheCaller() {
        val o = PageRun.lines("""
            (function () { eval("var b = 3;"); print(typeof b + ' ' + b); })();
            (function () { var z = 1; eval("var b = 3; z = 2;"); print(typeof b + ' ' + b + ' ' + z); })();
            (function () { (function () { eval("var b = 3;"); print(typeof b); })(); })();
            (function () { eval("var c = 4;"); function g() { return typeof c; } print(g()); })();
            (function () { var s = eval('var eval="glmhoacwlr";eval'); print(s + ' ' + typeof eval); })();
            (function () { var T; function g(Z) { return eval(Z); } var h = g("0,function(){return T}"); T = 9; print(h()); })();
            (function () { 'use strict'; eval("var q = 1;"); print(typeof q); })();
            (function () { eval("function fn() { return 5 }"); print(fn()); })();
        """, "")
        assertEquals(listOf("number 3", "number 3 2", "number", "number", "glmhoacwlr string", "9", "undefined", "5"), o)
    }
}
