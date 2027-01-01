package app.palladium.engine

import app.palladium.engine.layout.UrlUtil
import app.palladium.engine.net.CookieJar
import kotlin.test.*

class UrlCookieTest {
    @Test fun emptyPathBaseResolvesRelativeRefsAtRoot() {
        assertEquals("https://news.ycombinator.com/news.css?x", UrlUtil.resolve("https://news.ycombinator.com", "news.css?x"))
        assertEquals("https://a.test/dir/y.js", UrlUtil.resolve("https://a.test/dir/x", "y.js"))
    }

    @Test fun cookiePathRequiresALiteralBoundary() {
        val jar = CookieJar()
        val base = "https://example.test"
        jar.set("$base/", "a=1; Path=/account")
        jar.set("$base/", "b=2; Path=/account//")
        assertNull(jar.header("$base/account%2Fsettings"))
        assertNull(jar.header("$base/accounts"))
        assertEquals("a=1", jar.header("$base/account/settings"))
        assertEquals("b=2; a=1", jar.header("$base/account//settings"))
    }

    @Test fun defaultCookiePathKeepsEncodedSeparators() {
        val jar = CookieJar()
        val base = "https://example.test"
        jar.set("$base/a%2Fb/start", "item=1")
        assertNull(jar.header("$base/a/b/next"))
        assertEquals("item=1", jar.header("$base/a%2Fb/next"))
    }

    @Test fun persistReceivesIndependentSnapshot() {
        val jar = CookieJar()
        var got: List<app.palladium.engine.net.Cookie>? = null
        jar.persist = { got = it }
        jar.set("https://a.test/", "a=1; Max-Age=100")
        val first = got!!
        jar.set("https://a.test/", "b=2; Max-Age=100")
        assertEquals(1, first.size)
        assertEquals(2, got!!.size)
    }
}
