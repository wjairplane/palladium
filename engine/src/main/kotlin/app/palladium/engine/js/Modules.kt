package app.palladium.engine.js

/** `import { importName as local } from requests[request]`; [importName] "*" is a namespace import. */
class ImportEntry(val request: Int, val importName: String, val local: String)
/** `export { importName as exportName } from requests[request]`; [importName] "*" is `export * as exportName from`. */
class IndirectExport(val exportName: String, val request: Int, val importName: String)

/**
 * What a module's source says about its graph, kept with its compiled code ([FunctionCode.module]) and shared through the script
 * cache: no parse tree, no realm state.
 * [requests] are the specifiers of its static `import`s and `export ... from`s (deduplicated, in source order); [exports] maps each
 * name the module exports from its own bindings to the binding that holds it in [scope] (the module's own environment layout: every
 * top-level binding has a slot there); [indirectExports] and [starExports] are the re-exports. [init] hoists the module's function
 * declarations (run when the module is linked, so cyclic importers can call them before the module has run); null if it has none.
 * [unsupported] names an import attribute type we can't load (`json`, `css`).
 */
class ModuleInfo(
    val requests: List<String>, val topLevelAwait: Boolean, val exports: Map<String, String>, val scope: ScopeInfo,
    val imports: List<ImportEntry>, val indirectExports: List<IndirectExport>, val starExports: List<Int>, val unsupported: String?,
) {
    var init: FunctionCode? = null
}

object Modules {
    /** Parses and compiles [src] as a module (strict, its own scope). Throws [SyntaxErrorEx] or [IllegalStateException] for source that doesn't compile. Cached like scripts, apart from them. */
    fun compile(src: String, fileName: String): FunctionCode = CompiledScripts.get(fileName, src, module = true) {
        val prog = Parser(src, true).let { it.parseProgram() }
        val an = Analyzer(prog); an.run()
        val comp = Compiler(an, fileName)
        val fc = comp.compileProgram(prog)
        fc.module = info(prog).also { it.init = comp.moduleInit }
        fc
    }

    private fun info(p: Program): ModuleInfo {
        val requests = ArrayList<String>()
        fun req(s: String) = requests.indexOf(s).let { if (it >= 0) it else { requests.add(s); requests.size - 1 } }
        fun err(msg: String, n: Node): Nothing = throw SyntaxErrorEx(msg, n.line, n.col)
        val exports = LinkedHashMap<String, String>()
        val indirect = ArrayList<IndirectExport>()
        val stars = ArrayList<Int>()
        val imports = ArrayList<ImportEntry>()
        var unsupported: String? = null
        fun attr(t: String?) { if (t != null && unsupported == null) unsupported = t }
        val exported = HashSet<String>()
        fun addExport(name: String, n: Node) { if (!exported.add(name)) err("Duplicate export of '$name'", n) }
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
        val importByLocal = HashMap<String, ImportEntry>()
        val declared = HashSet<String>()
        fun declare(name: String, n: Node) { if (!declared.add(name)) { if (name in importByLocal) err("Identifier '$name' has already been declared", n) } }
        fun declDecl(d: Node?) {
            val out = ArrayList<String>()
            when (d) { is VarDecl -> d.decls.forEach { names(it.target, out) }; is FuncDecl -> d.fn.name?.let { out.add(it) }; is ClassDecl -> d.cls.name?.let { out.add(it) }; else -> {} }
            for (x in out) declare(x, d!!)
        }
        // imports first (they are hoisted), so a later declaration of the same name is a clash
        for (n in p.body) if (n is ImportDecl) {
            val r = req(n.source); attr(n.attrType)
            for (sp in n.specs) {
                if (sp.local in importByLocal) err("Identifier '${sp.local}' has already been declared", n)
                val e = ImportEntry(r, sp.imported, sp.local); imports.add(e); importByLocal[sp.local] = e
            }
        }
        for (n in p.body) when (n) {
            is VarDecl, is FuncDecl, is ClassDecl -> declDecl(n)
            is ExportNamed -> declDecl(n.decl)
            is ExportDefault -> when (val e = n.expr) { is FuncDecl -> e.fn.name?.takeIf { it != "default" }?.let { declare(it, n) }; is ClassDecl -> e.cls.name?.let { declare(it, n) }; else -> {} }
            else -> {}
        }
        for (n in p.body) when (n) {
            is ExportAll -> {
                val r = req(n.source); attr(n.attrType)
                if (n.exported == null) stars.add(r) else { addExport(n.exported, n); indirect.add(IndirectExport(n.exported, r, "*")) }
            }
            is ExportNamed -> {
                if (n.source != null) {
                    val r = req(n.source); attr(n.attrType)
                    for (s in n.specs) { addExport(s.exported, n); indirect.add(IndirectExport(s.exported, r, s.local)) }
                } else if (n.decl != null) {
                    val out = ArrayList<String>()
                    when (val d = n.decl) { is VarDecl -> d.decls.forEach { names(it.target, out) }; is FuncDecl -> d.fn.name?.let { out.add(it) }; is ClassDecl -> d.cls.name?.let { out.add(it) }; else -> {} }
                    for (x in out) { addExport(x, n); exports[x] = x }
                } else for (s in n.specs) {
                    addExport(s.exported, n)
                    val imp = importByLocal[s.local]
                    if (imp != null && imp.importName != "*") indirect.add(IndirectExport(s.exported, imp.request, imp.importName))
                    else {
                        if (imp == null && p.scope!!.vars[s.local] == null) err("Export '${s.local}' is not defined in module", n)
                        exports[s.exported] = s.local
                    }
                }
            }
            is ExportDefault -> { addExport("default", n); exports["default"] = when (val e = n.expr) { is FuncDecl -> e.fn.name?.takeIf { it != "default" } ?: "*default*"; is ClassDecl -> e.cls.name ?: "*default*"; else -> "*default*" } }
            else -> {}
        }
        return ModuleInfo(requests, p.topLevelAwait, exports, p.scope!!, imports, indirect, stars, unsupported)
    }
}
