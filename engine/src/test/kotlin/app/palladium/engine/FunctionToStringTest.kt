package app.palladium.engine

import kotlin.test.Test
import kotlin.test.assertEquals

/** A function with its own `toString` converts to a string through it (ECMAScript ToPrimitive: OrdinaryToPrimitive calls the object's `toString`). MDN's l10n returns such functions and Lit prints them. */
class FunctionToStringTest {
    @Test fun ownToStringIsUsed() {
        val o = PageRun.lines("""
            var n = function n(e) { return 1; }; n.toString = function () { return 'hello'; };
            print([String(n), '' + n, `${'$'}{n}`, n + '!', [n].join(), [n] + ''].join('|'));
            var d = document.createElement('div'); d.append(n); print(d.textContent);
            var t = document.createTextNode(n); print(t.data);
            d.textContent = n; print(d.textContent);
        """)
        assertEquals("hello|hello|hello|hello!|hello|hello", o[0])
        assertEquals("hello", o[1]); assertEquals("hello", o[2]); assertEquals("hello", o[3])
    }
}
