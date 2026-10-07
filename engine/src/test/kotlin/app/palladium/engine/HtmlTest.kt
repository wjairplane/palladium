package app.palladium.engine

import app.palladium.engine.dom.*
import app.palladium.engine.html.Html
import kotlin.test.*

fun dump(n: Node): String = when (n) {
    is Text -> n.data.replace("\n", "\\n")
    is Comment -> "<!--${n.data}-->"
    is Element -> "<${n.localName}" + n.attrs.entries.joinToString("") { " ${it.key}=\"${it.value}\"" } + ">" + (if (n.localName in setOf("br", "img", "input", "hr", "meta", "link")) "" else n.children.joinToString("") { dump(it) } + "</${n.localName}>")
    is Document -> n.children.joinToString("") { dump(it) }
    else -> ""
}

class HtmlTest {
    private fun body(s: String) = dump(Html.parse(s).body!!)

    @Test fun impliedStructure() {
        val d = Html.parse("hello")
        assertEquals("<html><head></head><body>hello</body></html>", dump(d))
    }
    @Test fun doctypeAndTitle() {
        val d = Html.parse("<!DOCTYPE html><title>A &amp; B</title><p>x")
        assertFalse(d.quirks)
        assertEquals("A & B", d.head!!.childElements[0].textContent)
        assertEquals("<body><p>x</p></body>", dump(d.body!!))
    }
    @Test fun pAutoClose() = assertEquals("<body><p>a</p><div>b</div></body>", body("<p>a<div>b"))
    @Test fun liAutoClose() = assertEquals("<body><ul><li>a</li><li>b</li></ul></body>", body("<ul><li>a<li>b</ul>"))
    @Test fun voidElements() = assertEquals("<body>a<br>b<img src=\"x\"></body>", body("a<br>b<img src=x>"))
    @Test fun entities() = assertEquals("<body><p>&<>©\"A</p></body>", body("<p>&amp;&lt;&gt;&copy;&quot;&#65;"))
    @Test fun attrs() = assertEquals("<body><a href=\"a?b=1&c=2\" class=\"x y\" disabled=\"\">t</a></body>", body("<a href='a?b=1&c=2' CLASS=\"x y\" disabled>t</a>"))
    @Test fun misnestedFormatting() = assertEquals("<body><p><b>1<i>2</i></b><i>3</i></p></body>", body("<p><b>1<i>2</b>3</i>"))
    @Test fun tableImpliedTbody() = assertEquals("<body><table><tbody><tr><td>a</td><td>b</td></tr></tbody></table></body>", body("<table><tr><td>a<td>b</table>"))
    @Test fun tableFoster() = assertEquals("<body>x<table><tbody><tr><td>a</td></tr></tbody></table></body>", body("<table>x<tr><td>a</table>"))
    @Test fun scriptRaw() {
        val (d, p) = Html.parseWithScripts("<script>if (a<b && c>d) x='</p>';</script><p>y", "about:blank")
        assertEquals(1, p.scripts.size)
        assertEquals("if (a<b && c>d) x='</p>';", p.scripts[0].textContent)
        assertEquals("<p>y</p>", dump(d.body!!.children[0]))
    }
    @Test fun textareaRcdata() = assertEquals("<body><textarea>a<b>&</textarea></body>", body("<textarea>\na&lt;b&gt;&amp;</textarea>").replace("a<b>","a<b>"))
    @Test fun comments() {
        assertEquals("<!--hi--><html><head></head><body>x</body></html>", dump(Html.parse("<!--hi-->x")))
        assertEquals("<body>a<!--hi-->b</body>", body("a<!--hi-->b"))
    }
    @Test fun svg() = assertTrue(body("<svg viewBox='0 0 1 1'><linearGradient/><path d='M0'/></svg>").contains("path"))
    @Test fun headElementsStayInHead() {
        val d = Html.parse("<meta charset=utf-8><link rel=stylesheet href=a.css><style>p{}</style><p>x")
        assertEquals(3, d.head!!.childElements.size)
    }
    @Test fun garbageDoesNotThrow() {
        val r = java.util.Random(1)
        val frags = listOf("<", ">", "</", "<div>", "</div>", "<table>", "<tr>", "<td>", "</td>", "<b>", "</b>", "<a href=x>", "<p>", "&", "&amp", "<!--", "-->", "<script>", "</script>", "text", "<select>", "<option>", "<li>", "<svg>", "<math>", "'", "\"", "=")
        repeat(2000) { val sb = StringBuilder(); repeat(r.nextInt(30)) { sb.append(frags[r.nextInt(frags.size)]) }; Html.parse(sb.toString()) }
    }
}
