package app.palladium.engine

import app.palladium.engine.layout.*
import kotlin.test.*

/**
 * Attributes a script sets on an SVG element with a camelCase name (`viewBox`, as React does when it renders an <svg>) must be found again:
 * the engine reads `viewbox`, and `setAttribute` used to keep the case, so the logo of nytimes.com (client-rendered) had no viewBox and
 * drew 300x150 instead of its own ratio.
 */
class SvgAttributeCaseTest {
    @Test fun getAttributeFindsACamelCaseAttributeSetByScript() {
        val out = PageRun.lines("""
            var ns = 'http://www.w3.org/2000/svg';
            var s = document.createElementNS(ns, 'svg');
            s.setAttribute('viewBox', '0 0 184 25');
            print(s.getAttribute('viewBox') + '|' + s.getAttribute('viewbox') + '|' + s.hasAttribute('viewBox'));
            s.removeAttribute('viewBox'); print(s.getAttribute('viewBox'));
            s.setAttributeNS(null, 'preserveAspectRatio', 'none'); print(s.getAttribute('preserveAspectRatio'));
        """)
        assertEquals(listOf("0 0 184 25|0 0 184 25|true", "null", "none"), out)
    }

    @Test fun aScriptBuiltSvgGetsTheSizeItsViewBoxGives() {
        val p = PageRun.page("<!doctype html><html><head><style>body{margin:0}#box{width:485px}</style></head><body><div id=box></div><script>" +
            "var s = document.createElementNS('http://www.w3.org/2000/svg', 'svg'); s.setAttribute('viewBox', '0 0 184 25'); s.id = 'logo';" +
            "document.getElementById('box').appendChild(s);</script></body></html>")
        val t = p.ensureLayout()
        val b = t.boxes[p.doc.getElementById("logo")!!] as ReplacedBox
        assertEquals(485.0, b.w, 0.01); assertEquals(485.0 * 25 / 184, b.h, 0.01)
    }
}
