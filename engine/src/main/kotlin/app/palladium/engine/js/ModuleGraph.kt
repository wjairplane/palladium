package app.palladium.engine.js

/** What a page (or a test) provides to the module system: URL resolution and fetching of module graphs. */
interface ModuleHost {
    /** Resolve [specifier] as written in a module at [referrerUrl] to an absolute URL (import maps included); throws a JS TypeError if it can't. */
    fun resolve(specifier: String, referrerUrl: String): String
    /** The URL relative specifiers of a script that came from [fileName] resolve against (`import()` in a classic script). */
    fun baseUrl(fileName: String): String
    /** Fetch the module at [url] and everything it imports into the realm's module map; later, on the script thread, call [done] with the root or the error. */
    fun loadGraph(url: String, referrerUrl: String, done: (ModuleRecord?, Any?) -> Unit)
}

/**
 * A source text module in a realm's module system: the compiled code ([code], shared between pages) plus what linking and evaluating
 * it produced. [requested] is filled by whoever loaded the graph (parallel to [ModuleInfo.requests]).
 * Statuses and the async-evaluation bookkeeping follow ECMA-262's Cyclic Module Record.
 */
class ModuleRecord(val url: String, val fileName: String, val code: FunctionCode, val inline: Boolean = false) {
    companion object { const val UNLINKED = 0; const val LINKING = 1; const val LINKED = 2; const val EVALUATING = 3; const val EVALUATING_ASYNC = 4; const val EVALUATED = 5 }
    val info: ModuleInfo get() = code.module!!
    @JvmField var requested: Array<ModuleRecord?> = arrayOfNulls(code.module!!.requests.size)
    var status = UNLINKED
    var hasError = false
    var error: Any? = null
    var environment: Scope? = null
    var meta: JSObject? = null
    internal var namespace: ModuleNamespace? = null
    internal var dfsIndex = 0; internal var dfsAncestor = 0
    internal var cycleRoot: ModuleRecord? = null
    internal var asyncOrder = 0L; internal var asyncEvaluation = false
    internal var capability: PromiseCapability? = null
    internal val asyncParents = ArrayList<ModuleRecord>()
    internal var pendingAsyncDeps = 0
    /** [ModuleSystem.evaluate] has been asked for (a second script for the same URL only fires `load`). */
    val evaluationRequested get() = capability != null || status >= EVALUATING
    val statusName get() = arrayOf("unlinked", "linking", "linked", "evaluating", "evaluating-async", "evaluated")[status]
    override fun toString() = "Module($url)"
}

/** An export resolved to the binding that holds it: [local] a name in [module]'s scope, or null for the module's namespace object. */
class ResolvedBinding(val module: ModuleRecord, val local: String?)

/** A module namespace exotic object: sealed, sorted names, live values. */
class ModuleNamespace(val module: ModuleRecord, val names: List<String>, private val bindings: Map<String, ResolvedBinding>, realm: Realm) : JSObject(null) {
    init {
        exotic = true
        toDict()
        extensible = false
        putProp(realm.symToStringTag, Prop("Module", 0))
    }
    override val className get() = "Module"
    private fun value(name: String): Any? {
        val b = bindings[name]!!
        if (b.local == null) return b.module.ns()
        val env = b.module.environment ?: throw Realm.current().referenceError("Cannot access '$name' before initialization")
        val v = env.slots[b.module.info.scope.vars[b.local]!!.slot]
        if (v === TDZ) throw Realm.current().referenceError("Cannot access '$name' before initialization")
        return v
    }
    override fun getOwnProperty(key: Any): Prop? {
        if (key !is String) return ownProp(key)
        if (key !in bindings) return null
        return Prop(value(key), PW or PE)
    }
    override fun get(key: Any, receiver: Any?): Any? {
        if (key !is String) return ownProp(key)?.value ?: Undefined
        return if (key in bindings) value(key) else Undefined
    }
    override fun hasProperty(key: Any): Boolean = if (key is String) key in bindings else ownProp(key) != null
    override fun set(key: Any, value: Any?, receiver: Any?) = false
    override fun delete(key: Any): Boolean = if (key is String) key !in bindings else ownProp(key) == null
    override fun defineOwnProperty(key: Any, d: Desc, throwOnFail: Boolean): Boolean {
        if (key !is String) {
            val cur = ownProp(key) ?: return fail(throwOnFail, "Cannot define property ${keyStr(key)}, object is not extensible")
            if (d.configurable == true || d.enumerable == true || d.isAccessor || d.writable == true || (d.value != null && !JS.sameValue(d.value, cur.value))) return fail(throwOnFail, "Cannot redefine property: ${keyStr(key)}")
            return true
        }
        if (key !in bindings) return fail(throwOnFail, "Cannot define property $key, object is not extensible")
        if (d.configurable == true || d.enumerable == false || d.isAccessor || d.writable == false || (d.value != null && !JS.sameValue(d.value, value(key)))) return fail(throwOnFail, "Cannot redefine property: $key")
        return true
    }
    override fun ownKeys(): List<Any> { val out = ArrayList<Any>(names); for (k in propKeys()) if (k !is String) out.add(k); return out }
    override fun setProto(p: JSObject?) = p == null
    override fun preventExtensions() = true
    override fun isExtensible() = false
}

private fun ModuleRecord.ns(): ModuleNamespace = namespace ?: throw IllegalStateException("namespace of an unlinked module")

/** The module system of one realm: the module map and the link and evaluate algorithms of ECMA-262 (cyclic module records, with top-level await). */
class ModuleSystem(private val realm: Realm) {
    /** Modules by URL (inline modules aren't in it): one instance per URL. */
    val map = HashMap<String, ModuleRecord>()
    private val byFile = HashMap<String, ModuleRecord>()
    var host: ModuleHost? = null
    private var asyncCounter = 0L

    fun unregister(rec: ModuleRecord) { if (map[rec.url] === rec) map.remove(rec.url); if (byFile[rec.fileName] === rec) byFile.remove(rec.fileName) }
    fun register(rec: ModuleRecord) { if (!rec.inline) map.putIfAbsent(rec.url, rec); byFile.putIfAbsent(rec.fileName, rec) }
    fun forFile(fileName: String): ModuleRecord? = byFile[fileName]

    /** Compile [src]; a JS SyntaxError if it doesn't parse. */
    fun parse(src: String, fileName: String, url: String, inline: Boolean): ModuleRecord {
        val code = try { Modules.compile(src, fileName) }
            catch (e: SyntaxErrorEx) { throw realm.syntaxErrorAt(e, fileName) }
            catch (e: IllegalStateException) { throw realm.syntaxError(e.message ?: "Syntax error") }
        return ModuleRecord(url, fileName, code, inline)
    }

    // ------------------------------------------------------------------ exports
    private val AMBIGUOUS = ResolvedBinding(ModuleRecord("", "", FunctionCode("", 0, IntArray(0), arrayOfNulls(0), 0, true, false, false, false, "script", IntArray(0), "").also { it.module = ModuleInfo(emptyList(), false, emptyMap(), ScopeInfo("module", null, null), emptyList(), emptyList(), emptyList(), null) }), null)

    fun exportedNames(m: ModuleRecord, seen: MutableSet<ModuleRecord> = HashSet()): List<String> {
        if (!seen.add(m)) return emptyList()
        val names = LinkedHashSet<String>()
        names.addAll(m.info.exports.keys); for (ie in m.info.indirectExports) names.add(ie.exportName)
        for (r in m.info.starExports) for (n in exportedNames(m.requested[r]!!, seen)) if (n != "default") names.add(n)
        return names.toList()
    }

    private class Seen(val m: ModuleRecord, val name: String)
    /** The binding [name] of [m] stands for, null if it has none, [AMBIGUOUS] if star exports conflict. */
    fun resolveExport(m: ModuleRecord, name: String): ResolvedBinding? = resolveExport(m, name, ArrayList())
    private fun resolveExport(m: ModuleRecord, name: String, seen: MutableList<Seen>): ResolvedBinding? {
        for (s in seen) if (s.m === m && s.name == name) return null
        seen.add(Seen(m, name))
        m.info.exports[name]?.let { return ResolvedBinding(m, it) }
        for (ie in m.info.indirectExports) if (ie.exportName == name) {
            val target = m.requested[ie.request]!!
            return if (ie.importName == "*") ResolvedBinding(target, null) else resolveExport(target, ie.importName, seen)
        }
        if (name == "default") return null
        var star: ResolvedBinding? = null
        for (r in m.info.starExports) {
            val res = resolveExport(m.requested[r]!!, name, seen)
            if (res === AMBIGUOUS) return AMBIGUOUS
            if (res != null) { if (star == null) star = res else if (res.module !== star.module || res.local != star.local) return AMBIGUOUS }
        }
        return star
    }

    fun namespace(m: ModuleRecord): ModuleNamespace {
        m.namespace?.let { return it }
        val names = ArrayList<String>(); val bindings = HashMap<String, ResolvedBinding>()
        for (n in exportedNames(m)) { val r = resolveExport(m, n); if (r != null && r !== AMBIGUOUS) { names.add(n); bindings[n] = r } }
        names.sort()
        return ModuleNamespace(m, names, bindings, realm).also { m.namespace = it }
    }

    // ------------------------------------------------------------------ link
    fun link(root: ModuleRecord) {
        val prev = Realm.enter(realm)
        val stack = ArrayList<ModuleRecord>()
        try { innerLink(root, stack, 0) }
        catch (e: JSException) { for (m in stack) { m.status = ModuleRecord.UNLINKED; m.environment = null }; throw e }
        finally { Realm.leave(prev) }
    }

    private fun missing(m: ModuleRecord, request: Int) = realm.typeError("Module ${m.info.requests[request]} was not loaded")

    private fun innerLink(m: ModuleRecord, stack: ArrayList<ModuleRecord>, index0: Int): Int {
        if (m.status != ModuleRecord.UNLINKED) return index0
        var index = index0
        m.status = ModuleRecord.LINKING; m.dfsIndex = index; m.dfsAncestor = index; index++
        stack.add(m)
        m.info.unsupported?.let { throw realm.syntaxError("Importing a module of type '$it' is not supported") }
        m.environment = realm.vm.scopeFor(m.info.scope, null)
        for (i in m.requested.indices) {
            val r = m.requested[i] ?: throw missing(m, i)
            index = innerLink(r, stack, index)
            if (r.status == ModuleRecord.LINKING) m.dfsAncestor = minOf(m.dfsAncestor, r.dfsAncestor)
        }
        initializeEnvironment(m)
        if (m.dfsAncestor == m.dfsIndex) while (true) { val x = stack.removeAt(stack.size - 1); x.status = ModuleRecord.LINKED; if (x === m) break }
        return index
    }

    private fun initializeEnvironment(m: ModuleRecord) {
        val info = m.info
        for (ie in info.indirectExports) {
            val r = resolveExport(m, ie.exportName)
            if (r == null || r === AMBIGUOUS) throw notProvided(m, ie.request, ie.importName, r === AMBIGUOUS)
        }
        val env = m.environment!!
        for (imp in info.imports) {
            val target = m.requested[imp.request]!!
            val slot = info.scope.vars[imp.local]!!.slot
            if (imp.importName == "*") { env.slots[slot] = namespace(target); continue }
            val r = resolveExport(target, imp.importName)
            if (r == null || r === AMBIGUOUS) throw notProvided(m, imp.request, imp.importName, r === AMBIGUOUS)
            env.slots[slot] = if (r.local == null) namespace(r.module) else ImportRef(r.module.environment!!, r.module.info.scope.vars[r.local]!!.slot)
        }
        info.init?.let { realm.vm.runModuleInit(it, env) }
    }
    private fun notProvided(m: ModuleRecord, request: Int, name: String, ambiguous: Boolean): JSException {
        val spec = m.info.requests[request]
        return realm.syntaxError(if (ambiguous) "The requested module '$spec' contains conflicting star exports for name '$name'" else "The requested module '$spec' does not provide an export named '$name'")
    }

    // ------------------------------------------------------------------ evaluate
    /** Evaluates [root] and its dependencies (each once); the promise settles when it, and everything it waits for, is done. */
    fun evaluate(root: ModuleRecord): JSObject {
        val prev = Realm.enter(realm)
        try {
            var m = root
            if (m.status == ModuleRecord.EVALUATING_ASYNC || m.status == ModuleRecord.EVALUATED) m = m.cycleRoot ?: m
            m.capability?.let { return it.promise }
            val stack = ArrayList<ModuleRecord>()
            val cap = realm.newPromiseCapability()
            m.capability = cap
            try {
                innerEvaluate(m, stack, 0)
                if (!m.asyncEvaluation) cap.resolve(Undefined)
            } catch (e: JSException) {
                for (x in stack) { x.status = ModuleRecord.EVALUATED; x.hasError = true; x.error = e.value }
                cap.reject(e.value)
            }
            return cap.promise
        } finally { Realm.leave(prev) }
    }

    private fun innerEvaluate(m: ModuleRecord, stack: ArrayList<ModuleRecord>, index0: Int): Int {
        if (m.status == ModuleRecord.EVALUATING_ASYNC || m.status == ModuleRecord.EVALUATED) { if (m.hasError) throw JSException(m.error); return index0 }
        if (m.status == ModuleRecord.EVALUATING) return index0
        check(m.status == ModuleRecord.LINKED) { "module ${m.url} is not linked" }
        var index = index0
        m.status = ModuleRecord.EVALUATING; m.dfsIndex = index; m.dfsAncestor = index; m.pendingAsyncDeps = 0; index++
        stack.add(m)
        for (r0 in m.requested) {
            var r = r0!!
            index = innerEvaluate(r, stack, index)
            if (r.status == ModuleRecord.EVALUATING) m.dfsAncestor = minOf(m.dfsAncestor, r.dfsAncestor)
            else { r = r.cycleRoot ?: r; if (r.hasError) throw JSException(r.error) }
            if (r.asyncEvaluation) { m.pendingAsyncDeps++; r.asyncParents.add(m) }
        }
        if (m.pendingAsyncDeps > 0 || m.info.topLevelAwait) {
            m.asyncEvaluation = true; m.asyncOrder = ++asyncCounter
            if (m.pendingAsyncDeps == 0) executeAsync(m)
        } else executeSync(m)
        if (m.dfsAncestor == m.dfsIndex) while (true) {
            val x = stack.removeAt(stack.size - 1)
            x.status = if (!x.asyncEvaluation) ModuleRecord.EVALUATED else ModuleRecord.EVALUATING_ASYNC
            x.cycleRoot = m
            if (x === m) break
        }
        return index
    }

    private fun executeSync(m: ModuleRecord) { realm.vm.runModuleBody(m.code, m.environment!!) }

    private fun executeAsync(m: ModuleRecord) {
        val p = try { realm.vm.runModuleBody(m.code, m.environment!!)!! } catch (e: JSException) { asyncRejected(m, e.value); return }
        realm.awaitValue(p, { asyncFulfilled(m) }, { e -> asyncRejected(m, e) })
    }

    private fun asyncFulfilled(m: ModuleRecord) {
        if (m.status == ModuleRecord.EVALUATED) return
        m.asyncEvaluation = false; m.status = ModuleRecord.EVALUATED
        m.capability?.resolve(Undefined)
        val list = ArrayList<ModuleRecord>()
        gather(m, list)
        list.sortBy { it.asyncOrder }
        for (x in list) {
            if (x.status == ModuleRecord.EVALUATED) continue
            if (x.info.topLevelAwait) executeAsync(x)
            else {
                try { executeSync(x) } catch (e: JSException) { asyncRejected(x, e.value); continue }
                x.asyncEvaluation = false; x.status = ModuleRecord.EVALUATED
                x.capability?.resolve(Undefined)
            }
        }
    }

    private fun gather(m: ModuleRecord, list: ArrayList<ModuleRecord>) {
        for (p in m.asyncParents) if (p !in list && !(p.cycleRoot ?: p).hasError) {
            if (--p.pendingAsyncDeps == 0) { list.add(p); if (!p.info.topLevelAwait) gather(p, list) }
        }
    }

    private fun asyncRejected(m: ModuleRecord, err: Any?) {
        if (m.status == ModuleRecord.EVALUATED) return
        m.hasError = true; m.error = err; m.asyncEvaluation = false; m.status = ModuleRecord.EVALUATED
        for (p in m.asyncParents) asyncRejected(p, err)
        m.capability?.reject(err)
    }

    // ------------------------------------------------------------------ import.meta and import()
    fun importMeta(fileName: String): JSObject {
        val m = byFile[fileName]
        m?.meta?.let { return it }
        val o = JSObject(null)
        val url = m?.url ?: fileName
        o.defineData("resolve", realm.native("resolve", 1) { _, a, _ ->
            val h = host ?: throw realm.typeError("import.meta.resolve is not supported")
            h.resolve(JS.toString(a.arg(0)), url)
        }, PWEC)
        o.defineData("url", url, PWEC)
        m?.meta = o
        return o
    }

    /** `import(spec)` from code of [fileName]: a promise for the namespace. */
    fun dynamicImport(spec: Any?, fileName: String): Any? {
        val cap = realm.newPromiseCapability()
        try {
            val s = JS.toString(spec)
            val h = host ?: throw realm.typeError("dynamic import is not supported")
            val referrer = byFile[fileName]?.url ?: h.baseUrl(fileName)
            val url = h.resolve(s, referrer)
            val known = map[url]
            if (known != null && known.status != ModuleRecord.UNLINKED) finishImport(known, cap)
            else h.loadGraph(url, referrer) { rec, err -> if (rec == null) cap.reject(err) else finishImport(rec, cap) }
        } catch (e: JSException) { cap.reject(e.value) }
        return cap.promise
    }

    private fun finishImport(rec: ModuleRecord, cap: PromiseCapability) {
        try {
            link(rec)
            val p = evaluate(rec)
            realm.awaitValue(p, { cap.resolve(namespace(rec)) }, { e -> cap.reject(e) })
        } catch (e: JSException) { cap.reject(e.value) }
    }
}
