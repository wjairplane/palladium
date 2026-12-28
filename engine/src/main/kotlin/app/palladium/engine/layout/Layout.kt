package app.palladium.engine.layout

import app.palladium.engine.css.*
import app.palladium.engine.dom.*
import kotlin.math.*

/** Collapsing margin accumulator (max positive + min negative). */
class MC(var pos: Double = 0.0, var neg: Double = 0.0) {
    fun add(m: Double): MC { if (m >= 0) pos = max(pos, m) else neg = min(neg, m); return this }
    fun merge(o: MC): MC { pos = max(pos, o.pos); neg = min(neg, o.neg); return this }
    val value get() = pos + neg
    companion object { fun of(m: Double) = MC().add(m) }
}

class LayoutEngine(val measurer: TextMeasurer, val res: Resources, var vw: Double, var vh: Double) {
    companion object {
        /** Off for the desktop harness that checks the memo changes no geometry. */ @JvmField @Volatile var memoEnabled = true
        /** Called for every block layout that really runs (not one the memo skipped); the desktop harness counts layouts per box and where they were asked from. */
        @JvmField @Volatile var blockHook: ((BlockBox) -> Unit)? = null
        /** The desktop harness's check of the memo: called with a box the memo would skip and a text of why it did, laid out for real instead; it compares the subtree before and after. */
        /** The desktop harness's tally of why a block layout was not skipped: the box and the reason, built only when set. */
        @JvmField @Volatile var memoMiss: ((BlockBox, String) -> Unit)? = null
        @JvmField @Volatile var memoVerify: ((BlockBox, String, () -> Unit) -> Unit)? = null
        private const val ABS_ESCAPES = 1; private const val FIXED = 2; private const val ANY_OOF = 4; private const val COMPUTED = 8; private const val TABLE_BELOW = 16; 
    }
    /** Work counters for diagnostics: block layouts, inline layouts (paragraphs), lines, tokens tokenized, intrinsic-size computations. */
    @JvmField var nBlocks = 0L; @JvmField var nInline = 0L; @JvmField var nLines = 0L; @JvmField var nToks = 0L; @JvmField var nIntrinsic = 0L
    fun counters() = "$nBlocks block layouts, $nInline inline layouts, $nLines lines, $nToks tokens, $nIntrinsic intrinsic sizes"
    private val minCache = java.util.IdentityHashMap<Box, Double>()
    private val maxCache = java.util.IdentityHashMap<Box, Double>()

    // containing-block stack for abspos
    private val cbStack = ArrayList<BlockBox>()
    lateinit var rootBox: BlockBox
    val fixedBoxes = ArrayList<Box>()

    fun layout(root: BlockBox): BlockBox {
        rootBox = root
        minCache.clear(); maxCache.clear()
        root.style.position.let { }
        cbStack.clear()
        val bfc = FloatCtx()
        resolveBox(root, vw)
        // root: the initial containing block is the viewport
        root.x = 0.0; root.y = 0.0
        layoutBlock(root, vw, bfc, 0.0, 0.0, forceBfc = true, fixedW = null)
        root.scrollW = max(root.w, scrollExtentW(root)); root.scrollH = max(root.h + root.mt + root.mb, scrollExtentH(root))
        return root
    }

    private fun scrollExtentW(b: Box): Double = extent(b, 0.0, 0.0, true)
    private fun scrollExtentH(b: Box): Double = extent(b, 0.0, 0.0, false)
    /** Max right/bottom edge (doc coordinates) of b's subtree; [ox],[oy] = parent's child-origin in doc space. */
    private fun extent(b: Box, ox: Double, oy: Double, horiz: Boolean): Double {
        val bx = ox + b.x; val by = oy + b.y
        var m = if (horiz) bx + b.w else by + b.h
        if (b is BlockBox && b.style.clipsOverflow) return m
        val cx = bx + b.childOffsetX; val cy = by + b.childOffsetY
        for (c in b.children) m = max(m, extent(c, cx, cy, horiz))
        if (b is BlockBox) for (l in b.lines) for (f in l.fragments) m = max(m, if (horiz) cx + f.x + f.w else cy + f.y + f.h)
        return m
    }
    private fun BlockBox.clipsOverflowBox() = style.clipsOverflow

    // ------------------------------------------------------------------------------------------------
    // box model
    // ------------------------------------------------------------------------------------------------
    fun resolveBox(b: Box, cbW: Double) {
        val s = b.style
        val base = max(cbW, 0.0)
        b.autoML = s.marginLeft.isAuto; b.autoMR = s.marginRight.isAuto; b.autoMT = s.marginTop.isAuto; b.autoMB = s.marginBottom.isAuto
        b.ml = if (b.autoML) 0.0 else s.marginLeft.resolve(base); b.mr = if (b.autoMR) 0.0 else s.marginRight.resolve(base)
        b.mt = if (b.autoMT) 0.0 else s.marginTop.resolve(base); b.mb = if (b.autoMB) 0.0 else s.marginBottom.resolve(base)
        b.pl = max(0.0, s.paddingLeft.resolve(base)); b.pr = max(0.0, s.paddingRight.resolve(base))
        b.pt = max(0.0, s.paddingTop.resolve(base)) + b.padExtraTop; b.pb = max(0.0, s.paddingBottom.resolve(base))
        b.bl = s.borderLeftWidth; b.br = s.borderRightWidth; b.bt = s.borderTopWidth; b.bb = s.borderBottomWidth
        if (b is BlockBox && b.kind == Kind.TABLE_CELL && b.collapseOverride) { b.bl = b.collapsedL / 2; b.br = b.collapsedR / 2; b.bt = b.collapsedT / 2; b.bb = b.collapsedB / 2 }
    }
    fun applyRelativePublic(box: Box, cbW: Double) = applyRelative(box, cbW)

    private fun establishesBfc(b: BlockBox): Boolean {
        val s = b.style
        return b.parent == null || b.isFloat || b.isOutOfFlow || b.inlineLevel || s.clipsOverflow || b.kind != Kind.BLOCK && b.kind != Kind.FLOW_ROOT && b.kind != Kind.TABLE_ROW && b.kind != Kind.TABLE_ROW_GROUP ||
            b.kind == Kind.FLOW_ROOT || b.isFlowButton || s.display == "flow-root" || (b.parent as? BlockBox)?.kind.let { it == Kind.FLEX || it == Kind.GRID } || s.contain.contains("layout") || s.contain.contains("paint") || s.contain == "strict" || s.contain == "content" ||
            (b.element != null && b.element?.parent === b.element?.document) || s.columnCount != null || s.columnWidth !is Len.Auto
    }

    // ------------------------------------------------------------------------------------------------
    // Block layout
    // ------------------------------------------------------------------------------------------------

    /**
     * Lay out [box] whose margins/padding/border are already resolved. Parent supplies y (border-box top, content-relative)
     * and the BFC position of the parent's content origin. Sets x,w,h.
     * [fixedW]: a forced border-box width (flex/grid items, shrink-to-fit results).
     */
    private var seq = 0
    @JvmField var nMemoSkipped = 0L

    /**
     * Lay out [box]. A box that is its own formatting context ([forceBfc], nothing in [bfc] yet: flex and grid items, table cells,
     * inline-blocks) is laid out the same way every time it is given the same width, height and mode, and flex layouts ask again and
     * again (a hypothetical size, then the real one, at every level of nesting). So such a box that was laid out with these inputs
     * last time, with nothing below it laid out since ([Box.touchedSeq]) and its own geometry as that layout left it, keeps what is
     * there. Not for boxes with out-of-flow descendants, which register with containing blocks outside.
     */
    fun layoutBlock(box: BlockBox, cbW: Double, bfc: FloatCtx, pBfcX: Double, pBfcY: Double, forceBfc: Boolean = false, fixedW: Double? = null, fixedH: Double? = null, shrink: Boolean = false) {
        // a box that makes its own formatting context (asked to by its parent, or by its style: flex and grid containers, flow-root, overflow, ...) lays
        // its content out without regard to where it sits; a table, and a box with a table below it, is left out (a table laid out again does not give what it gave
        // the first time: it reads what the last layout left)
        val memoable = memoEnabled && bfc.isEmpty() && (if (forceBfc) pBfcX == 0.0 && pBfcY == 0.0 else box.kind != Kind.TABLE && (oofMask(box) and TABLE_BELOW) == 0 && establishesBfc(box)) && (oofMask(box) and FIXED) == 0
        if (memoable) {
            val m = box.memo
            if (m != null && box.memoSeq == box.touchedSeq && m.cbW == cbW && m.fixedW == BlockMemo.bits(fixedW) && m.shrink == shrink && m.sameGeometry(box)) {
                val same = m.fixedH == BlockMemo.bits(fixedH)
                // a grid or flex item is laid out at its column width to find the row's height and again at that width with the row's height
                // as its own: for a box whose forced height reaches only its own height (not its children's layout) what is below is as it
                // should be, and only the height changes (out-of-flow boxes below it are placed against its height only if it is their containing block)
                val heightOnly = !same && heightOnlyOwn(box) && ((oofMask(box) and ANY_OOF) == 0 || !makesContainingBlock(box)) && (fixedH != null || !m.naturalH.isNaN())
                if (same || heightOnly) {
                    if (heightOnly) setForcedHeight(box, cbW, fixedW, fixedH, shrink, m)
                    if ((oofMask(box) and ABS_ESCAPES) != 0) reRegisterAbs(box)
                    val v = memoVerify
                    if (v != null) { v(box, "cbW=$cbW fixedW=$fixedW fixedH=$fixedH same=$same shrink=$shrink force=$forceBfc p=($pBfcX,$pBfcY) kind=${box.kind}") { layoutBlockNow(box, cbW, bfc, pBfcX, pBfcY, forceBfc, fixedW, fixedH, shrink) }; return }
                    nMemoSkipped++; return
                }
            }
        }
        memoMiss?.invoke(box, missReason(box, memoable, cbW, bfc, pBfcX, pBfcY, forceBfc, fixedW, fixedH, shrink))
        layoutBlockNow(box, cbW, bfc, pBfcX, pBfcY, forceBfc, fixedW, fixedH, shrink)
        val d = ++seq
        box.memoSeq = d
        var p: Box? = box
        while (p != null && p.touchedSeq < d) { p.touchedSeq = d; p = p.parent }
        box.memo = if (memoable) BlockMemo.of(box, cbW, fixedW, fixedH, shrink) else null
    }

    private fun missReason(box: BlockBox, memoable: Boolean, cbW: Double, bfc: FloatCtx, pBfcX: Double, pBfcY: Double, forceBfc: Boolean, fixedW: Double?, fixedH: Double?, shrink: Boolean): String {
        if (!memoEnabled) return "memo off"
        if (!memoable) {
            val mk = oofMask(box)
            return "not memoable: " + (if (!bfc.isEmpty()) "floats in the parent's context" else if (forceBfc && (pBfcX != 0.0 || pBfcY != 0.0)) "forced but placed in a context" else if (!forceBfc && box.kind == Kind.TABLE) "table"
                else if (!forceBfc && !establishesBfc(box)) "in the parent's formatting context (${box.kind})" else if (mk and TABLE_BELOW != 0 && !forceBfc) "table below" else if (mk and FIXED != 0) "fixed box below" else "abspos below with its containing block above")
        }
        val m = box.memo ?: return "first layout of this box (${box.kind})"
        if (box.memoSeq != box.touchedSeq) return "something below was laid out since (${box.kind})"
        if (m.cbW != cbW) return "other containing width (${box.kind}, ${box.parent?.let { (it as? BlockBox)?.kind }} parent)"
        if (m.fixedW != BlockMemo.bits(fixedW)) return "other forced width (${box.kind}, ${box.parent?.let { (it as? BlockBox)?.kind }} parent, ${if (fixedW == null) "now none" else "now set"})"
        if (m.shrink != shrink) return "other shrink-to-fit"
        if (!m.sameGeometry(box)) return "own geometry changed since"
        if (m.fixedH != BlockMemo.bits(fixedH)) return "other forced height (${box.kind}${if (fixedH == null) ", natural unknown" else ""}${if ((oofMask(box) and ANY_OOF) != 0 && makesContainingBlock(box)) ", containing block of oof below" else ""})"
        return "?"
    }

    /** True if [layoutBlockNow] uses a forced height ([fixedH]) only for the box's own height, not for laying out its children (flex and grid boxes pass it on; a table ignores it). */
    private fun heightOnlyOwn(b: BlockBox) = when (b.kind) {
        Kind.BLOCK, Kind.FLOW_ROOT -> !b.isFlowButton
        Kind.TABLE_CELL, Kind.TABLE_CAPTION, Kind.TABLE_ROW, Kind.TABLE_ROW_GROUP, Kind.RUBY -> true
        else -> false
    }
    /** What [layoutBlockNow] ends with when the content is already laid out: the border box takes the forced height (never below its padding and borders), or the height the content gave when none is forced. */
    private fun setForcedHeight(box: BlockBox, cbW: Double, fixedW: Double?, fixedH: Double?, shrink: Boolean, m: BlockMemo) {
        val vPad = box.pt + box.pb + box.bt + box.bb
        box.h = if (fixedH != null) max(0.0, fixedH - vPad) + vPad else m.naturalH   // forced, or back to what the content gives
        val d = ++seq
        box.memoSeq = d
        var p: Box? = box
        while (p != null && p.touchedSeq < d) { p.touchedSeq = d; p = p.parent }
        box.memo = BlockMemo.of(box, cbW, fixedW, fixedH, shrink, m.naturalH)
    }

    /**
     * The out-of-flow boxes below [b], as bits ([Box.oofBelow], cached): [ABS_ESCAPES] some absolutely positioned box whose containing block is above [b] (it
     * registers with that outer box: a skipped layout registers it again, [reRegisterAbs]), [FIXED] some `fixed` box (always placed from the root, by the document position of its
     * parent), [ANY_OOF] any at all (their geometry may depend on [b]'s own height), [TABLE_BELOW] a table. Absolutely positioned boxes whose containing block is [b] or below are laid out
     * inside [b]'s own layout and stay as it left them.
     */
    private fun oofMask(b: Box): Int {
        if (b.oofBelow != 0) return b.oofBelow
        var m = 0
        for (i in b.children.indices) {
            val c = b.children[i]
            if (c.isOutOfFlow) m = m or ANY_OOF or (if (c.style.position == "fixed") FIXED else ABS_ESCAPES)
            if (c is BlockBox && c.kind == Kind.TABLE) m = m or TABLE_BELOW
            m = m or (oofMask(c) and (FIXED or ABS_ESCAPES or ANY_OOF or TABLE_BELOW))
        }
        if (m and ABS_ESCAPES != 0 && makesContainingBlock(b)) m = m and ABS_ESCAPES.inv()
        b.oofBelow = m or COMPUTED
        return b.oofBelow
    }
    /**
     * What a layout of [b] would have done outside [b]: its absolutely positioned descendants whose containing block is above it register
     * with that block (which lays them out when it is done), with the static position the last layout gave them.
     */
    private fun reRegisterAbs(b: Box) {
        for (c in b.children) {
            if (c.isOutOfFlow) { if (c.style.position != "fixed") registerAbs(b, c, c.staticX, c.staticY) }
            else if ((oofMask(c) and ABS_ESCAPES) != 0) reRegisterAbs(c)
        }
    }
    /** The boxes [layoutBlockNow] puts on [cbStack] for their absolutely positioned descendants. */
    private fun makesContainingBlock(b: Box): Boolean {
        if (b !is BlockBox) return false
        val s = b.style
        return s.isPositioned || s.transform.isNotEmpty() || b.parent == null || s.filter != "none" || s.contain.contains("paint") || s.contain.contains("layout")
    }

    private fun layoutBlockNow(box: BlockBox, cbW: Double, bfc: FloatCtx, pBfcX: Double, pBfcY: Double, forceBfc: Boolean, fixedW: Double?, fixedH: Double?, shrink: Boolean) {
        nBlocks++
        blockHook?.invoke(box)
        val s = box.style
        box.buttonContentOffset = 0.0
        resolveBox(box, cbW)
        when (box.kind) {
            Kind.TABLE -> {
                // a positioned (or transformed...) table is the containing block of its absolutely positioned descendants, as any block is below
                val st = box.style
                val cbOfAbs = st.isPositioned || st.transform.isNotEmpty() || st.filter != "none" || st.contain.contains("paint") || st.contain.contains("layout")
                if (cbOfAbs) cbStack.add(box)
                layoutTableBox(box, cbW, bfc, pBfcX, pBfcY, fixedW)
                if (cbOfAbs) { cbStack.removeAt(cbStack.size - 1); layoutAbsolute(box) }
                return
            }
            else -> {}
        }
        // ---- width
        val extraH = box.pl + box.pr + box.bl + box.br
        var bw: Double   // border-box width
        val availForAuto = cbW - box.ml - box.mr
        val isReplacedLike = false
        val widthSpec = s.width
        fun contentToBorder(c: Double) = if (s.borderBoxSizing) c else c + extraH
        fun borderToContent(b: Double) = if (s.borderBoxSizing) b - 0.0 else b - extraH
        if (fixedW != null) bw = fixedW
        else if (widthSpec is Len.Auto || widthSpec is Len.Keyword) {
            val kw = (widthSpec as? Len.Keyword)?.name
            bw = when {
                kw == "min-content" -> minContent(box) + extraH
                kw == "max-content" -> maxContent(box) + extraH
                kw == "fit-content" -> min(max(minContent(box) + extraH, availForAuto), maxContent(box) + extraH)
                shrink || (box.isFloat || box.inlineLevel || (box.isOutOfFlow)) && kw != "stretch" -> min(max(minContent(box) + extraH, availForAuto), maxContent(box) + extraH)
                else -> availForAuto
            }
            if (!(box.autoML || box.autoMR) && !shrink && kw == null && !box.isFloat && !box.inlineLevel && !box.isOutOfFlow) bw = availForAuto
        } else {
            val cw = widthSpec.resolve(cbW)
            bw = if (s.borderBoxSizing) cw else cw + extraH
        }
        // min/max
        val maxW = s.maxWidth?.let { mw -> if (mw is Len.Keyword) null else mw.resolve(cbW).let { if (s.borderBoxSizing) it else it + extraH } }
        val minW = s.minWidth.let { mw -> if (mw is Len.Auto || mw is Len.Keyword) 0.0 else mw.resolve(cbW).let { if (s.borderBoxSizing) it else it + extraH } }
        if (fixedW == null) {
            if (maxW != null && bw > maxW) bw = maxW
            if (bw < minW) bw = minW
        }
        bw = max(bw, extraH)
        // auto margins / over-constrained
        val rem = cbW - bw - box.ml - box.mr
        val inFlexOrGrid = (box.parent as? BlockBox)?.kind.let { it == Kind.FLEX || it == Kind.GRID }
        if (!inFlexOrGrid && (!box.isFloat && !box.inlineLevel && !box.isOutOfFlow && fixedW == null || (fixedW != null && (box.autoML || box.autoMR)))) {
            if (box.autoML && box.autoMR) { val half = max(0.0, rem) / 2; box.ml = half; box.mr = half }
            else if (box.autoML) box.ml = max(0.0, rem)
            else if (box.autoMR) box.mr = max(0.0, rem)
            else if (s.direction == "rtl" && rem != 0.0) box.ml += rem
            else if (rem != 0.0 && fixedW == null) box.mr += rem
        }
        box.w = bw
        box.x = box.ml
        val contentW = max(0.0, bw - extraH)

        // ---- establishing contexts
        val ownBfc = forceBfc || establishesBfc(box)
        val myBfc = if (ownBfc) FloatCtx() else bfc
        val myBfcX: Double; val myBfcY: Double
        if (ownBfc) { myBfcX = 0.0; myBfcY = 0.0 }
        else { myBfcX = pBfcX + box.x + box.contentX; myBfcY = pBfcY + box.y + box.contentY }
        val pushedCb = box.style.isPositioned || box.style.transform.isNotEmpty() || box.parent == null || s.filter != "none" || s.contain.contains("paint") || s.contain.contains("layout")
        if (pushedCb) cbStack.add(box)

        val hSpec = s.height
        val explicitH: Double? = if (fixedH != null) borderToContentH(box, fixedH) else
            if (hSpec is Len.Auto || hSpec is Len.Keyword || (hSpec.hasPct && !percentHeightResolvable(box))) null
            else (hSpec.resolve(percentBaseHeight(box))).let { if (s.borderBoxSizing) it - (box.pt + box.pb + box.bt + box.bb) else it }
        val vPad = box.pt + box.pb + box.bt + box.bb
        val minH = s.minHeight.let { m -> if (m is Len.Auto || m is Len.Keyword || (m.hasPct && !percentHeightResolvable(box))) 0.0 else m.resolve(percentBaseHeight(box)).let { if (s.borderBoxSizing) it - vPad else it } }
        val maxH = s.maxHeight?.let { m -> if (m is Len.Keyword || (m.hasPct && !percentHeightResolvable(box))) null else m.resolve(percentBaseHeight(box)).let { if (s.borderBoxSizing) it - vPad else it } }
        // ---- content
        var contentH = 0.0
        when (box.kind) {
            Kind.FLEX -> contentH = layoutFlex(box, contentW, explicitH, if (fixedH == null) minH else 0.0, if (fixedH == null) maxH else null)
            Kind.GRID -> contentH = layoutGrid(box, contentW, explicitH)
            Kind.TABLE_CELL, Kind.TABLE_CAPTION, Kind.BLOCK, Kind.FLOW_ROOT, Kind.TABLE_ROW, Kind.TABLE_ROW_GROUP, Kind.TABLE_COLUMN, Kind.RUBY, Kind.TABLE -> {
                contentH = if (box.inlineContent) layoutInlineContent(box, contentW, myBfc, myBfcX, myBfcY, ownBfc)
                else layoutBlockFlow(box, contentW, myBfc, myBfcX, myBfcY, ownBfc)
            }
        }
        // marker
        layoutMarker(box)

        // ---- height
        var bh: Double
        var ch = explicitH ?: contentH
        if (ownBfc && explicitH == null) ch = max(ch, myBfc.bottom() - 0.0).let { if (box.kind == Kind.BLOCK || box.kind == Kind.FLOW_ROOT || box.kind == Kind.TABLE_CELL) it else ch }
        if (explicitH == null && s.aspectRatio != null && s.width !is Len.Auto) ch = max(ch, contentW / s.aspectRatio!!)
        else if (explicitH == null && s.aspectRatio != null && contentH == 0.0) ch = contentW / s.aspectRatio!!
        // min/max height
        if (fixedH == null) { if (maxH != null && ch > maxH) ch = maxH; if (ch < minH) ch = minH }
        ch = max(0.0, ch)
        bh = ch + vPad
        box.h = bh
        if (box.isFlowButton) {
            // Flow buttons center their contents within the content box. Insets on positioned
            // descendants still resolve against their normal containing block.
            box.buttonContentOffset = max(0.0, ch - max(contentH, myBfc.bottom())) / 2
            box.baselineOffset = box.baselineOffset?.plus(box.buttonContentOffset)
            box.lastBaselineOffset = box.lastBaselineOffset?.plus(box.buttonContentOffset)
        }
        box.scrollH = contentH + vPad + box.buttonContentOffset
        box.scrollW = max(contentW, box.scrollW)

        // ---- positioned descendants whose containing block is this box
        if (pushedCb) {
            cbStack.removeAt(cbStack.size - 1)
            layoutAbsolute(box)
        }
        // relative offset
        applyRelative(box, cbW)
    }

    private fun borderToContentH(box: Box, bh: Double) = max(0.0, bh - box.pt - box.pb - box.bt - box.bb)

    private val heightBases = ArrayList<Double?>()
    private fun percentHeightResolvable(box: Box): Boolean {
        val p = box.parent as? BlockBox ?: return true // root: viewport
        if (box.isOutOfFlow) return true
        val ps = p.style
        return explicitHeightOf(p) != null
    }
    private fun explicitHeightOf(p: BlockBox): Double? {
        val h = p.style.height
        if (h is Len.Auto || h is Len.Keyword) {
            if (p.parent == null) return vh
            if (p.kind == Kind.FLEX || p.kind == Kind.GRID) return null
            return null
        }
        if (h.hasPct) { val pp = p.parent as? BlockBox ?: return h.resolve(vh); return explicitHeightOf(pp)?.let { h.resolve(it) } }
        return h.resolve(0.0).let { if (p.style.borderBoxSizing) it - p.pt - p.pb - p.bt - p.bb else it }
    }
    /** The definite height a percentage `height` of [box] is a percentage of (its parent's own height), or null while that is auto. */
    internal fun definitePercentBase(box: Box): Double? {
        if (box.isOutOfFlow) return null
        val p = box.parent as? BlockBox ?: return null
        return explicitHeightOf(p)
    }
    private fun percentBaseHeight(box: Box): Double {
        if (box.isOutOfFlow) return (box.containingBlock?.let { cb -> cb.h - cb.bt - cb.bb } ?: vh)
        val p = box.parent as? BlockBox ?: return vh
        return explicitHeightOf(p) ?: 0.0
    }

    private fun applyRelative(box: Box, cbW: Double) {
        val s = box.style
        if (s.position != "relative" && s.position != "sticky") return
        if (s.position == "sticky") return
        var dx = 0.0; var dy = 0.0
        if (!s.left.isAuto) dx = s.left.resolve(cbW) else if (!s.right.isAuto) dx = -s.right.resolve(cbW)
        if (!s.top.isAuto) dy = s.top.resolve(cbW) else if (!s.bottom.isAuto) dy = -s.bottom.resolve(cbW)
        box.relX = dx; box.relY = dy
    }

    // ------------------------------------------------------------------------------------------------
    // Block flow (children are blocks)
    // ------------------------------------------------------------------------------------------------

    private fun isCollapsibleParentTop(b: BlockBox, ownBfc: Boolean) = !ownBfc && b.bt == 0.0 && b.pt == 0.0 && b.kind == Kind.BLOCK
    private fun isCollapsibleParentBottom(b: BlockBox, ownBfc: Boolean) = !ownBfc && b.bb == 0.0 && b.pb == 0.0 && b.kind == Kind.BLOCK && b.style.height is Len.Auto && b.style.minHeight.let { it is Len.Auto || (it is Len.Abs && it.px == 0.0 && it.pct == 0.0) }

    private fun inFlowBlockChildren(b: BlockBox) = b.children.filter { !it.isOutOfFlow && !it.isFloat }

    /** Does an element have any content (border/padding/height/line boxes) preventing margin collapse-through? */
    private fun isEmptyBlock(b: Box): Boolean {
        if (b !is BlockBox) return false
        if (b.kind != Kind.BLOCK || b.bt != 0.0 || b.bb != 0.0 || b.pt != 0.0 || b.pb != 0.0) return false
        if (!(b.style.height is Len.Auto || b.style.height.let { it is Len.Abs && it.px == 0.0 && it.pct == 0.0 })) return false
        if (b.style.minHeight.let { !(it is Len.Auto || it is Len.Abs && it.px == 0.0 && it.pct == 0.0) }) return false
        if (b.style.clipsOverflow || b.inlineLevel || b.style.display == "flow-root") return false
        if (b.inlineContent) return b.children.isEmpty() || b.children.all { it is TextBox && it.text.isBlank() && !TextUtil.preservesSpaces(it.style.whiteSpace) || it.isOutOfFlow || (it is Box && it.isFloat && false) } && b.marker == null
        return b.children.all { isEmptyBlock(it) || it.isOutOfFlow || it.isFloat }
    }

    /** Effective top margin set of [b] including collapse through its first child chain. */
    private fun effTop(b: BlockBox, cbW: Double, depth: Int = 0): MC {
        resolveBoxQuick(b, cbW)
        val mc = MC.of(b.mt)
        if (depth > 40) return mc
        if (b.inlineContent || !isCollapsibleParentTop(b, establishesBfc(b))) { if (isEmptyBlock(b)) mc.merge(MC.of(b.mb)); return mc }
        val first = b.children.firstOrNull { !it.isOutOfFlow && !it.isFloat }
        if (first is BlockBox && !first.inlineLevel && first.style.clear == "none") {
            val innerW = max(0.0, cbW - b.ml - b.mr - b.pl - b.pr - b.bl - b.br)
            mc.merge(effTop(first, innerW, depth + 1))
        } else if (first is ReplacedBox && !first.inlineLevel) { }
        if (isEmptyBlock(b)) mc.merge(MC.of(b.mb))
        return mc
    }
    private fun effBottom(b: BlockBox, cbW: Double, depth: Int = 0): MC {
        resolveBoxQuick(b, cbW)
        val mc = MC.of(b.mb)
        if (depth > 40) return mc
        if (b.inlineContent || !isCollapsibleParentBottom(b, establishesBfc(b))) return mc
        val kids = inFlowBlockChildren(b)
        val last = kids.lastOrNull()
        if (last is BlockBox && !last.inlineLevel) {
            val innerW = max(0.0, cbW - b.ml - b.mr - b.pl - b.pr - b.bl - b.br)
            mc.merge(effBottom(last, innerW, depth + 1))
        }
        return mc
    }
    private fun resolveBoxQuick(b: Box, cbW: Double) = resolveBox(b, cbW)

    fun layoutBlockFlow(box: BlockBox, contentW: Double, bfc: FloatCtx, bfcX: Double, bfcY: Double, ownBfc: Boolean): Double {
        var cursor = 0.0
        var pending = MC()   // bottom margin of previous sibling still collapsing
        var first = true
        val collapseTop = isCollapsibleParentTop(box, ownBfc)
        val collapseBottom = isCollapsibleParentBottom(box, ownBfc)
        val kids = box.children
        val flowKids = kids.filter { !it.isOutOfFlow && !it.isFloat }
        var lastFlowKid: Box? = flowKids.lastOrNull()
        val marker = box.marker
        for (c in kids) {
            if (c.isOutOfFlow) { registerAbs(box, c, 0.0, cursor + pending.value); continue }
            if (c.isFloat) { layoutFloat(c, box, contentW, bfc, bfcX, bfcY, cursor + pending.value, ownBfc); continue }
            if (c is ReplacedBox) { // block-level replaced
                resolveBox(c, contentW)
                sizeReplaced(c, contentW)
                val gap = if (first && collapseTop) 0.0 else MC().merge(pending).add(c.mt).value.let { if (first) c.mt else it }
                cursor += gap; pending = MC()
                c.y = cursor
                c.x = c.ml + if (c.autoML || c.autoMR) autoOffset(c, contentW) else 0.0
                cursor += c.h
                pending = MC.of(c.mb)
                first = false
                continue
            }
            val cb = c as? BlockBox ?: continue
            resolveBox(cb, contentW)
            val top = effTop(cb, contentW)
            var gap: Double
            if (first) {
                if (collapseTop) { gap = 0.0; /* parent absorbs */ pending = MC() }
                else gap = top.value
            } else {
                gap = MC().merge(pending).merge(top).value
            }
            first = false
            cursor += gap
            // clearance
            if (cb.style.clear != "none" && !bfc.isEmpty()) {
                val clearY = bfc.clearY(cb.style.clear) - bfcY
                if (clearY > cursor) cursor = clearY
            }
            // BFC-establishing blocks avoid floats
            val beside = ownBfcLike(cb) && !bfc.isEmpty()
            if (isEmptyBlock(cb)) {
                // collapse through: position at cursor, zero height; margins merge with neighbours
                cb.y = cursor; cb.h = 0.0; cb.x = cb.ml; cb.w = max(0.0, contentW - cb.ml - cb.mr)
                layoutBlock(cb, contentW, bfc, bfcX, bfcY, fixedH = null)
                if (cb.h == 0.0) { pending = MC().merge(pending).merge(top).merge(MC.of(cb.mb)); cursor -= gap; if (pending.value != 0.0 || true) { /* positioned at cursor */ }; continue }
            }
            cb.y = cursor
            if (beside) placeBesideFloats(cb, contentW, bfc, bfcX, bfcY)
            else layoutBlock(cb, contentW, bfc, bfcX, bfcY)
            cursor = cb.y + cb.h
            pending = effBottom(cb, contentW)
            if (cb === lastFlowKid) { /* handled at end */ }
        }
        // end: bottom margin
        if (collapseBottom && lastFlowKid != null) {
            // parent's bottom margin absorbs the pending margin; box.mb effective is computed by parent via effBottom
        } else cursor += pending.value
        if (flowKids.isEmpty() && marker != null && box.kind == Kind.BLOCK) cursor = max(cursor, 0.0)
        return max(cursor, if (ownBfc) 0.0 else 0.0)
    }

    private fun ownBfcLike(b: BlockBox) = b.style.clipsOverflow || b.kind == Kind.TABLE || b.kind == Kind.FLEX || b.kind == Kind.GRID || b.style.display == "flow-root" || b.kind == Kind.FLOW_ROOT

    private fun autoOffset(c: Box, contentW: Double): Double {
        val rem = contentW - c.w - c.ml - c.mr
        if (rem <= 0) return 0.0
        return if (c.autoML && c.autoMR) rem / 2 else if (c.autoML) rem else 0.0
    }

    private fun placeBesideFloats(cb: BlockBox, contentW: Double, bfc: FloatCtx, bfcX: Double, bfcY: Double) {
        // find y where the box fits next to floats
        var y = cb.y
        val outerMin = minContent(cb) + cb.pl + cb.pr + cb.bl + cb.br + cb.ml + cb.mr
        val specified = cb.style.width.let { it !is Len.Auto }
        while (true) {
            val l = bfc.leftEdge(bfcY + y, 1.0, bfcX) - bfcX
            val r = bfc.rightEdge(bfcY + y, 1.0, bfcX + contentW) - bfcX
            val avail = r - l
            if (avail >= outerMin - 0.01 || bfc.nextEdge(bfcY + y) == null) {
                cb.y = y
                val w = if (specified) null else avail - cb.ml - cb.mr
                layoutBlock(cb, avail, bfc, bfcX + l, bfcY, fixedW = w)
                cb.x += l
                return
            }
            y = bfc.nextEdge(bfcY + y)!! - bfcY
        }
    }

    // ---- floats
    fun layoutFloat(c: Box, parent: BlockBox, contentW: Double, bfc: FloatCtx, bfcX: Double, bfcY: Double, atY: Double, ownBfc: Boolean) {
        resolveBox(c, contentW)
        if (c is BlockBox) layoutBlock(c, contentW, bfc, bfcX, bfcY, forceBfc = true, shrink = true) else if (c is ReplacedBox) sizeReplaced(c, contentW)
        val mw = c.w + c.ml + c.mr; val mh = c.h + c.mt + c.mb
        var minY = bfcY + atY
        if (c.style.clear != "none") minY = max(minY, bfc.clearY(c.style.clear))
        val left = c.style.float == "left" || c.style.float == "inline-start"
        val fr = bfc.place(mw, mh, left, minY, bfcX, bfcX + contentW, c)
        c.x = fr.x - bfcX + c.ml
        c.y = fr.y - bfcY + c.mt
    }

    // ------------------------------------------------------------------------------------------------
    // Absolute positioning
    // ------------------------------------------------------------------------------------------------

    /** Inline boxes' line-span rectangles (relative to their block container content origin). */
    val inlineRects = java.util.IdentityHashMap<InlineBox, DoubleArray>()
    val inlineContainer = java.util.IdentityHashMap<InlineBox, BlockBox>()

    fun registerAbs(parent: Box, c: Box, sx: Double, sy: Double) {
        c.staticX = sx; c.staticY = sy
        c.isFixedPos = c.style.position == "fixed"
        if (!c.isFixedPos) {
            // nearest positioned inline ancestor (inside the current block container) acts as containing block
            var p: Box? = c.parent
            while (p != null && p is InlineBox) { if (p.style.isPositioned || p.style.transform.isNotEmpty()) { c.inlineCb = p; break }; p = p.parent }
        }
        val cb = if (c.isFixedPos) rootBox else cbStack.lastOrNull() ?: rootBox
        c.containingBlock = cb
        if (c.parent == null) c.parent = parent
        if (!cb.abspos.contains(c)) cb.abspos.add(c)
    }

    /** Document-space position of b's border-box origin. */
    fun docPos(b: Box): Pair<Double, Double> {
        var x = 0.0; var y = 0.0; var c: Box? = b
        while (c != null) { x += c.x; y += c.y; val p = c.parent; if (p != null) { x += p.childOffsetX; y += p.childOffsetY }; c = p }
        return x to y
    }

    private fun layoutAbsolute(cb: BlockBox) {
        // laying one out can add more to this list (a fixed box inside an absolute one has the root as its containing block): go on until none is left
        while (cb.abspos.isNotEmpty()) {
            val list = cb.abspos.toList(); cb.abspos.clear()
            for (a in list) layoutAbsBox(cb, a)
        }
    }

    fun layoutAbsBox(cb: BlockBox, a: Box) {
        val s = a.style
        val fixed = a.isFixedPos
        val (cbDocX, cbDocY) = docPos(cb)
        // containing block = padding box of cb (viewport for fixed / root)
        val isIcb = fixed || cb.parent == null
        var cbX = if (isIcb) 0.0 else cbDocX + cb.bl
        var cbY = if (isIcb) 0.0 else cbDocY + cb.bt
        var cbW = if (isIcb) vw else cb.w - cb.bl - cb.br
        var cbH = if (isIcb) vh else cb.h - cb.bt - cb.bb
        val icb = a.inlineCb
        val rect = icb?.let { inlineRects[it] }
        val container = icb?.let { inlineContainer[it] }
        if (icb != null && rect != null && container != null) {
            val (bx, by) = docPos(container)
            cbX = bx + container.childOffsetX + rect[0] + icb.bl; cbY = by + container.childOffsetY + rect[1] + icb.bt
            cbW = max(0.0, rect[2] - rect[0] - icb.bl - icb.br); cbH = max(0.0, rect[3] - rect[1] - icb.bt - icb.bb)
        }
        resolveBox(a, cbW)
        val parent = a.parent!!
        val (pdx, pdy) = docPos(parent)
        val parentOriginX = pdx + parent.childOffsetX; val parentOriginY = pdy + parent.childOffsetY
        val staticX = parentOriginX + a.staticX - cbX
        val staticY = parentOriginY + a.staticY - cbY
        val left = s.left; val right = s.right; val top = s.top; val bottom = s.bottom
        val hPad = a.pl + a.pr + a.bl + a.br; val vPad = a.pt + a.pb + a.bt + a.bb
        var bw: Double? = null
        val specW = s.width
        if (a is ReplacedBox) { sizeReplaced(a, cbW); bw = a.w }
        else if (specW !is Len.Auto && specW !is Len.Keyword) bw = specW.resolve(cbW).let { if (s.borderBoxSizing) it else it + hPad }
        else if (!left.isAuto && !right.isAuto) bw = cbW - left.resolve(cbW) - right.resolve(cbW) - a.ml - a.mr
        if (a is BlockBox) {
            if (bw == null) {
                val avail = cbW - (if (left.isAuto) 0.0 else left.resolve(cbW)) - (if (right.isAuto) 0.0 else right.resolve(cbW)) - a.ml - a.mr
                bw = min(max(minContent(a) + hPad, avail), maxContent(a) + hPad)
            }
            s.maxWidth?.let { if (it !is Len.Keyword) bw = min(bw!!, it.resolve(cbW).let { v -> if (s.borderBoxSizing) v else v + hPad }) }
            s.minWidth.let { if (it !is Len.Auto && it !is Len.Keyword) bw = max(bw!!, it.resolve(cbW).let { v -> if (s.borderBoxSizing) v else v + hPad }) }
        }
        val bwv = bw ?: a.w
        var ml = a.ml; var mr = a.mr
        if (!left.isAuto && !right.isAuto && (a.autoML || a.autoMR)) {
            val rem = cbW - left.resolve(cbW) - right.resolve(cbW) - bwv - (if (a.autoML) 0.0 else ml) - (if (a.autoMR) 0.0 else mr)
            if (a.autoML && a.autoMR) { ml = max(0.0, rem) / 2; mr = max(0.0, rem) / 2 } else if (a.autoML) ml = rem else mr = rem
        }
        val xPos = when {
            !left.isAuto -> left.resolve(cbW) + ml
            !right.isAuto -> cbW - right.resolve(cbW) - mr - bwv
            else -> staticX + ml
        }
        var bh: Double? = null
        val specH = s.height
        if (specH !is Len.Auto && specH !is Len.Keyword) bh = specH.resolve(cbH).let { if (s.borderBoxSizing) it else it + vPad }
        else if (!top.isAuto && !bottom.isAuto && a is BlockBox) bh = cbH - top.resolve(cbH) - bottom.resolve(cbH) - a.mt - a.mb
        if (a is BlockBox) {
            layoutBlock(a, cbW, FloatCtx(), 0.0, 0.0, forceBfc = true, fixedW = bwv, fixedH = bh)
        } else if (a is ReplacedBox) { a.w = bwv; if (bh != null) a.h = bh }
        a.ml = ml; a.mr = mr
        val bhv = a.h
        var mt = a.mt; var mb = a.mb
        if (!top.isAuto && !bottom.isAuto && (a.autoMT || a.autoMB)) {
            val rem = cbH - top.resolve(cbH) - bottom.resolve(cbH) - bhv - (if (a.autoMT) 0.0 else mt) - (if (a.autoMB) 0.0 else mb)
            if (a.autoMT && a.autoMB) { mt = max(0.0, rem) / 2; mb = max(0.0, rem) / 2 } else if (a.autoMT) mt = rem else mb = rem
        }
        val yPos = when {
            !top.isAuto -> top.resolve(cbH) + mt
            !bottom.isAuto -> cbH - bottom.resolve(cbH) - mb - bhv
            else -> staticY + mt
        }
        a.mt = mt; a.mb = mb
        // doc position of border box = cbX + xPos; convert to parent's child-origin space
        a.x = cbX + xPos - parentOriginX
        a.y = cbY + yPos - parentOriginY
    }

    // ------------------------------------------------------------------------------------------------
    // Markers
    // ------------------------------------------------------------------------------------------------
    private fun layoutMarker(box: BlockBox) {
        val m = box.marker ?: return
        val font = fontOf(m.style)
        if (m.imageUrl != null) { val im = res.image(m.imageUrl); m.markerW = im?.width ?: 0.0; m.markerH = im?.height ?: 0.0 }
        else { m.markerW = measurer.width(m.text ?: "", font); m.markerH = m.style.lineHeightPx }
        m.x = 0.0; m.y = 0.0
    }

    // ------------------------------------------------------------------------------------------------
    // Replaced elements
    // ------------------------------------------------------------------------------------------------
    fun sizeReplaced(r: ReplacedBox, cbW: Double) {
        val s = r.style
        resolveBox(r, cbW)
        val extraH = r.pl + r.pr + r.bl + r.br; val extraV = r.pt + r.pb + r.bt + r.bb
        var iw = r.intrinsicW; var ih = r.intrinsicH
        when (r.kind) {
            ReplacedKind.INPUT -> { val sz = controlSize(r); iw = sz.first; ih = sz.second }
            ReplacedKind.TEXTAREA -> {
                val e = r.element!!
                val cols = e.getAttribute("cols")?.toIntOrNull() ?: 20; val rows = e.getAttribute("rows")?.toIntOrNull() ?: 2
                val f = fontOf(s); iw = cols * measurer.width("0", f) + 8; ih = rows * s.lineHeightPx + 6
            }
            ReplacedKind.SELECT -> {
                val e = r.element!!; val f = fontOf(s)
                val opts = e.descendants().filter { it.isHtml("option") }.toList()
                val tw = opts.maxOfOrNull { measurer.width(Scan.collapseWs(it.textContent.trim()), f) } ?: 0.0
                val size = e.getAttribute("size")?.toIntOrNull() ?: 1
                iw = tw + 28
                ih = if (size > 1 || e.hasAttribute("multiple")) max(size, 4) * (s.lineHeightPx + 2) + 2 else s.lineHeightPx + 6
            }
            ReplacedKind.PROGRESS -> { iw = 160.0; ih = 16.0 }
            ReplacedKind.METER -> { iw = 80.0; ih = 16.0 }
            ReplacedKind.AUDIO -> { iw = 300.0; ih = 54.0 }
            else -> {}
        }
        val wSpec = s.width; val hSpec = s.height
        var w: Double? = if (wSpec is Len.Auto || wSpec is Len.Keyword) null else wSpec.resolve(cbW).let { if (s.borderBoxSizing) it - extraH else it }
        var h: Double? = if (hSpec is Len.Auto || hSpec is Len.Keyword || hSpec.hasPct && !percentHeightResolvable(r)) null else hSpec.resolve(percentBaseHeight(r)).let { if (s.borderBoxSizing) it - extraV else it }
        val ratio = s.aspectRatio ?: (if (iw != null && ih != null && ih > 0 && iw > 0) iw / ih else null)
        if (w == null && h == null && r.ratioOnly && cbW > 0.0 && s.aspectRatio == null && !inShrinkToFit(r)) {
            // viewBox only: the ratio is known, the size is not: as wide as the containing block, as in browsers
            w = max(0.0, cbW - r.ml - r.mr - extraH)
        }
        if (w == null && h == null) {
            w = iw; h = ih
            if (w == null && h != null && ratio != null) w = h * ratio
            if (h == null && w != null && ratio != null) h = w / ratio
            if (w == null) w = if (r.kind == ReplacedKind.IMAGE || r.kind == ReplacedKind.SVG) min(300.0, cbW) else 300.0
            if (h == null) h = if (ratio != null) w / ratio else 150.0
        } else if (w == null) { w = if (ratio != null) h!! * ratio else iw ?: 300.0 }
        else if (h == null) { h = if (ratio != null) w / ratio else ih ?: 150.0 }
        // max/min constraints (preserve ratio)
        var ww = w!!; var hh = h!!
        // cbW == 0 is the intrinsic-size probe (shrink-to-fit, table cells): percentage limits have no base there and must not collapse the image
        val maxW = s.maxWidth?.let { if (it is Len.Keyword || (it.hasPct && cbW <= 0.0)) null else it.resolve(cbW).let { v -> if (s.borderBoxSizing) v - extraH else v } }
        val minW = s.minWidth.let { if (it is Len.Auto || it is Len.Keyword || (it.hasPct && cbW <= 0.0)) 0.0 else it.resolve(cbW).let { v -> if (s.borderBoxSizing) v - extraH else v } }
        val maxH = s.maxHeight?.let { if (it is Len.Keyword || it.hasPct) null else it.resolve(0.0).let { v -> if (s.borderBoxSizing) v - extraV else v } }
        val minH = s.minHeight.let { if (it is Len.Auto || it is Len.Keyword || it.hasPct) 0.0 else it.resolve(0.0).let { v -> if (s.borderBoxSizing) v - extraV else v } }
        val autoBoth = (wSpec is Len.Auto) && (hSpec is Len.Auto)
        if (maxW != null && ww > maxW) { val k = maxW / ww; ww = maxW; if (hSpec is Len.Auto || autoBoth) hh *= k }
        if (maxH != null && hh > maxH) { val k = maxH / hh; hh = maxH; if (wSpec is Len.Auto) ww *= k }
        if (ww < minW) { val k = minW / max(ww, 0.0001); ww = minW; if (hSpec is Len.Auto) hh *= k }
        if (hh < minH) { val k = minH / max(hh, 0.0001); hh = minH; if (wSpec is Len.Auto) ww *= k }
        // auto-width replaced in a narrower container (block-level images with max-width:100% done by CSS)
        r.w = ww + extraH; r.h = hh + extraV
        // `position: relative` on an image (reCAPTCHA's challenge tiles are one big image shifted by percentages inside a clipping box)
        applyRelative(r, cbW)
    }

    /** True if [r] sits (at any depth) in a box whose width comes from its content: a table cell, a float, an absolutely positioned or inline-level box, a flex or grid item. */
    private fun inShrinkToFit(r: Box): Boolean {
        var c: Box = r
        while (true) {
            val p = c.parent ?: return false
            if (p is BlockBox) {
                val st = p.style
                if (p.kind == Kind.TABLE_CELL || p.kind == Kind.FLEX || p.kind == Kind.GRID && c === r) return true
                if (st.float != "none" || st.position == "absolute" || st.position == "fixed" || st.display.startsWith("inline")) return true
                val pp = p.parent
                if (pp is BlockBox && (pp.kind == Kind.FLEX || pp.kind == Kind.GRID)) return true
            }
            c = p
        }
    }

    fun controlSize(r: ReplacedBox): Pair<Double, Double> {
        val e = r.element!!; val s = r.style; val f = fontOf(s)
        val type = (e.getAttribute("type") ?: "text").lowercase()
        val lh = s.lineHeightPx
        return when (type) {
            "checkbox", "radio" -> 13.0 to 13.0
            "button", "submit", "reset" -> {
                val label = e.getAttribute("value") ?: if (type == "submit") "Submit" else if (type == "reset") "Reset" else ""
                (measurer.width(label, f) + 0.0) to lh
            }
            "image" -> (r.intrinsicW ?: 0.0) to (r.intrinsicH ?: 0.0)
            "range" -> 129.0 to 16.0
            "color" -> 50.0 to 27.0
            "file" -> (measurer.width("Choose File  No file chosen", f)) to lh
            else -> {
                val size = e.getAttribute("size")?.toIntOrNull() ?: 20
                (size * measurer.width("0", f) * 0.97) to lh
            }
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Intrinsic sizes (content-box widths)
    // ------------------------------------------------------------------------------------------------
    fun minContent(b: Box): Double = minCache.getOrPut(b) { computeIntrinsic(b, true) }
    fun maxContent(b: Box): Double = maxCache.getOrPut(b) { computeIntrinsic(b, false) }

    fun outerMin(b: Box): Double { resolveBox(b, 0.0); return minContentOuter(b, true) }
    fun outerMax(b: Box): Double { resolveBox(b, 0.0); return minContentOuter(b, false) }
    private fun minContentOuter(b: Box, min: Boolean): Double {
        // padding, borders and margins must be resolved before they are read: a child measured through its parent's intrinsic size
        // (computeIntrinsic) had not been resolved yet, so its padding was missing from the parent's width until some earlier pass had resolved it
        resolveBox(b, 0.0)
        val s = b.style
        val extra = b.pl + b.pr + b.bl + b.br + (if (s.marginLeft.isAuto) 0.0 else s.marginLeft.resolve(0.0)) + (if (s.marginRight.isAuto) 0.0 else s.marginRight.resolve(0.0))
        val wSpec = s.width
        val inner = if (wSpec is Len.Abs && wSpec.pct == 0.0) (if (s.borderBoxSizing) wSpec.px - (b.pl + b.pr + b.bl + b.br) else wSpec.px) else if (b is ReplacedBox) { sizeReplaced(b, 0.0); b.w - (b.pl + b.pr + b.bl + b.br) } else if (min) minContent(b) else maxContent(b)
        var v = inner
        s.maxWidth?.let { if (it is Len.Abs && it.pct == 0.0) v = min(v, if (s.borderBoxSizing) it.px - (b.pl + b.pr + b.bl + b.br) else it.px) }
        s.minWidth.let { if (it is Len.Abs && it.pct == 0.0) v = max(v, if (s.borderBoxSizing) it.px - (b.pl + b.pr + b.bl + b.br) else it.px) }
        return max(0.0, v) + extra
    }

    private fun computeIntrinsic(b: Box, min: Boolean): Double {
        if (b is ReplacedBox) { sizeReplaced(b, 0.0); return b.w - (b.pl + b.pr + b.bl + b.br) }
        if (b !is BlockBox) return 0.0
        resolveBox(b, 0.0)
        val s = b.style
        // explicit width => that is both min and max (for non-percentage)
        if (b.kind == Kind.TABLE) return tableIntrinsic(b, min)
        if (b.kind == Kind.FLEX) return flexIntrinsic(b, min)
        if (b.kind == Kind.GRID) return gridIntrinsic(b, min)
        if (b.inlineContent) return inlineIntrinsic(b, min)
        var m = 0.0
        for (c in b.children) {
            if (c.isOutOfFlow) continue
            m = max(m, minContentOuter(c, min).let { v -> if (c.isFloat && !min) v else v })
        }
        if (!min) {
            // floats stack side by side in max-content
            var fsum = 0.0; var anyFloat = false
            for (c in b.children) if (c.isFloat && !c.isOutOfFlow) { fsum += minContentOuter(c, false); anyFloat = true }
            if (anyFloat) m = max(m, fsum)
        }
        return m
    }
}
