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
