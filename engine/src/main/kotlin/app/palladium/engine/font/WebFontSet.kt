package app.palladium.engine.font

import app.palladium.engine.css.FontFaceRule
import app.palladium.engine.layout.FontSpec
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * One page's web fonts: the `@font-face` faces its style sheets declare (and the ones scripts add), which of them text needs, their
 * downloads and decoding, and what each text run is drawn with. Owned by the page; it keeps no font bytes (the platform holds the
 * font, registered under an id) and nothing outside the page refers to it, so closing the page ([release]) frees everything.
 *
 * Use is driven by layout: [resolve] answers per [FontSpec], and a code point that a not-yet-loaded face would draw starts that face's
 * download (only faces the page's text actually uses and whose unicode-range matches are fetched). Until a face arrives text uses
 * the next family of its list, which is what the browsers' `font-display: swap` does; every `font-display` value is treated so.
 * When fonts arrive the [Host] is told once per batch ([Host.changed]) and the page lays out again.
 */
class WebFontSet(private val host: Host) {
    interface Host {
        /** Blocking download of [url] (absolute or data:); throws on failure, size limits are the caller's. */
        fun fetch(url: String): ByteArray
        fun resolveUrl(url: String): String = url
        /** Run [task] on the page's download pool; false if the page is shut down. */
        fun submit(task: Runnable): Boolean
        /** Run [task] after [ms]; false if the page is shut down. */
        fun later(ms: Long, task: Runnable): Boolean
        fun register(id: Long, sfnt: ByteArray): Boolean
        fun unregister(id: Long)
        fun hasLocal(name: String): Boolean = false
        /** Fonts arrived or failed (after batching): lay the page out again. */
        fun changed()
        fun isCancel(e: Throwable): Boolean = Thread.currentThread().isInterrupted
        fun log(msg: String) {}
    }

    // ------------------------------------------------------------------ files and faces
    class FontFile(val key: String) {
        val id = nextId.incrementAndGet()
        /** Code point ranges the font covers; null: unknown (a `local()` font), treated as covering everything. */
        @Volatile var coverage: IntArray? = null
        @Volatile var axes: List<FontAxis> = emptyList()
        fun covers(cp: Int): Boolean {
            val c = coverage ?: return true
            var lo = 0; var hi = c.size / 2 - 1
            while (lo <= hi) { val m = (lo + hi) ushr 1; if (cp < c[m * 2]) hi = m - 1 else if (cp > c[m * 2 + 1]) lo = m + 1 else return true }
            return false
        }
        /** The family to draw with when this is a `local()` font. */
        @Volatile var local: String? = null
        val done = CompletableFuture<Boolean>()
        @Volatile var bytes = 0
    }

    class Face(@Volatile var def: FontFaceDef) {
        val status = AtomicInteger(UNLOADED)
        @Volatile var file: FontFile? = null
        @Volatile var error: String? = null
        /** Completes (with the face) when the face has loaded or failed. */
        val settled = CompletableFuture<Face>()
        /** Bytes a script handed over (`new FontFace(family, arrayBuffer)`), used instead of downloading; cleared once registered. */
        @Volatile var provided: ByteArray? = null
        /** Added by a script (`document.fonts.add`) rather than declared in CSS. */
        @Volatile var fromScript = false
    }

    private class State(val byFamily: Map<String, List<Face>>) { val isEmpty get() = byFamily.isEmpty() }

    private val ruleFaces = java.util.IdentityHashMap<FontFaceRule, Face?>()
    private val scriptFaces = ArrayList<Face>()
    private val allFaces = ArrayList<Face>()          // every face ever seen (guarded by this); kept for document.fonts
    private var activeRules: List<FontFaceRule> = emptyList()
    @Volatile private var state = State(emptyMap())
    private val files = ConcurrentHashMap<String, FontFile>()
    private val memo = ConcurrentHashMap<FontSpec, Resolved>()
    private val localMemo = ConcurrentHashMap<String, Boolean>()
    @Volatile private var closed = false
    /** False: faces are declared but never loaded (text keeps the fallback fonts); for comparing with and without web fonts. */
    @Volatile var enabled = true
    /** Bumped whenever what a face can draw changes: resolutions made earlier are recomputed. */
    val version = AtomicInteger()
    /** Bumped when a face finished loading or failed: a layout made before it may differ from one made after. */
    val loadVersion = AtomicInteger()
    private var order = 0

    /** True once any face is declared (a page without `@font-face` pays one volatile read per measure call). */
    val active: Boolean get() = !state.isEmpty

    // limits per page
    var maxFiles = 32
    var maxDownloadBytes = 40L shl 20
    var maxRegisteredBytes = 64L shl 20
    private val downloaded = AtomicLong(); private val registered = AtomicLong()
    private val started = AtomicInteger()
    private val inFlight = AtomicInteger()
    /** Faces whose download was asked for and has not settled. */
    val loadingFaces = AtomicInteger()
    /** A face started loading or a batch settled (any thread): `document.fonts` looks at its status again. */
    @Volatile var onActivity: (() -> Unit)? = null
    val stats = Stats()
    class Stats { val requests = AtomicInteger(); val loaded = AtomicInteger(); val failed = AtomicInteger(); val bytes = AtomicLong(); val decodeMs = AtomicLong(); val notifies = AtomicInteger() }

    /** Called (from a pool thread) after a batch of faces settled: `document.fonts` events. */
    @Volatile var onSettled: (() -> Unit)? = null

    // ------------------------------------------------------------------ declaring
    /** The `@font-face` rules the page's current style pass found (later rules win overlaps). Idempotent; cheap when nothing changed. */
    fun update(rules: List<FontFaceRule>) {
        synchronized(this) {
            if (rules.size == activeRules.size && rules.indices.all { rules[it] === activeRules[it] }) return
            activeRules = ArrayList(rules)
            for (r in rules) if (!ruleFaces.containsKey(r)) {
                val d = FontFaceDef.parse(r)
                val f = d?.let { Face(it).also { f -> allFaces.add(f) } }
                ruleFaces[r] = f
            }
            rebuild()
        }
    }

    /** A face made by a script (the `FontFace` constructor, once added to `document.fonts`). */
    fun addScriptFace(f: Face) {
        synchronized(this) { f.fromScript = true; if (f !in scriptFaces) scriptFaces.add(f); if (f !in allFaces) allFaces.add(f); rebuild() }
        if (f.status.get() == LOADED) changedSoon()   // text that names the family can use it now
    }
    fun removeScriptFace(f: Face) { synchronized(this) { scriptFaces.remove(f); rebuild() }; if (f.status.get() == LOADED) changedSoon() }
    fun clearScriptFaces() { val had = synchronized(this) { scriptFaces.any { it.status.get() == LOADED }.also { scriptFaces.clear(); rebuild() } }; if (had) changedSoon() }
    fun faces(): List<Face> = synchronized(this) { ArrayList(allFaces) }
    /** Faces now in effect (declared by the current rules, plus script ones), in declaration order. */
    fun effectiveFaces(): List<Face> = synchronized(this) { (activeRules.mapNotNull { ruleFaces[it] } + scriptFaces).distinct() }

    private fun rebuild() {
        val m = LinkedHashMap<String, ArrayList<Face>>()
        var i = 0
        for (r in activeRules) ruleFaces[r]?.let { f -> f.def.order = i++; m.getOrPut(f.def.family.lowercase()) { ArrayList() }.add(f) }
        for (f in scriptFaces) { f.def.order = i++; m.getOrPut(f.def.family.lowercase()) { ArrayList() }.add(f) }
        state = State(m)
        memo.clear(); version.incrementAndGet()
    }

    // ------------------------------------------------------------------ resolving
    /** A pending [version] check: what a `FontSpec` resolves to now. Null when no web font family is involved (the platform alone decides). */
    fun resolve(spec: FontSpec): Resolved? {
        val fam = spec.families
        if (fam.isEmpty() || WebFontKey.isKey(fam[0])) return null
        val st = state
        if (st.isEmpty) return null
        val v = version.get()
        val m = memo[spec]
        if (m != null && m.version == v) return if (m.involved) m else null
        val r = build(spec, st, v)
        if (memo.size > 3000) memo.clear()
        memo[spec] = r
        return if (r.involved) r else null
    }

    private fun isGeneric(l: String) = l in FontFaceDef.GENERIC || l.startsWith("ui-") || l == "-apple-system" || l == "blinkmacsystemfont"

    private fun build(spec: FontSpec, st: State, v: Int): Resolved {
        val steps = ArrayList<List<Face>?>()   // null: a system font ends the walk
        var involved = false
        for (name in spec.families) {
            val l = name.lowercase()
            val faces = st.byFamily[l]
            if (faces != null) {
                val best = FontMatcher.best(faces.map { it.def }, spec.weight.toDouble(), spec.italic, spec.stretch)
                steps.add(faces.filter { f -> best.any { it === f.def } }); involved = true
            } else if (isGeneric(l) || localMemo.getOrPut(l) { host.hasLocal(name) }) { steps.add(null); break }
        }
        return Resolved(this, spec, steps, involved, v)
    }

    /** Starts the face's download if nothing has (called from layout when text needs it). */
    internal fun request(face: Face) {
        if (closed || !enabled || !face.status.compareAndSet(UNLOADED, LOADING)) return
        stats.requests.incrementAndGet(); loadingFaces.incrementAndGet()
        if (!host.submit { runLoad(face) }) { face.status.set(UNLOADED); loadingFaces.decrementAndGet() } else onActivity?.invoke()
    }

    /** `FontFace.load()`/`document.fonts.load()`: start loading now whatever the text. */
    fun load(face: Face): CompletableFuture<Face> { request(face); return face.settled }

    // ------------------------------------------------------------------ loading
    private fun runLoad(face: Face) {
        inFlight.incrementAndGet()
        try {
            val provided = face.provided
            if (provided != null) { face.provided = null; if (tryBytes(face, provided, "script")) return else { settle(face, false, face.error ?: "invalid font data"); return } }
            var lastError = "no usable source"
            for (src in face.def.sources) {
                if (!src.supported) continue
                if (closed) { face.status.set(UNLOADED); loadingFaces.decrementAndGet(); return }
                if (src.local != null) {
                    if (!(localMemo.getOrPut(src.local.lowercase()) { host.hasLocal(src.local) })) continue
                    val f = files.computeIfAbsent("local:" + src.local.lowercase()) { FontFile(it).also { f -> f.local = src.local; f.done.complete(true) } }
                    face.file = f; settle(face, true, null); return
                }
                val url = host.resolveUrl(src.url!!)
                var file = files[url]
                val mine: Boolean
                if (file == null) {
                    if (started.incrementAndGet() > maxFiles) { lastError = "too many fonts on this page"; continue }
                    val nf = FontFile(url); val prev = files.putIfAbsent(url, nf)
                    mine = prev == null; file = prev ?: nf
                } else mine = false
                if (mine) {
                    val ok = try { fetchAndRegister(file, url) } catch (e: Throwable) {
                        if (host.isCancel(e) || closed) { files.remove(url, file); file.done.complete(false); face.status.set(UNLOADED); loadingFaces.decrementAndGet(); return }
                        lastError = "$url: ${e.message ?: e.javaClass.simpleName}"; false
                    }
                    if (!ok && file.coverage == null && lastError == "no usable source") lastError = "$url: failed"
                    file.done.complete(ok)
                    if (!ok) { files.remove(url, file) }
                    if (ok) { face.file = file; settle(face, true, null); return }
                } else {
                    val ok = try { file.done.get() } catch (e: Exception) { false }
                    if (ok) { face.file = file; settle(face, true, null); return }
                    lastError = "$url: failed"
                }
            }
            settle(face, false, lastError)
        } catch (e: Throwable) {
            if (host.isCancel(e) || closed) { face.status.set(UNLOADED); loadingFaces.decrementAndGet(); return }
            settle(face, false, "${e.javaClass.simpleName}: ${e.message}")
        } finally { inFlight.decrementAndGet() }
    }

    private fun fetchAndRegister(file: FontFile, url: String): Boolean {
        if (downloaded.get() > maxDownloadBytes) throw FontException("page font download budget used up")
        val t0 = System.nanoTime()
        val bytes = host.fetch(url)
        downloaded.addAndGet(bytes.size.toLong()); stats.bytes.addAndGet(bytes.size.toLong())
        file.bytes = bytes.size
        val ok = registerBytes(file, bytes)
        val ms = (System.nanoTime() - t0) / 1_000_000
        stats.decodeMs.addAndGet(ms)
        if (ok) host.log("web font: ${url.take(120)} ${bytes.size} bytes, ${file.axes.size} axes, fetch+decode $ms ms")
        return ok
    }

    private fun tryBytes(face: Face, bytes: ByteArray, what: String): Boolean {
        val f = FontFile("$what:" + face.def.family + "#" + nextId.incrementAndGet())
        files[f.key] = f
        val ok = try { registerBytes(f, bytes) } catch (e: FontException) { face.error = e.message; false }
        f.done.complete(ok)
        if (ok) { face.file = f; settle(face, true, null) }
        return ok
    }

    private fun registerBytes(file: FontFile, bytes: ByteArray): Boolean {
        val font = FontFormats.load(bytes)   // FontException: logged by the caller
        if (registered.addAndGet(font.data.size.toLong()) > maxRegisteredBytes) { registered.addAndGet(-font.data.size.toLong()); throw FontException("page font memory budget used up") }
        file.coverage = font.coverage; file.axes = font.axes
        if (closed) return false
        if (!host.register(file.id, font.data)) { registered.addAndGet(-font.data.size.toLong()); throw FontException("the platform rejected the font") }
        return true
    }

    private fun settle(face: Face, ok: Boolean, err: String?) {
        face.error = err
        face.status.set(if (ok) LOADED else FAILED); loadingFaces.decrementAndGet()
        if (ok) stats.loaded.incrementAndGet() else { stats.failed.incrementAndGet(); host.log("web font ${face.def.family} ${fmtW(face.def)}: $err") }
        face.settled.complete(face)
        changedSoon()
    }

    private fun fmtW(d: FontFaceDef) = if (d.weightMin == d.weightMax) d.weightMin.toInt().toString() else "${d.weightMin.toInt()}-${d.weightMax.toInt()}"

    // ------------------------------------------------------------------ change notification (batched)
    private val pending = AtomicBoolean()
    private fun changedSoon() {
        version.incrementAndGet(); loadVersion.incrementAndGet(); memo.clear()
        if (closed) return
        // fonts that arrive close together (a page's whole set is requested by its first layout) cause one relayout
        if (pending.compareAndSet(false, true)) {
            firstSettleNanos = System.nanoTime()
            if (!host.later(BATCH_MS) { tick() }) pending.set(false)
        }
    }
    @Volatile private var firstSettleNanos = 0L
    /** Waits for every download that was in flight when the first one settled (their arrival order and gaps, which vary under load, then don't matter); a slow one is waited for at most [MAX_WAIT_MS]. */
    private fun tick() {
        if (!closed && loadingFaces.get() > 0 && (System.nanoTime() - firstSettleNanos) / 1_000_000 < MAX_WAIT_MS) {
            if (host.later(BATCH_MS) { tick() }) return
        }
        flush()
    }
    private fun flush() {
        pending.set(false)
        if (closed) return
        stats.notifies.incrementAndGet()
        host.changed()
        onSettled?.invoke(); onActivity?.invoke()
    }

    /** True while any face is downloading. */
    val loading: Boolean get() = inFlight.get() > 0 || pending.get()

    /** The page is closed: downloads stop, fonts are unregistered, nothing is notified. */
    fun release() {
        closed = true; onSettled = null; onActivity = null
        val ids = files.values.map { it.id }
        files.clear(); memo.clear()
        synchronized(this) { ruleFaces.clear(); scriptFaces.clear(); allFaces.clear(); activeRules = emptyList(); state = State(emptyMap()) }
        for (id in ids) try { host.unregister(id) } catch (e: Throwable) {}
    }

    companion object {
        const val UNLOADED = 0; const val LOADING = 1; const val LOADED = 2; const val FAILED = 3
        const val BATCH_MS = 40L
        const val MAX_WAIT_MS = 250L
        private val nextId = AtomicLong(0)
    }
}

/** What one [FontSpec] draws with: its family list walked per code point ([pick]), with the platform specs for the web faces. */
class Resolved internal constructor(private val set: WebFontSet, val spec: FontSpec, private val steps: List<List<WebFontSet.Face>?>, val involved: Boolean, val version: Int) {
    private val specs = ConcurrentHashMap<WebFontSet.Face, FontSpec>(4)
    private val ascii = arrayOfNulls<Any>(128)   // UNSET until filled: Face or SYSTEM
    /** The same for the rest of the BMP below [LOW_LIMIT] (curly quotes, dashes, accents: common in text), in blocks of 128 made when first needed. */
    private val low = arrayOfNulls<Array<Any?>>(LOW_LIMIT shr 7)
    /** The spec for the platform's line metrics (the first loaded web face, else [spec]); made once, a [Resolved] lives only until the set changes. */
    private var primary: FontSpec? = null

    /** The face drawing [cp], or null for the platform's own font; starts a download for a face the text needs. */
    fun pick(cp: Int): WebFontSet.Face? {
        if (cp < 128) {
            val c = ascii[cp]
            if (c != null) return if (c === SYSTEM) null else c as WebFontSet.Face
            val f = compute(cp)
            ascii[cp] = f ?: SYSTEM
            return f
        }
        if (cp < LOW_LIMIT) {
            val block = low[cp shr 7] ?: arrayOfNulls<Any>(128).also { low[cp shr 7] = it }
            val c = block[cp and 127]
            if (c != null) return if (c === SYSTEM) null else c as WebFontSet.Face
            val f = compute(cp)
            block[cp and 127] = f ?: SYSTEM
            return f
        }
        return compute(cp)
    }

    /**
     * The spec to draw all of [text] with when one font draws every character (nearly always), else null (use [split]). Allocates nothing:
     * this runs for every measure and draw call of a page that has web fonts.
     */
    fun uniform(text: String): FontSpec? {
        var cur: WebFontSet.Face? = null; var first = true; var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val f = pick(cp)
            if (first) { cur = f; first = false } else if (f !== cur) return null
            i += Character.charCount(cp)
        }
        return if (cur == null) spec else specFor(cur)
    }

    /** The spec line metrics (ascent, descent, x-height) are taken from. */
    fun primarySpec(): FontSpec = primary ?: (primary().let { if (it == null) spec else specFor(it) }).also { primary = it }

    private fun compute(cp: Int): WebFontSet.Face? {
        for (step in steps) {
            if (step == null) return null
            for (i in step.indices.reversed()) {
                val f = step[i]
                if (!f.def.covers(cp)) continue
                when (f.status.get()) {
                    WebFontSet.UNLOADED -> set.request(f)
                    WebFontSet.LOADED -> { val file = f.file; if (file != null && file.covers(cp)) return f }
                }
                break   // the first face whose range has the character decides; if it cannot draw it yet, the next family does
            }
        }
        return null
    }

    /** The face that would draw [cp] if it were loaded (its state is whatever it is; nothing is requested): null for a platform font. For `document.fonts.check/load`. */
    fun matchFor(cp: Int): WebFontSet.Face? {
        for (step in steps) {
            if (step == null) return null
            for (i in step.indices.reversed()) { val f = step[i]; if (f.def.covers(cp)) return f }
        }
        return null
    }

    /** The first loaded face of the first web family: what line metrics come from (null: the platform's font). */
    fun primary(): WebFontSet.Face? {
        for (step in steps) {
            if (step == null) return null
            for (i in step.indices.reversed()) { val f = step[i]; if (f.status.get() == WebFontSet.LOADED && f.file != null && f.def.covers('x'.code)) return f }
        }
        return null
    }

    /** The spec to give the platform for text drawn with [face]. */
    fun specFor(face: WebFontSet.Face): FontSpec = specs.getOrPut(face) { build(face) }

    private fun build(face: WebFontSet.Face): FontSpec {
        val file = face.file!!
        file.local?.let { return FontSpec(listOf(it), spec.size, spec.weight, spec.italic, spec.smallCaps, spec.stretch, spec.variations) }
        val d = face.def
        val axes = ArrayList<Pair<String, Double>>()
        val byTag = file.axes.associateBy { it.tag }
        fun clamp(a: FontAxis, v: Double) = v.coerceIn(a.min, a.max)
        var hasWght = false
        byTag["wght"]?.let { a -> hasWght = true; axes.add("wght" to clamp(a, spec.weight.toDouble().coerceIn(d.weightMin, d.weightMax))) }
        byTag["wdth"]?.let { a -> axes.add("wdth" to clamp(a, spec.stretch.coerceIn(d.stretchMin, d.stretchMax))) }
        var hasSlant = false
        byTag["slnt"]?.let { a -> hasSlant = true
            val ang = if (spec.italic && d.style != FontFaceDef.Style.NORMAL) spec.let { 14.0.coerceIn(d.obliqueMin, d.obliqueMax) } else 0.0
            axes.add("slnt" to clamp(a, -ang)) }
        byTag["ital"]?.let { a -> hasSlant = true; axes.add("ital" to clamp(a, if (spec.italic && d.style == FontFaceDef.Style.ITALIC) 1.0 else 0.0)) }
        byTag["opsz"]?.let { a -> axes.add("opsz" to clamp(a, spec.size)) }
        // font-variation-settings: "wght" 650, "wdth" 80 (axes the font has; values clamped to the axis)
        if (spec.variations.isNotEmpty()) for (item in spec.variations.split(',')) {
            val p = item.trim().split(Regex("\\s+"))
            if (p.size != 2) continue
            val tag = p[0].trim('"', '\''); val v = p[1].toDoubleOrNull() ?: continue
            val a = byTag[tag] ?: continue
            axes.removeAll { it.first == tag }; axes.add(tag to clamp(a, v))
        }
        val fakeBold = spec.weight >= 600 && d.weightMax < 600 && !hasWght
        val fakeItalic = spec.italic && d.style == FontFaceDef.Style.NORMAL && !hasSlant
        return FontSpec(listOf(WebFontKey(file.id, axes, fakeBold, fakeItalic).encode()), spec.size, spec.weight, spec.italic, spec.smallCaps, spec.stretch, "")
    }

    /** A piece of a text run drawn with one font. */
    class Seg(val text: String, val spec: FontSpec)

    /** Splits [text] by the font that draws each character; one piece in the common case. */
    fun split(text: String): List<Seg> {
        var start = 0; var cur: WebFontSet.Face? = null; var i = 0; var any = false
        var out: ArrayList<Seg>? = null
        while (i < text.length) {
            val cp = text.codePointAt(i); val n = Character.charCount(cp)
            val f = pick(cp)
            if (!any) { cur = f; any = true }
            else if (f !== cur) {
                if (out == null) out = ArrayList(4)
                out.add(Seg(text.substring(start, i), if (cur == null) spec else specFor(cur)))
                start = i; cur = f
            }
            i += n
        }
        if (out == null) return listOf(Seg(text, if (cur == null) spec else specFor(cur)))
        out.add(Seg(text.substring(start), if (cur == null) spec else specFor(cur)))
        return out
    }
    private companion object { val SYSTEM = Any(); const val LOW_LIMIT = 0x3000 }
}
