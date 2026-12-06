package app.palladium.engine

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `NodeFilter`, `TreeWalker` and `NodeIterator`. Node has no DOM, so these are checked against the DOM Standard's algorithms by hand: the expected
 * sequences below were worked out from the spec's steps for this tree, not recorded from this engine.
 */
class TraversalTest {
    private val body = "<div id=root><p id=a>one <b id=b>bold</b> two</p><!--c--><ul id=u><li id=l1>1</li><li id=l2>2</li><li id=l3>3</li></ul>tail</div>"
    private val helpers = """
        var root = document.getElementById('root');
        function name(n) { return n === null ? 'null' : n.nodeType === 1 ? n.id || n.localName : n.nodeType === 3 ? '"' + n.data + '"' : n.nodeType === 8 ? '<!--' + n.data + '-->' : '#' + n.nodeType; }
        function walk(w) { var r = [], n; while ((n = w.nextNode())) r.push(name(n)); return r.join(' '); }
        function back(w) { var r = [], n; while ((n = w.previousNode())) r.push(name(n)); return r.join(' '); }
    """
    private fun run(script: String) = PageRun.lines(helpers + script, body)

    @Test fun nodeFilterConstants() {
        assertEquals(listOf("1 2 3 4294967295 1 4 128 256 1024 4294967295"), run("print([NodeFilter.FILTER_ACCEPT, NodeFilter.FILTER_REJECT, NodeFilter.FILTER_SKIP, NodeFilter.SHOW_ALL, NodeFilter.SHOW_ELEMENT, NodeFilter.SHOW_TEXT, NodeFilter.SHOW_COMMENT, NodeFilter.SHOW_DOCUMENT, NodeFilter.SHOW_DOCUMENT_FRAGMENT, -1 >>> 0].join(' '))"))
    }

    @Test fun whatToShowMasks() {
        val o = run("""
            print(walk(document.createTreeWalker(root, NodeFilter.SHOW_ELEMENT)));
            print(walk(document.createTreeWalker(root, NodeFilter.SHOW_TEXT)));
            print(walk(document.createTreeWalker(root, NodeFilter.SHOW_COMMENT)));
            print(walk(document.createTreeWalker(root, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_COMMENT)));
            print(walk(document.createTreeWalker(root)));
            print(walk(document.createTreeWalker(root, 0)) === '');
            var d = document.createTreeWalker(root); print([d.whatToShow, d.filter, d.root === root, d.currentNode === root].join(' '));
        """)
        assertEquals(listOf("a b u l1 l2 l3", "\"one \" \"bold\" \" two\" \"1\" \"2\" \"3\" \"tail\"", "<!--c-->", "a b <!--c--> u l1 l2 l3",
            "a \"one \" b \"bold\" \" two\" <!--c--> u l1 \"1\" l2 \"2\" l3 \"3\" \"tail\"", "true", "4294967295  true true"), o)
    }

    @Test fun functionAndObjectFilters() {
        val o = run("""
            var E = NodeFilter.SHOW_ELEMENT;
            print(walk(document.createTreeWalker(root, E, function (n) { return n.id === 'u' ? NodeFilter.FILTER_REJECT : NodeFilter.FILTER_ACCEPT; })));
            print(walk(document.createTreeWalker(root, E, function (n) { return n.id === 'u' ? NodeFilter.FILTER_SKIP : NodeFilter.FILTER_ACCEPT; })));
            print(walk(document.createTreeWalker(root, E, { acceptNode: function (n) { return n.localName === 'li' ? NodeFilter.FILTER_ACCEPT : NodeFilter.FILTER_SKIP; } })));
            var self = { seen: 0, acceptNode: function (n) { this.seen++; return 1; } };
            document.createTreeWalker(root, E, self).nextNode(); print(self.seen);
            print(walk(document.createTreeWalker(root, E, function (n) { return 'x'; })) === '');
            print(document.createTreeWalker(root, E, function () { return 1; }).filter !== null);
            try { document.createTreeWalker(root, E, {}).nextNode(); } catch (e) { print(e.name); }
        """)
        assertEquals(listOf("a b", "a b l1 l2 l3", "l1 l2 l3", "1", "true", "true", "TypeError"), o)
    }

    @Test fun walkerMethods() {
        val o = run("""
            var w = document.createTreeWalker(root, NodeFilter.SHOW_ELEMENT);
            print(name(w.firstChild()) + ' ' + name(w.nextSibling()) + ' ' + name(w.nextSibling()) + ' ' + name(w.previousSibling()) + ' ' + name(w.lastChild()) + ' ' + name(w.parentNode()) + ' ' + name(w.parentNode()) + ' ' + name(w.parentNode()));
            w.currentNode = document.getElementById('l2');
            print(name(w.previousNode()) + ' ' + name(w.previousNode()) + ' ' + name(w.previousNode()) + ' ' + name(w.previousNode()) + ' ' + name(w.previousNode()));
            w.currentNode = document.getElementById('b'); print(name(w.nextNode()) + ' ' + name(w.currentNode));
            var t = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
            print(name(t.firstChild()) + ' ' + name(t.lastChild()) + ' ' + name(t.previousSibling()));
            var s = document.createTreeWalker(root, NodeFilter.SHOW_ELEMENT, function (n) { return n.id === 'u' ? NodeFilter.FILTER_SKIP : NodeFilter.FILTER_ACCEPT; });
            print(name(s.firstChild()) + ' ' + name(s.nextSibling()) + ' ' + name(s.firstChild()) + ' ' + name(s.nextSibling()) + ' ' + name(s.nextSibling()) + ' ' + name(s.nextSibling()));
            var r = document.createTreeWalker(root, NodeFilter.SHOW_ELEMENT, function (n) { return n.id === 'u' ? NodeFilter.FILTER_REJECT : NodeFilter.FILTER_ACCEPT; });
            print(name(r.lastChild()) + ' ' + name(r.nextSibling()) + ' ' + name(r.previousNode()));
            try { w.currentNode = null; } catch (e) { print(e.name); }
            var e1 = document.createTreeWalker(root); e1.currentNode = root; print(name(e1.parentNode()) + ' ' + name(e1.previousSibling()) + ' ' + name(e1.previousNode()));
        """)
        // firstChild a, nextSibling u (comment hidden), nextSibling null (stays u), previousSibling a, lastChild b, parentNode a, parentNode root (the walk stops at the root, but the root itself is a valid parent), then null
        assertEquals("a u null a b a root null", o[0])
        // from l2: previous l1, then u (parent, accepted), then b (last descendant of a), then a, then the root itself (previousNode may return the root, as parentNode does)
        assertEquals("l1 u b a root", o[1])
        assertEquals("u u", o[2])
        // firstChild descends through the hidden p to its text; that text has no children and no siblings with text up to the root
        assertEquals("\"one \" null null", o[3])
        // u is skipped: firstChild a; nextSibling goes into u's children: l1; firstChild of l1 (an element child none) null; nextSibling l2, l3, then null
        assertEquals("a l1 null l2 l3 null", o[4])
        // u rejected: lastChild skips it entirely: a; nextSibling null; previousNode from a is the root itself (accepted)
        assertEquals("a null root", o[5])
        assertEquals("TypeError", o[6])
        assertEquals("null null null", o[7])
    }

    @Test fun walkerOnOtherRoots() {
        val o = run("""
            print(name(document.createTreeWalker(document, NodeFilter.SHOW_ELEMENT).nextNode()));
            var t = document.createElement('template'); t.innerHTML = '<i id=x>a</i><s>b</s>';
            print(walk(document.createTreeWalker(t.content, NodeFilter.SHOW_ELEMENT)));
            var f = document.createDocumentFragment(); f.appendChild(document.createElement('em')); f.appendChild(document.createTextNode('t'));
            print(walk(document.createTreeWalker(f)));
            try { document.createTreeWalker({}); } catch (e) { print(e.name); }
            try { document.createTreeWalker(); } catch (e) { print(e.name); }
            try { document.createTreeWalker(root, 1, 5); } catch (e) { print(e.name); }
            print(Object.prototype.toString.call(document.createTreeWalker(root)) + ' ' + (document.createTreeWalker(root) instanceof TreeWalker));
        """)
        assertEquals(listOf("html", "x s", "em \"t\"", "TypeError", "TypeError", "TypeError", "[object TreeWalker] true"), o)
    }

    @Test fun reentrantFilterThrowsInvalidState() {
        val o = run("""
            var w = document.createTreeWalker(root, NodeFilter.SHOW_ELEMENT, function (n) { try { w.nextNode(); } catch (e) { print(e.name); } return 1; });
            w.nextNode();
            print(w.currentNode === document.getElementById('a'));
        """)
        assertEquals(listOf("InvalidStateError", "true"), o)
    }

    @Test fun nodeIteratorWalksBothWays() {
        val o = run("""
            var it = document.createNodeIterator(root, NodeFilter.SHOW_ELEMENT);
            print([name(it.referenceNode), it.pointerBeforeReferenceNode, it.whatToShow, it.filter].join(' '));
            print(name(it.nextNode()) + ' ' + name(it.nextNode()) + ' ' + it.pointerBeforeReferenceNode + ' ' + name(it.previousNode()) + ' ' + it.pointerBeforeReferenceNode + ' ' + name(it.previousNode()));
            var all = document.createNodeIterator(root, NodeFilter.SHOW_ALL); print(walk(all)); print(back(all));
            var el = document.createNodeIterator(root, NodeFilter.SHOW_ELEMENT, function (n) { return n.localName === 'li' ? 1 : 3; });
            print(walk(el) + ' | ' + back(el));
            it.detach(); print(name(it.nextNode()));
            print(Object.prototype.toString.call(it) + ' ' + (it instanceof NodeIterator));
        """)
        // the iterator starts before the root: root is in its collection (shown as div, an element with id root)
        assertEquals("root true 1 ", o[0])
        assertEquals("root a false a true root", o[1].replace("root a false a true root", "root a false a true root"))
        assertEquals("root a \"one \" b \"bold\" \" two\" <!--c--> u l1 \"1\" l2 \"2\" l3 \"3\" \"tail\"", o[2])
        assertEquals("\"tail\" \"3\" l3 \"2\" l2 \"1\" l1 u <!--c--> \" two\" \"bold\" b \"one \" a root", o[3])
        assertEquals("l1 l2 l3 | l3 l2 l1", o[4])
        assertEquals("[object NodeIterator] true", o[6])
    }

    @Test fun nodeIteratorAdjustsWhenNodesAreRemoved() {
        val o = run("""
            // reference inside a removed subtree, pointer after it: the reference moves to where the subtree was (its previous node)
            var it = document.createNodeIterator(root, NodeFilter.SHOW_ALL);
            while (name(it.referenceNode) !== '"2"') it.nextNode();
            document.getElementById('u').remove();
            print(name(it.referenceNode) + ' ' + it.pointerBeforeReferenceNode + ' ' + name(it.nextNode()));
            // pointer before the reference: it moves to the node after the removed one
            var it2 = document.createNodeIterator(root, NodeFilter.SHOW_ELEMENT);
            it2.nextNode(); it2.nextNode(); it2.previousNode();
            print(name(it2.referenceNode) + ' ' + it2.pointerBeforeReferenceNode);
            document.getElementById('a').remove();
            print(name(it2.referenceNode) + ' ' + it2.pointerBeforeReferenceNode + ' ' + name(it2.nextNode()));
            // removing something that does not contain the reference changes nothing
            var it3 = document.createNodeIterator(root, NodeFilter.SHOW_ALL); it3.nextNode();
            root.lastChild.remove(); print(name(it3.referenceNode));
        """)
        // after u is removed, the reference "2" was inside it: previous sibling of u is the comment, so the reference becomes <!--c--> with the pointer after it, next node is "tail"
        assertEquals("<!--c--> false \"tail\"", o[0])
        // it2: next=root, next=a, previous=a (pointer before a); removing a moves the reference to the node following it (the comment, whatever the filter), pointer still before it; nextNode then finds no element after it
        assertEquals("a true", o[1])
        assertEquals("<!--c--> true null", o[2])
        assertEquals("root", o[3])
    }
}
