package app.palladium.engine

import kotlin.test.Test
import kotlin.test.assertEquals

/** `customElements`, classes extending HTMLElement, the three reactions, upgrades and `:defined`. */
class CustomElementsTest {
    private fun run(script: String, body: String = "") = PageRun.lines(script, body)

    @Test fun defineGetNameAndWhenDefined() {
        val o = run("""
            class A extends HTMLElement {}
            print(customElements.get('x-a') + ' ' + customElements.getName(A));
            customElements.define('x-a', A);
            print((customElements.get('x-a') === A) + ' ' + customElements.getName(A) + ' ' + customElements.getName(class extends HTMLElement {}) + ' ' + Object.prototype.toString.call(customElements));
            var order = [];
            customElements.whenDefined('x-b').then(function (c) { order.push('b:' + (c === B)); });
            var same = customElements.whenDefined('x-b') === customElements.whenDefined('x-b');
            class B extends HTMLElement {}
            order.push('before'); customElements.define('x-b', B);
            customElements.whenDefined('x-a').then(function (c) { order.push('a:' + (c === A)); });
            Promise.resolve().then(function () { Promise.resolve().then(function () { print(order.join(',') + ' ' + same); }); });
        """)
        assertEquals("undefined null", o[0])
        assertEquals("true x-a null [object CustomElementRegistry]", o[1])
        assertEquals("before,b:true,a:true true", o[2])
        assertEquals(3, o.size)
    }

    @Test fun defineValidation() {
        val o = run("""
            function t(f) { try { f(); return 'ok'; } catch (e) { return e.name; } }
            class C extends HTMLElement {}
            print([t(function () { customElements.define('nodash', class extends HTMLElement {}); }),
              t(function () { customElements.define('X-Upper', class extends HTMLElement {}); }),
              t(function () { customElements.define('font-face', class extends HTMLElement {}); }),
              t(function () { customElements.define('x-ok', 5); }),
              t(function () { customElements.define('x-ok', C); }),
              t(function () { customElements.define('x-ok', class extends HTMLElement {}); }),
              t(function () { customElements.define('x-two', C); }),
              t(function () { customElements.define('x-ext', class extends HTMLElement {}, { extends: 'button' }); }),
              t(function () { customElements.define('x-bad', class extends HTMLElement { }); customElements.define('x-bad2', Object.assign(function () {}, { })); }),
              t(function () { new HTMLElement(); }),
              t(function () { class D extends HTMLElement {} new D(); }),
              t(function () { Element(); })].join(' '));
            customElements.whenDefined('bad').catch(function (e) { print('rejected ' + e.name); });
        """)
        // 'x-ok' twice (new class) and one constructor twice are NotSupportedError; a class with no callbacks is fine
        assertEquals("SyntaxError SyntaxError SyntaxError TypeError ok NotSupportedError NotSupportedError NotSupportedError ok TypeError TypeError TypeError", o[0])
        assertEquals("rejected SyntaxError", o[1])
    }

    @Test fun constructionByNewAndCreateElement() {
        val o = run("""
            var log = [];
            class P extends HTMLElement {
              constructor() { super(); log.push('ctor ' + this.localName + ' ' + (this instanceof P) + ' ' + this.isConnected); }
              hello() { return 'hi ' + this.tagName; }
              get answer() { return 42; }
            }
            customElements.define('x-p', P);
            var a = new P(); a.setAttribute('made', 'yes');
            print(a.hello() + ' ' + a.answer + ' ' + a.getAttribute('made') + ' ' + a.parentNode + ' ' + (a instanceof HTMLElement) + ' ' + (a instanceof Node) + ' ' + (Object.getPrototypeOf(a) === P.prototype));
            var b = document.createElement('x-p'); print(b.hello() + ' ' + (b instanceof P) + ' ' + (b.constructor === P));
            var c = document.createElement('X-P'); print((c instanceof P) + ' ' + c.localName);
            var d = document.createElementNS('http://www.w3.org/1999/xhtml', 'x-p'); print(d instanceof P);
            var plain = document.createElement('x-unknown'); print((plain instanceof P) + ' ' + plain.localName + ' ' + (plain instanceof HTMLElement));
            print(log.join('|'));
            // a constructor that adds an attribute cannot be used by createElement (the DOM Standard's check), but `new` is fine
            class Q extends HTMLElement { constructor() { super(); this.setAttribute('role', 'x'); } }
            customElements.define('x-q', Q);
            print(new Q().getAttribute('role'));
            try { document.createElement('x-q'); print('no error'); } catch (e) { print(e.name); }
        """)
        assertEquals("hi X-P 42 yes null true true true", o[0])
        assertEquals("hi X-P true true", o[1])
        assertEquals("true x-p", o[2])
        assertEquals("true", o[3])
        assertEquals("false x-unknown true", o[4])
        assertEquals("ctor x-p true false|ctor x-p true false|ctor x-p true false|ctor x-p true false", o[5])
        assertEquals("x", o[6])
        assertEquals("NotSupportedError", o[7])
    }

    @Test fun existingElementsAreUpgradedWhenDefined() {
        val o = run("""
            var log = [];
            var one = document.getElementById('one'), two = document.getElementById('two');
            one.expando = 'kept';
            print(one.constructor === HTMLElement ? 'plain' : 'other');
            class U extends HTMLElement {
              static get observedAttributes() { return ['title', 'data-n']; }
              constructor() { super(); log.push('ctor ' + this.id + ' conn=' + this.isConnected + ' kids=' + this.childNodes.length + ' attr=' + this.getAttribute('data-n')); }
              connectedCallback() { log.push('connected ' + this.id); }
              attributeChangedCallback(n, o, v, ns) { log.push('attr ' + this.id + ' ' + n + ' ' + o + '>' + v + ' ' + ns); }
            }
            customElements.define('x-u', U);
            print(log.join('|'));
            print((one instanceof U) + ' ' + (document.getElementById('one') === one) + ' ' + one.expando + ' ' + (two instanceof U) + ' ' + (document.getElementById('three') instanceof U));
            log.length = 0; one.setAttribute('title', 't1'); one.setAttribute('title', 't2'); one.setAttribute('data-other', 'x'); one.removeAttribute('title'); one.removeAttribute('title');
            print(log.join('|'));
        """, "<x-u id=one data-n=5></x-u><div><x-u id=two title=hello><b>child</b></x-u></div><span id=three></span>")
        assertEquals("plain", o[0])
        assertEquals("ctor one conn=true kids=0 attr=5|attr one data-n null>5 null|connected one|ctor two conn=true kids=1 attr=null|attr two title null>hello null|connected two", o[1])
        assertEquals("true true kept true false", o[2])
        assertEquals("attr one title null>t1 null|attr one title t1>t2 null|attr one title t2>null null", o[3])
    }

    @Test fun connectedAndDisconnectedCallbacks() {
        val o = run("""
            var log = [];
            class L extends HTMLElement {
              connectedCallback() { log.push('+' + this.id + (this.parentNode ? '@' + this.parentNode.id : '')); }
              disconnectedCallback() { log.push('-' + this.id + (this.parentNode ? '@' + this.parentNode.id : '')); }
            }
            customElements.define('x-l', L);
            function show() { var s = log.join(' '); log.length = 0; return s; }
            var host = document.getElementById('host');
            var e1 = document.createElement('x-l'); e1.id = 'e1';
            print(show() === '');
            host.appendChild(e1); host.removeChild(e1); host.insertBefore(e1, null); print(show());
            var wrap = document.createElement('div'); wrap.id = 'wrap'; wrap.innerHTML = '<x-l id=n1></x-l><p id=p><x-l id=n2></x-l></p>';
            print(show() === '');
            host.appendChild(wrap); print(show());
            wrap.remove(); print(show());
            host.innerHTML = '<x-l id=m1></x-l><x-l id=m2></x-l>'; print(show());
            host.textContent = ''; print(show());
            var f = document.createDocumentFragment(); f.appendChild(document.createElement('x-l')).id = 'f1'; host.appendChild(f); print(show());
            host.appendChild(document.getElementById('f1')); print(show());
            document.getElementById('f1').after(document.createElement('x-l')); print(show());
            host.insertAdjacentHTML('beforeend', '<x-l id=ia></x-l>'); print(show());
            document.getElementById('ia').outerHTML = '<x-l id=oh></x-l>'; print(show());
        """, "<div id=host></div>")
        assertEquals(listOf("true", "+e1@host -e1 +e1@host", "true", "+n1@wrap +n2@p", "-n1@wrap -n2@p", "-e1 +m1@host +m2@host", "-m1 -m2", "+f1@host", "-f1 +f1@host", "+@host", "+ia@host", "-ia +oh@host"), o)
    }

    @Test fun definedPseudoClass() {
        val o = run("""
            var d = document.getElementById('d'), c = document.getElementById('c');
            print([d.matches(':defined'), c.matches(':defined'), c.matches(':not(:defined)'), document.querySelectorAll('x-d:not(:defined)').length].join(' '));
            customElements.define('x-d', class extends HTMLElement {});
            print([c.matches(':defined'), document.querySelectorAll(':not(:defined)').length, document.createElement('x-never').matches(':defined'), document.createElement('x-d').matches(':defined')].join(' '));
        """, "<div id=d></div><x-d id=c></x-d>")
        assertEquals("true false true 1", o[0])
        assertEquals("true 0 false true", o[1])
    }

    @Test fun parserCreatedElementsErrorsAndNestedReactions() {
        val o = run("""
            var log = [];
            class Bad extends HTMLElement { constructor() { super(); throw new Error('ctor failed'); } connectedCallback() { log.push('never'); } }
            class Cb extends HTMLElement { connectedCallback() { throw new Error('cb failed'); } }
            window.addEventListener('error', function (e) { log.push('error: ' + e.message.replace('Uncaught ', '')); });
            customElements.define('x-bad', Bad); customElements.define('x-cb', Cb);
            print(log.join('|'));
            print((document.getElementById('b') instanceof Bad) + ' ' + document.getElementById('b').matches(':defined'));
            var el = document.createElement('x-bad'); print(el.localName + ' ' + (el instanceof Bad) + ' ' + log.length);
            document.body.appendChild(document.createElement('x-cb')); print(log.length);
            class Nest extends HTMLElement {
              connectedCallback() { var k = document.createElement('x-kid'); this.appendChild(k); log.push('nest sees kid upgraded=' + (k instanceof Kid) + ' conn=' + k.isConnected); }
            }
            class Kid extends HTMLElement { connectedCallback() { log.push('kid connected'); } }
            customElements.define('x-kid', Kid); customElements.define('x-nest', Nest);
            document.body.appendChild(document.createElement('x-nest'));
            print(log.slice(3).join('|'));
        """, "<x-bad id=b></x-bad>")
        // a constructor or callback that throws is reported like an uncaught error; the page keeps going
        assertEquals("error: Error: ctor failed", o[0])
        // the failed upgrade leaves the prototype the constructor set (as browsers do), but the element is not :defined
        assertEquals("true false", o[1])
        assertEquals("x-bad false 2", o[2])
        assertEquals("3", o[3])
        // the nested appendChild's reactions run at once, inside the outer callback
        assertEquals("kid connected|nest sees kid upgraded=true conn=true", o[4])
    }

    @Test fun cloneAndImportUpgrade() {
        val o = run("""
            class K extends HTMLElement { constructor() { super(); this.tag = 'built'; } }
            var original = document.getElementById('o');
            customElements.define('x-k', K);
            var c = original.cloneNode(true); print((c instanceof K) + ' ' + c.tag + ' ' + c.isConnected);
            var i = document.importNode(original, true); print((i instanceof K) + ' ' + i.tag + ' ' + (i !== original));
            var t = document.createElement('template'); t.innerHTML = '<x-k></x-k>'; var inside = t.content.firstChild; print(inside instanceof K);
            document.body.appendChild(t.content); print(document.body.lastChild instanceof K);
            var other = document.implementation.createHTMLDocument('x'); var e2 = other.createElement('x-k'); print(e2 instanceof K);
            customElements.upgrade(inside); print(inside instanceof K);
            var adopted = document.adoptNode(original); print(adopted === original);
        """, "<x-k id=o></x-k>")
        // customElements.upgrade works on a detached tree too; another document has no registry
        assertEquals(listOf("true built false", "true built true", "false", "true", "false", "true", "true"), o)
    }
}
