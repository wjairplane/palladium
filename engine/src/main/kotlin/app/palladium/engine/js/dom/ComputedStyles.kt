package app.palladium.engine.js.dom

import app.palladium.engine.css.Color
import app.palladium.engine.css.Len
import app.palladium.engine.dom.Element
import app.palladium.engine.js.*
import app.palladium.engine.layout.Box
import app.palladium.engine.layout.InlineBox

/** Trims a CSS number: 12, 12.5, 33.3333. */
internal fun cssNum(v: Double): String = if (v == Math.floor(v) && Math.abs(v) < 1e9) v.toLong().toString() else java.math.BigDecimal(v).setScale(4, java.math.RoundingMode.HALF_UP).toPlainString().trimEnd('0').trimEnd('.')
private fun px(v: Double) = cssNum(v) + "px"
private fun rgb(c: Int): String {
    val a = Color.alpha(c)
    return if (a == 255) "rgb(${Color.red(c)}, ${Color.green(c)}, ${Color.blue(c)})" else "rgba(${Color.red(c)}, ${Color.green(c)}, ${Color.blue(c)}, ${cssNum(Math.round(a / 255.0 * 1000) / 1000.0)})"
}

/**
 * getComputedStyle(): a read-only view of the engine's computed style for one element, with used values for the box model
 * (width, height, margins, padding, borders come from the laid-out box). Reads bring layout up to date first.
 */
class ComputedStyleObj(proto: JSObject?, val el: Element, private val geo: GeoCache) : JSObject(proto) {
    init { exotic = true; toDict() }   // own-property lookups are overridden: never shape-cached, base-class code asks getOwnProperty
    override val className get() = "CSSStyleDeclaration"

    private fun member(key: Any) = key !is String || ownProp(key) != null || proto?.hasProperty(key) == true || key.toIntOrNull() != null
    override fun get(key: Any, receiver: Any?): Any? = if (!member(key)) value(kebab(key as String)) else if (key is String && key.toIntOrNull() != null) NAMES.getOrNull(key.toInt()) ?: Undefined else super.get(key, receiver)
    override fun set(key: Any, value: Any?, receiver: Any?): Boolean = if (!member(key)) true else super.set(key, value, receiver)   // read-only

    fun value(name: String): String {
        val tree = geo.get()?.tree ?: return ""
        val cs = tree.styles[el] ?: return ""
        if (name.startsWith("--")) return cs.customProps[name] ?: ""
        val b: Box? = tree.boxes[el]
        fun raw() = cs.raw[name] ?: ""
        /** Specified length in px when it is a plain one, else the cascaded text. */
        fun spec(l: Len, fallback: String) = if (l is Len.Abs && l.pct == 0.0) px(l.px) else cs.raw[name] ?: fallback
        fun used(v: Double?, l: Len, fallback: String) = if (b != null && b !is InlineBox && v != null) px(v) else if (b is InlineBox && (name == "width" || name == "height")) "auto" else spec(l, fallback)
        return when (name) {
            "display" -> cs.display
            "position" -> cs.position
            "float" -> cs.float
            "clear" -> cs.clear
            "visibility" -> cs.visibility
            "overflow-x" -> cs.overflowX
            "overflow-y" -> cs.overflowY
            "overflow" -> if (cs.overflowX == cs.overflowY) cs.overflowX else "${cs.overflowX} ${cs.overflowY}"
            "box-sizing" -> cs.boxSizing
            "width" -> used(b?.let { if (cs.borderBoxSizing) it.w else it.contentW }, cs.width, "auto")
            "height" -> used(b?.let { if (cs.borderBoxSizing) it.h else it.contentH }, cs.height, "auto")
            "min-width" -> spec(cs.minWidth, "auto"); "min-height" -> spec(cs.minHeight, "auto")
            "max-width" -> cs.maxWidth?.let { spec(it, "none") } ?: "none"; "max-height" -> cs.maxHeight?.let { spec(it, "none") } ?: "none"
            "margin-top" -> used(b?.mt, cs.marginTop, "0px"); "margin-right" -> used(b?.mr, cs.marginRight, "0px")
            "margin-bottom" -> used(b?.mb, cs.marginBottom, "0px"); "margin-left" -> used(b?.ml, cs.marginLeft, "0px")
            "padding-top" -> used(b?.pt, cs.paddingTop, "0px"); "padding-right" -> used(b?.pr, cs.paddingRight, "0px")
            "padding-bottom" -> used(b?.pb, cs.paddingBottom, "0px"); "padding-left" -> used(b?.pl, cs.paddingLeft, "0px")
            "margin" -> box4(value("margin-top"), value("margin-right"), value("margin-bottom"), value("margin-left"))
            "padding" -> box4(value("padding-top"), value("padding-right"), value("padding-bottom"), value("padding-left"))
            "border-top-width" -> px(b?.bt ?: cs.borderTopWidth); "border-right-width" -> px(b?.br ?: cs.borderRightWidth)
            "border-bottom-width" -> px(b?.bb ?: cs.borderBottomWidth); "border-left-width" -> px(b?.bl ?: cs.borderLeftWidth)
            "border-top-style" -> cs.borderTopStyle; "border-right-style" -> cs.borderRightStyle; "border-bottom-style" -> cs.borderBottomStyle; "border-left-style" -> cs.borderLeftStyle
            "border-top-color" -> rgb(cs.borderTopColor); "border-right-color" -> rgb(cs.borderRightColor); "border-bottom-color" -> rgb(cs.borderBottomColor); "border-left-color" -> rgb(cs.borderLeftColor)
            "top" -> spec(cs.top, "auto"); "right" -> spec(cs.right, "auto"); "bottom" -> spec(cs.bottom, "auto"); "left" -> spec(cs.left, "auto")
            "z-index" -> cs.zIndex?.toString() ?: "auto"
            "color" -> rgb(cs.color)
            "background-color" -> rgb(cs.backgroundColor)
            "opacity" -> cssNum(cs.opacity)
            "font-size" -> px(cs.fontSize)
            "font-weight" -> cs.fontWeight.toString()
            "font-style" -> cs.fontStyle
            "font-family" -> cs.fontFamily.joinToString(", ")
            "line-height" -> cs.lineHeight?.let { px(it) } ?: cs.lineHeightNum?.let { px(it * cs.fontSize) } ?: "normal"
            "letter-spacing" -> if (cs.letterSpacing == 0.0) "normal" else px(cs.letterSpacing)
            "word-spacing" -> if (cs.wordSpacing == 0.0) "normal" else px(cs.wordSpacing)
            "text-align" -> cs.textAlign
            "text-transform" -> cs.textTransform
            "text-decoration-line" -> if (cs.textDecorationLine.isEmpty()) "none" else cs.textDecorationLine.joinToString(" ")
            "white-space" -> cs.whiteSpace
            "vertical-align" -> cs.verticalAlignKw
            "direction" -> cs.direction
            "cursor" -> cs.cursor
            "pointer-events" -> cs.pointerEvents
            "user-select" -> cs.userSelect
            "list-style-type" -> cs.listStyleType
            "flex-direction" -> cs.flexDirection; "flex-wrap" -> cs.flexWrap
            "flex-grow" -> cssNum(cs.flexGrow); "flex-shrink" -> cssNum(cs.flexShrink)
            "justify-content" -> cs.justifyContent; "align-items" -> cs.alignItems; "align-self" -> cs.alignSelf; "align-content" -> cs.alignContent
            "order" -> cs.order.toString()
            "table-layout" -> cs.tableLayout
            "word-break" -> cs.wordBreak; "overflow-wrap" -> cs.overflowWrap
            "text-overflow" -> cs.textOverflow
            "transform" -> if (cs.transform.isEmpty()) "none" else raw().ifEmpty { "none" }
            "filter" -> cs.filter
            "content" -> cs.content ?: "normal"
            "outline-style" -> cs.outlineStyle; "outline-width" -> px(cs.outlineWidth)
            else -> raw()
        }
    }

    private fun box4(t: String, r: String, b: String, l: String) = when {
        t == r && r == b && b == l -> t
        t == b && r == l -> "$t $r"
        r == l -> "$t $r $b"
        else -> "$t $r $b $l"
    }

    companion object {
        val NAMES = listOf("display", "position", "float", "clear", "visibility", "overflow-x", "overflow-y", "box-sizing", "width", "height", "min-width", "min-height", "max-width", "max-height",
            "margin-top", "margin-right", "margin-bottom", "margin-left", "padding-top", "padding-right", "padding-bottom", "padding-left",
            "border-top-width", "border-right-width", "border-bottom-width", "border-left-width", "border-top-style", "border-right-style", "border-bottom-style", "border-left-style",
            "border-top-color", "border-right-color", "border-bottom-color", "border-left-color", "top", "right", "bottom", "left", "z-index", "color", "background-color", "opacity",
            "font-size", "font-weight", "font-style", "font-family", "line-height", "letter-spacing", "word-spacing", "text-align", "text-transform", "text-decoration-line", "white-space",
            "vertical-align", "direction", "cursor", "pointer-events", "user-select", "list-style-type", "flex-direction", "flex-wrap", "flex-grow", "flex-shrink", "justify-content",
            "align-items", "align-self", "align-content", "order", "table-layout", "word-break", "overflow-wrap", "text-overflow", "transform", "filter", "content", "outline-style", "outline-width")

        fun proto(r: Realm): JSObject = with(r) {
            val p = JSObject(objectProto)
            fun cs(t: Any?) = t as? ComputedStyleObj ?: throw typeError("Illegal invocation")
            method(p, "getPropertyValue", 1) { t, a, _ -> cs(t).value(JS.toStringSafe(a.arg(0)).let { if (it.startsWith("--")) it else it.lowercase() }) }
            method(p, "getPropertyPriority", 1) { _, _, _ -> "" }
            method(p, "item", 1) { _, a, _ -> NAMES.getOrNull(JS.toNumber(a.arg(0)).toInt()) ?: "" }
            method(p, "setProperty", 2) { _, _, _ -> Undefined }
            method(p, "removeProperty", 1) { _, _, _ -> "" }
            getter(p, "length") { _, _, _ -> NAMES.size.toDouble() }
            getter(p, "cssText") { _, _, _ -> "" }
            p
        }
    }
}
