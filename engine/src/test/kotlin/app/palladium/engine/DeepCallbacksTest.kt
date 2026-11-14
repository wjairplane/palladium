package app.palladium.engine

import kotlin.test.Test
import kotlin.test.assertEquals

/** Nested native-to-script calls (callbacks, thenables) go as deep as Node's stack does, and then fail with a RangeError the page can catch. */
class DeepCallbacksTest {
    @Test fun callbacksAndThenableChainsNestDeep() {
        val o = PageRun.lines("""
            var m = 0; function g() { m++; return [1].map(function () { return g(); })[0]; }
            try { g(); } catch (e) { print(e.name + ' ' + (m > 2300)); }
            class P { constructor(r) { var h = function (v) { if (v && typeof v.then === 'function') v.then(h, function () {}); else this.v = v; }.bind(this); r(h, function () {}); }
                      then(a) { var s = this; return new P(function (res) { res(a ? a(s.v) : s.v); }); } }
            function chain(k) { return k === 0 ? 1 : { then: function (res) { res(chain(k - 1)); } }; }
            function run(k) { try { new P(function (res) { res(chain(k)); }); return 'ok'; } catch (e) { return e.name; } }
            print(run(500) + ' ' + run(1500) + ' ' + run(100000));
            print((function f(n) { return n === 0 ? 0 : 1 + f(n - 1); })(2000));
        """)
        assertEquals("RangeError true", o[0])
        assertEquals("ok ok RangeError", o[1])
        assertEquals("2000", o[2])
    }
}

/** `CSS.supports` and `CSS.escape` (the names `@supports` knows; escape as CSSOM serializes identifiers; compare with Node-less spec examples). */
class CssNamespaceTest {
    @Test fun supportsAndEscape() {
        val o = PageRun.lines("""
            print([CSS.supports('display', 'grid'), CSS.supports('(display: flex)'), CSS.supports('not (frobnicate: 1)'), CSS.supports('frobnicate', '1'), CSS.supports('--x', '1')].join(' '));
            print(['a b', '1a', '-1', '-', 'a.b#c', 'ünï', 'x\u0001y', '--ok_1'].map(CSS.escape).join('|'));
            try { CSS.escape(); } catch (e) { print(e.name); }
            print(typeof CSS + ' ' + Object.prototype.toString.call(CSS));
        """)
        assertEquals("true true true false true", o[0])
        assertEquals("a\\ b|\\31 a|-\\31 |\\-|a\\.b\\#c|ünï|x\\1 y|--ok_1", o[1])
        assertEquals("TypeError", o[2])
        assertEquals("object [object CSS]", o[3])
    }
}
