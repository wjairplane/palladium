package app.palladium.engine

import app.palladium.engine.layout.UrlUtil
import app.palladium.engine.net.CookieJar
import kotlin.test.*

class UrlCookieTest {
    @Test fun emptyPathBaseResolvesRelativeRefsAtRoot() {
        assertEquals("https://news.ycombinator.com/news.css?x", UrlUtil.resolve("https://news.ycombinator.com", "news.css?x"))
        assertEquals("https://a.test/dir/y.js", UrlUtil.resolve("https://a.test/dir/x", "y.js"))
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
