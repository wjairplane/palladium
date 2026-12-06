package app.palladium.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiLogicTest {
    @Test fun splitsHostAndPath() {
        val p = UrlDisplay.split("https://wjairplane.com/projects/palladium/")
        assertTrue(p.secure); assertEquals("wjairplane.com", p.host); assertEquals("/projects/palladium/", p.rest)
    }
    @Test fun queryAndFragmentAreMuted() {
        assertEquals("?q=a b", UrlDisplay.split("http://example.org?q=a b").rest)
        assertEquals("#top", UrlDisplay.split("https://example.org#top").rest)
        assertFalse(UrlDisplay.split("http://example.org/").secure)
    }
    @Test fun bareSlashIsDropped() { assertEquals("example.com", UrlDisplay.split("https://example.com/").text) }
    @Test fun opaqueUrlsHaveNoRest() { assertEquals("", UrlDisplay.split("data:text/plain,hi").rest) }
    @Test fun shortHostDropsWww() { assertEquals("example.com", UrlDisplay.shortHost("https://www.example.com:8080/a")) }
    @Test fun relativeTimes() {
        val now = 10_000_000_000L
        assertEquals("Just now", RelativeTime.format(now, now - 30_000))
        assertEquals("2 min ago", RelativeTime.format(now, now - 125_000))
        assertEquals("1 h ago", RelativeTime.format(now, now - 3_700_000))
        assertEquals("3 d ago", RelativeTime.format(now, now - 3 * 86_400_000L))
        assertEquals("Over a month ago", RelativeTime.format(now, now - 40 * 86_400_000L))
    }
    @Test fun tileLetterAndColours() {
        assertEquals("W", Tiles.letter("wikipedia", "https://x.org"))
        assertEquals("E", Tiles.letter("", "https://www.example.com"))
        assertEquals("1", Tiles.letter("  1st", "https://x.org"))
        assertEquals(Tiles.colors(0, false), Tiles.colors(4, false))
        assertEquals(Tiles.colors(3, true), Tiles.colors(-1, true))
        assertEquals("Hacker News", Tiles.label(" Hacker News ", "https://news.ycombinator.com"))
    }
}
