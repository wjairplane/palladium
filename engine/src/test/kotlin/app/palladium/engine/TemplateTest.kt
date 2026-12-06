package app.palladium.engine

import kotlin.test.Test
import kotlin.test.assertEquals

/** `<template>` contents, DocumentFragment as a ParentNode, and `window.reportError`. */
class TemplateTest {
    private val body = "<template id=t><p class=x>hello <b>there</b></p><script>window.ran = 1</script><tr><td>cell</td></tr></template><div id=d></div>"

    @Test fun parserPutsTheContentsInTheFragment() {
        val o = PageRun.lines("""
            var t = document.getElementById('t');
            print([t.children.length, t.childNodes.length, t.content.childNodes.length, t.content.children.length, t.content.firstElementChild.localName].join(' '));
            print([document.querySelectorAll('p').length, document.querySelectorAll('td').length, typeof window.ran, t.content.querySelectorAll('p, td, script').length].join(' '));
            print(t.content.querySelector('p').textContent + '|' + t.content.querySelector('b').parentNode.className + '|' + (t.content instanceof DocumentFragment) + '|' + t.content.nodeType);
            print(t.innerHTML);
            print(typeof document.createElement('div').content + ' ' + (document.createElement('template').content.childNodes.length) + ' ' + (t.content === t.content));
        """, body)
        assertEquals("0 0 3 3 p", o[0])
        assertEquals("0 0 undefined 3", o[1])
        assertEquals("hello there|x|true|11", o[2])
        assertEquals("<p class=\"x\">hello <b>there</b></p><script>window.ran = 1</script><tr><td>cell</td></tr>", o[3])
        assertEquals("undefined 0 true", o[4])
    }

    @Test fun templateInHeadKeepsItsContent() {
        val p = PageRun.page("<!doctype html><html><head><template id=t><div id=in>x</div><p>y</p></template><title>T</title></head><body><b id=bb></b></body></html>")
        val doc = p.doc
        assertEquals(0, doc.getElementById("in")?.let { 1 } ?: 0, "the template's div is not in the page's tree")
        val t = doc.head!!.children.filterIsInstance<app.palladium.engine.dom.Element>().first { it.localName == "template" }
        assertEquals(2, t.templateContent!!.children.size)
        assertEquals(listOf("template", "title"), doc.head!!.children.filterIsInstance<app.palladium.engine.dom.Element>().map { it.localName })
        assertEquals("bb", doc.body!!.children.filterIsInstance<app.palladium.engine.dom.Element>().first().id)
    }

    @Test fun innerHtmlCloneAndAppend() {
        val o = PageRun.lines("""
            var t = document.createElement('template');
            t.innerHTML = '<i id=a>1</i><i id=b>2</i>';
            print(t.content.childNodes.length + ' ' + t.childNodes.length + ' ' + t.innerHTML);
            var copy = t.content.cloneNode(true); print(copy.childNodes.length + ' ' + (copy !== t.content) + ' ' + copy.querySelector('#b').textContent);
            var d = document.getElementById('d'); d.appendChild(t.content.cloneNode(true));
            print(d.innerHTML + ' ' + t.content.childNodes.length + ' ' + document.querySelectorAll('i').length);
            d.appendChild(t.content); print(d.childNodes.length + ' ' + t.content.childNodes.length);
            var t2 = t.cloneNode(true); t2.innerHTML = '<u>z</u>'; print(t2.innerHTML + '|' + t.innerHTML + '|');
            var t3 = document.getElementById('t').cloneNode(true); print(t3.content.querySelectorAll('p').length + ' ' + t3.content.querySelector('p').outerHTML);
            var s = document.getElementById('t').content.querySelector('script').cloneNode(true); d.appendChild(s); print(typeof window.ran);
        """, body)
        assertEquals("2 0 <i id=\"a\">1</i><i id=\"b\">2</i>", o[0])
        assertEquals("2 true 2", o[1])
        assertEquals("<i id=\"a\">1</i><i id=\"b\">2</i> 2 2", o[2])
        assertEquals("4 0", o[3])
        assertEquals("<u>z</u>||", o[4])
        assertEquals("1 <p class=\"x\">hello <b>there</b></p>", o[5])
        // a script copied out of the content runs when it is inserted (as in browsers: the parser never started it)
        assertEquals("number", o[6])
    }

    @Test fun fragmentsAreParentNodes() {
        val o = PageRun.lines("""
            var f = document.createDocumentFragment();
            f.append('t', document.createElement('a')); f.prepend(document.createElement('b'));
            print([f.childNodes.length, f.childElementCount, f.firstElementChild.localName, f.lastElementChild.localName, f.children.length, f.textContent].join(' '));
            f.firstElementChild.id = 'q'; print([f.getElementById('q').localName, f.querySelector('a').localName, f.querySelectorAll('*').length, f.getElementById('zz')].join(' '));
            var g = new DocumentFragment(); print(g.childNodes.length + ' ' + (g instanceof DocumentFragment) + ' ' + (g instanceof Node));
            document.getElementById('d').append(f); print(document.getElementById('d').children.length + ' ' + f.childNodes.length);
            var tx = document.createTextNode('x'); document.getElementById('d').appendChild(tx); tx.remove(); print(document.getElementById('d').lastChild.localName);
        """, body)
        assertEquals(listOf("3 2 b a 2 t", "b a 2 ", "0 true true", "2 0", "a"), o)
    }

    @Test fun reportErrorGoesToTheErrorHandlers() {
        val o = PageRun.lines("""
            var seen = [];
            window.addEventListener('error', function (e) { seen.push(e.message); });
            window.reportError(new Error('boom'));
            print(seen.length + ' ' + (seen[0] || '').indexOf('boom'));
            print(typeof window.reportError + ' ' + typeof reportError);
            var prev = window.reportError; window.reportError = function (e) { prev.apply(null, [e]); }; window.reportError(new Error('again')); print(seen.length);
            try { prev(); } catch (e) { print(e.name); }
        """, "")
        assertEquals(listOf("1 16", "function function", "2", "TypeError"), o)
    }

    @Test fun attributesAndInterfaceObjects() {
        val o = PageRun.lines("""
            var m = document.querySelector('meta[name=nyt_uri]');
            print([m instanceof HTMLMetaElement, m.content, document.body instanceof HTMLMetaElement, document.createElement('ul') instanceof HTMLUListElement].join(' '));
            var d = document.getElementById('d'), names = [];
            for (var a of d.attributes) names.push(a.name + '=' + a.value);
            print(names.join(',') + ' ' + d.attributes.length + ' ' + d.attributes.item(1).name + ' ' + d.attributes.getNamedItem('title').value + ' ' + d.attributes.getNamedItem('zz'));
            d.attributes[0].value = 'changed'; print(d.getAttribute('id'));
            print(Object.prototype.toString.call(d.attributes[0]) + ' ' + [...d.attributes].map(function (x) { return x.ownerElement === d; }).join());
        """, "<meta name=nyt_uri content=/x><div id=d title=t class=c></div>")
        assertEquals("true /x false true", o[0])
        assertEquals("id=d,title=t,class=c 3 title t null", o[1])
        assertEquals("changed", o[2])
        assertEquals("[object Attr] true,true,true", o[3])
    }

    @Test fun templateInnerHtmlKeepsRowsAndCells() {
        val o = PageRun.lines("""
            var t = document.createElement('template'); t.innerHTML = '<tr><td>a</td><th>b</th></tr><!>text';
            print(t.content.childNodes.length + ' ' + t.content.firstChild.localName + ' ' + t.content.firstChild.childNodes.length + ' ' + t.innerHTML);
            var tb = document.createElement('tbody'); tb.innerHTML = '<tr><td>x</td></tr>'; print(tb.firstChild.localName + ' ' + tb.querySelector('td').textContent);
            var d = document.createElement('div'); d.innerHTML = '<tr><td>x</td></tr>'; print(d.innerHTML);
        """, "")
        assertEquals("3 tr 2 <tr><td>a</td><th>b</th></tr><!---->text", o[0])
        assertEquals("tr x", o[1])
        assertEquals("x", o[2])
    }
}
