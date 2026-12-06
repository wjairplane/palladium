package app.palladium.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/** `URL` and `URLSearchParams` (the WHATWG URL Standard, `net/WhatwgUrl.kt`) against what Node 22 printed for the same table of cases (`js/url.expected`). */
class UrlTest {
    private fun resource(name: String) = UrlTest::class.java.getResource("/js/$name")!!.readText()

    private fun run(src: String) = PageRun.lines(src)

    @Test fun tableOfUrlsSettersAndSearchParamsMatchesNode() {
        val got = run(resource("url.js")); val want = resource("url.expected").trimEnd().lines()
        val diffs = ArrayList<String>()
        for (i in 0 until maxOf(got.size, want.size)) if (got.getOrNull(i) != want.getOrNull(i)) diffs.add("got:  ${got.getOrNull(i)}\nwant: ${want.getOrNull(i)}")
        if (diffs.isNotEmpty()) fail("url.js differs from Node in ${diffs.size} of ${want.size} lines:\n" + diffs.take(30).joinToString("\n"))
    }

    @Test fun nonSpecialSchemesParse() {
        assertEquals(listOf("sveltekit-internal://|null|sveltekit-internal:"), run("var u = new URL('sveltekit-internal://'); print([u.href, u.origin, u.protocol].join('|'))"))
        assertEquals(listOf("true|false|true|true"), run("print([URL.canParse('blob:https://x.test/id'), URL.canParse('nope'), URL.canParse('data:,x'), URL.canParse('about:blank')].join('|'))"))
        assertEquals(listOf("https://x.test"), run("print(new URL('blob:https://x.test/id').origin)"))
    }
}
