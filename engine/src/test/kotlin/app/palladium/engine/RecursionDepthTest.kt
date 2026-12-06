package app.palladium.engine

import app.palladium.engine.js.JsShell
import app.palladium.engine.js.Realm
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * How deep scripts may recurse. V8 (Node 22) reaches about 10,000 frames for a plain function and 2,500-4,000 through native callbacks;
 * a page tuned to it (clientag.js on nytimes.com resolves a synchronous promise polyfill through hundreds of nested `then`s) must not run out here first.
 * Running out must always be a catchable RangeError, on the 64 MB script thread and on a thread with a small stack alike.
 */
class RecursionDepthTest {
    private fun run(stackMb: Long, src: String): List<String> {
        val out = ArrayList<String>(); var failure: Throwable? = null
        val t = Thread(null, {
            try {
                val r = Realm(); JsShell.installConsole(r) { out.add(it) }
                r.errorReporter = { out.add("Uncaught " + JsShell.inspect(it, 0)) }
                r.runScript(src)
            } catch (e: Throwable) { failure = e }
        }, "palladium-js-test", stackMb * 1024 * 1024)
        t.start(); t.join(); failure?.let { throw it }
        return out
    }

    private val prelude = """
        var out = {};
        function run(name, fn) { var m = {d: 0}; try { fn(m); out[name] = 'NO OVERFLOW ' + m.d; } catch (e) { out[name] = (e instanceof RangeError ? '' : '!' + e + ' ') + m.d; } }
    """.trimIndent()

    /** One shape per case: [m.d] holds the deepest level reached when the RangeError arrives. */
    private val shapes = """
        run('simple', function(m){ function f(n){ m.d = n; return f(n + 1); } f(0); });
        run('locals', function(m){ function f(n){ var a=n,b=a+1,c=b+1,d=c+1,e={x:d},g=[a,b]; m.d = n; return f(n + 1) + a + b + c + d + e.x + g[0]; } f(0); });
        run('getter', function(m){ var o = { get x(){ m.d++; return this.x; } }; o.x; });
        run('call', function(m){ function f(n){ m.d = n; return f.call(null, n + 1); } f(0); });
        run('apply', function(m){ function f(n){ m.d = n; return f.apply(null, [n + 1]); } f(0); });
        run('walker', function(m){ function w(o, n){ m.d = n; var r = 0; for (var k in o) r += w(o[k], n + 1); return r; } var root = {}, c = root; for (var i = 0; i < 100000; i++) { c.a = {}; c = c.a; } w(root, 0); });
        run('forEach', function(m){ function f(n){ m.d = n; [1].forEach(function(){ f(n + 1); }); } f(0); });
        run('map', function(m){ function f(n){ m.d = n; return [1].map(function(){ return f(n + 1); }); } f(0); });
        run('replacer', function(m){ function f(n){ m.d = n; return JSON.stringify({a: 1}, function(k, v){ return k === 'a' ? f(n + 1) : v; }); } f(0); });
        run('toString', function(m){ var o = { toString: function(){ m.d++; return '' + o; } }; '' + o; });
        run('valueOf', function(m){ var o = { valueOf: function(){ m.d++; return +o; } }; +o; });
        run('proxy', function(m){ var p = new Proxy({}, { get: function(t, k, r){ m.d++; return r[k]; } }); p.x; });
        run('construct', function(m){ function F(n){ m.d = n; new F(n + 1); } new F(0); });
        run('reflect', function(m){ function f(n){ m.d = n; return Reflect.apply(f, null, [n + 1]); } f(0); });
        run('thenable', function(m){ function mk(n){ m.d = n; return { then: function(r){ mk(n + 1).then(r); } }; } mk(0).then(function(){}); });
    """.trimIndent()

    private fun depths(stackMb: Long): Map<String, String> {
        val out = run(stackMb, prelude + "\n" + shapes + "\nconsole.log(JSON.stringify(out)); console.log('after ' + (1 + 1));")
        assertTrue(out.last() == "after 2", "the engine must keep working afterwards: $out")
        return Regex("\"(\\w+)\":\"([^\"]*)\"").findAll(out[out.size - 2]).associate { it.groupValues[1] to it.groupValues[2] }
    }

    /** Every case ends in a RangeError (a plain number, no "!" or "NO OVERFLOW" prefix) at least this deep (Node 22 reaches the figure in the comment). */
    @Test fun depthsOnTheScriptThread() {
        val minimum = mapOf(
            "simple" to 10000,      // node 10460
            "locals" to 6900,       // 6969
            "getter" to 3000,       // 3138
            "call" to 3000,         // 8966 (V8 calls it natively; here every one is a re-entry)
            "apply" to 3000,        // 8364
            "walker" to 5400,       // 5457
            "forEach" to 2700,      // 2789
            "map" to 2500,          // 2510
            "replacer" to 2000,
            "toString" to 2900,     // 2919
            "valueOf" to 3000,      // 4184
            "proxy" to 3000,        // 3586
            "construct" to 4400,    // 4482
            "reflect" to 3000,      // 7842
            "thenable" to 2000)
        val d = depths(64)
        println("depths on 64 MB: $d")
        for ((k, min) in minimum) {
            val v = d[k] ?: error("no result for $k in $d")
            val n = v.toIntOrNull() ?: error("$k did not end in a RangeError: '$v'")
            assertTrue(n >= min, "$k reached only $n, expected at least $min")
        }
    }

    /** A thread with 1 MB of stack meets the Java limit before the engine's own: still a RangeError the page can catch, and the engine goes on. */
    @Test fun smallStackGivesRangeErrorsToo() {
        val d = depths(1)
        println("depths on 1 MB: $d")
        for ((k, v) in d) assertTrue(v.toIntOrNull() != null, "$k on a small stack did not end in a RangeError: '$v'")
    }

    @Test fun overflowCanBeCaughtAndTheEngineWorksAfterwards() {
        val out = run(64, """
            function f(n) { return f(n + 1) + 1; }
            var caught = 0;
            for (var i = 0; i < 3; i++) { try { f(0); } catch (e) { if (e instanceof RangeError && /call stack/.test(e.message)) caught++; } }
            // the same through a native callback, then ordinary work
            function g() { [1].forEach(g); }
            try { g(); } catch (e) { if (e instanceof RangeError) caught++; }
            var s = 0; for (var i = 0; i < 1000; i++) s += i;
            // finally blocks still run while unwinding
            var fin = 0;
            function h(n) { try { return h(n + 1); } finally { fin++; } }
            try { h(0); } catch (e) { caught++; }
            console.log(caught + ' ' + s + ' ' + (fin > 10000) + ' ' + JSON.stringify([1, {a: 2}]) + ' ' + [3, 1, 2].sort().join());
        """.trimIndent())
        assertEquals(listOf("5 499500 true [1,{\"a\":2}] 1,2,3"), out)
    }

    @Test fun overflowInsideAPromiseJobIsARejection() {
        val out = run(64, """
            function f(n) { return f(n + 1); }
            Promise.resolve().then(function(){ f(0); }).catch(function(e){ console.log('rejected ' + (e instanceof RangeError)); });
        """.trimIndent())
        assertEquals(listOf("rejected true"), out)
    }

    @Test fun infiniteRecursionThroughHooksIsARangeError() {
        for (stack in listOf(64L, 1L)) {
            val out = run(stack, """
                var r = [];
                function t(fn) { try { fn(); r.push('no error'); } catch (e) { r.push(e instanceof RangeError ? 'RangeError' : String(e)); } }
                t(function(){ var o = { get x(){ return this.x; } }; o.x; });
                t(function(){ var o = { set x(v){ this.x = v; } }; o.x = 1; });
                t(function(){ var o = { toString: function(){ return '' + this; } }; '' + o; });
                t(function(){ var o = { valueOf: function(){ return o * 2; } }; o * 2; });
                t(function(){ var o = { toJSON: function(){ return JSON.stringify(o); } }; JSON.stringify(o); });
                t(function(){ var p = new Proxy({}, { get: function(t, k, rc){ return rc[k]; } }); p.x; });
                t(function(){ var p = new Proxy({}, { has: function(t, k){ return k in p; } }); 'x' in p; });
                t(function(){ var p = new Proxy(function(){}, { apply: function(t, th, a){ return p(); } }); p(); });
                t(function(){ var p = new Proxy({}, { ownKeys: function(t){ return Reflect.ownKeys(p); } }); Object.keys(p); });
                t(function(){ var f = function(k, v){ return JSON.stringify({a: 1}, f); }; JSON.stringify({a: 1}, f); });
                t(function(){ var a = []; a[0] = a; function deep(x){ return JSON.stringify(x, function(k, v){ return deep([v]); }); } deep(1); });
                t(function(){ var o = {}; o.toString = function(){ return [o].join(); }; String(o); });
                t(function(){ function f(){ return [1].map(f); } f(); });
                t(function(){ var d = Object.defineProperty({}, 'x', { get: function(){ return Object.getOwnPropertyDescriptor(d, 'x').get.call(d); } }); d.x; });
                t(function(){ var s = new Array(200000).join('[') + new Array(200000).join(']'); JSON.parse(s); });
                console.log(r.join());
                var ok = 0; function after() { return 'fine'; } console.log(after());
            """.trimIndent())
            assertEquals(2, out.size, "$stack MB: $out")
            assertEquals(List(15) { "RangeError" }.joinToString(","), out[0], "$stack MB")
            assertEquals("fine", out[1])
        }
    }
}
