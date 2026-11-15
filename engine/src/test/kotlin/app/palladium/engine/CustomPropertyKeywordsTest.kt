package app.palladium.engine

import app.palladium.engine.layout.*
import kotlin.test.*

/** `--x: initial` is the guaranteed-invalid value (var() takes its fallback); `inherit` and `unset` keep the inherited value. */
class CustomPropertyKeywordsTest {
    private fun lay(html: String, vw: Double = 1385.0) = Pipeline.layoutHtml("<!doctype html><style>body{margin:0}</style>$html", vw)
    private fun RenderTree.box(id: String) = boxes[doc.getElementById(id)!!] as BlockBox

    @Test fun initialMakesVarUseItsFallback() {
        assertEquals(120.0, lay("<div style='--w: initial'><div id=a style='width: var(--w, 120px)'></div></div>").box("a").w)
    }

    @Test fun initialOverridesAnInheritedValueAndIsInheritedItself() {
        val t = lay("<div style='--w: 30px'><div style='--w: initial'><div><div id=a style='width: var(--w, 7px)'></div></div></div></div>")
        assertEquals(7.0, t.box("a").w)
    }

    @Test fun inheritAndUnsetKeepTheInheritedValue() {
        val t = lay("<div style='--w: 50px'><div style='--w: inherit'><div id=a style='width: var(--w, 10px)'></div></div><div style='--w: unset'><div id=b style='width: var(--w, 10px)'></div></div></div>")
        assertEquals(50.0, t.box("a").w); assertEquals(50.0, t.box("b").w)
    }

    /** The shape of nytimes.com's grids: a cell resets `--hp-grid-gap` with `initial`, and a grid below it uses `var(--hp-grid-gap, calc(...))` for its gap. Chromium: c1 283, c2 at 300 (308 wide track pair). */
    @Test fun aGridInsideACellThatResetsTheGapVariableStillGetsTheFallbackGap() {
        val t = lay("""
            <style>
              .wrap{--hp-gutter:min(1rem, 18px);margin:0 .625rem;padding:1rem 0;border:1px solid #000}
              .grid{grid-column-gap:var(--hp-grid-gap,calc(var(--hp-gutter,1rem) * 2 + 1px));display:grid}
              .cell{--hp-grid-gap:initial;min-width:0;position:relative}
              .nogr{margin-right:calc(-1 * var(--hp-gutter,1rem))}
            </style>
            <div style="width:1200px"><div class=grid style="grid-template-columns: repeat(20, 1fr)">
              <div class=cell style="grid-column: span 14"><div><div class=wrap>
                <div class=grid style="grid-template-columns: repeat(14, 1fr)">
                  <div id=c1 class="cell nogr" style="grid-column: span 5"><div style="height:50px"></div></div>
                  <div id=c2 class=cell style="grid-column: span 9"><div style="height:50px"></div></div>
                </div></div></div></div>
              <div class=cell style="grid-column: span 6"><div style="height:20px"></div></div>
            </div></div>""")
        assertEquals(283.0, t.box("c1").w, 0.6)
        assertEquals(508.0, t.box("c2").w, 0.6)
        // the second cell starts one track plus the 33 px gap from the first: 283 - 16 + 33 = 300 from the grid's left edge
        assertEquals(300.0, t.box("c2").x, 0.6)
    }
}
