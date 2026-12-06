package app.palladium.engine

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Shadow DOM: trees, `attachShadow`, `getRootNode`, declarative shadow DOM, slots. Node has no DOM, so the expected values below come from the DOM
 * Standard ("shadow trees", "assign slottables", "find flattened slottables") and the HTML Standard ("attachShadow" element list), worked out by hand,
 * not recorded from this engine.
 */
class ShadowDomTest {
    private fun run(script: String, body: String = "") = PageRun.lines(script, body)

    @Test fun attachShadowOpenAndClosed() {
        val o = run("""
            var a = document.getElementById('a'), b = document.getElementById('b');
            var sa = a.attachShadow({mode: 'open'}), sb = b.attachShadow({mode: 'closed'});
            print([a.shadowRoot === sa, String(b.shadowRoot), sa.mode, sb.mode, sa.host === a, sb.host === b].join(' '));
            print([sa.nodeType, sa.nodeName, sa instanceof ShadowRoot, sa instanceof DocumentFragment, sa instanceof Node, Object.prototype.toString.call(sa)].join(' '));
            print([sa.delegatesFocus, a.attachShadow === b.attachShadow, typeof ShadowRoot, sa.slotAssignment].join(' '));
            var sc = document.createElement('div').attachShadow({mode: 'open', delegatesFocus: true}); print(sc.delegatesFocus);
        """, "<div id=a></div><div id=b></div>")
        assertEquals("true null open closed true true", o[0])
        assertEquals("11 #document-fragment true true true [object ShadowRoot]", o[1])
        assertEquals("false true function named", o[2])
        assertEquals("true", o[3])
    }

    @Test fun attachShadowErrors() {
        val o = run("""
            function t(f) { try { f(); return 'ok'; } catch (e) { return e.name; } }
            print(t(function () { document.createElement('a').attachShadow({mode: 'open'}); }));
            print(t(function () { document.createElement('input').attachShadow({mode: 'open'}); }));
            print(t(function () { document.createElement('x-foo').attachShadow({mode: 'open'}); }));
            print(t(function () { document.createElement('foo').attachShadow({mode: 'open'}); }));
            print(t(function () { var d = document.createElement('div'); d.attachShadow({mode: 'open'}); d.attachShadow({mode: 'open'}); }));
            print(t(function () { document.createElement('div').attachShadow({mode: 'weird'}); }));
            print(t(function () { document.createElement('div').attachShadow({}); }));
            print(t(function () { document.createElement('div').attachShadow(); }));
            var ok = []; ['article','aside','blockquote','body','div','footer','h1','h6','header','main','nav','p','section','span'].forEach(function (n) { ok.push(t(function () { document.createElement(n).attachShadow({mode:'open'}); })); });
            print(ok.join(','));
            print(t(function () { document.createElementNS('http://www.w3.org/2000/svg', 'g').attachShadow({mode: 'open'}); }));
        """)
        assertEquals(listOf("NotSupportedError", "NotSupportedError", "ok", "NotSupportedError", "NotSupportedError", "TypeError", "TypeError", "TypeError",
            "ok,ok,ok,ok,ok,ok,ok,ok,ok,ok,ok,ok,ok,ok", "NotSupportedError"), o)
    }

    @Test fun documentQueriesDoNotSeeShadowTrees() {
        val o = run("""
            var h = document.getElementById('h'), s = h.attachShadow({mode: 'open'});
            s.innerHTML = '<p id=in class=c>in</p><b>bold</b>';
            print([String(document.getElementById('in')), String(document.querySelector('p')), document.querySelectorAll('.c').length, document.getElementsByTagName('p').length, document.getElementsByClassName('c').length, document.getElementsByTagName('b').length].join(' '));
            print([s.getElementById('in').id, s.querySelector('p').tagName, s.querySelectorAll('p, b').length, s.children.length, s.childNodes.length, s.firstElementChild.id, s.lastElementChild.tagName].join(' '));
            print([h.children.length, h.childNodes.length, h.innerHTML, String(h.querySelector('p')), h.getElementsByTagName('p').length].join('|'));
            print(s.innerHTML + '|' + s.textContent);
            print(document.querySelectorAll('*').length + ' ' + document.body.querySelectorAll('*').length);
            s.innerHTML = '<i>x</i>'; print(s.innerHTML + ' ' + s.children.length + ' ' + String(s.querySelector('p')));
            print(document.getElementById('light').textContent);
        """, "<div id=h><span id=light>light</span></div>")
        assertEquals("null null 0 0 0 0", o[0])
        assertEquals("in P 2 2 2 in B", o[1])
        assertEquals("1|1|<span id=\"light\">light</span>|null|0", o[2])
        assertEquals("<p id=\"in\" class=\"c\">in</p><b>bold</b>|inbold", o[3])
        // html, head, body, div#h, span (script elements too: the test script is in the body)
        assertEquals(o[4].split(' ')[0].toInt() - 3, o[4].split(' ')[1].toInt(), "the document has html, head and body more than body.querySelectorAll")
        assertEquals("<i>x</i> 1 null", o[5])
        assertEquals("light", o[6])
    }

    @Test fun connectedAndRoots() {
        val o = run("""
            var h = document.createElement('div'), s = h.attachShadow({mode: 'open'});
            var c = document.createElement('p'); s.appendChild(c);
            print([c.isConnected, s.isConnected, h.isConnected, c.parentNode === s, String(c.parentElement), c.getRootNode() === s, c.getRootNode({composed: true}) === h, c.ownerDocument === document].join(' '));
            document.body.appendChild(h);
            print([c.isConnected, s.isConnected, c.getRootNode() === s, c.getRootNode({composed: true}) === document, s.getRootNode() === s, s.getRootNode({composed: true}) === document, h.getRootNode() === document].join(' '));
            print([h.contains(c), s.contains(c), document.contains(c), document.body.contains(h), c.parentNode.nodeType].join(' '));
            h.remove();
            print([c.isConnected, s.isConnected, c.getRootNode({composed: true}) === h].join(' '));
            var nested = document.createElement('div'); s.appendChild(nested); var s2 = nested.attachShadow({mode: 'open'}); var d2 = document.createElement('i'); s2.appendChild(d2);
            print([d2.getRootNode() === s2, d2.getRootNode({composed: true}) === h, s2.host === nested, d2.isConnected].join(' '));
            document.body.appendChild(h); print(d2.isConnected + ' ' + (d2.getRootNode({composed: true}) === document));
        """)
        assertEquals("false false false true null true true true", o[0])
        assertEquals("true true true true true true true", o[1])
        assertEquals("false true false true 11", o[2])
        assertEquals("false false true", o[3])
        assertEquals("true true true false", o[4])
        assertEquals("true true", o[5])
    }

    @Test fun declarativeShadowDom() {
        val o = run("""
            var h = document.getElementById('h'), c = document.getElementById('c'), w = document.getElementById('w');
            print([h.shadowRoot !== null, h.shadowRoot.mode, h.shadowRoot.delegatesFocus, h.shadowRoot.children.length, h.shadowRoot.querySelector('p').textContent, h.children.length, String(h.querySelector('template'))].join(' '));
            print([String(c.shadowRoot), w.shadowRoot === null, document.getElementById('in') === null, document.querySelectorAll('template').length].join(' '));
            print(h.shadowRoot.querySelector('slot').assignedNodes().map(function (n) { return n.id || n.nodeName; }).join(','));
            // innerHTML never makes a shadow root (the DOM Standard: only setHTMLUnsafe / parseHTMLUnsafe do)
            var d = document.createElement('div'); d.innerHTML = '<div id=x><template shadowrootmode=open><i>no</i></template></div>';
            print([String(d.firstChild.shadowRoot), d.firstChild.children.length, d.firstChild.firstChild.content.children.length].join(' '));
            print(h.getRootNode() === document && h.shadowRoot.querySelector('p').getRootNode() === h.shadowRoot);
        """, """<div id=h><template shadowrootmode=open shadowrootdelegatesfocus><p id=in>shadow</p><slot></slot></template><span id=s1>light</span></div>
            <div id=c><template shadowrootmode=closed><b>closed</b></template></div>
            <a id=w><template shadowrootmode=open><i>no host</i></template></a>""")
        assertEquals("true open true 2 shadow 1 null", o[0])
        assertEquals("null true true 1", o[1])
        assertEquals("s1", o[2])
        assertEquals("null 1 1", o[3])
        assertEquals("true", o[4])
    }

    // ---- slots

    private val comp = """
        var host = document.getElementById('host');
        var sr = host.attachShadow({mode: 'open'});
        sr.innerHTML = '<header><slot name=title id=st>default title</slot></header><main><slot id=sd><em>fallback</em></slot></main><slot name=none id=sn></slot>';
        function names(l) { return l.map(function (n) { return n.nodeType === 3 ? '"' + n.data.trim() + '"' : n.id || n.localName; }).join(','); }
        var st = sr.getElementById('st'), sd = sr.getElementById('sd'), sn = sr.getElementById('sn');
    """

    @Test fun slotAssignment() {
        val o = run(comp + """
            print('title:' + names(Array.from(st.assignedNodes())) + ' default:' + names(Array.from(sd.assignedNodes())) + ' none:' + names(Array.from(sn.assignedNodes())));
            print(names(Array.from(sd.assignedElements())) + ' ' + sd.assignedElements().length);
            var t = document.getElementById('t'), p = document.getElementById('p'), u = document.getElementById('u');
            print([t.assignedSlot === st, p.assignedSlot === sd, u.assignedSlot === sd, String(host.assignedSlot), String(sr.getElementById('st').assignedSlot), host.childNodes[2].assignedSlot === sd].join(' '));
            print([t.slot, p.slot === '', typeof document.createElement('div').slot, st.name, sd.name, sn.name].join('|'));
        """, "<div id=host><h2 slot=title id=t>T</h2><p id=p>one</p>text<span id=u>two</span></div>")
        assertEquals("title:t default:p,\"text\",u none:", o[0])
        assertEquals("p,u 2", o[1])
        assertEquals("true true true null null true", o[2])
        assertEquals("title|true|string|title||none", o[3])
    }

    @Test fun flattenedSlottables() {
        val o = run(comp + """
            // nothing assigned: the fallback content is what "flatten" gives, as nodes
            var h2 = document.createElement('div'), s2 = h2.attachShadow({mode: 'open'});
            s2.innerHTML = '<slot id=a><b id=fb1>x</b><slot id=inner><u id=fb2>y</u></slot></slot>';
            var a = s2.getElementById('a'), inner = s2.getElementById('inner');
            print(a.assignedNodes().length + ' ' + names(Array.from(a.assignedNodes({flatten: true}))));
            // a slot assigned to another shadow tree's slot is replaced by what that one holds
            var outer = document.createElement('div'), so = outer.attachShadow({mode: 'open'});
            so.innerHTML = '<slot id=os></slot>';
            var mid = document.createElement('div'); outer.appendChild(mid); var sm = mid.attachShadow({mode: 'open'});
            sm.innerHTML = '<slot id=ms slot=none></slot>';
            var leaf = document.createElement('i'); leaf.id = 'leaf'; mid.appendChild(leaf);
            var ms = sm.getElementById('ms');
            print(names(Array.from(ms.assignedNodes())) + ' ' + names(Array.from(ms.assignedNodes({flatten: true}))));
            print(sd.assignedNodes({flatten: true}).length + ' ' + names(Array.from(sd.assignedNodes({flatten: true}))));
        """, "<div id=host></div>")
        assertEquals("0 fb1,fb2", o[0])
        assertEquals("leaf leaf", o[1])
        assertEquals("1 em", o[2])
    }

    @Test fun slotAttributeChangesAssignment() {
        val o = run(comp + """
            var p = document.getElementById('p');
            print(names(Array.from(sd.assignedNodes())) + ' ' + names(Array.from(st.assignedNodes())));
            p.setAttribute('slot', 'title');
            print(names(Array.from(sd.assignedNodes())) + ' ' + names(Array.from(st.assignedNodes())) + ' ' + (p.assignedSlot === st));
            p.slot = 'missing';
            print(names(Array.from(sd.assignedNodes())) + ' ' + names(Array.from(st.assignedNodes())) + ' ' + String(p.assignedSlot));
            p.removeAttribute('slot'); st.setAttribute('name', 'renamed');
            print(names(Array.from(sd.assignedNodes())) + ' ' + names(Array.from(st.assignedNodes())));
            // two slots with one name: the first in tree order takes the nodes
            var dup = document.createElement('slot'); dup.id = 'dup'; dup.name = 'renamed'; sr.insertBefore(dup, sr.firstChild);
            var q = document.createElement('q'); q.id = 'q'; q.slot = 'renamed'; host.appendChild(q);
            print(names(Array.from(dup.assignedNodes())) + ' ' + names(Array.from(st.assignedNodes())));
            host.removeChild(q); print(dup.assignedNodes().length);
        """, "<div id=host><p id=p>one</p></div>")
        assertEquals("p ", o[0])
        assertEquals(" p true", o[1])
        assertEquals("  null", o[2])
        assertEquals("p ", o[3])
        assertEquals("q ", o[4])
        assertEquals("0", o[5])
    }

    @Test fun slotchangeEvents() {
        val o = run(comp + """
            var log = [];
            sr.addEventListener('slotchange', function (e) { log.push('root:' + e.target.id + ':' + e.bubbles); });
            host.addEventListener('slotchange', function (e) { log.push('host!'); });
            document.addEventListener('slotchange', function (e) { log.push('doc!'); });
            var p = document.createElement('p'); p.id = 'p'; host.appendChild(p);
            log.push('sync');
            Promise.resolve().then(function () {
                log.push('after:' + sd.assignedNodes().length);
                var t = document.createElement('b'); t.slot = 'title'; host.appendChild(t); p.remove();
                Promise.resolve().then(function () { Promise.resolve().then(function () { print(log.join(' ')); }); });
            });
        """, "<div id=host></div>")
        // slotchange is queued like a mutation observer microtask: after the change, before later promise jobs run past it; the slot's own event stops at the shadow root (not composed)
        assertEquals("sync root:sd:true after:1 root:st:true root:sd:true", o[0])
    }

    @Test fun slotchangeForInitialAssignment() {
        val o = run("""
            var host = document.getElementById('host'), log = [];
            var sr = host.attachShadow({mode: 'open'});
            sr.addEventListener('slotchange', function (e) { log.push(e.target.id); });
            sr.innerHTML = '<slot id=one></slot><slot id=two name=x></slot>';
            Promise.resolve().then(function () { Promise.resolve().then(function () { print(log.join(',')); }); });
        """, "<div id=host><i>a</i></div>")
        // the default slot gets its content when it is inserted; the empty named one has nothing to announce
        assertEquals("one", o[0])
    }
}
