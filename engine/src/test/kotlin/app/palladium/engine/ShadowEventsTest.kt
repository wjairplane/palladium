package app.palladium.engine

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Events across shadow boundaries (DOM Standard 2.9 "Dispatching events", 2.10 "Firing events", "composedPath"): retargeting, `composed`, phases at a host,
 * `composedPath()` with open and closed roots. Expected values worked out from the standard's algorithm by hand.
 */
class ShadowEventsTest {
    private val setup = """
        var h = document.getElementById('h'), sr = h.attachShadow({mode: 'open'});
        sr.innerHTML = '<div id=d><button id=b>go</button><slot></slot></div>';
        var d = sr.getElementById('d'), b = sr.getElementById('b'), slot = sr.querySelector('slot'), light = document.getElementById('light');
        var log = [];
        function id(n) { return n === null ? 'null' : n === document ? 'document' : n === window ? 'window' : n === sr ? 'root' : n.id || n.nodeName; }
        function on(node, name, type, cap) { node.addEventListener(type || 'x', function (e) { log.push(name + '(' + id(e.target) + ',' + e.eventPhase + ')'); }, !!cap); }
    """
    private fun run(script: String) = PageRun.lines(setup + script, "<div id=h><span id=light>l</span></div>")

    @Test fun nonComposedEventStopsAtTheShadowRoot() {
        val o = run("""
            on(b, 'b'); on(d, 'd'); on(sr, 'root'); on(h, 'host'); on(document.body, 'body'); on(document, 'doc'); on(window, 'win');
            var ne = new Event('x', {bubbles: true});
            b.dispatchEvent(ne);
            print(log.join(' '));
            print(new Event('y').composed + ' ' + new Event('y', {composed: true}).composed + ' ' + id(ne.target));
        """)
        assertEquals("b(b,2) d(b,3) root(b,3)", o[0])
        // a target left inside a shadow tree is hidden again after the dispatch
        assertEquals("false true null", o[1])
    }

    @Test fun composedEventIsRetargetedForOutsideListeners() {
        val o = run("""
            on(b, 'b'); on(d, 'd'); on(sr, 'root'); on(h, 'host'); on(document.body, 'body'); on(document, 'doc'); on(window, 'win');
            var e = new Event('x', {bubbles: true, composed: true});
            b.dispatchEvent(e);
            print(log.join(' '));
            print(id(e.target) + ' ' + e.eventPhase + ' ' + id(e.currentTarget));
        """)
        // inside the tree the target is the button; the host is "at target" (phase 2) with itself as the target; outside, the host stands for it (phase 3).
        // After the dispatch the event keeps the last target a listener saw (the host); "clear targets" only hides a target still inside a shadow tree.
        assertEquals("b(b,2) d(b,3) root(b,3) host(h,2) body(h,3) doc(h,3) win(h,3)", o[0])
        assertEquals("h 0 null", o[1])
    }

    @Test fun captureAndBubbleAtAHost() {
        val o = run("""
            on(document, 'docCap', 'x', true); on(h, 'hostCap', 'x', true); on(sr, 'rootCap', 'x', true); on(d, 'dCap', 'x', true); on(b, 'bCap', 'x', true);
            on(b, 'b'); on(d, 'd'); on(sr, 'root'); on(h, 'host'); on(document, 'doc');
            b.dispatchEvent(new Event('x', {bubbles: true, composed: true}));
            print(log.join(' '));
        """)
        // capture pass: document (capturing), host (at target: capture listeners only), root, d, b (target: capture listeners); then bubble pass: b, d, root, host (at target), document
        assertEquals("docCap(h,1) hostCap(h,2) rootCap(b,1) dCap(b,1) bCap(b,2) b(b,2) d(b,3) root(b,3) host(h,2) doc(h,3)", o[0])
    }

    @Test fun nonBubblingComposedEventStillReachesTheHost() {
        val o = run("""
            on(b, 'b'); on(sr, 'root'); on(h, 'host'); on(document.body, 'body'); on(document.body, 'bodyCap', 'x', true);
            b.dispatchEvent(new Event('x', {composed: true}));
            print(log.join(' '));
        """)
        // the host is at target for the event, whatever `bubbles` says; its ancestors only see the capture pass of a non-bubbling event
        assertEquals("bodyCap(h,1) b(b,2) host(h,2)", o[0])
    }

    @Test fun slottedTargetIsNotRetargeted() {
        val o = run("""
            on(light, 'light'); on(slot, 'slot'); on(d, 'd'); on(sr, 'root'); on(h, 'host'); on(document.body, 'body');
            light.dispatchEvent(new Event('x', {bubbles: true}));
            print(log.join(' '));
            log.length = 0;
            on(light, 'c2', 'y'); on(h, 'h2', 'y'); on(slot, 's2', 'y');
            var e;
            slot.addEventListener('y', function (ev) { e = ev.composedPath().map(id).join(','); });
            light.dispatchEvent(new Event('y', {bubbles: true}));
            print(log.join(' ') + ' | ' + e);
        """)
        // a slotted node's path goes through its slot, up the shadow tree, then the host: the root is in the path though the event is not composed, and nobody sees a retargeted target
        assertEquals("light(light,2) slot(light,3) d(light,3) root(light,3) host(light,3) body(light,3)", o[0])
        assertEquals("c2(light,2) s2(light,3) h2(light,3) | light,SLOT,d,root,h,BODY,HTML,document,window", o[1])
    }

    @Test fun composedPathOpenAndClosed() {
        val o = run("""
            var paths = [];
            function rec(n, name) { n.addEventListener('x', function (e) { paths.push(name + ':' + e.composedPath().map(id).join('>')); }); }
            rec(b, 'b'); rec(h, 'host'); rec(document, 'doc');
            b.dispatchEvent(new Event('x', {bubbles: true, composed: true}));
            print(paths.join(' '));
            print(b.dispatchEvent(new Event('x')) + ' ' + new Event('z').composedPath().length);
            // a closed root: the host's listeners and everyone outside don't see what is inside
            var h2 = document.createElement('div'); h2.id = 'h2'; document.body.appendChild(h2);
            var sc = h2.attachShadow({mode: 'closed'}); sc.innerHTML = '<i id=in>i</i>';
            var inner = sc.getElementById('in'); var cp = [];
            inner.addEventListener('x', function (e) { cp.push('inner:' + e.composedPath().map(id).join('>')); });
            h2.addEventListener('x', function (e) { cp.push('host:' + e.composedPath().map(id).join('>')); });
            document.addEventListener('x', function (e) { cp.push('doc:' + e.composedPath().map(id).join('>')); });
            sc.addEventListener('x', function (e) { cp.push('root:' + e.composedPath().map(id).join('>')); });
            inner.dispatchEvent(new Event('x', {bubbles: true, composed: true}));
            print(cp.join(' '));
        """)
        // an open root hides nothing: the host's and the document's listeners see the whole path
        val whole = "b>d>root>h>BODY>HTML>document>window"
        assertEquals("b:$whole host:$whole doc:$whole", o[0])
        assertEquals("true 0", o[1])
        assertEquals("inner:in>#document-fragment>h2>BODY>HTML>document>window root:in>#document-fragment>h2>BODY>HTML>document>window host:h2>BODY>HTML>document>window doc:h2>BODY>HTML>document>window", o[2])
    }

    @Test fun relatedTargetIsRetargeted() {
        val o = run("""
            var seen = [];
            document.body.addEventListener('x', function (e) { seen.push('body:' + id(e.target) + '/' + id(e.relatedTarget)); });
            h.addEventListener('x', function (e) { seen.push('host:' + id(e.target) + '/' + id(e.relatedTarget)); });
            b.addEventListener('x', function (e) { seen.push('b:' + id(e.target) + '/' + id(e.relatedTarget)); });
            sr.addEventListener('x', function (e) { seen.push('root:' + id(e.target) + '/' + id(e.relatedTarget)); });
            // from the light tree to something inside: outside listeners see the host as relatedTarget, the inner ones the real node
            light.addEventListener('x', function (e) { seen.push('light:' + id(e.target) + '/' + id(e.relatedTarget)); });
            light.dispatchEvent(new MouseEvent('x', {bubbles: true, composed: true, relatedTarget: b}));
            print(seen.join(' '));
            seen.length = 0;
            b.dispatchEvent(new MouseEvent('x', {bubbles: true, composed: true, relatedTarget: light}));
            print(seen.join(' '));
        """)
        // the slotted node's path runs through its slot and the shadow tree: the root sees the real node as relatedTarget, everything outside sees its host
        assertEquals("light:light/h root:light/b host:light/h body:light/h", o[0])
        assertEquals("b:b/light root:b/light host:h/light body:h/light", o[1])
    }

    @Test fun userAgentClicksAreComposed() {
        val o = run("""
            var seen = [];
            document.addEventListener('click', function (e) { seen.push('doc:' + id(e.target) + ':' + e.composed + ':' + e.bubbles); });
            b.click();
            h.addEventListener('click', function (e) { seen.push('host:' + id(e.target)); });
            b.click();
            print(seen.join(' '));
        """)
        assertEquals("doc:h:true:true host:h doc:h:true:true", o[0])
    }

    @Test fun anEventAtTheDocumentReachesTheWindow() {
        val o = run("""
            var seen = [];
            window.addEventListener('x', function (e) { seen.push('win:' + id(e.target) + ':' + e.eventPhase); });
            document.addEventListener('x', function (e) { seen.push('doc:' + id(e.target) + ':' + e.eventPhase); });
            document.dispatchEvent(new Event('x', {bubbles: true}));
            document.dispatchEvent(new Event('x'));
            document.dispatchEvent(new Event('load'));
            print(seen.join(' '));
        """)
        // at the document: the document's listeners at target, the window's in the bubble pass, only for bubbling events
        assertEquals("doc:document:2 win:document:3 doc:document:2", o[0])
    }

    @Test fun eventsWithoutShadowRootsKeepTheirOrder() {
        val o = run("""
            var p = document.getElementById('light'); log.length = 0;
            p.addEventListener('x', function () { log.push('t1'); }); p.addEventListener('x', function () { log.push('tc'); }, true); p.addEventListener('x', function () { log.push('t2'); });
            document.body.addEventListener('x', function (e) { log.push('bodyBubble:' + e.eventPhase); }); document.body.addEventListener('x', function (e) { log.push('bodyCapture:' + e.eventPhase); }, true);
            p.dispatchEvent(new Event('x', {bubbles: true}));
            print(log.join(' '));
        """)
        // modern DOM: at the target, capture listeners run in the capture pass, the others in the bubble pass
        assertEquals("bodyCapture:1 tc t1 t2 bodyBubble:3", o[0])
    }
}
