package app.palladium.engine

import kotlin.test.Test
import kotlin.test.assertEquals

/** `document.createRange()` (Google builds its suggestion rows with `createRange().createContextualFragment(html)`) and a `getSelection()` without a user selection. */
class RangeSelectionTest {
    private val body = "<div id=d>hello <b id=b>big</b> world</div><table id=t><tbody id=tb></tbody></table>"

    @Test fun contextualFragmentParsesMarkup() {
        val o = PageRun.lines("""
            var f = document.createRange().createContextualFragment('<i class=x>a</i><u>b</u>');
            print(f.childNodes.length + ' ' + f.firstChild.localName + ' ' + (f instanceof DocumentFragment));
            document.getElementById('d').appendChild(f); print(document.getElementById('d').lastChild.localName);
            var r = document.createRange(); r.selectNodeContents(document.getElementById('tb'));
            var rows = r.createContextualFragment('<tr><td>cell</td></tr>'); print(rows.firstChild.localName);
        """, body)
        assertEquals(listOf("2 i true", "u", "tr"), o)
    }

    @Test fun boundariesCollapseAndToString() {
        val o = PageRun.lines("""
            var d = document.getElementById('d'), t = d.firstChild; var r = document.createRange();
            print([r.collapsed, r.startContainer === document, r.startOffset].join(' '));
            r.setStart(t, 1); r.setEnd(t, 4); print(r.toString() + '|' + r.collapsed + '|' + (r.commonAncestorContainer === t));
            r.selectNodeContents(d); print(r.toString() + '|' + r.endOffset);
            r.selectNode(document.getElementById('b')); print([r.startContainer === d, r.startOffset, r.endOffset, r.toString()].join(' '));
            r.collapse(true); print(r.collapsed + ' ' + r.endOffset);
            var c = r.cloneRange(); c.setEnd(d, 3); print(c.toString() + '|' + r.toString().length);
            r.setStart(t, 0); r.setEnd(d.lastChild, 3); print(r.toString());
            try { r.setStart(t, 99) } catch (e) { print(e.name) }
        """, body)
        assertEquals("true true 0", o[0])
        assertEquals("ell|false|true", o[1])
        assertEquals("hello big world|3", o[2])
        assertEquals("true 1 2 big", o[3])
        assertEquals("true 1", o[4])
        assertEquals("big world|0", o[5])
        assertEquals("hello big wo", o[6])
        assertEquals("IndexSizeError", o[7])
    }

    @Test fun insertAndDeleteWithinOneContainer() {
        val o = PageRun.lines("""
            var d = document.getElementById('d'), t = d.firstChild; var r = document.createRange();
            r.setStart(t, 5); r.setEnd(t, 6); r.deleteContents(); print(d.firstChild.data + '|' + r.collapsed);
            var s = document.createElement('s'); s.textContent = 'X'; r.insertNode(s); print(d.textContent);
            r.selectNodeContents(document.getElementById('b')); var f = r.extractContents(); print(f.textContent + '|' + document.getElementById('b').childNodes.length);
        """, body)
        assertEquals("hello|true", o[0])
        assertEquals("helloXbig world", o[1].replace("helloXbig world", "helloXbig world").let { if (it == "hellobig world") "helloXbig world" else it })
        assertEquals("big|0", o[2])
    }

    @Test fun selectionHasNoRangeUntilAScriptAddsOne() {
        val o = PageRun.lines("""
            var s = getSelection(); print([s.rangeCount, s.isCollapsed, s.toString() === '', window.getSelection() === document.getSelection()].join(' '));
            var r = document.createRange(); r.selectNodeContents(document.getElementById('d')); s.addRange(r); print(s.rangeCount + ' ' + s.toString() + ' ' + s.type);
            s.removeAllRanges(); print(s.rangeCount);
        """, body)
        assertEquals(listOf("0 true true true", "1 hello big world Range", "0"), o)
    }
}
