package app.palladium.engine.js

class VarInfo(val name: String, var kind: String, val scope: ScopeInfo) {
    var captured = false
    var slot = -1
    var used = false
    /** How many places write this binding (declarators with an initialiser, assignments, `++`/`--`, `for-in/of` targets, destructuring targets); counted by [Analyzer]. */
    @JvmField var writes = 0
    /** Written by something that is not an identifier in the tree: Annex B's block-function hoisting assigns the `var` when the function statement runs. */
    @JvmField var extraWrite = false
    /** The value ([Double] or [String]) this binding always has once its declaration has run, when [Analyzer.markConstVars] proved it; null otherwise. */
    @JvmField var constValue: Any? = null
    /** A `var` only because Annex B hoists a block-level function declaration into the function scope: a let/const/class of the same name wins and nothing is hoisted. */
    var annexB = false
    /** The shared [Analyzer.Resolution] of each kind for this variable (a reference to it need not allocate one). */
    @JvmField var res0: Analyzer.Resolution? = null; @JvmField var res1: Analyzer.Resolution? = null; @JvmField var res2: Analyzer.Resolution? = null
    val lexical get() = kind == "let" || kind == "const" || kind == "class"
    val isConst get() = kind == "const" || kind == "fnname-const"
}

/** Static scope. kinds: function, block, catch, class, global, module, eval, with, for */
class ScopeInfo(val kind: String, val parent: ScopeInfo?, fn: FuncNode?) {
    /** The function this scope belongs to: parse tree, needed only while compiling; [detachTree] drops it (compiled code keeps its scopes). */
    var fn: FuncNode? = fn; private set
    /** Kind of that function ("derivedConstructor", ...), kept for the runtime after the tree is dropped. */
    var fnKind: String? = fn?.kind
    /** Whether that function is an arrow (a direct eval inside it takes `super`, `new.target` and `arguments` rules from the function around the arrow). */
    var fnIsArrow = fn?.isArrow ?: false
    val vars = LinkedHashMap<String, VarInfo>()
    /** Name-based (dynamic) access required: direct eval or with in scope. */
    var dynamic = false
    /** Sloppy direct eval: the var/function names it declares in the caller's variable environment (they are not bindings of the eval's own scope). */
    var evalVars: List<String> = emptyList()
    var runtime = false
    var size = 0
    val funcDecls = ArrayList<FuncNode>()
    /** True if this block scope's bindings are captured inside a loop body (needs per-iteration copy). */
    var strict = false
    val isFunctionScope get() = kind == "function" || kind == "global" || kind == "module" || kind == "eval"

    fun declare(name: String, kind: String): VarInfo {
        val ex = vars[name]
        if (ex != null) {
            if (ex.annexB && (kind == "let" || kind == "const" || kind == "class")) { ex.kind = kind; ex.annexB = false; return ex }
            if (ex.annexB && kind == "function") ex.annexB = false
            if (kind == "function" && (ex.kind == "var" || ex.kind == "function" || ex.kind == "param")) { ex.kind = if (ex.kind == "param") "param" else "function"; return ex }
            return ex
        }
        val v = VarInfo(name, kind, this); vars[name] = v; return v
    }
    /** Compiled code holds this scope for the rest of the page (and, in the shared script cache, the session): it must not hold the script's parse tree. */
    fun detachTree() { fn = null; funcDecls.clear() }
    fun functionScope(): ScopeInfo { var s: ScopeInfo = this; while (!s.isFunctionScope && s.parent != null) s = s.parent!!; return s }
    fun names(): Array<String> { val a = arrayOfNulls<String>(size); for (v in vars.values) if (v.captured && v.slot >= 0 && v.slot < size) a[v.slot] = v.name; return Array(size) { a[it] ?: "" } }
}

/** Runtime environment record for captured / dynamic bindings. */
open class Scope(@JvmField val parent: Scope?, @JvmField val slots: Array<Any?>, @JvmField val info: ScopeInfo?) {
    /** Bindings created at runtime by sloppy direct eval. */
    var extra: HashMap<String, Any?>? = null
    fun copy(): Scope = Scope(parent, slots.copyOf(), info).also { it.extra = extra?.let { e -> HashMap(e) } }
}
class WithScope(parent: Scope?, val obj: JSObject) : Scope(parent, NO_ARGS, null)

/**
 * Scope analysis: declarations, resolution, captured-variable marking.
 * Pseudo-variables per non-arrow function: "this", "new.target", "%home", "arguments", "%fn".
 */
class Analyzer(private val program: Program, private val evalParent: ScopeInfo? = null, private val evalStrict: Boolean = false) {
    private val refs = ArrayList<Pair<Ident, ScopeInfo>>()
    /** The identifiers that are written (assignment, update, declarator, loop or destructuring target): what [VarInfo.writes] counts. */
    private val writeRefs = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Ident, Boolean>())
    /** The statement lists of the program and of every function, with their scopes: [markConstVars] reads their opening statements. */
    private val prologues = ArrayList<Pair<List<Node>, ScopeInfo>>()
    /** Compile-time constant folding (see [ConstFold]); the compiler uses the same instance, so what the analysis proved is what it folds. */
    val fold = ConstFold { id -> constOf(id) }
    private fun constOf(id: Ident): Any? {
        val r = resolutions[id] ?: return null
        val v = r.v ?: return null
        val k = v.constValue ?: return null
        return if (r.kind == 0 || (r.kind == 1 && v.scope.kind == "global")) k else null
    }
    private val collected = ArrayList<ScopeInfo>()
    private fun mk(kind: String, parent: ScopeInfo?, fn: FuncNode?): ScopeInfo = ScopeInfo(kind, parent, fn).also { collected.add(it) }

    fun run(): ScopeInfo {
        val kind = when { evalParent != null -> "eval"; program.isModule -> "module"; else -> "global" }
        val root = mk(kind, evalParent, null)
        root.strict = program.strict || evalStrict
        program.scope = root
        hoistVars(program.body, root)
        declareLexical(program.body, root)
        prologues.add(program.body to root)
        if (kind == "eval" && !root.strict) {
            // `eval("var b = 1")` creates b in the CALLER's variable environment: the eval's own scope has no binding for it, so every use is by name
            val names = root.vars.values.filter { it.kind == "var" || it.kind == "function" }.map { it.name }
            root.evalVars = names; names.forEach { root.vars.remove(it) }; root.dynamic = true
        }
        for (s in program.body) visit(s, root)
        resolveAll()
        return root
    }

    // ------------------------------------------------------------------ declarations
    private fun hoistVars(body: List<Node>, fnScope: ScopeInfo) {
        fun boundNames(p: Node, out: MutableList<String>) {
            when (p) {
                is Ident -> out.add(p.name)
                is AssignPattern -> boundNames(p.target, out)
                is ArrayPattern -> { p.elements.forEach { it?.let { e -> boundNames(e, out) } }; p.rest?.let { boundNames(it, out) } }
                is ObjectPattern -> { p.props.forEach { boundNames(it.value, out) }; p.rest?.let { boundNames(it, out) } }
                is Spread -> boundNames(p.arg, out)
                else -> {}
            }
        }
        /** let/const/class (and block function) names of the blocks around the statement being walked: Annex B.3.3 does not hoist a block function whose name one of them declares. */
        val lexStack = ArrayList<Set<String>>()
        fun lexNames(list: List<Node>): Set<String> {
            val out = HashSet<String>()
            for (st in list) { var x = st; while (x is Labeled) x = x.body
                when (x) { is VarDecl -> if (x.kind != "var") x.decls.forEach { d -> val l = ArrayList<String>(); boundNames(d.target, l); out.addAll(l) }; is ClassDecl -> x.cls.name?.let { out.add(it) }; is FuncDecl -> x.fn.name?.let { out.add(it) }; else -> {} } }
            return out
        }
        fun walk(n: Node?, topLevel: Boolean, direct: Boolean = false) {
            when (n) {
                null -> {}
                is VarDecl -> if (n.kind == "var") n.decls.forEach { d -> val names = ArrayList<String>(); boundNames(d.target, names); names.forEach { fnScope.declare(it, "var") } }
                is FuncDecl -> if (!topLevel && !fnScope.strict && n.fn.name != null && !n.fn.isAsync && !n.fn.isGenerator) {
                    val nm = n.fn.name!!
                    val outer = if (direct && lexStack.isNotEmpty()) lexStack.subList(0, lexStack.size - 1) else lexStack
                    if (outer.none { nm in it }) { val fresh = !fnScope.vars.containsKey(nm); fnScope.declare(nm, "var").also { if (fresh) it.annexB = true; it.extraWrite = true } } // Annex B block function
                }
                is If -> { walk(n.cons, false); walk(n.alt, false) }
                is For -> { val ln = (n.init as? VarDecl)?.takeIf { it.kind != "var" }?.let { lexNames(listOf(it)) }; if (ln != null) lexStack.add(ln); walk(n.init, false); walk(n.body, false); if (ln != null) lexStack.removeAt(lexStack.size - 1) }
                is ForIn -> { val ln = (n.left as? VarDecl)?.takeIf { it.kind != "var" }?.let { lexNames(listOf(it)) }; if (ln != null) lexStack.add(ln); walk(n.left, false); walk(n.body, false); if (ln != null) lexStack.removeAt(lexStack.size - 1) }
                is ForOf -> { val ln = (n.left as? VarDecl)?.takeIf { it.kind != "var" }?.let { lexNames(listOf(it)) }; if (ln != null) lexStack.add(ln); walk(n.left, false); walk(n.body, false); if (ln != null) lexStack.removeAt(lexStack.size - 1) }
                is While -> walk(n.body, false)
                is DoWhile -> walk(n.body, false)
                is Block -> { lexStack.add(lexNames(n.body)); n.body.forEach { walk(it, false, true) }; lexStack.removeAt(lexStack.size - 1) }
                is Try -> { walk(n.block, false); val pn = n.param?.let { p -> val l = ArrayList<String>(); boundNames(p, l); if (p is Ident) emptySet() else l.toSet() }; if (pn != null) lexStack.add(pn); walk(n.handler, false); if (pn != null) lexStack.removeAt(lexStack.size - 1); walk(n.finalizer, false) }
                is Switch -> { lexStack.add(lexNames(n.cases.flatMap { it.body })); n.cases.forEach { c -> c.body.forEach { walk(it, false, true) } }; lexStack.removeAt(lexStack.size - 1) }
                is Labeled -> walk(n.body, topLevel, direct)
                is With -> walk(n.body, false)
                is ExportNamed -> walk(n.decl, topLevel)
                else -> {}
            }
        }
        body.forEach { walk(it, true) }
    }

    private fun boundNames(p: Node): List<String> {
        val out = ArrayList<String>()
        fun b(p: Node) { when (p) { is Ident -> out.add(p.name); is AssignPattern -> b(p.target); is ArrayPattern -> { p.elements.forEach { it?.let(::b) }; p.rest?.let(::b) }; is ObjectPattern -> { p.props.forEach { b(it.value) }; p.rest?.let(::b) }; is Spread -> b(p.arg); else -> {} } }
        b(p); return out
    }

    /** Declare let/const/class and function declarations of a statement list into [s]. */
    private fun declareLexical(body: List<Node>, s: ScopeInfo) {
        for (n0 in body) {
            var n = n0
            while (n is Labeled) n = n.body
            if (n is ExportNamed && n.decl != null) n = n.decl!!
            if (n is ExportDefault) {
                val e = n.expr
                if (e is FuncDecl) { val nm = e.fn.name ?: "*default*"; if (e.fn.name == null) e.fn.name = "default"; s.declare(if (e.fn.name == "default" && nm == "*default*") "*default*" else nm, "function"); s.funcDecls.add(e.fn); if (nm == "*default*") e.fn.name = "default" }
                else if (e is ClassDecl) s.declare(e.cls.name ?: "*default*", "let")
                else s.declare("*default*", "const")
                continue
            }
            when (n) {
                is VarDecl -> if (n.kind != "var") n.decls.forEach { d -> boundNames(d.target).forEach { s.declare(it, n.kind) } }
                is ClassDecl -> n.cls.name?.let { s.declare(it, "class") }
                is FuncDecl -> { val nm = n.fn.name ?: continue; if (s.isFunctionScope) s.declare(nm, "function") else s.declare(nm, "let").kind = "blockfn"; s.funcDecls.add(n.fn) }
                is ImportDecl -> n.specs.forEach { s.declare(it.local, if (it.imported == "*") "const" else "import") }
                else -> {}
            }
        }
    }

    // ------------------------------------------------------------------ traversal
    private fun visitFunction(fn: FuncNode, outer: ScopeInfo) {
        val fs = mk("function", outer, fn)
        fs.strict = fn.strict || outer.strict
        fn.strict = fs.strict
        fn.scope = fs
        if (!fn.isArrow) {
            fs.declare("this", "this"); fs.declare("new.target", "this"); fs.declare("%home", "this"); fs.declare("arguments", "arguments")
            if (fn.isExpression && fn.name != null && !fn.nameInferred && fn.kind == "normal") fs.declare("%fnname:" + fn.name, "this")
        }
        for (p in fn.params) boundNames(p).forEach { fs.declare(it, "param") }
        // named function expression binding
        if (fn.isExpression && fn.name != null && !fn.nameInferred && !fs.vars.containsKey(fn.name!!)) fs.declare(fn.name!!, "fnname")
        hoistVars(fn.body, fs)
        declareLexical(fn.body, fs)
        if (fn.exprBody == null) prologues.add(fn.body to fs)
        val savedParamScopes = paramScopes
        paramScopes = savedParamScopes + fs
        for (p in fn.params) visitPattern(p, fs)
        paramScopes = savedParamScopes
        for (s in fn.body) visit(s, fs)
        if (fn.exprBody == null) {}
    }

    private fun visitPattern(p: Node, s: ScopeInfo) {
        when (p) {
            is Ident -> { ref(p, s); writeRefs.add(p) }
            is AssignPattern -> { visitPattern(p.target, s); visit(p.default, s) }
            is ArrayPattern -> { p.elements.forEach { it?.let { e -> visitPattern(e, s) } }; p.rest?.let { visitPattern(it, s) } }
            is ObjectPattern -> { p.props.forEach { if (it.computed) visit(it.key, s); visitPattern(it.value, s) }; p.rest?.let { visitPattern(it, s) } }
            is Spread -> visitPattern(p.arg, s)
            else -> visit(p, s)
        }
    }

    /** Functions whose parameter list (defaults, computed keys) we are inside: what it names must not resolve to the body's own var/let/function declarations. */
    private var paramScopes: List<ScopeInfo> = emptyList()
    private val paramRefs = java.util.IdentityHashMap<Ident, List<ScopeInfo>>()
    private fun ref(id: Ident, s: ScopeInfo) { refs.add(id to s); if (paramScopes.isNotEmpty()) paramRefs[id] = paramScopes }

    /** Mark pseudo variable use ("this", "arguments", ...) resolving through arrows. */
    private fun usePseudo(name: String, s: ScopeInfo, node: Node) {
        val id = Ident(name); id.line = node.line
        pseudoRefs[node] = id
        refs.add(id to s)
    }
    val pseudoRefs = java.util.IdentityHashMap<Node, Ident>()
    /** The implicit `this` reference made by each `super` expression. */
    val superThis = java.util.IdentityHashMap<Node, Ident>()

    private fun visitBlock(body: List<Node>, parent: ScopeInfo, kind: String = "block"): ScopeInfo {
        val bs = mk(kind, parent, parent.fn)
        bs.strict = parent.strict
        declareLexical(body, bs)
        for (st in body) visit(st, bs)
        return bs
    }

    fun visit(n: Node?, s: ScopeInfo) {
        when (n) {
            null -> {}
            is Ident -> ref(n, s)
            is NumLit, is StrLit, is BoolLit, is NullLit, is RegexLit, is BigIntLit, is Empty, is Debugger, is Break, is Continue -> {}
            is ThisExpr -> usePseudo("this", s, n)
            is SuperExpr -> { usePseudo("%home", s, n); val ti = Ident("this"); ti.line = n.line; superThis[n] = ti; refs.add(ti to s) }
            is MetaProp -> if (n.meta == "new") usePseudo("new.target", s, n)
            is TemplateLit -> n.exprs.forEach { visit(it, s) }
            is TaggedTemplate -> { visit(n.tag, s); visit(n.quasi, s) }
            is ArrayLit -> n.elements.forEach { visit(it, s) }
            is ObjectLit -> n.props.forEach { p -> if (p.computed) visit(p.key, s); visit(p.value, s) }
            is PropNode -> { if (n.computed) visit(n.key, s); visit(n.value, s) }
            is FuncExpr -> visitFunction(n.fn, s)
            is FuncDecl -> visitFunction(n.fn, s)
            is ClassExpr -> visitClass(n.cls, s)
            is ClassDecl -> { n.cls.name?.let { ref(Ident(it), s) }; visitClass(n.cls, s) }
            is Unary -> { visit(n.arg, s); if (n.op == "typeof" && n.arg is Ident) {} }
            is Update -> { visit(n.arg, s); if (n.arg is Ident) writeRefs.add(n.arg) }
            is Binary -> { visit(n.left, s); visit(n.right, s) }
            is Logical -> { visit(n.left, s); visit(n.right, s) }
            is Assign -> { if (n.target is Ident) { ref(n.target, s); writeRefs.add(n.target) } else visitPattern(n.target, s); visit(n.value, s) }
            is Cond -> { visit(n.test, s); visit(n.cons, s); visit(n.alt, s) }
            is Call -> {
                visit(n.callee, s); n.args.forEach { visit(it, s) }
                if (n.callee is Ident && n.callee.name == "eval") markDirectEval(s)
                if (n.callee is SuperExpr) usePseudo("new.target", s, Ident("nt"))
            }
            is New -> { visit(n.callee, s); n.args.forEach { visit(it, s) } }
            is Member -> { visit(n.obj, s); if (n.computed || n.prop is PrivateName) visit(n.prop, s) }
            is PrivateName -> ref(Ident("#" + n.name), s)
            is PrivateIn -> { ref(Ident("#" + n.name), s); visit(n.right, s) }
            is OptChain -> visit(n.expr, s)
            is Seq -> n.exprs.forEach { visit(it, s) }
            is Spread -> visit(n.arg, s)
            is Yield -> visit(n.arg, s)
            is Await -> visit(n.arg, s)
            is ImportCall -> visit(n.source, s)
            is ArrayPattern, is ObjectPattern, is AssignPattern -> visitPattern(n, s)
            is PatProp -> visitPattern(n, s)
            is VarDecl -> n.decls.forEach { d -> visitPattern(d.target, s); visit(d.init, s) }
            is Declarator -> { visitPattern(n.target, s); visit(n.init, s) }
            is Return -> visit(n.arg, s)
            is If -> { visit(n.test, s); visitSub(n.cons, s); visitSub(n.alt, s) }
            is For -> {
                val fsc = mk("for", s, s.fn); fsc.strict = s.strict
                val init = n.init
                if (init is VarDecl && init.kind != "var") init.decls.forEach { d -> boundNames(d.target).forEach { fsc.declare(it, init.kind) } }
                n.scope = fsc
                visit(n.init, fsc); visit(n.test, fsc); visit(n.update, fsc); visitSub(n.body, fsc)
            }
            is ForIn -> { val fsc = forHead(n.left, s); n.scope = fsc; visit(n.right, fsc); visitLeft(n.left, fsc); visitSub(n.body, fsc) }
            is ForOf -> { val fsc = forHead(n.left, s); n.scope = fsc; visit(n.right, fsc); visitLeft(n.left, fsc); visitSub(n.body, fsc) }
            is While -> { visit(n.test, s); visitSub(n.body, s) }
            is DoWhile -> { visitSub(n.body, s); visit(n.test, s) }
            is Throw -> visit(n.arg, s)
            is Try -> {
                n.block.scope = visitBlock(n.block.body, s)
                if (n.handler != null) {
                    val cs = mk("catch", s, s.fn); cs.strict = s.strict
                    n.param?.let { p -> boundNames(p).forEach { cs.declare(it, "let") }; visitPattern(p, cs) }
                    n.catchScope = cs
                    n.handler.scope = visitBlock(n.handler.body, cs)
                }
                n.finalizer?.let { it.scope = visitBlock(it.body, s) }
            }
            is Switch -> {
                visit(n.disc, s)
                val bs = mk("block", s, s.fn); bs.strict = s.strict
                val all = n.cases.flatMap { it.body }
                declareLexical(all, bs)
                n.scope = bs
                n.cases.forEach { c -> visit(c.test, bs); c.body.forEach { visit(it, bs) } }
            }
            is Labeled -> visitSub(n.body, s)
            is Block -> n.scope = visitBlock(n.body, s)
            is ExprStmt -> visit(n.expr, s)
            is With -> {
                visit(n.obj, s)
                val ws = mk("with", s, s.fn); ws.dynamic = true; ws.strict = s.strict
                markDynamic(s)
                visitSub(n.body, ws)
            }
            is ImportDecl -> {}
            is ExportNamed -> { visit(n.decl, s); if (n.source == null) n.specs.forEach { ref(Ident(it.local), s) } }
            is ExportDefault -> { val e = n.expr; if (e is FuncDecl) visitFunction(e.fn, s) else if (e is ClassDecl) visitClass(e.cls, s) else visit(e, s) }
            is ExportAll -> {}
            is SwitchCase -> {}
            is ClassMember -> {}
            is ImportSpec, is ExportSpec, is Program -> {}
            else -> {}
        }
    }

    private fun visitSub(n: Node?, s: ScopeInfo) {
        if (n is FuncDecl || n is ClassDecl || (n is VarDecl && n.kind != "var")) {
            // single-statement position declaration: give it its own block scope
            val b = Block(listOf(n)); b.scope = visitBlock(b.body, s)
            subBlocks[n] = b
            return
        }
        visit(n, s)
    }
    val subBlocks = java.util.IdentityHashMap<Node, Block>()

    private fun forHead(left: Node, s: ScopeInfo): ScopeInfo {
        val fsc = mk("for", s, s.fn); fsc.strict = s.strict
        if (left is VarDecl && left.kind != "var") left.decls.forEach { d -> boundNames(d.target).forEach { fsc.declare(it, left.kind) } }
        return fsc
    }
    private fun visitLeft(left: Node, s: ScopeInfo) { if (left is VarDecl) left.decls.forEach { visitPattern(it.target, s) } else visitPattern(left, s) }

    private fun visitClass(c: ClassNode, outer: ScopeInfo) {
        c.superClass?.let { visit(it, outer) }
        val cs = mk("class", outer, outer.fn); cs.strict = true
        c.scope = cs
        c.name?.let { cs.declare(it, "const") }
        for (m in c.members) if (m.isPrivate) {
            val nm = "#" + (m.key as PrivateName).name
            cs.declare(nm, "const")
        }
        cs.declare("%class", "const")
        for (m in c.members) {
            if (m.computed) visit(m.key, cs)
            val v = m.value
            if (v is FuncExpr) {
                v.fn.classNode = c
                visitFunction(v.fn, cs)
            }
        }
    }

    private fun markDirectEval(s: ScopeInfo) {
        var x: ScopeInfo? = s
        while (x != null) { x.dynamic = true; x = x.parent }
        // the eval's code may name `arguments`, `this`, `new.target` and `super` of the nearest non-arrow function: bind them
        x = s
        while (x != null) {
            if (x.kind == "function" && x.fn?.isArrow == false) { for (n in PSEUDO_NAMES) x.vars[n]?.used = true; break }
            x = x.parent
        }
    }
    private val PSEUDO_NAMES = arrayOf("this", "new.target", "%home", "arguments")
    private fun markDynamic(s: ScopeInfo) {
        // variables of enclosing scopes must be addressable by name from within the with body
        var x: ScopeInfo? = s
        while (x != null) { x.dynamic = true; x = x.parent }
    }

    // ------------------------------------------------------------------ resolution
    class Resolution(val kind: Int, val v: VarInfo?) // kind 0=var 1=global 2=dynamic
    private val noVar1 = Resolution(1, null); private val noVar2 = Resolution(2, null)
    private fun res(kind: Int, v: VarInfo?): Resolution {
        if (v == null) return if (kind == 2) noVar2 else noVar1
        return when (kind) {
            0 -> v.res0 ?: Resolution(0, v).also { v.res0 = it }
            1 -> v.res1 ?: Resolution(1, v).also { v.res1 = it }
            else -> v.res2 ?: Resolution(2, v).also { v.res2 = it }
        }
    }
    val resolutions = java.util.IdentityHashMap<Ident, Resolution>()

    private fun resolveAll() {
        for ((id, s) in refs) {
            val r = resolve(id.name, s, true, paramRefs[id])
            resolutions[id] = r
            if (r.v != null && id in writeRefs) r.v.writes++
        }
        for ((body, scope) in prologues) markConstVars(body, scope)
        assignSlots(program.scope!!)
    }

    fun resolve(name: String, from: ScopeInfo, mark: Boolean, inParams: List<ScopeInfo>? = null): Resolution {
        var s: ScopeInfo? = from
        var crossedFn = false
        var dynamic = false
        while (s != null) {
            if (s.kind == "with") dynamic = true
            var v = s.vars[name]
            if (v != null && inParams != null && s in inParams && v.kind != "param" && v.kind != "this" && v.kind != "arguments" && !v.kind.startsWith("fnname")) v = null
            if (v != null) {
                if (mark) v.used = true
                if (s.kind == "global") return res(if (dynamic) 2 else 1, v)
                if (mark && (crossedFn || dynamic || s.dynamic)) v.captured = true
                return if (dynamic) res(2, v) else res(0, v)
            }
            if (s.dynamic && (s.kind == "function" || s.kind == "eval")) dynamic = true
            if (s.kind == "function") crossedFn = true
            s = s.parent
        }
        return res(if (dynamic) 2 else 1, null)
    }

    /**
     * Effectively constant variables. A `var`/`let`/`const` gets [VarInfo.constValue] (and the compiler replaces its reads by the value, see [ConstFold]) when
     *  1. it is declared in the opening statements of a function, module or program body ("prologue"): function declarations, `;`, directives, and
     *     declarations whose initialisers are constants, function literals, or absent. Nothing in that stretch can call anything, so no code that could
     *     read the variable (a closure, hoisted or not) runs before its declarator has; later reads, in the body or in nested functions, see the value;
     *  2. its initialiser folds to a number or string, using only constants that were already set (so `var a = b + 1, b = 2` is not folded);
     *  3. the declarator is its only write anywhere ([VarInfo.writes] == 1: no assignment, `++`, `for-in/of` or destructuring target, second `var`
     *     declaration; no Annex B block-function assignment) and its kind is still var/let/const (a parameter or function of the same name is not);
     *  4. no direct `eval` or `with` can reach its scope ([ScopeInfo.dynamic]);
     *  5. it is not a global object property that other scripts or the page could change: a classic script's top-level `var` is one, and so is a top-level
     *     `let` (another script may assign it), so only a top-level `const` qualifies there. Eval code is never folded.
     * The declaration and its store stay as they were (eval, debuggers and `arguments` see the same variable); only reads in this program's own code are replaced.
     */
    private fun markConstVars(body: List<Node>, scope: ScopeInfo) {
        if (scope.dynamic || scope.kind == "eval") return
        for (st in body) {
            when (st) {
                is Empty, is FuncDecl -> continue
                is ExprStmt -> if (st.expr is StrLit) continue else return
                is VarDecl -> {
                    for (d in st.decls) {
                        val init = d.init ?: continue
                        val t = d.target as? Ident ?: return
                        val value = fold.eval(init)
                        if (value == null) { if (init is FuncExpr && init.fn.kind == "normal") continue else return }
                        val v = scope.vars[t.name] ?: continue
                        if (resolutions[t]?.v !== v) continue
                        if (v.kind != "var" && v.kind != "let" && v.kind != "const") continue
                        if (scope.kind == "global" && v.kind != "const") continue
                        if (v.writes != 1 || v.extraWrite) continue
                        v.constValue = value
                    }
                }
                else -> return
            }
        }
    }

    /** Assign registers (per function) and runtime slots (per scope). */
    private fun assignSlots(root: ScopeInfo) {
        // gather all scopes by walking vars' scopes from refs and declarations; simplest: traverse AST-owned scopes recorded during visit
        for (s in allScopes) {
            if (s.dynamic) for (v in s.vars.values) v.captured = true
        }
        val regCounter = java.util.IdentityHashMap<FuncNode?, IntArray>()
        for (s in allScopes) {
            var n = 0
            for (v in s.vars.values) {
                if (s.kind == "global") continue
                // a module's bindings all live in its environment (a [Scope] the host creates), so a loader can read exports by slot later
                if (v.captured || s.kind == "module") { v.captured = true; v.slot = n++ }
                else { val c = regCounter.getOrPut(s.fn) { IntArray(1) }; v.slot = c[0]++ }
            }
            s.size = n
            s.runtime = n > 0 || s.dynamic || s.kind == "with" || s.kind == "module"
        }
        for ((fn, c) in regCounter) if (fn != null) fn.registerCount = c[0]
        topRegisters = regCounter[null]?.get(0) ?: 0
    }
    var topRegisters = 0

    /** Analyze a function created after the main pass (synthesized default constructors). */
    fun analyzeFunction(fn: FuncNode, outer: ScopeInfo) {
        val before = refs.size
        val beforeScopes = collected.size
        visit(FuncExpr(fn), outer)
        for (i in before until refs.size) { val (id, s) = refs[i]; resolutions[id] = resolve(id.name, s, true, paramRefs[id]) }
        val newScopes = collected.subList(beforeScopes, collected.size).toList()
        val counter = IntArray(1)
        for (s in newScopes) {
            var n = 0
            for (v in s.vars.values) { if (s.dynamic) v.captured = true; if (v.captured) v.slot = n++ else v.slot = counter[0]++ }
            s.size = n; s.runtime = n > 0 || s.dynamic
        }
        fn.registerCount = counter[0]
    }

    private val allScopes: List<ScopeInfo> get() = collected
    /** After compiling: the scopes (kept by the compiled code) no longer point into the parse tree, which can then be collected. */
    fun detachTrees() { for (s in collected) s.detachTree() }

}
