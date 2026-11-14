package app.palladium.engine.js

/**
 * What a module's source says about its graph, kept with its compiled code ([FunctionCode.module]) and shared through the script
 * cache: no parse tree, no realm state.
 * [requests] are the specifiers of its static `import`s and `export ... from`s (deduplicated, in source order); [exports] maps each
 * name the module exports itself (`export const a`, `export { b as c }`, `export default`) to the binding that holds it in [scope],
 * the module's own environment layout (every top-level binding has a slot there, so a loader can read exports by slot).
 */
class ModuleInfo(val requests: List<String>, val topLevelAwait: Boolean, val exports: Map<String, String>, val scope: ScopeInfo) {
    /** Why a host without a module graph or async evaluation can't run this module ("static import", "re-export", "top-level await"), else null. */
    val needsGraph: String? get() = when {
        requests.isNotEmpty() -> if (reexports) "re-export" else "static import"
        topLevelAwait -> "top-level await"
        else -> null
    }
    var reexports = false
}

/**
 * A module in a realm's module map: the compiled code plus what evaluating it produced. [environment] is the module's top-level
 * scope (not the global object: its declarations are private to it) and exists once evaluation has started; [meta] is `import.meta`.
 * Statuses: "linked" (nothing left to resolve; the only state a module without imports can be in before running), "evaluating",
 * "evaluated", "errored" (then [error] is what it threw). A loader for module graphs adds the states before "linked".
 */
class ModuleRecord(val url: String, val fileName: String, val code: FunctionCode, val inline: Boolean = false) {
    val info: ModuleInfo get() = code.module!!
    var status = "linked"
    var error: Any? = null
    var environment: Scope? = null
    var meta: JSObject? = null
}

object Modules {
    /** Parses and compiles [src] as a module (strict, its own scope). Throws [SyntaxErrorEx] or [IllegalStateException] for source that doesn't compile. Cached like scripts, apart from them. */
    fun compile(src: String, fileName: String): FunctionCode = CompiledScripts.get(fileName, src, module = true) {
        val prog = Parser(src, true).let { it.parseProgram() }
        val an = Analyzer(prog); an.run()
        val fc = Compiler(an, fileName).compileProgram(prog)
        fc.module = info(prog)
        fc
    }

    private fun info(p: Program): ModuleInfo {
        val requests = LinkedHashSet<String>()
        val exports = LinkedHashMap<String, String>()
        var reexports = false
        fun names(n: Node, out: MutableList<String>) {
            when (n) {
                is Ident -> out.add(n.name)
                is AssignPattern -> names(n.target, out)
                is ArrayPattern -> { n.elements.forEach { it?.let { e -> names(e, out) } }; n.rest?.let { names(it, out) } }
                is ObjectPattern -> { n.props.forEach { names(it.value, out) }; n.rest?.let { names(it, out) } }
                is Spread -> names(n.arg, out)
                else -> {}
            }
        }
        for (n in p.body) when (n) {
            is ImportDecl -> requests.add(n.source)
            is ExportAll -> { requests.add(n.source); reexports = true }
            is ExportNamed -> {
                if (n.source != null) { requests.add(n.source); reexports = true }
                else if (n.decl != null) {
                    val out = ArrayList<String>()
                    when (val d = n.decl) { is VarDecl -> d.decls.forEach { names(it.target, out) }; is FuncDecl -> d.fn.name?.let { out.add(it) }; is ClassDecl -> d.cls.name?.let { out.add(it) }; else -> {} }
                    for (x in out) exports[x] = x
                } else for (s in n.specs) exports[s.exported] = s.local
            }
            is ExportDefault -> exports["default"] = when (val e = n.expr) { is FuncDecl -> e.fn.name?.takeIf { it != "default" } ?: "*default*"; is ClassDecl -> e.cls.name ?: "*default*"; else -> "*default*" }
            else -> {}
        }
        return ModuleInfo(requests.toList(), p.topLevelAwait, exports, p.scope!!).also { it.reexports = reexports }
    }
}
