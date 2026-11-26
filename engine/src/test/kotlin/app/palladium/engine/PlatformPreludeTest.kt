package app.palladium.engine

import kotlin.test.Test
import kotlin.test.assertEquals

/** requestIdleCallback, interface objects, window.orientation, Trusted Types (feature-tested by Google's SearchGuard). */
class PlatformPreludeTest {
    @Test fun interfacesAndOrientation() {
        val o = PageRun.lines("""
            print([typeof requestIdleCallback, typeof cancelIdleCallback, typeof Navigator, navigator instanceof Navigator, screen instanceof Screen, history instanceof History, typeof Permissions, typeof window.orientation].join(' '));
            try { new Navigator() } catch (e) { print(e.name) }
            var id = requestIdleCallback(function () {}); print(typeof id); cancelIdleCallback(id);
        """, "")
        assertEquals("function function function true true true function number", o[0])
        assertEquals("TypeError", o[1]); assertEquals("number", o[2])
    }

    /** What Chrome's navigator.serviceWorker does for a page with no registered service worker (NYT's pay.google.com frame reads it unguarded). */
    @Test fun navigatorServiceWorkerWithoutRegistrations() {
        val o = PageRun.lines("""
            var c = navigator.serviceWorker;
            print([typeof c, 'serviceWorker' in navigator, c instanceof ServiceWorkerContainer, c instanceof EventTarget, String(c.controller), Object.prototype.toString.call(c), c === navigator.serviceWorker].join(' '));
            c.getRegistration().then(function (r) { print('reg ' + r); });
            c.getRegistration('/x').then(function (r) { print('reg2 ' + r); });
            c.getRegistrations().then(function (r) { print('regs ' + JSON.stringify(r) + ' ' + Array.isArray(r)); });
            c.register('/sw.js', { scope: '/' }).then(function () { print('registered?!'); }, function (e) { print('rejected ' + e.name + ' ' + (e instanceof DOMException) + ' ' + (e instanceof Error)); });
            var r1 = c.ready, r2 = c.ready; print('ready ' + (r1 instanceof Promise) + ' ' + (r1 === r2));
            r1.then(function () { print('ready resolved?!'); });
            var got = 0; c.addEventListener('message', function () { got++; }); c.dispatchEvent(new Event('message')); print('events ' + got);
            try { new ServiceWorkerContainer() } catch (e) { print('ctor ' + e.name) }
        """, "")
        assertEquals("object true true true null [object ServiceWorkerContainer] true", o[0])
        assertEquals("ready true true", o[1])
        assertEquals("events 1", o[2])
        assertEquals("ctor TypeError", o[3])
        assertEquals(listOf("reg undefined", "reg2 undefined", "regs [] true", "rejected NotSupportedError true true"), o.drop(4).take(4))
        assertEquals(8, o.size, o.toString())   // 'ready resolved?!' never shows
    }

    @Test fun trustedTypes() {
        val o = PageRun.lines("""
            var p = trustedTypes.createPolicy('ks', { createHTML: function (s) { return s; }, createScript: function (s) { return s; }, createScriptURL: function (s) { return s; } });
            var s = p.createScript('1+1');
            print([typeof trustedTypes, s instanceof TrustedScript, String(s), trustedTypes.isScript(s), (0, eval)(s), eval(s), String(p.createHTML('<b>')), p.name].join(' '));
            print(typeof trustedTypes.createPolicy('ks', {}))
            try { trustedTypes.createPolicy('x', {}).createHTML('a') } catch (e) { print(e.name) }
            try { new TrustedHTML() } catch (e) { print(e.name) }
        """, "")
        assertEquals("object true 1+1 true 2 2 <b> ks", o[0])
        assertEquals("object", o[1]); assertEquals("TypeError", o[2]); assertEquals("TypeError", o[3])
    }

    @Test fun legacyEventInitializersAndClassNames() {
        val o = PageRun.lines("""
            var e = document.createEvent('MouseEvents'); e.initMouseEvent('click', true, true, window, 0, 1, 2, 3, 4, false, false, true, false, 0, null);
            print([e.type, e.bubbles, e.cancelable, e.clientX, e.shiftKey, Object.prototype.toString.call(e)].join(' '));
            var x = document.createEvent('Events'); x.initEvent('foo', false, true); print(x.type + ' ' + x.bubbles + ' ' + x.cancelable + ' ' + typeof document.createEvent('UIEvents').initUIEvent);
            print([Object.prototype.toString.call(document.createElement('img')), Object.prototype.toString.call(document.createElement('div')), Object.prototype.toString.call(document.createElement('foo')), Object.prototype.toString.call(window), window instanceof Window].join(' '));
        """, "")
        assertEquals("click true true 3 true [object MouseEvent]", o[0])
        assertEquals("foo false true function", o[1])
        assertEquals("[object HTMLImageElement] [object HTMLDivElement] [object HTMLElement] [object Window] true", o[2])
    }
}
