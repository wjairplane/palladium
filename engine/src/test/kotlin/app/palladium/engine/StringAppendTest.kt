package app.palladium.engine

import app.palladium.engine.js.JsShell
import app.palladium.engine.js.Realm
import kotlin.test.*

/**
 * `x += piece;` on a local keeps a long string as a builder in the register (StrAcc): the same values as `x = x + piece`, in linear time.
 * Each case builds a result both ways inside the engine and prints whether they match.
 */
class StringAppendTest {
    private fun run(src: String): List<String> {
        val out = ArrayList<String>(); var failure: Throwable? = null
        val t = Thread(null, {
            try {
                val r = Realm(); JsShell.installConsole(r) { out.add(it) }
                r.errorReporter = { out.add("Uncaught " + JsShell.inspect(it, 0)) }
                r.runScript(src)
            } catch (e: Throwable) { failure = e }
        }, "append-test", 256L * 1024 * 1024)
        t.start(); t.join(); failure?.let { throw it }
        return out
    }

    @Test fun appendingMatchesPlainConcatenation() {
        val out = run("""
            function same(name, a, b) { print(name + ' ' + (a === b ? 'ok' : 'DIFF ' + String(a).slice(0, 40) + ' | ' + String(b).slice(0, 40))); }
            function print(s) { console.log(s); }
            // characters, long enough to switch to the builder
            function f1(n) { var s = ''; for (var i = 0; i < n; i++) s += String.fromCharCode(65 + i % 26); return s; }
            function g1(n) { var s = ''; for (var i = 0; i < n; i++) s = s + String.fromCharCode(65 + i % 26); return s; }
            same('chars', f1(5000), g1(5000));
            // pieces of other types after the string got long
            function f2() { var s = 'x'.repeat(2000); s += 1; s += 2.5; s += true; s += null; s += undefined; s += [1, 2]; s += { toString: function () { return 'T'; } }; s += { valueOf: function () { return 7; } }; s += 10n; return s; }
            function g2() { var s = 'x'.repeat(2000); s = s + 1; s = s + 2.5; s = s + true; s = s + null; s = s + undefined; s = s + [1, 2]; s = s + { toString: function () { return 'T'; } }; s = s + { valueOf: function () { return 7; } }; s = s + 10n; return s; }
            same('types', f2(), g2());
            // reads in the middle: length, a method call, comparison, passing it on
            function f3() { var s = 'y'.repeat(1500), seen = []; for (var i = 0; i < 5; i++) { s += 'ab'; seen.push(s.length); seen.push(s.charAt(s.length - 1)); seen.push(s === 'q'); seen.push(s.slice(-3)); } return seen.join() + s.length; }
            function g3() { var s = 'y'.repeat(1500), seen = []; for (var i = 0; i < 5; i++) { s = s + 'ab'; seen.push(s.length); seen.push(s.charAt(s.length - 1)); seen.push(s === 'q'); seen.push(s.slice(-3)); } return seen.join() + s.length; }
            same('reads', f3(), g3());
            // the value reads the variable itself
            function f4() { var s = 'z'.repeat(1100); for (var i = 0; i < 4; i++) s += s.length; return s.slice(1090); }
            function g4() { var s = 'z'.repeat(1100); for (var i = 0; i < 4; i++) s = s + s.length; return s.slice(1090); }
            same('self', f4(), g4());
            // parameters, let, nested blocks, try/catch/finally, generators
            function f5(p) { let t = p; for (let i = 0; i < 3000; i++) { try { t += 'k'; if (i === 2999) throw 1; } catch (e) { t += 'c'; } finally { t += 'f'; } } return t; }
            function g5(p) { let t = p; for (let i = 0; i < 3000; i++) { try { t = t + 'k'; if (i === 2999) throw 1; } catch (e) { t = t + 'c'; } finally { t = t + 'f'; } } return t; }
            same('param/let/try', f5('start'), g5('start'));
            function* f6() { var s = 'g'.repeat(1200); for (var i = 0; i < 3; i++) { s += 'a'; yield s.length; s += 'b'; } return s; }
            var it6 = f6(), r6 = [], x6; while (!(x6 = it6.next()).done) r6.push(x6.value); r6.push(x6.value.length);
            same('generator', r6.join(), '1201,1203,1205,1206');
            // a closure that captures the variable keeps the ordinary path
            function f7() { var s = 'h'.repeat(1300); var get = function () { return s; }; for (var i = 0; i < 3; i++) s += 'c'; return get().length; }
            same('captured', f7(), 1303);
            // evaluation order: the left side is read before the value runs
            function f8() { var s = 'o'.repeat(1200); var log = []; function side() { log.push('side'); return 'S'; } s += side(); return log.join() + s.slice(-2); }
            same('order', f8(), 'sideoS');
            // errors: TDZ, symbols, the string length limit
            function f9() { try { u += 'a'; let u = ''; } catch (e) { return e.name; } }
            same('tdz', f9(), 'ReferenceError');
            function f10() { var s = 'q'.repeat(2000); try { s += Symbol('x'); } catch (e) { return e.name + s.length; } }
            same('symbol', f10(), 'TypeError2000');
            function f11() { var s = 'q'.repeat(1 << 25); try { s += s; s += s; s += 'x'; } catch (e) { return e.name; } }
            same('too long', f11(), 'RangeError');
            // a value that is an object whose toString throws leaves the old string alone
            function f12() { var s = 'w'.repeat(1500); try { s += { toString: function () { throw new Error('no'); } }; } catch (e) {} return s.length; }
            same('throwing', f12(), 1500);
            // the result of the statement is not used, but an expression use keeps working
            function f13() { var s = 'e'.repeat(1200); var r = (s += 'x'); return r.length + s.length; }
            same('as expression', f13(), 2402);
            console.log('DONE');
        """.trimIndent())
        val bad = out.filter { !it.endsWith(" ok") && it != "DONE" }
        assertTrue(bad.isEmpty(), bad.toString())
        assertTrue(out.contains("DONE"), out.toString())
    }

    @Test fun buildingALongStringIsLinear() {
        val t0 = System.nanoTime()
        val out = run("""
            function dec(f) { var I = ''; for (var G = 0; G < f.length; G++) I += String.fromCharCode(f.charCodeAt(G) ^ 5); return I; }
            var src = 'a'.repeat(400000); var r = dec(src);
            console.log(r.length + ' ' + r.charCodeAt(0) + ' ' + r.charCodeAt(399999));
        """.trimIndent())
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertEquals(listOf("400000 100 100"), out)
        assertTrue(ms < 3000, "took $ms ms: appending is not linear")
    }
}
