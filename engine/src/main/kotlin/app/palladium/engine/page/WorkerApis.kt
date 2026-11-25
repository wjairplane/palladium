package app.palladium.engine.page

import app.palladium.engine.js.*

/**
 * `new Worker(url, options)` for a window's scripts: a few natives (`__worker.create/post/terminate`) and `worker-prelude.js`, which builds the
 * `Worker` class (an EventTarget with `onmessage`/`onerror`/`onmessageerror`, `postMessage`, `terminate`) on top of them. The workers themselves are
 * [WorkerRunner]s owned by the window's [WorkerSet]; see NOTES-workers.md.
 */
internal object WorkerApis {
    fun install(r: Realm, set: WorkerSet) = with(r) {
        val w = JSObject(objectProto)
        method(w, "create", 4) { _, a, _ -> set.create(r, JS.toStringSafe(a.arg(0)), JS.toStringSafe(a.arg(1)), JS.toBoolean(a.arg(2)), a.arg(3)).toDouble() }
        method(w, "post", 3) { _, a, _ -> set.get(JS.toNumber(a.arg(0)).toInt())?.receive(Realm.current(), a.arg(1), a.arg(2)); Undefined }
        method(w, "terminate", 1) { _, a, _ -> set.get(JS.toNumber(a.arg(0)).toInt())?.terminate("terminate()"); Undefined }
        global.defineData("__worker", w, PWC)
        WorkerApis::class.java.getResourceAsStream("/app/palladium/worker-prelude.js")?.use { String(it.readBytes(), Charsets.UTF_8) }?.let { src -> isolate { evalScript(src, "worker-prelude.js") } }
    }
}
