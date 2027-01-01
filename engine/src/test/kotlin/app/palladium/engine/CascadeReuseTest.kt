package app.palladium.engine

import app.palladium.engine.layout.Pipeline
import kotlin.test.*

class CascadeReuseTest {
    @Test fun repeatedSelectorsResolveVariablesAndKeywordsForEachParent() {
        val tree = Pipeline.layoutHtml("""
            <!doctype html><style>
            .first { --size: 12px; height: 20px }
            .second { --size: 32px }
            .item { width: var(--size); height: inherit; margin-left: initial; top: unset }
            </style>
            <div class=first><div id=a class=item></div></div>
            <div class=second><div id=b class=item></div></div>
        """.trimIndent(), 400.0)
        fun props(id: String) = tree.styles[tree.doc.getElementById(id)!!]!!.raw
        assertEquals("12px", props("a")["width"])
        assertEquals("32px", props("b")["width"])
        assertEquals("20px", props("a")["height"])
        assertNull(props("b")["height"])
        assertNull(props("a")["margin-left"])
        assertNull(props("a")["top"])
    }

    @Test fun orderingSurvivesReuseAcrossInlineAndImportantDeclarations() {
        val tree = Pipeline.layoutHtml("""
            <!doctype html><style>
            .item { width: 1px; width: 2px; height: 3px !important; left: 4px }
            #a { left: 5px }
            .item { left: 6px }
            </style>
            <div id=a class=item style="height:7px"></div>
            <div id=b class=item style="height:8px !important"></div>
        """.trimIndent(), 400.0)
        fun props(id: String) = tree.styles[tree.doc.getElementById(id)!!]!!.raw
        assertEquals("2px", props("a")["width"])
        assertEquals("3px", props("a")["height"])
        assertEquals("5px", props("a")["left"])
        assertEquals("6px", props("b")["left"])
        assertEquals("8px", props("b")["height"])
    }
}
