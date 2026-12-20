package app.palladium.engine.selftest

/**
 * Keep the workload stable across phone builds. Bump its version when changing the DOM, styles or passes.
 * The short about: URL alone is stored in history, screenshots and reports.
 */
object MemoryFixture {
    const val URL = "about:selftest-memory"

    fun html(): String = buildString {
        append("""<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width">
            <title>Memory v1 in progress</title><style>
            body { margin:0; color:#213141; font:16px sans-serif; background:#f3f6fa }
            header { background:#104644; color:white; padding:36px 16px 18px }
            main { padding:10px } article { padding:14px; margin:8px 0; background:white }
            .card { border-left:4px solid #298678 } .card > * { margin:4px 0 }
            .story h2 { font-size:18px } .card span { color:#14625d }
            article p { color:#43546a; line-height:1.3 } .card small { font-size:12px }
            main.compact .story { padding-top:4px; padding-bottom:4px }
            main.compact h2 { font-size:15px }
        """)
        repeat(17) { append(".c$it .summary { padding-left:${it}px }") }
        append("</style><header id=status>Memory v1 in progress</header><main id=list>")
        for (i in 1..600) {
            append("""<article class="card story c${i % 17}" style="margin-left:${i % 11}px">
                <h2><span>Article $i</span></h2><p class="summary">Offline reading list. This paragraph wraps at the width of the screen.</p>
                <small>Section ${i % 17 + 1}</small></article>""")
        }
        append("""</main><script>
            var list = document.getElementById('list'), heights = [];
            for (var i = 0; i < 4; ++i) {
                list.className = i % 2 ? 'regular' : 'compact';
                heights.push(list.offsetHeight);
            }
            if (heights[0] > 0 && heights[1] > heights[0] && heights[2] === heights[0] && heights[3] === heights[1]) {
                document.title = 'Memory v1: 600 articles, 4 passes';
                document.getElementById('status').textContent = document.title;
            } else {
                document.title = 'Memory v1 incomplete';
            }
        </script>""")
    }
}
