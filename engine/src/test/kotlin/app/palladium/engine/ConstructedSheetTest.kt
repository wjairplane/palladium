package app.palladium.engine

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `CSSStyleSheet` constructor and `adoptedStyleSheets` (CSSOM, "Constructing a CSSStyleSheet"; Web Components' adoptedStyleSheets as an observable array).
 * Expected values come from those specifications by hand.
 */
class ConstructedSheetTest {
    private fun run(script: String, body: String = "") = PageRun.lines(script, body)

    @Test fun sheetApi() {
        val o = run("""
            function t(f) { try { f(); return 'ok'; } catch (e) { return e.name; } }
            var s = new CSSStyleSheet();
            print([s instanceof CSSStyleSheet, s.cssRules.length, String(s.ownerNode), String(s.href), s.disabled, typeof CSSStyleSheet.prototype.replace, typeof CSSStyleSheet.prototype.replaceSync, 'adoptedStyleSheets' in Document.prototype, 'adoptedStyleSheets' in ShadowRoot.prototype].join(' '));
            s.replaceSync('a { color: red } b { color: blue }');
            print([s.cssRules.length, s.cssRules[0].cssText, s.cssRules[1].selectorText].join('|'));
            print(s.insertRule('i { color: green }', 1) + ' ' + s.cssRules.length + ' ' + s.cssRules[1].selectorText);
            s.deleteRule(0); print(s.cssRules.length + ' ' + s.cssRules[0].selectorText);
            print(t(function () { s.insertRule('p{}', 9); }) + ' ' + t(function () { s.deleteRule(9); }));
            var p = s.replace('u { color: black }'); print(p instanceof Promise);
            p.then(function (r) { print('replaced ' + (r === s) + ' ' + s.cssRules.length + ' ' + s.cssRules[0].selectorText); });
            print(t(function () { document.getElementById('st').sheet.replaceSync('a{}'); }) + ' ' + document.getElementById('st').sheet.cssRules.length);
            print(t(function () { CSSStyleSheet(); }));
            var m = new CSSStyleSheet({media: 'print', disabled: true}); print(m.media + ' ' + m.disabled);
        """, "<style id=st>p { margin: 0 } div { margin: 1px }</style>")
        assertEquals("true 0 null null false function function true true", o[0])
        assertEquals("2|a { color: red }|b", o[1])
        assertEquals("1 3 i", o[2])
        assertEquals("2 i", o[3])
        assertEquals("IndexSizeError IndexSizeError", o[4])
        assertEquals("true", o[5])
        assertEquals("NotAllowedError 2", o[6])
        assertEquals("TypeError", o[7])
        assertEquals("print true", o[8])
        assertEquals("replaced true 1 u", o[9])
    }

    @Test fun adoptedSheetsStyleTheShadowTree() {
        val o = run("""
            var h = document.getElementById('h'), sr = h.attachShadow({mode: 'open'});
            sr.innerHTML = '<p id=p>x</p><span id=s>y</span>';
            var p = sr.getElementById('p'), s = sr.getElementById('s'), lp = document.getElementById('lp');
            function c(e) { return getComputedStyle(e).color; }
            var sheet = new CSSStyleSheet(); sheet.replaceSync('p { color: rgb(1, 2, 3) } span { color: rgb(4, 5, 6) }');
            print(c(p) + ' ' + c(lp));
            sr.adoptedStyleSheets = [sheet];
            print(c(p) + ' ' + c(s) + ' ' + c(lp) + ' ' + sr.adoptedStyleSheets.length + ' ' + (sr.adoptedStyleSheets[0] === sheet));
            sheet.replaceSync('p { color: rgb(7, 7, 7) }');
            print(c(p) + ' ' + c(s));
            sheet.insertRule('p { color: rgb(8, 8, 8) }', 1);
            print(c(p));
            sr.adoptedStyleSheets = [];
            print(c(p) + ' ' + sr.adoptedStyleSheets.length);
        """, "<div id=h></div><p id=lp>lp</p>")
        assertEquals("rgb(0, 0, 0) rgb(0, 0, 0)", o[0])
        assertEquals("rgb(1, 2, 3) rgb(4, 5, 6) rgb(0, 0, 0) 1 true", o[1])
        assertEquals("rgb(7, 7, 7) rgb(0, 0, 0)", o[2])
        assertEquals("rgb(8, 8, 8)", o[3])
        assertEquals("rgb(0, 0, 0) 0", o[4])
    }

    @Test fun arrayMutationAsLitDoesIt() {
        val o = run("""
            var h = document.getElementById('h'), sr = h.attachShadow({mode: 'open'}); sr.innerHTML = '<p id=p>x</p>';
            var p = sr.getElementById('p');
            function c(e) { return getComputedStyle(e).color; }
            function mk(css) { var s = new CSSStyleSheet(); s.replaceSync(css); return s; }
            var a = mk('p { color: rgb(1, 1, 1) }'), b = mk('p { color: rgb(2, 2, 2) }'), arr = sr.adoptedStyleSheets;
            print(Array.isArray(arr) + ' ' + arr.length + ' ' + (arr === sr.adoptedStyleSheets));
            arr.push(a); print(c(p) + ' ' + sr.adoptedStyleSheets.length);
            sr.adoptedStyleSheets = [...sr.adoptedStyleSheets, b]; print(c(p) + ' ' + sr.adoptedStyleSheets.length);
            sr.adoptedStyleSheets.splice(1, 1); print(c(p));
            sr.adoptedStyleSheets.unshift(b); print(c(p) + ' ' + sr.adoptedStyleSheets.length);
            sr.adoptedStyleSheets.pop(); print(c(p));
            sr.adoptedStyleSheets.shift(); print(c(p));
            function t(f) { try { f(); return 'ok'; } catch (e) { return e.name; } }
            print(t(function () { sr.adoptedStyleSheets = [{}]; }) + ' ' + t(function () { sr.adoptedStyleSheets.push('x'); }) + ' ' + sr.adoptedStyleSheets.length);
            // the same sheet in two roots, and in the document
            var h2 = document.getElementById('h2'), s2 = h2.attachShadow({mode: 'open'}); s2.innerHTML = '<p id=p2>y</p>';
            var shared = mk('p { color: rgb(9, 9, 9) }'); sr.adoptedStyleSheets = [shared]; s2.adoptedStyleSheets = [shared];
            document.adoptedStyleSheets = [mk('#lp { color: rgb(5, 5, 5) } #p { color: rgb(6, 6, 6) }')];
            print(c(p) + ' ' + c(s2.getElementById('p2')) + ' ' + c(document.getElementById('lp')));
            shared.replaceSync('p { color: rgb(3, 3, 3) }'); print(c(p) + ' ' + c(s2.getElementById('p2')));
        """, "<div id=h></div><div id=h2></div><p id=lp>lp</p>")
        assertEquals("true 0 true", o[0])
        assertEquals("rgb(1, 1, 1) 1", o[1])
        assertEquals("rgb(2, 2, 2) 2", o[2])
        assertEquals("rgb(1, 1, 1)", o[3])
        assertEquals("rgb(1, 1, 1) 2", o[4])      // [b, a]: a comes later and wins
        assertEquals("rgb(2, 2, 2)", o[5])         // [b]
        assertEquals("rgb(0, 0, 0)", o[6])
        assertEquals("TypeError TypeError 0", o[7])
        // the document's #p rule does not reach into the shadow tree; the shared sheet applies to both roots; the document sheet to the document
        assertEquals("rgb(9, 9, 9) rgb(9, 9, 9) rgb(5, 5, 5)", o[8])
        assertEquals("rgb(3, 3, 3) rgb(3, 3, 3)", o[9])
    }
}
