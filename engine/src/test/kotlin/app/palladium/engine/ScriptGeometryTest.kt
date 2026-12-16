package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import kotlin.test.*

/** Layout geometry, scrolling, getComputedStyle, elementFromPoint and the observers as page scripts see them. Text is 8px per character, line height 19.2px. */
class ScriptGeometryTest {
    private val logs = ArrayList<String>()
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) { logs.add(msg) }
    }
    private val vp = "<meta name=viewport content='width=device-width'>"
    /** Standards mode, and every element with an id is also a global of that name (as in browsers) to keep the scripts short. */
    private fun page(html: String, quirks: Boolean = false, setup: (Page) -> Unit = {}) = Page(platform, HttpClient()).also {
        it.javascriptEnabled = true; setup(it)
        it.loadHtml((if (quirks) "" else "<!doctype html>") + html.replace("<body>", "<body><script>document.querySelectorAll('[id]').forEach(function (e) { window[e.id] = e })</script>"), "https://example.test/")
    }
    /** Under the page monitor: a page event may be changing the title on the script thread meanwhile. */
    private fun title(p: Page) = synchronized(p) { p.doc.getElementsByTagName("title").firstOrNull()?.textContent ?: "" }
    /** Runs [script] at the end of the body and returns what it put in <title>. */
    private fun run(body: String, script: String, head: String = "", quirks: Boolean = false, setup: (Page) -> Unit = {}): String {
        val p = page("<head>$vp<title></title>$head</head><body>$body<script>try { document.title = [$script].join('|') } catch (e) { document.title = 'ERR ' + e }</script></body>", quirks, setup)
        assertTrue(logs.none { it.startsWith("js error") }, logs.toString())
        return title(p)
    }
    private fun waitFor(what: String, cond: () -> Boolean) { val end = System.currentTimeMillis() + 3000; while (!cond() && System.currentTimeMillis() < end) Thread.sleep(10); assertTrue(cond(), "timed out waiting for $what; logs=$logs") }

    @Test fun blockBoxGeometry() {
        val t = run("<div id=a></div>", """a.offsetWidth, a.offsetHeight, a.offsetLeft, a.offsetTop, a.clientWidth, a.clientHeight, a.clientLeft, a.clientTop, a.offsetParent === document.body""",
            head = "<style>body{margin:0} #a{width:200px;height:50px;margin:10px;padding:5px;border:2px solid #000}</style>")
        assertEquals("214|64|10|10|210|60|2|2|true", t)
    }

    @Test fun boundingClientRectIsADomRect() {
        val t = run("<div id=a></div>", """JSON.stringify(a.getBoundingClientRect()), a.getBoundingClientRect() instanceof DOMRect, a.getClientRects().length""",
            head = "<style>body{margin:0} #a{width:200px;height:50px;margin:10px 20px;padding:5px;border:2px solid #000}</style>")
        assertEquals("""{"x":20,"y":10,"width":214,"height":64,"top":10,"right":234,"bottom":74,"left":20}|true|1""", t)
    }

    @Test fun viewportSizesAgreeWithTheLayout() {
        assertEquals("400|800|400|800|400|800", run("", "innerWidth, innerHeight, document.documentElement.clientWidth, document.documentElement.clientHeight, screen.width, screen.height"))
        // quirks mode: the body is the page scroller, so its client size is the viewport's
        assertEquals("400|800|3000", run("<div style='height:3000px'></div>", "document.body.clientWidth, document.body.clientHeight, document.body.scrollHeight", head = "<style>body{margin:0}</style>", quirks = true))
        // no <meta viewport>: a phone lays the page out at 980px and shows it scaled down (400/980); the viewport is 980 x 1960 CSS px
        val p = page("<head><title></title></head><body><script>document.title = [innerWidth, innerHeight, document.documentElement.clientWidth, screen.width, devicePixelRatio, visualViewport.width, document.body.offsetWidth, matchMedia('(max-width: 600px)').matches].join('|')</script></body>")
        assertEquals("980|1960|980|400|2|980|964|false", title(p))
    }

    /** A phone's width in CSS px is fractional (1080 px at density 2.75): the window and screen sizes are still whole numbers, as in Chrome. YouTube sends them as int32 and answered 400. */
    @Test fun windowAndScreenSizesAreWholeNumbersOnAFractionalPhone() {
        val t = run("", "innerWidth, innerHeight, outerWidth, outerHeight, screen.width, screen.height, screen.availWidth, screen.availHeight, JSON.stringify({ w: innerWidth, sw: screen.width })",
            setup = { it.deviceWidth = 1080 / 2.75; it.deviceHeight = 2340 / 2.75; it.devicePixelRatio = 2.75 })
        val parts = t.split('|')
        for (i in 0..7) assertEquals(parts[i].toDouble().toLong().toDouble(), parts[i].toDouble(), "part $i of $t")
        assertEquals("393", parts[0]); assertEquals("393", parts[4]); assertEquals("""{"w":393,"sw":393}""", parts[8])
    }

    @Test fun rootAndBodySizes() {
        val t = run("<div style='height:3000px'></div>", "document.documentElement.scrollHeight, document.documentElement.scrollWidth, document.body.offsetHeight, document.body.clientHeight, document.documentElement.offsetHeight",
            head = "<style>body{margin:8px}</style>")
        assertEquals("3016|400|3000|3000|3016", t)
    }

    @Test fun inlineElementsReportLineBoxes() {
        // 8px glyphs: "aaaa bbbb" is 72px and fits on a 100px line, the next word wraps
        val t = run("<p id=p style='margin:0;width:100px'><span id=s>aaaa bbbb cccc dddd</span></p><p id=q style='margin:0'><b id=b>hello</b></p>",
            """s.getClientRects().length, Math.round(s.getClientRects()[0].width), Math.round(s.getClientRects()[1].width), Math.round(s.getClientRects()[1].top - s.getClientRects()[0].top),
               Math.round(s.getBoundingClientRect().width), s.offsetHeight > s.getClientRects()[0].height, b.getClientRects().length, b.getBoundingClientRect().width, b.clientWidth""",
            head = "<style>body{margin:0}</style>")
        val v = t.split('|')
        assertEquals("2", v[0]); assertEquals("72", v[1]); assertEquals("72", v[2]); assertEquals("19", v[3]); assertEquals("72", v[4]); assertEquals("true", v[5])
        assertEquals("1", v[6]); assertEquals("40", v[7]); assertEquals("0", v[8])
    }

    @Test fun flexItemsAreLaidOutBesideEachOther() {
        val t = run("<div id=f><i id=a></i><i id=b></i><i id=c></i></div>", "a.offsetWidth, b.offsetLeft, c.offsetLeft, c.getBoundingClientRect().right, f.offsetHeight",
            head = "<style>body{margin:0} #f{display:flex;width:300px;height:40px} #f i{display:block;flex:1}</style>")
        assertEquals("100|100|200|300|40", t)
    }

    @Test fun positionedBoxesUseTheirOffsetParent() {
        val t = run("<div id=r><div id=a></div></div><div id=x></div>", """a.offsetParent === r, a.offsetLeft, a.offsetTop, a.getBoundingClientRect().left, a.getBoundingClientRect().top,
                String(x.offsetParent), x.getBoundingClientRect().left, x.getBoundingClientRect().top, x.offsetLeft, x.offsetTop""",
            head = "<style>body{margin:0} #r{position:relative;margin:20px;padding:10px;border:3px solid;width:200px;height:100px} #a{position:absolute;left:30px;top:40px;width:50px;height:20px} #x{position:fixed;left:6px;top:5px;width:10px;height:10px}</style>")
        // relative to the offsetParent's padding edge (inside its border); the page rect adds margin and border
        assertEquals("true|30|40|53|63|null|6|5|6|5", t)
    }

    @Test fun transformsMoveClientRectsButNotOffsets() {
        val t = run("<div id=t></div><div id=p><div id=c></div></div>", """JSON.stringify(t.getBoundingClientRect()), t.offsetWidth, t.offsetLeft, c.getBoundingClientRect().left, c.getBoundingClientRect().top, c.offsetLeft, c.offsetTop""",
            head = "<style>body{margin:0} #t{width:100px;height:50px;transform:translate(10px,20px) scale(2)} #p{margin-top:100px;transform:translateX(100px)} #c{width:10px;height:10px;margin-left:5px}</style>")
        // scale(2) about the centre (50,25), then translate: x -40..160, y -5..95
        assertEquals("""{"x":-40,"y":-5,"width":200,"height":100,"top":-5,"right":160,"bottom":95,"left":-40}|100|0|105|150|5|150""", t)
    }

    @Test fun gridFloatTableAndInlineBlockBoxes() {
        val t = run("<div id=g><i id=g1></i><i id=g2></i></div><div id=c><b id=fl></b></div><div id=ib><span id=i1></span></div><table id=tb><tr><td id=c1></td><td id=c2></td></tr></table><img id=im width=40 height=20>",
            """g2.offsetLeft, g2.offsetWidth, g2.offsetParent === document.body, fl.offsetLeft, fl.offsetTop, i1.offsetWidth, i1.offsetHeight, i1.offsetLeft, c2.offsetLeft, c2.offsetParent === tb, c1.offsetWidth, c1.offsetHeight, tb.offsetWidth, im.offsetWidth, im.offsetHeight""",
            head = "<style>body{margin:0} #g{display:grid;grid-template-columns:100px 1fr;width:300px} #g i{display:block;height:10px} #c{width:400px;height:30px} #fl{float:right;width:50px;height:20px}" +
                " #i1{display:inline-block;width:30px;height:10px} table{border-spacing:0;width:120px} td{padding:0;width:60px;height:30px}</style>")
        assertEquals("100|200|true|350|10|30|10|0|60|true|60|30|120|40|20", t)
    }

    @Test fun hiddenAndDetachedElementsAreEmpty() {
        val t = run("<div id=h style='display:none;width:50px;height:50px'><i id=k>x</i></div><div id=v style='visibility:hidden;width:50px;height:30px'></div>",
            """JSON.stringify(h.getBoundingClientRect()), h.offsetWidth, h.offsetHeight, h.getClientRects().length, String(h.offsetParent), k.offsetWidth, h.clientWidth, h.scrollHeight,
               v.offsetHeight, document.createElement('div').offsetWidth, JSON.stringify(document.createElement('p').getBoundingClientRect()) === JSON.stringify(h.getBoundingClientRect())""")
        assertEquals("""{"x":0,"y":0,"width":0,"height":0,"top":0,"right":0,"bottom":0,"left":0}|0|0|0|null|0|0|0|30|0|true""", t)
    }

    @Test fun changesThatCannotChangeRenderingForceNoLayout() {
        val p = page("<head>$vp<title></title><style>body{margin:0} div{height:20px} .tall{height:50px} [data-on]{height:5px}</style></head><body><div id=a></div><script>" +
            "var r=[a.offsetHeight];" +
            "a.setAttribute('data-x','1'); a.setAttribute('aria-hidden','true'); a.className='nothing-styles-me'; r.push(a.offsetHeight);" +
            "var s=document.createElement('script'); s.text='0'; document.head.appendChild(s); r.push(a.offsetHeight);" +
            "var d=document.createElement('div'); d.appendChild(document.createElement('p')); d.className='tall'; r.push(a.offsetHeight);" +
            "a.appendChild(document.createComment('c')); r.push(a.offsetHeight);" +
            "a.className='nothing-styles-me tall'; r.push(a.offsetHeight); a.setAttribute('data-on',''); r.push(a.offsetHeight);" +
            "document.title=r.join('|')</script></body>")
        assertEquals("20|20|20|20|20|50|5", title(p))
        // the first layout, then only the class `tall` and the selector-matched data-on attribute count
        assertEquals(3, p.scriptLayouts, "layouts")
    }

    @Test fun geometryFollowsDomAndStyleChangesWithoutRelayoutOnEveryRead() {
        val p = page("<head>$vp<title></title><style>body{margin:0} div{width:100px;height:20px}</style></head><body><div id=a></div><script>" +
            "var r=[]; r.push(a.offsetHeight); for (var i=0;i<50;i++) a.offsetHeight; r.push(document.body.offsetHeight);" +
            "a.style.height='70px'; r.push(a.offsetHeight, document.body.offsetHeight);" +
            "var d=document.createElement('div'); document.body.appendChild(d); r.push(document.body.offsetHeight, d.offsetTop);" +
            "d.setAttribute('class','big'); var s=document.createElement('style'); s.textContent='.big{height:300px}'; document.head.appendChild(s); r.push(d.offsetHeight, document.body.offsetHeight);" +
            "d.remove(); r.push(document.body.offsetHeight, d.offsetHeight); document.title=r.join('|')</script></body>")
        assertEquals("20|20|70|70|90|70|300|370|70|0", title(p))
        // 1 first layout + height change + append + class/style change + remove (the appendChild of <style> and the class change are read together) = 5 at most
        assertTrue(p.scriptLayouts in 4..5, "layouts: ${p.scriptLayouts}")
    }

    @Test fun stylesheetsAreAppliedBeforeScriptsRun() {
        val css = java.net.URLEncoder.encode("#a{width:123px;height:7px}", "UTF-8").replace("+", "%20")
        val t = run("<div id=a></div>", "a.offsetWidth, a.offsetHeight", head = "<link rel=stylesheet href='data:text/css,$css'><style>body{margin:0}</style>")
        assertEquals("123|7", t)
    }

    @Test fun getComputedStyleGivesUsedValues() {
        val t = run("<div id=o><div id=a>x</div></div><span id=s>y</span>",
            """(function () { var c = getComputedStyle(a); return [c.width, c.height, c.display, c.getPropertyValue('margin-top'), c.paddingLeft, c.color, c.fontSize, c.position, c.getPropertyValue('--x'), getComputedStyle(s).display, getComputedStyle(s).width,
               getComputedStyle(a).marginLeft, c.boxSizing, getComputedStyle(document.createElement('p')).display === ''].join('/') })()""",
            head = "<style>body{margin:0} #o{width:400px;--x:7} #a{width:50%;height:10px;margin:3px 4px;padding:2px 6px;color:#f00;font-size:20px;box-sizing:border-box}</style>")
        assertEquals("200px/10px/block/3px/6px/rgb(255, 0, 0)/20px/static/7/inline/auto/4px/border-box/true", t)
    }

    @Test fun elementFromPointFindsTheTopmostElement() {
        val t = run("<div id=a></div><div id=b></div>", "document.elementFromPoint(10, 10).id, document.elementFromPoint(10, 70).id, document.elementFromPoint(390, 500) === document.documentElement, String(document.elementFromPoint(-1, 5)), String(document.elementFromPoint(10, 5000))",
            head = "<style>body{margin:0} #a{height:50px;background:#eee} #b{height:50px;margin-top:20px;background:#ccc}</style>")
        assertEquals("a|b|true|null|null", t)
    }

    @Test fun innerScrollersKeepAnOffsetAndMoveTheirContent() {
        val t = run("<div id=s><div id=k></div></div>", """s.scrollHeight, s.clientHeight, s.scrollTop, (s.scrollTop = 50, s.scrollTop), k.getBoundingClientRect().top, (s.scrollTop = 9999, s.scrollTop), (s.scrollTop = -5, s.scrollTop), k.offsetTop, s.scrollWidth""",
            head = "<style>body{margin:0} #s{overflow:auto;height:100px;width:100px} #k{height:500px;width:300px}</style>")
        assertEquals("500|100|0|50|-50|400|0|0|300", t)
    }

    @Test fun matchMediaAgreesWithMediaRules() {
        val queries = listOf("(max-width: 600px)", "(min-width: 401px)", "(width >= 400px)", "(400px <= width <= 800px)", "(width < 300px)", "screen and (min-width: 400px)", "print", "(orientation: portrait)", "(orientation: landscape)",
            "(hover: none) and (pointer: coarse)", "(hover: hover)", "(hover)", "(prefers-color-scheme: dark)", "(prefers-color-scheme: light)", "(min-resolution: 2dppx)", "(min-resolution: 3dppx)", "(-webkit-min-device-pixel-ratio: 2)",
            "not (max-width: 100px)", "(max-width: 100px), (min-width: 400px)", "(foo)", "not (foo)", "(min-width: abc)", "((max-width: 500px) and (min-width: 300px)) or (width: 1px)", "(min-aspect-ratio: 1/3)", "(display-mode: browser)", "(prefers-reduced-motion: reduce)", "(min-device-width: 400px)")
        val css = queries.withIndex().joinToString("") { (i, q) -> "@media $q { #q$i { width: 11px } }" }
        val divs = queries.indices.joinToString("") { "<div id=q$it></div>" }
        val qs = queries.joinToString(",") { "'" + it.replace("'", "\\'") + "'" }
        val t = run(divs, """[$qs].map(function (q, i) { var css = getComputedStyle(document.getElementById('q' + i)).width === '11px'; return matchMedia(q).matches === css ? 'ok' : 'MISMATCH ' + q }).join(',')""",
            head = "<style>div{width:1px}$css</style>")
        assertEquals(queries.indices.joinToString(",") { "ok" }, t)
    }

    @Test fun matchMediaValuesAndSerialization() {
        val t = run("", """matchMedia('(max-width: 600px)').matches, matchMedia('(MIN-WIDTH:100PX)').media, matchMedia('screen and (min-width:100px)').media, matchMedia('(foo)').matches, matchMedia('(foo)').media, matchMedia('(').media,
            matchMedia('(width>=400px)').media, matchMedia('').matches, matchMedia('').media, matchMedia('(prefers-color-scheme: dark)').matches, matchMedia('(foo), (min-width: 1px)').media, matchMedia('(foo), (min-width: 1px)').matches,
            matchMedia('(min-aspect-ratio:16/9)').media, matchMedia('(max-width: 600px)') instanceof MediaQueryList""")
        assertEquals("true|(min-width: 100px)|screen and (min-width: 100px)|false|not all|not all|(width >= 400px)|true||false|not all, (min-width: 1px)|true|(min-aspect-ratio: 16 / 9)|true", t)
        val dark = run("", "matchMedia('(prefers-color-scheme: dark)').matches, matchMedia('(prefers-color-scheme: light)').matches") { it.darkMode = true }
        assertEquals("true|false", dark)
    }

    @Test fun matchMediaFiresChangeWhenTheEnvironmentChanges() {
        val p = page("<head>$vp<title></title></head><body><script>var log=[]; var m=matchMedia('(max-width: 600px)'); var d=matchMedia('(prefers-color-scheme: dark)');" +
            "function upd() { document.title = log.join(',') }" +
            "m.addEventListener('change', e => { log.push('m:' + e.matches + ':' + e.media + ':' + (e.target === m || e.currentTarget === m)); upd() });" +
            "m.addListener(function (e) { log.push('legacy:' + e.matches); upd() }); d.onchange = function (e) { log.push('d:' + e.matches); upd() };" +
            "var gone = function () { log.push('removed-ran') }; m.addEventListener('change', gone); m.removeEventListener('change', gone);" +
            "addEventListener('resize', () => { log.push('resize:' + innerWidth); upd() })</script></body>")
        p.deviceWidth = 700.0
        waitFor("change") { title(p).contains("legacy:false") }
        assertEquals("resize:700,m:false:(max-width: 600px):true,legacy:false", title(p))
        p.darkMode = true
        waitFor("dark change") { title(p).contains("d:true") }
        p.deviceWidth = 500.0
        waitFor("back") { title(p).endsWith("legacy:true") }
        assertEquals("resize:700,m:false:(max-width: 600px):true,legacy:false,d:true,resize:500,m:true:(max-width: 600px):true,legacy:true", title(p))
    }

    @Test fun windowScrollingMovesThePageAndReportsPositions() {
        val moves = ArrayList<Pair<Double, Double>>()
        val p = page("<head>$vp<title></title><style>body{margin:0}</style></head><body><div id=t style='height:3000px;width:900px'></div><div id=m style='height:10px'></div>" +
            "<script>document.addEventListener('click', function () { scrollTo(0, 500); var a = [scrollY, pageYOffset, m.getBoundingClientRect().top, document.documentElement.scrollTop];" +
            "scrollBy(30, 20); a.push(scrollX, scrollY); scrollTo({top: 99999}); a.push(scrollY); scrollTo(-5, -5); a.push(scrollX, scrollY);" +
            "m.scrollIntoView(); a.push(scrollY, Math.round(m.getBoundingClientRect().top)); document.documentElement.scrollTop = 12; a.push(scrollY); document.title = a.join('|') })</script></body>") { it.onScrollRequest = { x, y -> synchronized(moves) { moves.add(x to y) } } }
        p.dispatchClick(p.doc.getElementById("t")!!)
        assertEquals("500|500|2500|500|30|520|2210|0|0|2210|790|12", title(p))
        assertEquals(listOf(0.0 to 500.0, 30.0 to 520.0, 30.0 to 2210.0, 0.0 to 0.0, 0.0 to 2210.0, 0.0 to 12.0), moves)
    }

    @Test fun scrollEventsAndPositionsReachScriptWhenTheHostScrolls() {
        val p = page("<head>$vp<title></title><style>body{margin:0}</style></head><body><div id=t style='height:3000px'></div><div id=m style='height:10px'></div>" +
            "<script>var n = 0; document.addEventListener('scroll', function () { n++; document.title = 'scroll:' + scrollY + ':' + Math.round(m.getBoundingClientRect().top) + ':' + n });</script></body>")
        p.scrollY = 100.0
        waitFor("scroll event") { title(p).startsWith("scroll:100:2900") }
        for (y in 101..140) p.scrollY = y.toDouble()      // a burst: coalesced, the last position always arrives
        waitFor("last scroll") { title(p).startsWith("scroll:140:2860") }
        assertTrue(title(p).substringAfterLast(':').toInt() < 41, title(p))
    }

    @Test fun intersectionObserverReportsInitialStateAndScrolling() {
        val p = page("<head>$vp<title></title><style>body{margin:0} .b{height:100px;width:200px} #far{margin-top:2000px} #half{margin-top:650px}</style></head><body><div id=near class=b></div><div id=half class=b></div><div id=far class=b></div>" +
            "<script>var log = {}; var io = new IntersectionObserver(function (es, o) { es.forEach(function (e) { log[e.target.id] = (log[e.target.id] || '') + (e.isIntersecting ? 'in' : 'out') + e.intersectionRatio.toFixed(2) + ';'; });" +
            "document.title = JSON.stringify(log) + (o === io) }, {threshold: [0, 0.5, 1]}); io.observe(near); io.observe(half); io.observe(far);</script></body>")
        // half starts at y=750 of an 800px viewport: 50px of 100 visible
        waitFor("initial") { title(p).contains("far") }
        assertEquals("""{"near":"in1.00;","half":"in0.50;","far":"out0.00;"}true""", title(p))
        p.scrollY = 1000.0      // far is at 2850: still out. half scrolls out.
        waitFor("half leaves") { title(p).contains("half\":\"in0.50;out0.00;") }
        p.scrollY = 2300.0
        waitFor("far arrives") { title(p).contains("far\":\"out0.00;in") }
    }

    @Test fun intersectionObserverHandlesRootMarginAndHiddenTargets() {
        val p = page("<head>$vp<title></title><style>body{margin:0} #a{margin-top:900px;height:50px} </style></head><body><div id=a></div><div id=h style='display:none'></div>" +
            "<script>var out = []; new IntersectionObserver(function (es) { es.forEach(function (e) { out.push(e.target.id + ':' + e.isIntersecting + ':' + JSON.stringify(e.rootBounds)); }); document.title = out.join(' ') }, {rootMargin: '0px 0px 200px 0px'}).observe(a);" +
            "var io2 = new IntersectionObserver(function (es) { out.push('h:' + es[0].isIntersecting + es[0].intersectionRatio); document.title = out.join(' ') }); io2.observe(h)</script></body>")
        waitFor("both") { title(p).contains("h:") && title(p).contains("a:") }
        assertTrue(title(p).contains("""a:true:{"x":0,"y":0,"width":400,"height":1000,"top":0,"right":400,"bottom":1000,"left":0}"""), title(p))
        assertTrue(title(p).contains("h:false0"), title(p))
    }

    @Test fun resizeObserverReportsRealSizesAndChanges() {
        val p = page("<head>$vp<title></title><style>body{margin:0} #a{width:120px;height:30px;padding:5px} #z{width:0;height:0}</style></head><body><div id=a></div><div id=z></div>" +
            "<script>var out = []; var ro = new ResizeObserver(function (es) { es.forEach(function (e) { var r = e.contentRect; out.push(e.target.id + ':' + r.width + 'x' + r.height + '@' + r.left + ',' + r.top + '/' + e.borderBoxSize[0].inlineSize); }); document.title = out.join(' ') });" +
            "ro.observe(a); ro.observe(z); document.addEventListener('click', function () { a.style.width = '200px' });</script></body>")
        waitFor("initial") { title(p).contains("a:") }
        assertEquals("a:120x30@5,5/130", title(p))     // the zero-size element is not reported, as in browsers
        p.dispatchClick(p.doc.getElementById("z")!!)
        waitFor("resize") { title(p).contains("a:200x30") }
        assertEquals("a:120x30@5,5/130 a:200x30@5,5/210", title(p))
    }

    @Test fun pagesWithoutLayoutStillRunDomScripts() {
        // the headless binding (no page behind it) answers zeros instead of failing
        val doc = app.palladium.engine.html.Html.parse("<div id=a>x</div>")
        val out = ArrayList<String>()
        val th = Thread(null, {
            val r = app.palladium.engine.js.Realm(); app.palladium.engine.js.JsShell.installConsole(r) { out.add(it) }
            app.palladium.engine.js.dom.DomBindings.install(r, doc)
            r.runScript("var a = document.getElementById('a'); console.log(a.offsetWidth, JSON.stringify(a.getBoundingClientRect()), a.getClientRects().length, getComputedStyle(a).display === '')", "t.js")
        }, "js", 64L * 1024 * 1024)
        th.start(); th.join()
        assertEquals(listOf("0 {\"x\":0,\"y\":0,\"width\":0,\"height\":0,\"top\":0,\"right\":0,\"bottom\":0,\"left\":0} 0 true"), out)
    }
}

