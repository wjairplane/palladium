package app.palladium.engine

import app.palladium.engine.html.Html
import app.palladium.engine.js.*
import app.palladium.engine.js.dom.DomBindings
import kotlin.test.*

class DomJsTest {
    private fun run(html: String, script: String, url: String? = null): List<String> {
        val doc = if (url == null) Html.parse(html) else Html.parse(html, url)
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

    /** `a.origin`, `a.hostname`... read the parts of the resolved href (Sourcepoint's consent loader builds script paths from `a.origin`). */
    @Test fun anchorsExposeTheParts() {
        val o = run("<body><a id=a href='/p/q.html?x=1#frag'>l</a><a id=b>no href</a><a id=c href='https://u:pw@cdn.example:8443/x'>c</a><p id=p>x</p></body>", """
            var a = document.getElementById('a'), b = document.getElementById('b'), c = document.getElementById('c'), p = document.getElementById('p');
            console.log([a.protocol, a.host, a.hostname, a.port || '-', a.pathname, a.search, a.hash, a.origin].join(' '));
            console.log([c.protocol, c.host, c.hostname, c.port, c.pathname, c.origin].join(' '));
            console.log(JSON.stringify([b.origin, b.hash, b.protocol, typeof p.origin, typeof p.hostname]));
            var d = document.createElement('a'); d.href = 'http://x.test/dir/'; console.log(d.origin + d.pathname);
            a.hash = 'new'; a.search = '?k=v'; a.pathname = 'z'; console.log(a.href);
        """, "https://site.test/page")
        assertEquals(listOf("https: site.test site.test - /p/q.html ?x=1 #frag https://site.test", "https: cdn.example:8443 cdn.example 8443 /x https://cdn.example:8443",
            "[\"\",\"\",\":\",\"undefined\",\"undefined\"]", "http://x.test/dir/", "https://site.test/z?k=v#new"), o)
    }

    /** `matches` and `closest` with text that isn't a selector throw a SyntaxError the page can catch (they used to escape as an engine fault). */
    @Test fun invalidSelectorsThrowSyntaxErrors() {
        val o = run("<p id=p class=x>x</p>", """
            var p = document.getElementById('p');
            for (var f of [() => p.matches('@media screen and (min-width: 600px)'), () => p.closest('@@'), () => p.querySelector('['), () => p.matches('.x')]) {
                try { console.log(f()) } catch (e) { console.log(e.name) }
            }
        """)
        assertEquals(listOf("SyntaxError", "SyntaxError", "SyntaxError", "true"), o)
    }

    @Test fun langDirAndTitleReflect() {
        val o = run("<html lang=en-x-mtfrom-de dir=RTL><body><p id=p title=tip>x</p></body></html>", """
            var h = document.documentElement, p = document.getElementById('p');
            console.log(h.lang.indexOf('-x-mtfrom-') > 0, h.dir, p.lang === '', p.title, p.dir === '');
            p.lang = 'fr'; console.log(p.getAttribute('lang'), document.body.title === '');
        """)
        assertEquals(listOf("true rtl true tip true", "fr true"), o)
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

    @Test fun characterDataAndNodeValueChangeTheDocument() {
        val o = run("<p id=p>12:00</p><!--c-->", """
            var t = document.getElementById('p').firstChild, v = document.documentElement.ownerDocument;
            t.nodeValue = '12:01'; console.log(t.data, t.length, document.getElementById('p').nodeValue);
            t.data = '9:41'; t.appendData(' am'); t.insertData(0, '<'); t.deleteData(1, 1); t.replaceData(0, 1, '[');
            console.log(document.getElementById('p').textContent, t.substringData(1, 3));
            var c = document.body.lastChild; console.log(c.nodeType, c.nodeValue);
            try { t.deleteData(99, 1) } catch (e) { console.log(e.name) }
        """)
        assertEquals(listOf("12:01 5 null", "[:41 am :41", "8 c", "RangeError"), o)
    }

    @Test fun innerTextOuterHtmlAndInsertAdjacent() {
        val o = run("<div id=d><span id=s>x</span></div>", """
            var d = document.getElementById('d'), s = document.getElementById('s');
            s.insertAdjacentHTML('beforebegin', '<i>1</i>'); s.insertAdjacentHTML('afterbegin', '2'); s.insertAdjacentText('beforeend', '3<'); s.insertAdjacentHTML('afterend', '<b>4</b>');
            console.log(d.innerHTML);
            var e = document.createElement('em'); console.log(d.insertAdjacentElement('beforeend', e) === e, d.lastChild.tagName);
            try { d.insertAdjacentHTML('middle', 'x') } catch (err) { console.log(err.name) }
            s.innerText = 'a\nb'; console.log(s.innerHTML, s.innerText);
            s.outerHTML = '<u>new</u>'; console.log(d.innerHTML, s.parentNode);
        """)
        assertEquals(listOf("<i>1</i><span id=\"s\">2x3&lt;</span><b>4</b>", "true EM", "SyntaxError", "a<br>b ab", "<i>1</i><u>new</u><b>4</b><em></em> null"), o)
    }

    @Test fun childNodeAndParentNodeMethods() {
        val o = run("<ul id=l><li id=a>a</li><li id=b>b</li><li id=c>c</li></ul>", """
            var l = document.getElementById('l'), a = document.getElementById('a'), b = document.getElementById('b'), c = document.getElementById('c');
            function show() { console.log(Array.prototype.map.call(l.childNodes, function (n) { return n.textContent }).join(',')) }
            b.before('x', c); show();
            b.after(a, 'y'); show();
            b.replaceWith('z', b); show();
            var f = document.createDocumentFragment(); f.appendChild(document.createTextNode('f1')); f.appendChild(document.createTextNode('f2'));
            l.append(f, 'e'); show();
            l.replaceChildren('only', c); show(); console.log(a.parentNode, l.children.length);
            l.replaceChildren(); console.log(l.childNodes.length);
        """)
        assertEquals(listOf("a,x,c,b", "x,c,b,a,y", "x,c,z,b,a,y", "x,c,z,b,a,y,f1,f2,e", "only,c", "null 1", "0"), o)
    }

    @Test fun elementSiblingsAndUrlAttributes() {
        val o = run("<p id=a>x</p>text<!--c--><p id=b><a id=l href='../x?y=1#z'>l</a><img id=i src=/i.png><span id=s></span></p>", """
            var a = document.getElementById('a'), b = document.getElementById('b');
            console.log(a.nextElementSibling === b, b.previousElementSibling === a, a.previousElementSibling, a.nextSibling.nextElementSibling === b);
            var l = document.getElementById('l'); console.log(l.href, l.getAttribute('href'), document.getElementById('i').src, document.getElementById('s').href);
            l.href = 'https://other.test/'; console.log(l.getAttribute('href'), document.createElement('a').href === '');
        """, "https://ex.test/a/b")
        assertEquals(listOf("true true null true", "https://ex.test/x?y=1#z ../x?y=1#z https://ex.test/i.png undefined", "https://other.test/ true"), o)
    }

    @Test fun namespacedElementsFormControlsAndObjectToString() {
        val o = run("<input id=i type=checkbox><input id=t value=a><div id=d></div>", """
            var svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg'), h = document.createElementNS('http://www.w3.org/1999/xhtml', 'DIV');
            console.log(svg.namespaceURI, svg.tagName, h.tagName, Object.prototype.toString.call(document.getElementById('d')), Object.prototype.toString.call(svg));
            var c = document.getElementById('i'), t = document.getElementById('t');
            console.log(c.checked); c.checked = true; console.log(c.checked, c.matches(':checked'));
            console.log(t.value); t.value = 'b'; console.log(t.value, t.getAttribute('value'));
        """)
        assertEquals(listOf("http://www.w3.org/2000/svg svg DIV [object HTMLDivElement] [object SVGElement]", "false", "true true", "a", "b a"), o)
    }

    @Test fun selectOptionsAndEqualNode() {
        val o = run("<select id=s><option value=a>A</option><option value=b selected>B</option><option>C</option></select><div id=x><i a=1></i>t</div><div id=y><i a=1></i>t</div>", """
            var s = document.getElementById('s'), op = s.options;
            console.log(op.length, s.selectedIndex, s.value, op[2].value, op[1].selected, op[0].selected);
            s.value = 'C'; console.log(s.selectedIndex, op[2].selected); op[0].selected = true; console.log(s.value, s.selectedIndex); s.value = 'zz'; console.log(s.selectedIndex);
            s.multiple = true; console.log(s.hasAttribute('multiple'), s.multiple);
            var x = document.getElementById('x'), y = document.getElementById('y');
            y.removeAttribute('id'); x.removeAttribute('id');
            console.log(x.isEqualNode(y), x === y, x.isSameNode(x), x.isSameNode(y), x.isEqualNode(null)); y.firstChild.setAttribute('a', '2'); console.log(x.isEqualNode(y), x.isEqualNode(x.cloneNode(true)));
        """)
        assertEquals(listOf("3 1 b C true false", "2 true", "a 0", "-1", "true true", "true false true false false", "false true"), o)
    }
}
