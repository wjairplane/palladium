package app.palladium.engine

import app.palladium.engine.html.Html
import app.palladium.engine.js.*
import app.palladium.engine.js.dom.DomBindings
import kotlin.test.*

class DomJsTest {
    private fun run(html: String, script: String): List<String> {
        val doc = Html.parse(html)
        val out = ArrayList<String>()
        var err: Throwable? = null
        val t = Thread(null, {
            try {
                val r = Realm()
                JsShell.installConsole(r) { out.add(it) }
                r.errorReporter = { out.add("Uncaught " + JsShell.inspect(it, 0)) }
                DomBindings.install(r, doc)
                r.runScript(script, "test.js")
            } catch (e: Throwable) { err = e }
        }, "js", 64L * 1024 * 1024)
        t.start(); t.join(); err?.let { throw it }
        return out
    }

    @Test fun queryAndRead() {
        val o = run("<div id=a class='x y'><p>hi</p><p>there</p></div>", """
            var a = document.getElementById('a');
            console.log(a.tagName, a.className, a.children.length, a.querySelectorAll('p').length);
            console.log(document.querySelector('div > p').textContent, a.textContent, a.getAttribute('class'), a.getAttribute('nope'));
            console.log(a.matches('.x'), a.firstChild.parentNode === a, document.getElementById('zzz'));
        """)
        assertEquals(listOf("DIV x y 2 2", "hi hithere x y null", "true true null"), o)
    }

    @Test fun mutateTree() {
        val doc = Html.parse("<body><ul id=l><li>1</li></ul></body>")
        val out = ArrayList<String>()
        val th = Thread(null, {
            val r = Realm(); JsShell.installConsole(r) { out.add(it) }
            DomBindings.install(r, doc)
            r.runScript("""
                var l = document.getElementById('l');
                var li = document.createElement('li'); li.textContent = '2'; li.setAttribute('data-x', 'a"b');
                l.appendChild(li);
                l.firstChild.className = 'first';
                console.log(l.innerHTML);
                l.innerHTML = '<li>z</li><br>';
                console.log(l.outerHTML, l.children.length);
                document.body.removeChild(l);
                console.log(document.body.children.length, document.title === '');
            """, "t.js")
        }, "js", 64L * 1024 * 1024)
        th.start(); th.join()
        assertEquals(listOf("<li class=\"first\">1</li><li data-x=\"a&quot;b\">2</li>", "<ul id=\"l\"><li>z</li><br></ul> 2", "0 true"), out)
        assertTrue(doc.version > 0)
    }

    @Test fun badSelectorThrowsSyntaxError() {
        val o = run("<p>x</p>", "try { document.querySelector('['); } catch (e) { console.log(e.name) }")
        assertEquals(listOf("SyntaxError"), o)
    }
}
