package app.palladium.engine

import kotlin.test.Test
import kotlin.test.assertEquals

/** compareDocumentPosition, XMLSerializer and DOMParser (Google's HTML templates use all three families of API). */
class SerializationTest {
    @Test fun compareDocumentPositionIsTheDomStandardMask() {
        val o = PageRun.lines("""
            var d = document.getElementById('d'), a = document.getElementById('a'), b = document.getElementById('b'), c = document.getElementById('c');
            var lone = document.createElement('p'), lone2 = document.createElement('p');
            print([d.compareDocumentPosition(d), d.compareDocumentPosition(a), a.compareDocumentPosition(d), a.compareDocumentPosition(b), b.compareDocumentPosition(a), a.compareDocumentPosition(c), c.compareDocumentPosition(a)].join(' '));
            var r = lone.compareDocumentPosition(a), r2 = a.compareDocumentPosition(lone), r3 = lone.compareDocumentPosition(lone2), r4 = lone2.compareDocumentPosition(lone);
            print([r & 1, r & 32, (r & 6) != 0, r2 & 1, ((r2 & 6) != 0) && (r2 & 6) != (r & 6), (r3 & 1) + ' ' + (r3 & 32), (r3 & 6) != (r4 & 6)].join(' '));
            print([document.compareDocumentPosition(a), a.compareDocumentPosition(document), a.firstChild.compareDocumentPosition(a), (Node.DOCUMENT_POSITION_CONTAINED_BY | Node.DOCUMENT_POSITION_FOLLOWING)].join(' '));
            try { d.compareDocumentPosition(null) } catch (e) { print(e.name) }
        """, "<div id=d><p id=a>x</p><p id=b></p></div><span id=c></span>")
        assertEquals("0 20 10 4 2 4 2", o[0])   // d~d, a inside d, d contains a, b follows a, a precedes b, c follows a, a precedes c
        assertEquals("1 32 true 1 true 1 32 true", o[1])
        assertEquals("20 10 10 20", o[2])
        assertEquals("TypeError", o[3])
    }

    @Test fun xmlSerializerWritesNamespacesVoidsAndEscapes() {
        val o = PageRun.lines("""
            var s = new XMLSerializer();
            var d = document.implementation.createHTMLDocument('');
            var el = d.createElement('div'); el.setAttribute('class', 'a"b'); el.innerHTML = 'x &amp; <b>y</b> &lt;z&gt;<br><img src=q><i></i>';
            print(s.serializeToString(el));
            var svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg'); svg.appendChild(document.createElementNS('http://www.w3.org/2000/svg', 'path'));
            print(s.serializeToString(svg));
            var h = document.createElement('p'); h.appendChild(svg);
            print(s.serializeToString(h));
            print(s.serializeToString(document.createTextNode('a<b')) + '|' + s.serializeToString(document.createComment('c')));
            try { s.serializeToString({}) } catch (e) { print(e.name) }
            try { XMLSerializer() } catch (e) { print(e.name) }
            print(Object.prototype.toString.call(s));
        """, "")
        assertEquals("<div xmlns=\"http://www.w3.org/1999/xhtml\" class=\"a&quot;b\">x &amp; <b>y</b> &lt;z&gt;<br /><img src=\"q\" /><i></i></div>", o[0])
        assertEquals("<svg xmlns=\"http://www.w3.org/2000/svg\"><path/></svg>", o[1])
        assertEquals("<p xmlns=\"http://www.w3.org/1999/xhtml\"><svg xmlns=\"http://www.w3.org/2000/svg\"><path/></svg></p>", o[2])
        assertEquals("a&lt;b|<!--c-->", o[3])
        assertEquals("TypeError", o[4]); assertEquals("TypeError", o[5]); assertEquals("[object XMLSerializer]", o[6])
    }

    @Test fun domParserMakesAnInertDocument() {
        val o = PageRun.lines("""
            var p = new DOMParser();
            var d = p.parseFromString('<!doctype html><title>T</title><body><p id=x>hi</p><script>window.ran = 1<\/script><noscript><b>ns</b></noscript>', 'text/html');
            print([d.title, d.getElementById('x').textContent, typeof window.ran, d.querySelectorAll('noscript b').length, d.body.children.length, d === document].join(' '));
            try { p.parseFromString('x', 'text/plain') } catch (e) { print(e.name) }
            try { p.parseFromString('x') } catch (e) { print(e.name) }
        """, "")
        assertEquals("T hi undefined 1 3 false", o[0])
        assertEquals("TypeError", o[1]); assertEquals("TypeError", o[2])
    }
}
