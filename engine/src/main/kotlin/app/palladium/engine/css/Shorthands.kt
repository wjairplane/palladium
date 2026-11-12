package app.palladium.engine.css

/** Expands shorthand declarations to longhands. Values are raw strings (var() already substituted). */
object Shorthands {
    private val BORDER_STYLES = setOf("none", "hidden", "dotted", "dashed", "solid", "double", "groove", "ridge", "inset", "outset")
    private val WIDTH_KW = setOf("thin", "medium", "thick")
    private val GLOBAL = setOf("inherit", "initial", "unset", "revert", "revert-layer")

    fun isShorthand(p: String) = p in SHORT
    private val SHORT = setOf("margin", "padding", "border", "border-top", "border-right", "border-bottom", "border-left", "border-width", "border-style", "border-color", "border-radius", "background", "font", "flex", "flex-flow", "gap", "grid-gap", "grid-template", "grid-area", "grid-column", "grid-row", "list-style", "outline", "text-decoration", "overflow", "inset", "transition", "animation", "columns", "place-items", "place-content", "place-self", "border-block", "border-inline", "margin-block", "margin-inline", "padding-block", "padding-inline", "inset-block", "inset-inline", "grid", "border-spacing", "mask", "-webkit-box-flex", "-webkit-mask", "white-space", "word-wrap", "text-wrap", "overscroll-behavior", "border-top-left-radius")

    private val ALIAS = mapOf(
        "margin-block-start" to "margin-top", "margin-block-end" to "margin-bottom", "margin-inline-start" to "margin-left", "margin-inline-end" to "margin-right",
        "padding-block-start" to "padding-top", "padding-block-end" to "padding-bottom", "padding-inline-start" to "padding-left", "padding-inline-end" to "padding-right",
        "inset-block-start" to "top", "inset-block-end" to "bottom", "inset-inline-start" to "left", "inset-inline-end" to "right",
        "inline-size" to "width", "block-size" to "height", "min-inline-size" to "min-width", "max-inline-size" to "max-width", "min-block-size" to "min-height", "max-block-size" to "max-height",
        "border-block-start" to "border-top", "border-block-end" to "border-bottom", "border-inline-start" to "border-left", "border-inline-end" to "border-right",
        "border-block-start-width" to "border-top-width", "border-block-end-width" to "border-bottom-width", "border-inline-start-width" to "border-left-width", "border-inline-end-width" to "border-right-width",
        "border-block-start-color" to "border-top-color", "border-block-end-color" to "border-bottom-color", "border-inline-start-color" to "border-left-color", "border-inline-end-color" to "border-right-color",
        "border-block-start-style" to "border-top-style", "border-block-end-style" to "border-bottom-style", "border-inline-start-style" to "border-left-style", "border-inline-end-style" to "border-right-style",
        "border-start-start-radius" to "border-top-left-radius", "border-start-end-radius" to "border-top-right-radius", "border-end-start-radius" to "border-bottom-left-radius", "border-end-end-radius" to "border-bottom-right-radius",
        "border-block-width" to "border-block-width", "overflow-block" to "overflow-y", "overflow-inline" to "overflow-x", "contain-intrinsic-size" to "contain-intrinsic-size",
        "-webkit-box-sizing" to "box-sizing", "-moz-box-sizing" to "box-sizing", "-webkit-border-radius" to "border-radius", "-moz-border-radius" to "border-radius",
        "-webkit-transform" to "transform", "-ms-transform" to "transform", "-webkit-transition" to "transition", "-webkit-animation" to "animation", "-webkit-box-shadow" to "box-shadow",
        "-webkit-flex" to "flex", "-webkit-flex-direction" to "flex-direction", "-webkit-flex-wrap" to "flex-wrap", "-webkit-align-items" to "align-items", "-webkit-justify-content" to "justify-content",
        "-webkit-mask-image" to "mask-image", "-webkit-mask-size" to "mask-size", "-webkit-mask-position" to "mask-position", "-webkit-mask-repeat" to "mask-repeat", "-webkit-mask-origin" to "mask-origin", "-webkit-mask-clip" to "mask-clip",
        "-webkit-user-select" to "user-select", "-moz-user-select" to "user-select", "-webkit-appearance" to "appearance", "-moz-appearance" to "appearance", "word-wrap" to "overflow-wrap",
        "grid-column-gap" to "column-gap", "grid-row-gap" to "row-gap", "-webkit-text-size-adjust" to "text-size-adjust", "-webkit-line-clamp" to "line-clamp", "-webkit-background-clip" to "background-clip",
        "-webkit-transform-origin" to "transform-origin", "-webkit-opacity" to "opacity", "-webkit-filter" to "filter", "-webkit-backdrop-filter" to "backdrop-filter",
        "-webkit-text-fill-color" to "-webkit-text-fill-color", "page-break-before" to "break-before", "page-break-after" to "break-after", "-webkit-font-smoothing" to "-webkit-font-smoothing",
    )

    fun expand(prop0: String, value: String, out: MutableMap<String, String>) {
        val prop = ALIAS[prop0] ?: prop0
        val v = value.trim()
        if (prop !in SHORT) { out[prop] = v; return }
        if (v.lowercase() in GLOBAL) { for (l in longhands(prop)) out[l] = v; return }
        val parts = TopLevel.splitSpace(v)
        when (prop) {
            "margin", "padding" -> box(prop, "", parts, out)
            "margin-block", "margin-inline", "padding-block", "padding-inline" -> {
                val base = prop.substringBefore('-'); val horiz = prop.endsWith("inline")
                val a = parts.getOrElse(0) { "0" }; val b = parts.getOrElse(1) { a }
                if (horiz) { out["$base-left"] = a; out["$base-right"] = b } else { out["$base-top"] = a; out["$base-bottom"] = b }
            }
            "inset" -> { val f = four(parts); out["top"] = f[0]; out["right"] = f[1]; out["bottom"] = f[2]; out["left"] = f[3] }
            "inset-block" -> { out["top"] = parts.getOrElse(0) { "auto" }; out["bottom"] = parts.getOrElse(1) { parts.getOrElse(0) { "auto" } } }
            "inset-inline" -> { out["left"] = parts.getOrElse(0) { "auto" }; out["right"] = parts.getOrElse(1) { parts.getOrElse(0) { "auto" } } }
            "border-width" -> { val f = four(parts); for ((i, s) in SIDES.withIndex()) out["border-$s-width"] = f[i] }
            "border-style" -> { val f = four(parts); for ((i, s) in SIDES.withIndex()) out["border-$s-style"] = f[i] }
            "border-color" -> { val f = four(parts); for ((i, s) in SIDES.withIndex()) out["border-$s-color"] = f[i] }
            "border" -> { for (s in SIDES) border(s, parts, out); out["border-image-source"] = "none" }
            "border-top", "border-right", "border-bottom", "border-left" -> border(prop.substring(7), parts, out)
            "border-block" -> { border("top", parts, out); border("bottom", parts, out) }
            "border-inline" -> { border("left", parts, out); border("right", parts, out) }
            "border-radius" -> radius(v, out)
            "border-top-left-radius" -> out[prop] = v
            "border-spacing" -> { out["border-spacing-h"] = parts.getOrElse(0) { "0" }; out["border-spacing-v"] = parts.getOrElse(1) { parts.getOrElse(0) { "0" } } }
            "overflow" -> { out["overflow-x"] = parts.getOrElse(0) { "visible" }; out["overflow-y"] = parts.getOrElse(1) { parts.getOrElse(0) { "visible" } } }
            "gap", "grid-gap" -> { out["row-gap"] = parts.getOrElse(0) { "0" }; out["column-gap"] = parts.getOrElse(1) { parts.getOrElse(0) { "0" } } }
            "place-items" -> { out["align-items"] = parts.getOrElse(0) { "normal" }; out["justify-items"] = parts.getOrElse(1) { parts.getOrElse(0) { "normal" } } }
            "place-content" -> { out["align-content"] = parts.getOrElse(0) { "normal" }; out["justify-content"] = parts.getOrElse(1) { parts.getOrElse(0) { "normal" } } }
            "place-self" -> { out["align-self"] = parts.getOrElse(0) { "auto" }; out["justify-self"] = parts.getOrElse(1) { parts.getOrElse(0) { "auto" } } }
            "flex-flow" -> {
                for (p in parts) if (p in setOf("row", "row-reverse", "column", "column-reverse")) out["flex-direction"] = p else if (p in setOf("wrap", "nowrap", "wrap-reverse")) out["flex-wrap"] = p
            }
            "flex" -> flex(parts, out)
            "-webkit-box-flex" -> { out["flex-grow"] = parts.firstOrNull() ?: "0" }
            "list-style" -> {
                out["list-style-type"] = "disc"; out["list-style-position"] = "outside"; out["list-style-image"] = "none"
                var typeSet = false
                for (p in parts) when {
                    p == "inside" || p == "outside" -> out["list-style-position"] = p
                    p.startsWith("url(") || p.contains("gradient(") -> out["list-style-image"] = p
                    p == "none" -> { if (!typeSet) { out["list-style-type"] = "none"; typeSet = true } }
                    else -> { out["list-style-type"] = p; typeSet = true }
                }
            }
            "outline" -> {
                out["outline-width"] = "medium"; out["outline-style"] = "none"; out["outline-color"] = "currentcolor"
                for (p in parts) when { p in BORDER_STYLES -> out["outline-style"] = p; p in WIDTH_KW || startsNum(p) -> out["outline-width"] = p; else -> out["outline-color"] = p }
            }
            "text-decoration" -> {
                out["text-decoration-line"] = "none"; out["text-decoration-style"] = "solid"; out["text-decoration-color"] = "currentcolor"
                val lines = ArrayList<String>()
                for (p in parts) when {
                    p in setOf("underline", "overline", "line-through", "blink") -> lines.add(p)
                    p == "none" -> {}
                    p in setOf("solid", "double", "dotted", "dashed", "wavy") -> out["text-decoration-style"] = p
                    p.startsWith("from-font") || startsNum(p) -> {}
                    else -> out["text-decoration-color"] = p
                }
                if (lines.isNotEmpty()) out["text-decoration-line"] = lines.joinToString(" ")
            }
            "white-space" -> { out["white-space"] = v }
            "text-wrap" -> { out["text-wrap"] = v }
            "overscroll-behavior" -> {}
            "columns" -> {
                out["column-count"] = "auto"; out["column-width"] = "auto"
                for (p in parts) if (p.toIntOrNull() != null) out["column-count"] = p else if (p != "auto") out["column-width"] = p
            }
            "background" -> background(v, out)
            "font" -> font(v, parts, out)
            "transition" -> transition(v, out)
            "animation" -> animation(v, out)
            "grid-area" -> {
                val seg = TopLevel.splitSlash(v)
                if (seg.size == 1) { out["grid-row-start"] = seg[0]; out["grid-column-start"] = seg[0]; out["grid-row-end"] = seg[0]; out["grid-column-end"] = seg[0] }
                else { out["grid-row-start"] = seg[0]; out["grid-column-start"] = seg.getOrElse(1) { "auto" }; out["grid-row-end"] = seg.getOrElse(2) { "auto" }; out["grid-column-end"] = seg.getOrElse(3) { "auto" } }
            }
            "grid-column", "grid-row" -> {
                val seg = TopLevel.splitSlash(v); val k = prop.substringAfter('-')
                out["grid-$k-start"] = seg[0]; out["grid-$k-end"] = seg.getOrElse(1) { if (Scan.isInt(seg[0]) || seg[0].startsWith("span")) "auto" else seg[0] }
            }
            "grid-template", "grid" -> gridTemplate(v, out)
            "mask", "-webkit-mask" -> {
                val tmp = LinkedHashMap<String, String>(); background(v, tmp)
                for ((k, vv) in tmp) if (k != "background-color" && k != "background-attachment") out["mask-" + k.removePrefix("background-")] = vv
            }
        }
    }

    val SIDES = listOf("top", "right", "bottom", "left")
    private fun startsNum(p: String) = p.isNotEmpty() && (p[0].isDigit() || p[0] == '.' || p[0] == '-' || p[0] == '+') || p.startsWith("calc(")
    private fun four(p: List<String>): List<String> = when (p.size) {
        0 -> listOf("0", "0", "0", "0"); 1 -> listOf(p[0], p[0], p[0], p[0]); 2 -> listOf(p[0], p[1], p[0], p[1]); 3 -> listOf(p[0], p[1], p[2], p[1]); else -> p.take(4)
    }
    private fun box(base: String, suffix: String, parts: List<String>, out: MutableMap<String, String>) {
        val f = four(parts); for ((i, s) in SIDES.withIndex()) out["$base-$s$suffix"] = f[i]
    }
    private fun border(side: String, parts: List<String>, out: MutableMap<String, String>) {
        var w = "medium"; var st = "none"; var c = "currentcolor"
        for (p in parts) when { p.lowercase() in BORDER_STYLES -> st = p; p.lowercase() in WIDTH_KW || startsNum(p) -> w = p; else -> c = p }
        out["border-$side-width"] = w; out["border-$side-style"] = st; out["border-$side-color"] = c
    }
    private fun radius(v: String, out: MutableMap<String, String>) {
        val sl = TopLevel.splitSlash(v)
        val h = four(TopLevel.splitSpace(sl[0])); val vv = if (sl.size > 1) four(TopLevel.splitSpace(sl[1])) else h
        val names = listOf("top-left", "top-right", "bottom-right", "bottom-left")
        for (i in 0..3) out["border-${names[i]}-radius"] = "${h[i]} ${vv[i]}"
    }
    private fun flex(parts: List<String>, out: MutableMap<String, String>) {
        if (parts.size == 1) when (parts[0]) {
            "none" -> { out["flex-grow"] = "0"; out["flex-shrink"] = "0"; out["flex-basis"] = "auto"; return }
            "auto" -> { out["flex-grow"] = "1"; out["flex-shrink"] = "1"; out["flex-basis"] = "auto"; return }
            "initial" -> { out["flex-grow"] = "0"; out["flex-shrink"] = "1"; out["flex-basis"] = "auto"; return }
        }
        var grow = "1"; var shrink = "1"; var basis = "0%"; var nums = 0
        for (p in parts) {
            if (p.toDoubleOrNull() != null) { if (nums == 0) grow = p else shrink = p; nums++ }
            else basis = p
        }
        if (nums == 0 && parts.isNotEmpty()) { grow = "1"; shrink = "1" }
        out["flex-grow"] = grow; out["flex-shrink"] = shrink; out["flex-basis"] = basis
    }

    private val BG_REPEAT = setOf("repeat", "repeat-x", "repeat-y", "no-repeat", "space", "round")
    private val BG_BOX = setOf("border-box", "padding-box", "content-box", "text")
    private val POS_KW = setOf("left", "right", "top", "bottom", "center")
    private fun background(v: String, out: MutableMap<String, String>) {
        val layers = TopLevel.splitComma(v)
        val img = ArrayList<String>(); val pos = ArrayList<String>(); val size = ArrayList<String>(); val rep = ArrayList<String>()
        val att = ArrayList<String>(); val org = ArrayList<String>(); val clip = ArrayList<String>()
        var color = "transparent"
        for ((li, layer) in layers.withIndex()) {
            val toks = TopLevel.splitSpace(layer)
            var i = ""; var p = ArrayList<String>(); var s = ArrayList<String>(); var r = "repeat"; var a = "scroll"
            val boxes = ArrayList<String>(); var afterSlash = false
            for (t in toks) {
                val l = t.lowercase()
                when {
                    t == "/" -> afterSlash = true
                    t.startsWith("/") -> { afterSlash = true; s.add(t.substring(1)) }
                    l == "none" || l.startsWith("url(") || l.contains("gradient(") || l.startsWith("image-set(") || l.startsWith("-webkit-image-set(") || l.startsWith("image(") -> i = t
                    l in BG_REPEAT -> r = t
                    l == "scroll" || l == "fixed" || l == "local" -> a = t
                    l in BG_BOX -> boxes.add(t)
                    afterSlash -> s.add(t)
                    l in POS_KW || startsNum(l) -> p.add(t)
                    else -> if (li == layers.size - 1) color = t
                }
            }
            img.add(i.ifEmpty { "none" }); pos.add(if (p.isEmpty()) "0% 0%" else p.joinToString(" ")); size.add(if (s.isEmpty()) "auto" else s.joinToString(" "))
            rep.add(r); att.add(a)
            org.add(boxes.getOrElse(0) { "padding-box" }); clip.add(boxes.getOrElse(1) { boxes.getOrElse(0) { "border-box" } })
        }
        out["background-image"] = img.joinToString(", "); out["background-position"] = pos.joinToString(", "); out["background-size"] = size.joinToString(", ")
        out["background-repeat"] = rep.joinToString(", "); out["background-attachment"] = att.joinToString(", "); out["background-origin"] = org.joinToString(", ")
        out["background-clip"] = clip.joinToString(", "); out["background-color"] = color
    }

    private val FONT_KW = setOf("caption", "icon", "menu", "message-box", "small-caption", "status-bar")
    private fun font(v: String, parts: List<String>, out: MutableMap<String, String>) {
        out["font-style"] = "normal"; out["font-variant"] = "normal"; out["font-weight"] = "normal"; out["font-stretch"] = "normal"; out["line-height"] = "normal"
        if (v.lowercase() in FONT_KW) { out["font-size"] = "13.333px"; out["font-family"] = "sans-serif"; return }
        var i = 0
        while (i < parts.size) {
            val p = parts[i].lowercase()
            when {
                p == "normal" -> {}
                p == "italic" || p == "oblique" -> out["font-style"] = p
                p == "small-caps" -> out["font-variant"] = p
                p.toIntOrNull() != null && p.toInt() in 1..1000 -> out["font-weight"] = p
                p == "bold" || p == "bolder" || p == "lighter" -> out["font-weight"] = p
                p in setOf("condensed", "expanded", "semi-condensed", "ultra-condensed", "extra-condensed", "semi-expanded", "extra-expanded", "ultra-expanded") -> out["font-stretch"] = p
                else -> break
            }
            i++
        }
        if (i >= parts.size) return
        val sz = parts[i]
        if (sz.contains('/')) { val (a, b) = sz.split('/', limit = 2); out["font-size"] = a; if (b.isNotEmpty()) out["line-height"] = b else if (i + 1 < parts.size) { out["line-height"] = parts[i + 1]; i++ } }
        else {
            out["font-size"] = sz
            if (i + 1 < parts.size && parts[i + 1] == "/") { if (i + 2 < parts.size) out["line-height"] = parts[i + 2]; i += 2 }
            else if (i + 1 < parts.size && parts[i + 1].startsWith("/")) { out["line-height"] = parts[i + 1].substring(1); i++ }
        }
        i++
        out["font-family"] = parts.drop(i).joinToString(" ")
    }

    private fun transition(v: String, out: MutableMap<String, String>) {
        if (v == "none") { out["transition-property"] = "none"; return }
        val props = ArrayList<String>(); val dur = ArrayList<String>(); val fn = ArrayList<String>(); val del = ArrayList<String>()
        for (layer in TopLevel.splitComma(v)) {
            var p = "all"; var d = "0s"; var f = "ease"; var dl = "0s"; var times = 0
            for (t in TopLevel.splitSpace(layer)) when {
                t.endsWith("s") && startsNum(t) -> { if (times == 0) d = t else dl = t; times++ }
                t.startsWith("cubic-bezier") || t.startsWith("steps") || t in setOf("ease", "linear", "ease-in", "ease-out", "ease-in-out", "step-start", "step-end") -> f = t
                else -> p = t
            }
            props.add(p); dur.add(d); fn.add(f); del.add(dl)
        }
        out["transition-property"] = props.joinToString(", "); out["transition-duration"] = dur.joinToString(", ")
        out["transition-timing-function"] = fn.joinToString(", "); out["transition-delay"] = del.joinToString(", ")
    }

    private val ANIM_DIR = setOf("normal", "reverse", "alternate", "alternate-reverse")
    private val ANIM_FILL = setOf("none", "forwards", "backwards", "both")
    private fun animation(v: String, out: MutableMap<String, String>) {
        if (v == "none") { out["animation-name"] = "none"; return }
        val n = ArrayList<String>(); val d = ArrayList<String>(); val f = ArrayList<String>(); val dl = ArrayList<String>(); val it = ArrayList<String>(); val di = ArrayList<String>(); val fi = ArrayList<String>(); val ps = ArrayList<String>()
        for (layer in TopLevel.splitComma(v)) {
            var name = "none"; var dur = "0s"; var fn = "ease"; var del = "0s"; var iter = "1"; var dir = "normal"; var fill = "none"; var play = "running"; var times = 0
            for (t in TopLevel.splitSpace(layer)) when {
                t.endsWith("s") && startsNum(t) -> { if (times == 0) dur = t else del = t; times++ }
                t.startsWith("cubic-bezier") || t.startsWith("steps") || t in setOf("ease", "linear", "ease-in", "ease-out", "ease-in-out", "step-start", "step-end") -> fn = t
                t == "infinite" || t.toDoubleOrNull() != null -> iter = t
                t in ANIM_DIR -> dir = t
                t in ANIM_FILL && t != "none" -> fill = t
                t == "running" || t == "paused" -> play = t
                else -> name = t
            }
            n.add(name); d.add(dur); f.add(fn); dl.add(del); it.add(iter); di.add(dir); fi.add(fill); ps.add(play)
        }
        out["animation-name"] = n.joinToString(", "); out["animation-duration"] = d.joinToString(", "); out["animation-timing-function"] = f.joinToString(", ")
        out["animation-delay"] = dl.joinToString(", "); out["animation-iteration-count"] = it.joinToString(", "); out["animation-direction"] = di.joinToString(", ")
        out["animation-fill-mode"] = fi.joinToString(", "); out["animation-play-state"] = ps.joinToString(", ")
    }

    private fun gridTemplate(v: String, out: MutableMap<String, String>) {
        val slash = TopLevel.splitSlash(v)
        if (v.contains('"') || v.contains('\'')) {
            // template with areas: strings per row, optional track sizes after each string
            val rows = ArrayList<String>(); val areas = ArrayList<String>()
            for (m in AREAS_AND_SIZES.findAll(slash[0])) { areas.add(m.groupValues[1].trim('"', '\'')); rows.add(m.groupValues[2].trim().ifEmpty { "auto" }) }
            out["grid-template-areas"] = areas.joinToString(" / ") { "\"$it\"" }; out["grid-template-rows"] = rows.joinToString(" ")
            if (slash.size > 1) out["grid-template-columns"] = slash[1]
        } else if (slash.size == 2) { out["grid-template-rows"] = slash[0]; out["grid-template-columns"] = slash[1] }
        else if (v == "none") { out["grid-template-rows"] = "none"; out["grid-template-columns"] = "none" }
    }

    fun longhands(p: String): List<String> = when (p) {
        "margin", "padding" -> SIDES.map { "$p-$it" }
        "border" -> SIDES.flatMap { s -> listOf("width", "style", "color").map { "border-$s-$it" } }
        "border-top", "border-right", "border-bottom", "border-left" -> listOf("width", "style", "color").map { "$p-$it" }
        "border-width", "border-style", "border-color" -> SIDES.map { "border-$it-${p.substringAfter('-')}" }
        "border-radius" -> listOf("top-left", "top-right", "bottom-right", "bottom-left").map { "border-$it-radius" }
        "background" -> listOf("image", "position", "size", "repeat", "attachment", "origin", "clip", "color").map { "background-$it" }
        "font" -> listOf("font-style", "font-variant", "font-weight", "font-stretch", "font-size", "line-height", "font-family")
        "flex" -> listOf("flex-grow", "flex-shrink", "flex-basis")
        "flex-flow" -> listOf("flex-direction", "flex-wrap")
        "gap", "grid-gap" -> listOf("row-gap", "column-gap")
        "overflow" -> listOf("overflow-x", "overflow-y")
        "inset" -> SIDES
        "list-style" -> listOf("list-style-type", "list-style-position", "list-style-image")
        "outline" -> listOf("outline-width", "outline-style", "outline-color")
        "text-decoration" -> listOf("text-decoration-line", "text-decoration-style", "text-decoration-color")
        "transition" -> listOf("transition-property", "transition-duration", "transition-timing-function", "transition-delay")
        "animation" -> listOf("animation-name", "animation-duration", "animation-timing-function", "animation-delay", "animation-iteration-count", "animation-direction", "animation-fill-mode", "animation-play-state")
        "columns" -> listOf("column-count", "column-width")
        "place-items" -> listOf("align-items", "justify-items")
        "place-content" -> listOf("align-content", "justify-content")
        "place-self" -> listOf("align-self", "justify-self")
        "grid-area" -> listOf("grid-row-start", "grid-column-start", "grid-row-end", "grid-column-end")
        "grid-column" -> listOf("grid-column-start", "grid-column-end")
        "grid-row" -> listOf("grid-row-start", "grid-row-end")
        "grid-template", "grid" -> listOf("grid-template-rows", "grid-template-columns", "grid-template-areas")
        "border-spacing" -> listOf("border-spacing-h", "border-spacing-v")
        else -> listOf(p)
    }
}

private val AREAS_AND_SIZES = Regex("(\"[^\"]*\"|'[^']*')\\s*([^\"'/]*)")
