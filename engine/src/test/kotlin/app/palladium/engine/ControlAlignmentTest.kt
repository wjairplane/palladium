package app.palladium.engine

import app.palladium.engine.layout.Geometry
import app.palladium.engine.layout.Pipeline
import app.palladium.engine.paint.HitTest
import app.palladium.engine.paint.PaintHost
import app.palladium.engine.paint.PaintOptions
import app.palladium.engine.paint.Painter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class ControlAlignmentTest {
    @Test fun flexStretchedButtonCentersItsSvg() {
        val tree = Pipeline.layoutHtml(
            """<!doctype html><style>
            body{margin:0}
            .row{display:flex;height:48px}
            button{position:relative;box-sizing:border-box;width:40px;padding:0 0 0 10px;border:0}
            svg{display:block}
            .marker{position:absolute;top:3px;left:0;width:4px;height:4px}
            </style>
            <div class=row><button id=control><svg id=icon width=20 height=20><rect width="20" height="20"/></svg><span class=marker id=marker></span></button></div>""",
            400.0
        )
        val geometry = Geometry.of(tree, 400.0, 600.0)
        val button = tree.doc.getElementById("control")!!
        val icon = tree.doc.getElementById("icon")!!
        val marker = tree.doc.getElementById("marker")!!
        assertEquals(48.0, geometry.layoutRects(button).single().h)
        assertEquals(14.0, geometry.layoutRects(icon).single().y)
        assertEquals(3.0, geometry.layoutRects(marker).single().y)
        fun painter() = Painter(tree, tree.layout.measurer, object : PaintHost {}, PaintOptions(0.0, 0.0, 400.0, 600.0))
        assertSame(icon, HitTest.at(tree, ::painter, 15.0, 24.0))
        assertSame(button, HitTest.at(tree, ::painter, 15.0, 5.0))
    }

    @Test fun inlineFlexControlsAlignIconsWithinTheirMinHeight() {
        val tree = Pipeline.layoutHtml(
            """<!doctype html><style>
            body{margin:0}
            .control{display:inline-flex;align-items:center;justify-content:center;box-sizing:border-box;min-width:44px;min-height:44px;padding:0;border:1px solid}
            .icon{display:inline-block;width:20px;height:20px}
            </style>
            <label id=label class=control><span id=menu class=icon></span></label>
            <button id=button class=control><span id=search class=icon></span></button>""",
            400.0
        )
        val geometry = Geometry.of(tree, 400.0, 600.0)
        for ((controlId, iconId) in listOf("label" to "menu", "button" to "search")) {
            val control = geometry.layoutRects(tree.doc.getElementById(controlId)!!).single()
            val icon = geometry.layoutRects(tree.doc.getElementById(iconId)!!).single()
            assertEquals(44.0, control.h)
            assertEquals(12.0, icon.y - control.y)
        }
    }

    @Test fun rowFlexAlignmentUsesItsClampedHeight() {
        val tree = Pipeline.layoutHtml(
            """<!doctype html><style>body{margin:0}</style>
            <div id=row style="display:flex;height:80px;max-height:44px;align-items:center">
              <div id=item style="height:20px;width:20px"></div>
            </div>""",
            400.0
        )
        val geometry = Geometry.of(tree, 400.0, 600.0)
        assertEquals(44.0, geometry.layoutRects(tree.doc.getElementById("row")!!).single().h)
        assertEquals(12.0, geometry.layoutRects(tree.doc.getElementById("item")!!).single().y)
    }
}
