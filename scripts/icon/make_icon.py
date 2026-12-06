#!/usr/bin/env python3
"""Regenerates Palladium's icon drawables (periodic-table cell for element 46) from the bundled Inter font.

Dependencies: Python 3, `pip install fonttools uharfbuzz`. Run from anywhere: `python3 scripts/icon/make_icon.py`.
Writes (all vector paths, no text, so nothing depends on a font at run time):
  app/src/main/res/drawable/ic_launcher_foreground.xml  "46" + "Pd", white, inside the 66 dp safe zone of the 108 dp adaptive canvas
  app/src/main/res/drawable/ic_launcher_monochrome.xml  the same paths, one colour, for Android 13 themed icons
  app/src/main/res/drawable/about_cell.xml              the full cell (number, weight, symbol, name) on its blue block, for the About screen
The design is AppIcon.dc.html (108-unit viewBox: "46" Inter 600 size 17 at 16,30; "Pd" Inter 700 size 50 centred at 54,80, letter-spacing -1).
"""
import io, os
from fontTools.ttLib import TTFont
from fontTools.varLib import instancer
from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.basePen import BasePen
import uharfbuzz as hb

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
FONT = os.path.join(ROOT, "app/src/main/assets/fonts/InterVariable.ttf")
RES = os.path.join(ROOT, "app/src/main/res/drawable")
BLUE = "#0B57D0"

_cache = {}
def face(wght):
    if wght not in _cache:
        f = instancer.instantiateVariableFont(TTFont(FONT), {"wght": wght})
        buf = io.BytesIO(); f.save(buf); data = buf.getvalue()
        font = hb.Font(hb.Face(data))
        _cache[wght] = (TTFont(io.BytesIO(data)), font, f["head"].unitsPerEm)
    return _cache[wght]

def text_path(s, wght, size, x, y, anchor="start", spacing=0.0, tf=lambda x, y: (x, y)):
    """Path data (and its points) of `s` set like an SVG <text>. tf maps design units to output units."""
    ttf, font, upem = face(wght)
    buf = hb.Buffer(); buf.add_str(s); buf.guess_segment_properties()
    hb.shape(font, buf, {"kern": True, "liga": False})
    k = size / upem
    advs = [p.x_advance * k + spacing for p in buf.glyph_positions]
    total = sum(advs)
    x0 = x - (total if anchor == "end" else total / 2 if anchor == "middle" else 0)
    order = ttf.getGlyphOrder(); gs = ttf.getGlyphSet()
    d = []; pts = []; pen_x = x0
    for info, pos, adv in zip(buf.glyph_infos, buf.glyph_positions, advs):
        sp = SVGPathPen(None, ntos=lambda v: ("%.2f" % v).rstrip("0").rstrip("."))
        ox = pen_x + pos.x_offset * k
        def m(px, py, ox=ox):  # font units (y up) -> design units (y down) -> output units
            return tf(ox + px * k, y - py * k)
        class MapPen(BasePen):
            def _moveTo(s, p): sp.moveTo(m(*p)); pts.append(m(*p))
            def _lineTo(s, p): sp.lineTo(m(*p)); pts.append(m(*p))
            def _curveToOne(s, a, b, c): sp.curveTo(m(*a), m(*b), m(*c)); pts.extend([m(*c)])
            def _qCurveToOne(s, a, b): sp.qCurveTo(m(*a), m(*b)); pts.extend([m(*b)])
            def _closePath(s): sp.closePath()
            def _endPath(s): sp.endPath()
        gs[order[info.codepoint]].draw(MapPen(gs))
        d.append(sp.getCommands()); pen_x += adv
    return "".join(d), pts

def vec(w, h, vw, vh, body):
    return ('<?xml version="1.0" encoding="utf-8"?>\n<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
            f'    android:width="{w}dp" android:height="{h}dp" android:viewportWidth="{vw}" android:viewportHeight="{vh}">\n{body}</vector>\n')

def path(d, color, alpha=None, extra=""):
    a = f' android:fillAlpha="{alpha}"' if alpha is not None else ""
    return f'    <path android:fillColor="{color}"{a}{extra}\n        android:pathData="{d}" />\n'

def launcher_layers():
    # design layout in 108 units; scale and centre it so every glyph point lies in the 66 dp safe zone (circle of 66 dp diameter)
    n_d, n_p = text_path("46", 600, 17, 16, 30)
    p_d, p_p = text_path("Pd", 700, 50, 54, 80, "middle", -1)
    pts = n_p + p_p
    xs = [p[0] for p in pts]; ys = [p[1] for p in pts]
    cx, cy = (min(xs) + max(xs)) / 2, (min(ys) + max(ys)) / 2
    r = max(((x - cx) ** 2 + (y - cy) ** 2) ** .5 for x, y in pts)
    w, h = max(xs) - min(xs), max(ys) - min(ys)
    # the bounding box must fit in 66; the corner "4" is allowed slightly outside the 66 circle, but within the 72 dp circle all launcher masks keep
    s = min(66 / w, 66 / h, 36 / r)
    tf = lambda x, y: (54 + (x - cx) * s, 54 + (y - cy) * s)
    print(f"design box {w:.1f}x{h:.1f}, farthest point {r:.1f} from its centre, scale {s:.3f}")
    n_d, _ = text_path("46", 600, 17, 16, 30, tf=tf)
    p_d, _ = text_path("Pd", 700, 50, 54, 80, "middle", -1, tf=tf)
    return n_d, p_d

def write(name, s):
    with open(os.path.join(RES, name), "w") as f: f.write(s)

def main():
    n_d, p_d = launcher_layers()
    write("ic_launcher_foreground.xml", vec(108, 108, 108, 108, path(n_d, "#FFFFFF", 0.85) + path(p_d, "#FFFFFF")))
    write("ic_launcher_monochrome.xml", vec(108, 108, 108, 108, path(n_d, "#000000") + path(p_d, "#000000")))
    # About cell: the design's last block, a 140 px cell in a 20 px padded rounded block (units of the 108 viewBox: padding 15.4)
    pad = 15.4; tot = 108 + 2 * pad
    tf = lambda x, y: (x + pad, y + pad)
    bg = f'M22,0H{tot - 22:g}A22,22 0 0 1 {tot:g},22V{tot - 22:g}A22,22 0 0 1 {tot - 22:g},{tot:g}H22A22,22 0 0 1 0,{tot - 22:g}V22A22,22 0 0 1 22,0Z'
    cell = ("M16,2H92A14,14 0 0 1 106,16V92A14,14 0 0 1 92,106H16A14,14 0 0 1 2,92V16A14,14 0 0 1 16,2Z")
    body = path(bg, BLUE)
    body += (f'    <group android:translateX="{pad}" android:translateY="{pad}">\n'
             f'    <path android:strokeColor="#FFFFFF" android:strokeWidth="3" android:pathData="{cell}" />\n    </group>\n')
    for s_, w_, sz, x, y, anc, ls, al in [("46", 600, 13, 13, 24, "start", 0, None), ("106.42", 500, 10, 95, 24, "end", 0, 0.85),
                                           ("Pd", 700, 42, 54, 70, "middle", -1, None), ("Palladium", 500, 11, 54, 92, "middle", 0, None)]:
        d, _ = text_path(s_, w_, sz, x, y, anc, ls, tf)
        body += path(d, "#FFFFFF", al)
    write("about_cell.xml", vec(160, 160, round(tot, 1), round(tot, 1), body))

main()
