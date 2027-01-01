package app.palladium.engine

import app.palladium.engine.net.NetworkTrace
import kotlin.test.*

class NetworkTraceTest {
    @Test fun lateCookieNamesSurviveLongHeaders() {
        val request = NetworkTrace.request("GET", "https://example.test/", linkedMapOf(
            "User-Agent" to "x".repeat(850), "Cookie" to "one=SECRET; two=SECRET=more", "If-None-Match" to "etag"))
        val line = NetworkTrace.bounded(request, 700)
        assertTrue(line.startsWith("GET https://example.test/"))
        assertTrue(line.contains("Cookie: [one, two]"))
        assertTrue(line.contains("[truncated]"))
        assertTrue(line.length <= 700)
        assertFalse(request.contains("SECRET"))
    }

    @Test fun redactCredentialsAndKeepShortLinesUnchanged() {
        val line = NetworkTrace.request("POST", "https://example.test/", mapOf(
            "authorization" to "Bearer SECRET", "PROXY-Authorization" to "SECRET", "cookie" to "abc=SECRET"))
        assertFalse(line.contains("SECRET"))
        assertEquals(line, NetworkTrace.bounded(line))
    }

    @Test fun namesAndStatusSurviveLongRedirect() {
        val line = NetworkTrace.bounded(NetworkTrace.response(302, "https://example.test/" + "x".repeat(900),
            mapOf("Set-Cookie" to listOf("abc=SECRET; Secure", "def=SECRET; Path=/"))), 700)
        assertTrue(line.startsWith("  -> 302 set-cookie: [abc, def] Location: "))
        assertFalse(line.contains("SECRET"))
        assertTrue(line.endsWith("[truncated]"))
        assertTrue(line.length <= 700)
    }

    @Test fun boundedEvenForOversizedOrIncompleteNames() {
        for (suffix in listOf("", "]")) {
            val line = "GET https://example.test/ | Cookie: [" + "x".repeat(8000) + suffix
            for (limit in listOf(0, 5, 30, 300, 700, 3995)) {
                val clipped = NetworkTrace.bounded(line, limit)
                assertTrue(clipped.length <= limit)
                if (limit >= 30) assertTrue(clipped.contains("[truncated]"))
            }
        }
    }
}
