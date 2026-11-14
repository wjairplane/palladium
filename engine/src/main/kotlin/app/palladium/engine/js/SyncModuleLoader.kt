package app.palladium.engine.js

/**
 * A [ModuleHost] that reads module sources through [read] (url to source, null if there is none) one after another, on the calling thread:
 * for tests and the desktop `JsRun` harness. Pages use the parallel loader in ScriptRunner.
 */
class SyncModuleLoader(private val realm: Realm, private val importMap: ImportMap = ImportMap.EMPTY, private val read: (String) -> String?) : ModuleHost {
    private val failed = HashMap<String, Any?>()
    init { realm.modules.host = this }

    override fun resolve(specifier: String, referrerUrl: String): String =
        try { importMap.resolve(specifier, referrerUrl) } catch (e: ResolveError) { throw realm.typeError(e.message ?: "cannot resolve module") }
    override fun baseUrl(fileName: String) = fileName

    /** Builds the record of [url] and everything it imports; syntax errors and unreadable sources throw (as JS errors). */
    fun load(url: String, referrer: String? = null): ModuleRecord {
        realm.modules.map[url]?.let { return it }
        val err = if (failed.containsKey(url)) failed[url] else null
        if (failed.containsKey(url)) throw JSException(err)
        val src = read(url) ?: throw realm.typeError("Failed to fetch dynamically imported module: $url" + (referrer?.let { " (imported from $it)" } ?: "")).also { failed[url] = it.value }
        val rec = try { realm.parseModule(src, url, url) } catch (e: JSException) { failed[url] = e.value; throw e }
        realm.modules.register(rec)
        try {
            for ((i, spec) in rec.info.requests.withIndex()) rec.requested[i] = load(resolve(spec, url), url)
        } catch (e: JSException) { realm.modules.map.remove(url); throw e }
        return rec
    }

    override fun loadGraph(url: String, referrerUrl: String, done: (ModuleRecord?, Any?) -> Unit) {
        // like a real fetch, the answer comes later: after the current script
        val r = try { load(url, referrerUrl) to null } catch (e: JSException) { null to e.value }
        realm.microtasks.add { done(r.first, r.second) }
    }
}
