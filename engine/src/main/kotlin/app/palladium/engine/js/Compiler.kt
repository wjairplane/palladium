package app.palladium.engine.js

/** Compiles analyzed AST into FunctionCode bytecode. */
class Compiler(private val an: Analyzer, private val fileName: String = "script") {

    private class Loop(val labels: List<String>, val isLoop: Boolean, val handlerDepth: Int, val scopeDepth: Int, val stackDepth: Int) {
        val breaks = ArrayList<Int>()      // patch positions
        val continues = ArrayList<Int>()
        var continueTarget = -1
        val viaFinallyBreaks = ArrayList<Int>()
        val viaFinallyContinues = ArrayList<Int>()
        var breakHandlerDepth = handlerDepth     // for-of: breaks leave the iterator handler too
        var breakStackDepth = stackDepth
    }

    private inner class Ctx(val fn: FuncNode?, val parent: Ctx?, var scope: ScopeInfo) {
        var code = IntArray(256)
        /** The next free word. External reads of [n] are label captures (a loop head, a patched jump target): they set [barrier], which keeps the peephole below from merging ops across them. */
        var pos = 0
        var barrier = -1
        val n: Int get() { barrier = pos; return pos }
        val consts = ArrayList<Any?>(); val constIdx = HashMap<Any, Int>()
        val lines = ArrayList<Int>(); var lastLine = -1; var lastCol = -1
        val callSites = ArrayList<Int>()
        var nRegs = (fn?.registerCount ?: an.topRegisters)
        var handlerDepth = 0
        var scopeDepth = 0
        var stackDepth = 0       // values kept on the stack across statements (loop iterators)
        val loops = ArrayList<Loop>()
        var pendingLabels = ArrayList<String>()
        fun emit(op: Int) { if (fuse(op, 0, 0, 0)) return; ensure(1); note(pos, op); code[pos++] = op }
        fun emit(op: Int, a: Int) { if (fuse(op, a, 0, 0)) return; ensure(2); note(pos, op); code[pos++] = op; code[pos++] = a }
        fun emit(op: Int, a: Int, b: Int) { if (fuse(op, a, b, 0)) return; ensure(3); note(pos, op); code[pos++] = op; code[pos++] = a; code[pos++] = b }
        fun emit(op: Int, a: Int, b: Int, c: Int) { if (fuse(op, a, b, c)) return; ensure(4); note(pos, op); code[pos++] = op; code[pos++] = a; code[pos++] = b; code[pos++] = c }
        fun emit(op: Int, a: Int, b: Int, c: Int, d: Int) { ensure(5); note(pos, op); code[pos++] = op; code[pos++] = a; code[pos++] = b; code[pos++] = c; code[pos++] = d }

        // ---- peephole: the last emitted ops and the one before, so a new op can be merged with them (never across a label: see [barrier])
        private var s1 = -1; private var o1 = -1; private var s2 = -1; private var o2 = -1
        private fun note(start: Int, op: Int) { s2 = s1; o2 = o1; s1 = start; o1 = op }
        /** A line entry made for the op about to be emitted at [pos] moves to [to], where the merged op starts (the merged op fails where its last part would). */
        private fun relocLine(to: Int) {
            val ls = lines
            if (ls.size >= 3 && ls[ls.size - 3] == pos) {
                if (ls.size >= 6 && ls[ls.size - 6] == to) { ls.removeAt(ls.size - 6); ls.removeAt(ls.size - 5); ls.removeAt(ls.size - 4) }
                ls[ls.size - 3] = to
            }
        }
        /** A source-position entry lies strictly inside the ops from [from] up to the one being emitted at [pos] (an entry at [pos] itself moves with the merged op, see [relocLine]). */
        private fun hasLineInside(from: Int): Boolean { var i = lines.size - 3; while (i >= 0 && lines[i] > from) { if (lines[i] < pos) return true; i -= 3 }; return false }
        private fun hasLineAfter(p: Int) = lines.size >= 3 && lines[lines.size - 3] > p
        /** Rewrites the last op as the merged [op] with operands, restarting at [at]. */
        private fun put(at: Int, op: Int, a: Int, b: Int, c: Int, words: Int) {
            relocLine(at)
            pos = at; ensure(words)
            code[pos++] = op; if (words > 1) code[pos++] = a; if (words > 2) code[pos++] = b; if (words > 3) code[pos++] = c
            note(at, op)
            // the merged op replaces the previous one: forget the older pair so a chain merges only what it should
            s2 = -1; o2 = -1
        }
        private fun fuse(op: Int, a: Int, b: Int, c: Int): Boolean {
            if (s1 < 0 || barrier > s1) return false
            when (op) {
                Op.POP -> if (o1 == Op.STORE_REG && o2 == Op.DUP && s2 + 1 == s1 && barrier <= s2 && !hasLineAfter(s2)) {   // `x = e;` : DUP, STORE_REG, POP
                    val r = code[s1 + 1]; pos = s2; ensure(2); code[pos++] = Op.STORE_REG; code[pos++] = r; note(s2, Op.STORE_REG); s2 = -1; o2 = -1; return true }
                Op.STORE_REG -> if (o1 == Op.LOAD_ARG) {
                    val ai = code[s1 + 1]
                    // the next parameter of a run: ARG_RUN, LOAD_ARG, STORE_REG with consecutive argument and register numbers
                    if (o2 == Op.ARG_RUN && s2 + 4 == s1 && barrier <= s2 && !hasLineAfter(s2) && code[s2 + 1] + code[s2 + 3] == ai && code[s2 + 2] + code[s2 + 3] == a) {
                        code[s2 + 3]++; pos = s2 + 4; s1 = s2; o1 = Op.ARG_RUN; s2 = -1; o2 = -1; return true
                    }
                    put(s1, Op.ARG_RUN, ai, a, 1, 4); return true
                }
                Op.BAND, Op.BOR, Op.BXOR, Op.SHL, Op.SHR, Op.USHR, Op.ADD, Op.SUB, Op.MOD -> if (o1 == Op.PUSH_INT || o1 == Op.PUSH_CONST && constInt(code[s1 + 1]) != null) {
                    val imm = if (o1 == Op.PUSH_INT) code[s1 + 1] else constInt(code[s1 + 1])!!
                    val k = when (op) { Op.BAND -> Op.BAND_I; Op.BOR -> Op.BOR_I; Op.BXOR -> Op.BXOR_I; Op.SHL -> Op.SHL_I; Op.SHR -> Op.SHR_I; Op.USHR -> Op.USHR_I; Op.ADD -> Op.ADD_I; Op.SUB -> Op.SUB_I; else -> Op.MOD_I }
                    put(s1, k, imm, 0, 0, 2); return true
                }
                Op.GET_ELEM -> if (o1 == Op.PUSH_INT || o1 == Op.PUSH_CONST && constInt(code[s1 + 1]) != null) {
                    val imm = if (o1 == Op.PUSH_INT) code[s1 + 1] else constInt(code[s1 + 1])!!
                    // `r[imm]`: LOAD_REG, PUSH_INT, GET_ELEM become one op (no source position between them, no jump target in them)
                    if (o2 == Op.LOAD_REG && s2 + 2 == s1 && barrier <= s2 && !hasLineInside(s2)) put(s2, Op.GET_ELEM_REG_I, code[s2 + 1], imm, 0, 3)
                    else put(s1, Op.GET_ELEM_I, imm, 0, 0, 2)
                    return true
                }
                Op.LOAD_REG -> {
                    if (o1 == Op.STORE_REG && code[s1 + 1] == a) { put(s1, Op.STORE_REG_KEEP, a, 0, 0, 2); return true }
                    if (o1 == Op.LOAD_REG) { put(s1, Op.LOAD_REG2, code[s1 + 1], a, 0, 3); return true }
                }
                Op.GET_PROP -> if (o1 == Op.LOAD_REG) { put(s1, Op.GET_PROP_REG, code[s1 + 1], a, b, 4); return true }
                Op.GET_METHOD -> if (o1 == Op.LOAD_REG) { put(s1, Op.GET_METHOD_REG, code[s1 + 1], a, b, 4); return true }
                Op.JUMP_TRUE -> if (o1 == Op.SEQ) { put(s1, Op.JSEQ_T, a, 0, 0, 2); return true }
                Op.JUMP_FALSE -> {
                    val f = when (o1) { Op.LT -> Op.JLT_F; Op.GT -> Op.JGT_F; Op.LE -> Op.JLE_F; Op.GE -> Op.JGE_F; Op.SEQ -> Op.JSEQ_F; Op.SNE -> Op.JSNE_F; else -> 0 }
                    if (f != 0) { put(s1, f, a, 0, 0, 2); return true }
                }
            }
            return false
        }
        /** The constant-table entry [i] as an Int when it is a whole number a `*_I` op can carry (not -0, within +-1e9), else null. */
        private fun constInt(i: Int): Int? { val v = consts[i]; return if (v is Double && v == Math.floor(v) && v >= -1e9 && v <= 1e9 && !(v == 0.0 && 1 / v < 0)) v.toInt() else null }
        private fun ensure(k: Int) { if (pos + k > code.size) code = code.copyOf(maxOf(code.size * 2, pos + k)) }
        fun const(v: Any?): Int {
            if (v is String || v is Double) { constIdx[v]?.let { return it }; consts.add(v); constIdx[v] = consts.size - 1; return consts.size - 1 }
            consts.add(v); return consts.size - 1
        }
        fun temp(): Int = nRegs++
        var icCount = 0
        /** A new inline-cache slot for a property site. */
        fun ic(): Int = icCount++
        fun jump(op: Int): Int { emit(op, -1); return pos - 1 }
        fun patch(at: Int) { code[at] = pos; barrier = pos }
        /** Nothing emitted from here on merges with what came before (a register that holds the TDZ marker must really be written). */
        fun noFuse() { barrier = pos }
        fun patchTo(at: Int, target: Int) { code[at] = target }
        /** Note [node]'s source position for the code emitted from here on (statements, and just before ops that can fail on a value). */
        fun line(node: Node) {
            if (node.line <= 0 || (node.line == lastLine && node.col == lastCol)) return
            if (lines.size >= 3 && lines[lines.size - 3] == pos) { lines[lines.size - 2] = node.line; lines[lines.size - 1] = node.col }
            else { lines.add(pos); lines.add(node.line); lines.add(node.col) }
            lastLine = node.line; lastCol = node.col
        }
        /** The call op just emitted calls [callee]: remembered so "x is not a function" can name it. */
        fun site(callee: Node) { if (callee.end > callee.start) { callSites.add(pos); callSites.add(callee.start); callSites.add(callee.end) } }
    }

    private lateinit var c: Ctx
    private var scriptSrc: String? = null
    private var isModule = false
    /** For a module: the code that creates its hoisted function declarations (run at link time), null if it has none. */
    var moduleInit: FunctionCode? = null

    // ================================================================== entry points
    fun compileProgram(p: Program): FunctionCode {
        val root = p.scope!!
        scriptSrc = p.source
        c = Ctx(null, null, root)
        if (root.kind == "eval" && !root.strict) {
            // sloppy eval: var/function declarations go to the caller's variable environment
            val varNames = root.evalVars
            for (nm in varNames) c.emit(Op.DECLARE_NAME_VAR, c.const(nm))
        }
        isModule = root.kind == "module"
        if (isModule) {
            // function declarations exist from linking on (a cyclic importer may call them before the module runs)
            if (root.funcDecls.isNotEmpty()) {
                hoistFunctions(root)
                c.emit(Op.PUSH_UNDEF); c.emit(Op.RETURN)
                moduleInit = finish("<module-init>", 0, true, false, false, false, "script", p.source)
            }
            c = Ctx(null, null, root)
        }
        // a module's environment is created by the host and passed in as the frame's scope (see Realm.evaluateModule)
        if (root.runtime && root.kind != "global" && !isModule) { c.emit(Op.PUSH_SCOPE, c.const(root)); c.scopeDepth++ }
        initLexicals(root)
        if (root.kind == "global") {
            for (v in root.vars.values) when (v.kind) {
                "var" -> c.emit(Op.DECLARE_GLOBAL_VAR, c.const(v.name))
                "let", "const", "class" -> c.emit(Op.DECLARE_GLOBAL_LEX, c.const(v.name), if (v.kind == "const") 1 else 0)
            }
        }
        if (!isModule) hoistFunctions(root)
        val resultReg = c.temp()
        c.emit(Op.PUSH_UNDEF); c.emit(Op.STORE_REG, resultReg)
        for (s in p.body) statement(s, resultReg)
        c.emit(Op.LOAD_REG, resultReg)
        c.emit(Op.RETURN)
        val fc = finish("<script>", 0, p.strict, false, isModule && p.topLevelAwait, false, "script", p.source)
        an.detachTrees()
        return fc
    }

    private fun finish(name: String, length: Int, strict: Boolean, arrow: Boolean, async: Boolean, gen: Boolean, kind: String, src: String, srcStart: Int = -1, srcEnd: Int = -1): FunctionCode {
        val fc = FunctionCode(name, length, c.code.copyOf(c.n), c.consts.toTypedArray(), c.nRegs, strict, arrow, async, gen, kind, c.lines.toIntArray(), src)
        fc.fileName = fileName
        fc.script = scriptSrc
        fc.srcStart = srcStart; fc.srcEnd = srcEnd
        if (c.callSites.isNotEmpty()) fc.callSites = c.callSites.toIntArray()
        if (c.icCount > 0) fc.ics = arrayOfNulls(c.icCount)
        return fc
    }

    // ================================================================== scopes
    private fun initLexicals(s: ScopeInfo) {
        for (v in s.vars.values) {
            if (!(v.lexical || v.kind == "blockfn")) continue
            if (s.kind == "global") continue
            if (v.kind == "blockfn") continue
            if (!v.captured) { c.emit(Op.PUSH_TDZ); c.emit(Op.STORE_REG, v.slot) }
        }
    }

    private fun hoistFunctions(s: ScopeInfo) {
        for (fn in s.funcDecls) {
            val code = compileFunction(fn)
            c.emit(Op.CLOSURE, c.const(code))
            val name = fn.name ?: continue
            if (s.kind == "global") c.emit(Op.DECLARE_GLOBAL_FUNC, c.const(name))
            else if (s.kind == "eval" && !s.strict) { c.emit(Op.STORE_NAME, c.const(name), 0) }
            else storeBinding(if (name == "default" && s.vars[name] == null) "*default*" else name, s, init = true)
        }
    }

    private fun enterScope(s: ScopeInfo?) {
        if (s == null) return
        c.scope = s
        if (s.runtime) { c.emit(Op.PUSH_SCOPE, c.const(s)); c.scopeDepth++ }
        initLexicals(s)
        hoistFunctions(s)
    }
    private fun exitScope(s: ScopeInfo?) {
        if (s == null) return
        if (s.runtime) { c.emit(Op.POP_SCOPE); c.scopeDepth-- }
        c.scope = s.parent!!
    }

    // ================================================================== variable access
    private fun hops(target: ScopeInfo): Int {
        var h = 0; var s: ScopeInfo? = c.scope
        while (s != null && s !== target) { if (s.runtime) h++; s = s.parent }
        return h
    }

    private fun resolution(id: Ident): Analyzer.Resolution = an.resolutions[id] ?: an.resolve(id.name, c.scope, false)

    private fun load(id: Ident, typeofMode: Boolean = false) {
        val r = resolution(id)
        loadRes(id.name, r, typeofMode)
    }

    private fun loadRes(name: String, r: Analyzer.Resolution, typeofMode: Boolean = false) {
        val v = r.v
        when {
            r.kind == 2 -> c.emit(if (typeofMode) Op.LOAD_NAME_TYPEOF else Op.LOAD_NAME, c.const(name))
            r.kind == 1 || v == null -> c.emit(if (typeofMode) Op.LOAD_GLOBAL_TYPEOF else Op.LOAD_GLOBAL, c.const(name))
            v.kind == "import" -> c.emit(Op.LOAD_IMPORT, hops(v.scope), v.slot, c.const(name))
            v.captured -> {
                if (v.lexical || v.kind == "this" && isDerivedThis(v) || v in paramTdz) c.emit(Op.LOAD_SCOPE_TDZ, hops(v.scope), v.slot, c.const(name))
                else c.emit(Op.LOAD_SCOPE, hops(v.scope), v.slot)
            }
            else -> {
                if (v.lexical || v.kind == "this" && isDerivedThis(v) || v in paramTdz) c.emit(Op.LOAD_REG_TDZ, v.slot, c.const(name)) else c.emit(Op.LOAD_REG, v.slot)
            }
        }
    }
    /** Parameters whose default-value expressions are being compiled: reads of them check the temporal dead zone. */
    private val paramTdz = HashSet<VarInfo>()
    private fun isDerivedThis(v: VarInfo) = v.name == "this" && v.scope.fnKind == "derivedConstructor"

    /** Store value on top of stack into binding (pops). */
    private fun storeBinding(name: String, scope: ScopeInfo?, init: Boolean = false, id: Ident? = null) {
        val r = if (id != null) resolution(id) else an.resolve(name, c.scope, false)
        val v = r.v
        when {
            r.kind == 2 -> c.emit(if (init) Op.INIT_NAME else Op.STORE_NAME, c.const(name), if (strict()) 1 else 0)
            r.kind == 1 || v == null -> {
                if (init && v != null && v.lexical) c.emit(Op.INIT_GLOBAL_LEX, c.const(name)) else c.emit(Op.STORE_GLOBAL, c.const(name), if (strict()) 1 else 0)
            }
            else -> {
                if (!init && (v.isConst || v.kind == "import")) { c.emit(Op.POP); c.emit(Op.THROW_CONST, c.const(name)); return }
                if (!init && v.kind == "fnname") { if (strict()) { c.emit(Op.POP); c.emit(Op.THROW_CONST, c.const(name)) } else c.emit(Op.POP); return }
                if (!init && v.lexical) { if (v.captured) c.emit(Op.CHECK_SCOPE_TDZ, hops(v.scope), v.slot, c.const(name)) else c.emit(Op.CHECK_REG_TDZ, v.slot, c.const(name)) }
                if (v.captured) c.emit(Op.STORE_SCOPE, hops(v.scope), v.slot) else c.emit(Op.STORE_REG, v.slot)
            }
        }
    }

    private fun strict() = c.scope.strict

    private fun pseudo(node: Node): Analyzer.Resolution? = an.pseudoRefs[node]?.let { an.resolutions[it] }

    private fun loadSuperThis(sup: Node) {
        val r = an.superThis[sup]?.let { an.resolutions[it] }
        if (r == null || r.v == null || r.kind != 0) { c.emit(Op.LOAD_THIS_RAW); return }
        loadRes("this", r)
    }

    private fun loadThis(node: Node) {
        val r = pseudo(node)
        if (r != null && r.v != null && r.kind == 2 && c.fn?.isArrow == true) { c.emit(Op.LOAD_NAME, c.const("this")); return }   // an arrow made by eval: the `this` of the function that called eval
        if (r == null || r.v == null || r.kind != 0) { c.emit(if (c.fn?.isArrow == true) (if (isModule) Op.PUSH_UNDEF else Op.LOAD_GLOBAL_THIS) else Op.LOAD_THIS_RAW); return }
        loadRes("this", r)
    }

    // ================================================================== functions
    fun compileFunction(fn: FuncNode): FunctionCode {
        val saved = c
        val fs = fn.scope!!
        c = Ctx(fn, saved, fs)
        // function scope
        if (fs.runtime) { c.emit(Op.PUSH_SCOPE, c.const(fs)); c.scopeDepth++ }
        // pseudo vars
        fun bindPseudo(name: String, op: Int) {
            val v = fs.vars[name] ?: return
            if (!v.used) return
            c.emit(op)
            if (v.captured) c.emit(Op.STORE_SCOPE, 0, v.slot) else c.emit(Op.STORE_REG, v.slot)
        }
        if (!fn.isArrow) {
            if (fn.kind == "derivedConstructor") { fs.vars["this"]?.let { v -> if (v.used || true) { c.emit(Op.PUSH_TDZ); if (v.captured) c.emit(Op.STORE_SCOPE, 0, v.slot) else c.emit(Op.STORE_REG, v.slot) } } }
            else bindPseudo("this", Op.LOAD_THIS_RAW)
            bindPseudo("new.target", Op.LOAD_NEW_TARGET_RAW)
            bindPseudo("%home", Op.LOAD_HOME_RAW)
            bindPseudo("arguments", Op.CREATE_ARGUMENTS)
            for (v in fs.vars.values) if (v.name.startsWith("%fnname:")) {}
        }
        if (fn.isExpression && fn.name != null && !fn.nameInferred) fs.vars[fn.name!!]?.let { v -> if (v.kind == "fnname" && v.used) { c.emit(Op.LOAD_FUNC); if (v.captured) c.emit(Op.STORE_SCOPE, 0, v.slot) else c.emit(Op.STORE_REG, v.slot) } }
        // lexical TDZ
        initLexicals(fs)
        // parameters. With a non-simple list they are in their temporal dead zone until their own initializer ran: `function f(a = b, b) {}` throws
        val tdzParams = ArrayList<VarInfo>()
        if (!fn.hasSimpleParams) {
            fun names(n: Node?, out: MutableList<String>) { when (n) { is Ident -> out.add(n.name); is AssignPattern -> names(n.target, out); is Spread -> names(n.arg, out); is ArrayPattern -> { n.elements.forEach { names(it, out) }; names(n.rest, out) }; is ObjectPattern -> { n.props.forEach { names(it.value, out) }; names(n.rest, out) }; else -> {} } }
            val all = ArrayList<String>(); fn.params.forEach { names(it, all) }
            for (nm in all) { val v = fs.vars[nm] ?: continue; if (v.kind != "param" || v in tdzParams) continue; tdzParams.add(v); c.emit(Op.PUSH_TDZ); if (v.captured) c.emit(Op.STORE_SCOPE, 0, v.slot) else c.emit(Op.STORE_REG, v.slot) }
            paramTdz.addAll(tdzParams)
        }
        for ((i, p) in fn.params.withIndex()) {
            when (p) {
                is Ident -> { c.emit(Op.LOAD_ARG, i); if (tdzParams.isNotEmpty()) c.noFuse(); storeParam(p) }
                is Spread -> { c.emit(Op.LOAD_REST, i); bindPattern(p.arg, true) }
                is AssignPattern -> {
                    c.emit(Op.LOAD_ARG, i)
                    val skip = c.jump(Op.JUMP_NOT_UNDEF)
                    c.emit(Op.POP)
                    expr(p.default)
                    nameAnon(p.default, (p.target as? Ident)?.name)
                    c.patch(skip)
                    bindPattern(p.target, true)
                }
                else -> { c.emit(Op.LOAD_ARG, i); bindPattern(p, true) }
            }
        }
        paramTdz.removeAll(tdzParams.toSet())
        // hoisted functions (after params so defaults can't see them... per spec they are initialized before body)
        hoistFunctions(fs)
        if (fn.kind == "constructor") c.emit(Op.INIT_FIELDS)
        if (fn.isGenerator) c.emit(Op.GEN_START)
        // body
        for (s in fn.body) statement(s, -1)
        if (fn.kind == "derivedConstructor") { c.emit(Op.PUSH_UNDEF); c.emit(Op.RETURN) } else { c.emit(Op.PUSH_UNDEF); c.emit(Op.RETURN) }
        val length = fn.params.indexOfFirst { it is AssignPattern || it is Spread }.let { if (it < 0) fn.params.size else it }
        val code = finish(fn.name ?: "", length, fn.strict, fn.isArrow, fn.isAsync, fn.isGenerator, fn.kind, fn.source, fn.srcStart, fn.srcEnd)
        code.isClassConstructor = fn.kind == "constructor" || fn.kind == "derivedConstructor"
        code.derived = fn.kind == "derivedConstructor"
        code.hasSimpleParams = fn.hasSimpleParams
        c = saved
        return code
    }

    private fun storeParam(id: Ident) {
        val v = c.scope.vars[id.name]
        if (v != null) { if (v.captured) c.emit(Op.STORE_SCOPE, hops(v.scope), v.slot) else c.emit(Op.STORE_REG, v.slot) }
        else storeBinding(id.name, c.scope, true, id)
    }

    private fun nameAnon(e: Node?, name: String?) {
        if (name == null) return
        if ((e is FuncExpr && e.fn.name == null) || (e is ClassExpr && e.cls.name == null && e.cls.ctorName == null)) c.emit(Op.SET_FUNC_NAME, c.const(name))
    }

    // ================================================================== statements
    private var inSub: Node? = null
    private fun statement(s: Node, resultReg: Int) {
        c.line(s)
        an.subBlocks[s]?.let { b ->
            // a declaration in single-statement position (`l: function f(){}`, `if (x) function f(){}`) has a block scope of its own, whose only statement it is
            if (inSub !== s) { val prev = inSub; inSub = s; try { blockStatement(b, resultReg) } finally { inSub = prev }; return }
        }
        when (s) {
            is ExprStmt -> { if (resultReg >= 0 || !tryAppendStmt(s.expr)) { expr(s.expr); if (resultReg >= 0) c.emit(Op.STORE_REG, resultReg) else c.emit(Op.POP) } }
            is VarDecl -> varDecl(s)
            is FuncDecl -> annexBFunction(s)
            is ClassDecl -> { classDef(s.cls); storeBinding(s.cls.name!!, c.scope, init = true) }
            is Return -> returnStmt(s)
            is If -> {
                expr(s.test)
                val j = c.jump(Op.JUMP_FALSE)
                statement(s.cons, resultReg)
                if (s.alt != null) { val e = c.jump(Op.JUMP); c.patch(j); statement(s.alt, resultReg); c.patch(e) } else c.patch(j)
            }
            is Block -> blockStatement(s, resultReg)
            is Empty, is Debugger -> {}
            is Throw -> { expr(s.arg); c.emit(Op.THROW) }
            is While -> {
                val loop = pushLoop(true)
                val top = c.n; loop.continueTarget = top
                expr(s.test); val j = c.jump(Op.JUMP_FALSE)
                statement(s.body, resultReg)
                c.emit(Op.JUMP, top)
                c.patch(j)
                popLoop(loop, top)
            }
            is DoWhile -> {
                val loop = pushLoop(true)
                val top = c.n
                statement(s.body, resultReg)
                val cont = c.n
                expr(s.test); c.emit(Op.JUMP_TRUE, top)
                popLoop(loop, cont)
            }
            is For -> forStatement(s, resultReg)
            is ForIn -> forIn(s, resultReg)
            is ForOf -> forOf(s, resultReg)
            is Break -> breakContinue(s.label, true)
            is Continue -> breakContinue(s.label, false)
            is Labeled -> {
                c.pendingLabels.add(s.label)
                var body = s.body
                while (body is Labeled) body = body.body   // "a: b: for": both labels belong to the loop, so `continue a` finds it
                if (body is For || body is ForIn || body is ForOf || body is While || body is DoWhile) statement(s.body, resultReg)
                else {
                    val labels = ArrayList(c.pendingLabels); c.pendingLabels.clear()
                    val loop = Loop(labels, false, c.handlerDepth, c.scopeDepth, c.stackDepth)
                    c.loops.add(loop)
                    statement(s.body, resultReg)
                    c.loops.remove(loop)
                    for (b in loop.breaks) c.patch(b)
                    for (b in loop.viaFinallyBreaks) c.patch(b)
                }
                c.pendingLabels.clear()
            }
            is Try -> tryStatement(s, resultReg)
            is Switch -> switchStatement(s, resultReg)
            is With -> {
                expr(s.obj)
                c.emit(Op.PUSH_WITH); c.scopeDepth++
                val ws = an.resolve("", c.scope, false) // no-op
                val saved = c.scope
                // the analyzer created a "with" scope as parent of the body scope; find it
                c.scope = withScopeOf(s) ?: saved
                statement(s.body, resultReg)
                c.scope = saved
                c.emit(Op.POP_SCOPE); c.scopeDepth--
            }
            is ImportDecl, is ExportAll -> {}
            is ExportNamed -> s.decl?.let { statement(it, resultReg) }
            is ExportDefault -> {
                val e = s.expr
                when (e) {
                    is FuncDecl -> {}
                    is ClassDecl -> { classDef(e.cls); storeBinding(e.cls.name ?: "*default*", c.scope, init = true) }
                    else -> { expr(e); nameAnon(e, "default"); storeBinding("*default*", c.scope, init = true) }
                }
            }
            else -> throw IllegalStateException("Unsupported statement ${s.javaClass.simpleName}")
        }
    }

    private fun withScopeOf(w: With): ScopeInfo? {
        // body nodes were visited with the with-scope; find via any resolution from body idents is complex; recompute by scanning analyzer scopes
        return withScopes[w] ?: run {
            // create a matching runtime with-scope info
            val ws = ScopeInfo("with", c.scope, null); ws.fnKind = c.scope.fnKind; ws.dynamic = true; ws.runtime = true; ws.strict = c.scope.strict
            withScopes[w] = ws; ws
        }
    }
    private val withScopes = java.util.IdentityHashMap<With, ScopeInfo>()

    private fun annexBFunction(s: FuncDecl) {
        // declarations are hoisted at scope entry; in sloppy block scopes also copy to the var binding
        val sc = c.scope
        if (!sc.isFunctionScope && !sc.strict && s.fn.name != null) {
            val fnScope = sc.functionScope()
            if (fnScope.vars[s.fn.name!!]?.kind == "var" || (fnScope.kind == "eval" && s.fn.name!! in fnScope.evalVars)) {
                load(Ident(s.fn.name!!).also { an.resolutions[it] = an.resolve(s.fn.name!!, sc, false) })
                val r = an.resolve(s.fn.name!!, fnScope, false)
                val v = r.v
                if (r.kind == 0 && v != null) { if (v.captured) c.emit(Op.STORE_SCOPE, hops(v.scope), v.slot) else c.emit(Op.STORE_REG, v.slot) }
                else if (r.kind == 1) c.emit(Op.STORE_GLOBAL, c.const(s.fn.name!!), 0)
                else c.emit(Op.STORE_NAME, c.const(s.fn.name!!), 0)
            }
        }
    }

    private fun blockStatement(b: Block, resultReg: Int) {
        val s = b.scope
        enterScope(s)
        for (st in b.body) statement(st, resultReg)
        exitScope(s)
    }

    private fun varDecl(d: VarDecl) {
        for (dc in d.decls) {
            if (dc.init == null) {
                if (d.kind == "var") continue
                c.emit(Op.PUSH_UNDEF)
                bindPattern(dc.target, true)
                continue
            }
            expr(dc.init)
            nameAnon(dc.init, (dc.target as? Ident)?.name)
            if (dc.target is ObjectPattern || dc.target is ArrayPattern) destructSrc = dc.init
            bindPattern(dc.target, d.kind != "var")
            destructSrc = null
        }
    }

    private fun returnStmt(s: Return) {
        if (s.arg != null) expr(s.arg) else c.emit(Op.PUSH_UNDEF)
        val fn = c.fn
        if (fn != null && fn.isAsync && !fn.isGenerator && s.arg != null) { /* async return value resolved by driver */ }
        if (fn != null && fn.isAsync && fn.isGenerator) c.emit(Op.AWAIT)
        if (c.handlerDepth > 0) c.emit(Op.RETURN_VIA_FINALLY) else c.emit(Op.RETURN)
    }

    // ------------------------------------------------------------------ loops
    private fun pushLoop(isLoop: Boolean): Loop {
        val labels = ArrayList(c.pendingLabels); c.pendingLabels.clear()
        val l = Loop(labels, isLoop, c.handlerDepth, c.scopeDepth, c.stackDepth)
        c.loops.add(l)
        return l
    }
    private fun popLoop(l: Loop, continueTarget: Int) {
        c.loops.remove(l)
        for (p in l.continues) c.patchTo(p, continueTarget)
        for (p in l.viaFinallyContinues) c.patchTo(p, continueTarget)
        for (p in l.breaks) c.patch(p)
        for (p in l.viaFinallyBreaks) c.patch(p)
    }

    private fun breakContinue(label: String?, isBreak: Boolean) {
        // an unlabeled break leaves the innermost loop or switch (a switch has no labels; a labeled block is not a target); continue the innermost loop
        val target = (if (label != null) c.loops.lastOrNull { label in it.labels } else if (isBreak) c.loops.lastOrNull { it.isLoop || it.labels.isEmpty() } else c.loops.lastOrNull { it.isLoop })
            ?: throw IllegalStateException(if (label != null) "Undefined label '$label'" else if (isBreak) "Illegal break statement" else "Illegal continue statement: no surrounding iteration statement")
        val wantHd = if (isBreak) target.breakHandlerDepth else target.handlerDepth
        val wantSt = if (isBreak) target.breakStackDepth else target.stackDepth
        if (c.handlerDepth > wantHd) {
            // unwind through finally / iterator handlers in the VM
            c.emit(Op.JUMP_VIA_FINALLY, -1, wantHd, target.scopeDepth, wantSt)
            (if (isBreak) target.viaFinallyBreaks else target.viaFinallyContinues).add(c.n - 4)
            return
        }
        for (i in 0 until c.scopeDepth - target.scopeDepth) c.emit(Op.POP_SCOPE)
        val j = c.jump(Op.JUMP)
        (if (isBreak) target.breaks else target.continues).add(j)
    }

    private fun forStatement(s: For, resultReg: Int) {
        val fs = s.scope
        enterScope(fs)
        val init = s.init
        if (init is VarDecl) varDecl(init) else if (init != null) { expr(init); c.emit(Op.POP) }
        val perIteration = fs != null && fs.runtime && init is VarDecl && init.kind != "var"
        val loop = pushLoop(true)
        if (perIteration) c.emit(Op.COPY_SCOPE)
        val top = c.n
        var exitJump = -1
        if (s.test != null) { expr(s.test); exitJump = c.jump(Op.JUMP_FALSE) }
        statement(s.body, resultReg)
        val cont = c.n
        if (perIteration) c.emit(Op.COPY_SCOPE)
        if (s.update != null) { expr(s.update); c.emit(Op.POP) }
        c.emit(Op.JUMP, top)
        if (exitJump >= 0) c.patch(exitJump)
        popLoop(loop, cont)
        exitScope(fs)
    }

    private fun forIn(s: ForIn, resultReg: Int) {
        val fs = s.scope
        // evaluate object in a TDZ scope for the loop bindings
        enterScope(fs)
        expr(s.right)
        exitScope(fs)
        c.emit(Op.FOR_IN_INIT)
        c.emit(Op.ITER_PUSH, 0); c.handlerDepth++; c.stackDepth++
        val loop = pushLoop(true)
        val top = c.n
        val done = c.jump(Op.FOR_IN_NEXT)
        enterScope(fs)
        assignLoopTarget(s.left)
        statement(s.body, resultReg)
        exitScope(fs)
        c.emit(Op.JUMP, top)
        c.patch(done)
        c.loops.remove(loop)
        for (p in loop.continues) c.patchTo(p, top)
        for (p in loop.viaFinallyContinues) c.patchTo(p, top)
        c.emit(Op.TRY_POP); c.handlerDepth--
        c.emit(Op.POP); c.stackDepth--
        for (p in loop.breaks) c.patch(p)
        for (p in loop.viaFinallyBreaks) c.patch(p)
    }

    private fun forOf(s: ForOf, resultReg: Int) {
        val fs = s.scope
        enterScope(fs)
        expr(s.right)
        exitScope(fs)
        c.emit(if (s.isAwait) Op.GET_ASYNC_ITER else Op.GET_ITER)
        c.site(s.right)
        c.emit(Op.ITER_PUSH, 1); c.handlerDepth++; c.stackDepth++
        val loop = pushLoop(true)
        loop.breakHandlerDepth = c.handlerDepth - 1; loop.breakStackDepth = c.stackDepth - 1
        val top = c.n
        val done: Int
        if (s.isAwait) { c.emit(Op.ASYNC_ITER_STEP); c.emit(Op.AWAIT); done = c.jump(Op.AWAIT_RESULT) }
        else done = c.jump(Op.ITER_STEP)
        enterScope(fs)
        assignLoopTarget(s.left)
        statement(s.body, resultReg)
        exitScope(fs)
        c.emit(Op.JUMP, top)
        c.patch(done)
        c.loops.remove(loop)
        for (p in loop.continues) c.patchTo(p, top)
        for (p in loop.viaFinallyContinues) c.patchTo(p, top)
        c.emit(Op.TRY_POP); c.handlerDepth--
        c.emit(Op.POP); c.stackDepth--
        for (p in loop.breaks) c.patch(p)
        for (p in loop.viaFinallyBreaks) c.patch(p)
    }

    private fun assignLoopTarget(left: Node) {
        if (left is VarDecl) bindPattern(left.decls[0].target, left.kind != "var")
        else assignPattern(left)
    }

    private fun tryStatement(s: Try, resultReg: Int) {
        val hasFinally = s.finalizer != null
        var finPush = -1
        if (hasFinally) { c.emit(Op.TRY_PUSH, -1, -1); finPush = c.n - 2; c.handlerDepth++ }
        var catchPush = -1
        if (s.handler != null) { c.emit(Op.TRY_PUSH, -1, -1); catchPush = c.n - 2; c.handlerDepth++ }
        blockStatement(s.block, resultReg)
        var afterCatch = -1
        if (s.handler != null) {
            c.emit(Op.TRY_POP); c.handlerDepth--
            afterCatch = c.jump(Op.JUMP)
            c.code[catchPush] = c.n   // catch target: exception on stack
            val cs = s.catchScope
            enterScope(cs)
            if (s.param != null) bindPattern(s.param, true) else c.emit(Op.POP)
            blockStatement(s.handler, resultReg)
            exitScope(cs)
        }
        if (afterCatch >= 0) c.patch(afterCatch)
        if (hasFinally) {
            c.emit(Op.TRY_POP); c.handlerDepth--
            c.emit(Op.FINALLY_NORMAL)
            c.code[finPush + 1] = c.n   // finally entry
            blockStatement(s.finalizer!!, -1)
            c.emit(Op.END_FINALLY)
        }
    }

    private fun switchStatement(s: Switch, resultReg: Int) {
        expr(s.disc)
        val disc = c.temp()
        c.emit(Op.STORE_REG, disc)
        enterScope(s.scope)
        val loop = pushLoop(false)
        loop.labels.let { }
        val caseJumps = IntArray(s.cases.size) { -1 }
        // labels that are all numbers or strings known at compile time (possibly folded): one table lookup instead of a compare and a jump per label
        val keys = s.cases.map { cs -> cs.test?.let { an.fold.eval(it) } }
        val table = if (s.cases.count { it.test != null } >= 3 && s.cases.indices.all { s.cases[it].test == null || keys[it] != null }) SwitchTable() else null
        var toDefault = -1
        if (table != null) { c.emit(Op.LOAD_REG, disc); c.emit(Op.SWITCH_TABLE, c.const(table)) }
        else {
            for ((i, cs) in s.cases.withIndex()) {
                if (cs.test == null) continue
                c.emit(Op.LOAD_REG, disc); expr(cs.test); c.emit(Op.SEQ)
                caseJumps[i] = c.jump(Op.JUMP_TRUE)
            }
            toDefault = c.jump(Op.JUMP)
        }
        val defaultIdx = s.cases.indexOfFirst { it.test == null }
        val bodyStart = IntArray(s.cases.size)
        for ((i, cs) in s.cases.withIndex()) {
            bodyStart[i] = c.n
            for (st in cs.body) statement(st, resultReg)
        }
        val end = c.n
        for ((i, j) in caseJumps.withIndex()) if (j >= 0) c.patchTo(j, bodyStart[i])
        val defaultTarget = if (defaultIdx >= 0) bodyStart[defaultIdx] else end
        if (toDefault >= 0) c.patchTo(toDefault, defaultTarget)
        if (table != null) {
            table.default = defaultTarget
            for ((i, k) in keys.withIndex()) if (k != null && !(k is Double && k.isNaN())) table.targets.putIfAbsent(if (k is Double && k == 0.0) SwitchTable.ZERO else k, bodyStart[i])
        }
        // break in switch: treat switch as breakable
        c.loops.remove(loop)
        for (p in loop.breaks) c.patch(p)
        for (p in loop.viaFinallyBreaks) c.patch(p)
        exitScope(s.scope)
    }

    // ================================================================== patterns
    /** Bind value on stack to pattern (declaration). Pops the value. */
    private fun bindPattern(p: Node, init: Boolean) {
        when (p) {
            is Ident -> storeBinding(p.name, c.scope, init, p)
            is AssignPattern -> {
                val skip = c.jump(Op.JUMP_NOT_UNDEF)
                c.emit(Op.POP); expr(p.default); nameAnon(p.default, (p.target as? Ident)?.name)
                c.patch(skip)
                bindPattern(p.target, init)
            }
            is ArrayPattern -> arrayDestructure(p) { t -> bindPattern(t, init) }
            is ObjectPattern -> objectDestructure(p) { t -> bindPattern(t, init) }
            is Member -> assignTargetFromStack(p)
            else -> throw IllegalStateException("bad pattern ${p.javaClass.simpleName}")
        }
    }

    /** Assignment-pattern (expression targets). Value on stack is consumed. */
    private fun assignPattern(p: Node) {
        when (p) {
            is Ident -> storeBinding(p.name, c.scope, false, p)
            is Member -> assignTargetFromStack(p)
            is AssignPattern -> { val skip = c.jump(Op.JUMP_NOT_UNDEF); c.emit(Op.POP); expr(p.default); nameAnon(p.default, (p.target as? Ident)?.name); c.patch(skip); assignPattern(p.target) }
            is ArrayPattern -> arrayDestructure(p) { assignPattern(it) }
            is ObjectPattern -> objectDestructure(p) { assignPattern(it) }
            else -> throw IllegalStateException("bad assignment target")
        }
    }

    private fun assignTargetFromStack(m: Member) {
        // value on stack; evaluate object (and key) then set
        val tmp = c.temp()
        c.emit(Op.STORE_REG, tmp)
        if (m.obj is SuperExpr) {
            loadHome(m.obj); loadSuperThis(m.obj)
            if (m.computed) { expr(m.prop); c.emit(Op.TO_PROPKEY); c.emit(Op.LOAD_REG, tmp); c.emit(Op.SET_SUPER_ELEM) }
            else { c.emit(Op.LOAD_REG, tmp); c.emit(Op.SET_SUPER, c.const((m.prop as Ident).name)) }
            c.emit(Op.POP); return
        }
        expr(m.obj)
        when {
            m.prop is PrivateName -> { load(Ident("#" + (m.prop as PrivateName).name)); c.emit(Op.LOAD_REG, tmp); c.emit(Op.SET_PRIVATE) }
            m.computed -> { expr(m.prop); c.emit(Op.LOAD_REG, tmp); c.emit(Op.SET_ELEM, if (strict()) 1 else 0) }
            else -> { c.emit(Op.LOAD_REG, tmp); c.emit(Op.SET_PROP, c.const((m.prop as Ident).name), if (strict()) 1 else 0, c.ic()) }
        }
        c.emit(Op.POP)
    }

    private fun arrayDestructure(p: ArrayPattern, target: (Node) -> Unit) {
        c.emit(Op.GET_ITER)
        destructSrc?.let { c.site(it) }; destructSrc = null
        c.emit(Op.ITER_PUSH, 1); c.handlerDepth++; c.stackDepth++
        for (el in p.elements) {
            // iterator on stack: ITER_VALUE pushes next value or undefined when done
            c.emit(Op.ITER_VALUE)
            if (el == null) c.emit(Op.POP) else target(el)
        }
        if (p.rest != null) { c.emit(Op.ARRAY_FROM_ITER); target(p.rest) }
        c.emit(Op.TRY_POP); c.handlerDepth--; c.stackDepth--
        c.emit(Op.ITER_CLOSE)
    }

    /** The initializer being destructured (`var {a} = init`): its text goes into "Cannot destructure property 'a' of 'init' as it is undefined." */
    private var destructSrc: Node? = null
    private fun objectDestructure(p: ObjectPattern, target: (Node) -> Unit) {
        val firstKey = p.props.firstOrNull()?.takeIf { !it.computed }?.let { (it.key as? StrLit)?.value }
        c.emit(Op.REQUIRE_OBJECT_COERCIBLE, if (firstKey != null) c.const(firstKey) else -1)
        destructSrc?.let { c.site(it) }; destructSrc = null
        val src = c.temp()
        c.emit(Op.STORE_REG, src)
        val keyRegs = ArrayList<Int>()
        for (pp in p.props) {
            c.emit(Op.LOAD_REG, src)
            if (pp.computed) {
                expr(pp.key); c.emit(Op.TO_PROPKEY)
                if (p.rest != null) { val kr = c.temp(); c.emit(Op.DUP); c.emit(Op.STORE_REG, kr); keyRegs.add(kr) }
                c.emit(Op.GET_ELEM)
            } else {
                val name = (pp.key as StrLit).value
                if (p.rest != null) { val kr = c.temp(); c.emit(Op.PUSH_CONST, c.const(name)); c.emit(Op.STORE_REG, kr); keyRegs.add(kr) }
                emitGet(c.const(name))
            }
            target(pp.value)
        }
        if (p.rest != null) {
            c.emit(Op.LOAD_REG, src)
            for (kr in keyRegs) c.emit(Op.LOAD_REG, kr)
            c.emit(Op.COPY_DATA_PROPS, keyRegs.size)
            target(p.rest)
        }
    }

    // ================================================================== expressions
    /** Pushes the number [v]: a small integer (the shared boxes of [Dbl]) as PUSH_INT, anything else from the constant table (PUSH_INT of a larger number would allocate a Double on every run). */
    private fun numConst(v: Double) {
        if (v == Math.floor(v) && v >= -128 && v <= 1023 && !(v == 0.0 && 1 / v < 0)) c.emit(Op.PUSH_INT, v.toInt()) else c.emit(Op.PUSH_CONST, c.const(v))
    }
    /** Emits [e] as one constant if [ConstFold] can evaluate it at compile time (literal-only operators, effectively constant variables); false if not. */
    private fun foldConst(e: Node): Boolean {
        val k = an.fold.eval(e) ?: return false
        if (k is Double) numConst(k) else c.emit(Op.PUSH_CONST, c.const(k))
        return true
    }
    fun expr(e: Node) {
        when (e) {
            is NumLit -> numConst(e.value)
            is StrLit -> c.emit(Op.PUSH_CONST, c.const(e.value))
            is BoolLit -> c.emit(if (e.value) Op.PUSH_TRUE else Op.PUSH_FALSE)
            is NullLit -> c.emit(Op.PUSH_NULL)
            is BigIntLit -> c.emit(Op.PUSH_CONST, c.const(e.value))
            is Ident -> { if (!foldConst(e)) { if (e.name == "undefined" && resolution(e).let { it.kind == 1 }) c.emit(Op.PUSH_UNDEF) else load(e) } }
            is ThisExpr -> loadThis(e)
            is TemplateLit -> {
                c.emit(Op.PUSH_CONST, c.const(e.cooked[0] ?: ""))
                for ((i, x) in e.exprs.withIndex()) {
                    expr(x); c.emit(Op.TO_STRING); c.emit(Op.ADD)
                    val q = e.cooked[i + 1] ?: ""
                    if (q.isNotEmpty()) { c.emit(Op.PUSH_CONST, c.const(q)); c.emit(Op.ADD) }
                }
            }
            is TaggedTemplate -> {
                // callee with this
                calleeAndThis(e.tag)
                c.emit(Op.TEMPLATE, c.const(TemplateSite(e.quasi.cooked, e.quasi.raw)))
                for (x in e.quasi.exprs) expr(x)
                c.emit(Op.CALL, e.quasi.exprs.size + 1)
            }
            is RegexLit -> c.emit(Op.REGEXP, c.const(RegexSite(e.pattern, e.flags)))
            is ArrayLit -> arrayLiteral(e)
            is ObjectLit -> objectLiteral(e)
            is FuncExpr -> { val code = compileFunction(e.fn); c.emit(Op.CLOSURE, c.const(code)) }
            is ClassExpr -> classDef(e.cls)
            is Unary -> { if (!foldConst(e)) unary(e) }
            is Update -> update(e)
            is Binary -> {
                if (foldConst(e)) return
                expr(e.left); expr(e.right)
                c.emit(when (e.op) {
                    "+" -> Op.ADD; "-" -> Op.SUB; "*" -> Op.MUL; "/" -> Op.DIV; "%" -> Op.MOD; "**" -> Op.EXP
                    "&" -> Op.BAND; "|" -> Op.BOR; "^" -> Op.BXOR; "<<" -> Op.SHL; ">>" -> Op.SHR; ">>>" -> Op.USHR
                    "==" -> Op.EQ; "!=" -> Op.NE; "===" -> Op.SEQ; "!==" -> Op.SNE; "<" -> Op.LT; ">" -> Op.GT; "<=" -> Op.LE; ">=" -> Op.GE
                    "in" -> Op.IN; "instanceof" -> Op.INSTANCEOF
                    else -> throw IllegalStateException("op ${e.op}")
                })
            }
            is PrivateIn -> { load(Ident("#" + e.name)); expr(e.right); c.emit(Op.HAS_PRIVATE) }
            is Logical -> {
                expr(e.left)
                val j = when (e.op) { "&&" -> c.jump(Op.JUMP_FALSE_KEEP); "||" -> c.jump(Op.JUMP_TRUE_KEEP); else -> c.jump(Op.JUMP_NOT_NULLISH_KEEP) }
                c.emit(Op.POP)
                expr(e.right)
                c.patch(j)
            }
            is Cond -> { expr(e.test); val j = c.jump(Op.JUMP_FALSE); expr(e.cons); val k = c.jump(Op.JUMP); c.patch(j); expr(e.alt); c.patch(k) }
            is Assign -> assign(e)
            is Seq -> {
                // `(0, f)(x)`: a leading literal (or constant) has no effect, so it is neither pushed nor popped
                val last = e.exprs.size - 1
                for ((i, x) in e.exprs.withIndex()) { if (i < last && an.fold.eval(x) != null) continue; expr(x); if (i < last) c.emit(Op.POP) }
            }
            is Member -> { if (!foldConst(e)) member(e, null) }
            is OptChain -> { val exits = ArrayList<Int>(); chainExpr(e.expr, exits); val end = c.n; for (x in exits) c.patchTo(x, end) }
            is Call -> call(e, null)
            is New -> {
                expr(e.callee)
                c.line(e)
                if (e.args.any { it is Spread }) { argsArray(e.args); c.line(e); c.emit(Op.NEW_ARRAY) }
                else { for (a in e.args) expr(a); c.line(e); c.emit(Op.NEW, e.args.size) }
                c.site(e.callee)
            }
            is Spread -> throw IllegalStateException("unexpected spread")
            is Yield -> {
                if (e.delegate) { expr(e.arg!!); c.emit(Op.YIELD_DELEGATE) }
                else { if (e.arg != null) expr(e.arg) else c.emit(Op.PUSH_UNDEF); if (c.fn?.isAsync == true) c.emit(Op.AWAIT); c.emit(Op.YIELD) }
            }
            is Await -> { expr(e.arg); c.emit(Op.AWAIT) }
            is MetaProp -> {
                if (e.meta == "new") { val r = pseudo(e); if (r != null && r.v != null && r.kind == 2 && c.fn?.isArrow == true) c.emit(Op.LOAD_NAME, c.const("new.target")) else if (r == null || r.kind != 0) c.emit(Op.LOAD_NEW_TARGET_RAW) else loadRes("new.target", r) }
                else c.emit(Op.IMPORT_META)
            }
            is ImportCall -> { expr(e.source); c.emit(Op.IMPORT_DYNAMIC) }
            is SuperExpr -> throw IllegalStateException("'super' keyword unexpected here")
            is AssignPattern, is ArrayPattern, is ObjectPattern -> throw IllegalStateException("Invalid destructuring assignment target")
            else -> throw IllegalStateException("Unsupported expression ${e.javaClass.simpleName}")
        }
    }

    private fun loadHome(sup: Node) {
        val r = an.pseudoRefs[sup]?.let { an.resolutions[it] }
        if (r == null || r.v == null) c.emit(Op.LOAD_HOME_RAW) else loadRes("%home", r)
    }

    private fun arrayLiteral(e: ArrayLit) {
        // only constants: one op that copies a template (obfuscated code makes tables like [23, "W", "push"] at the start of every call)
        if (e.elements.size in 1..32 && e.elements.all { it is NumLit || it is StrLit || it is NullLit || it is BoolLit }) {
            val t = arrayOfNulls<Any?>(e.elements.size)
            for ((i, el) in e.elements.withIndex()) t[i] = when (el) { is NumLit -> el.value; is StrLit -> el.value; is BoolLit -> el.value; else -> JSNull }
            c.emit(Op.ARRAY_CONST, c.const(t)); return
        }
        if (e.elements.size in 1..8 && e.elements.all { it != null && it !is Spread }) {
            for (el in e.elements) expr(el!!)
            c.emit(Op.ARRAY_N, e.elements.size); return
        }
        c.emit(Op.ARRAY, e.elements.size)
        for (el in e.elements) {
            when (el) {
                null -> c.emit(Op.ARRAY_HOLE)
                is Spread -> { expr(el.arg); c.emit(Op.ARRAY_SPREAD); c.site(el.arg) }
                else -> { expr(el); c.emit(Op.ARRAY_PUSH) }
            }
        }
    }

    private fun argsArray(args: List<Node>) {
        c.emit(Op.ARRAY, args.size)
        for (a in args) { if (a is Spread) { expr(a.arg); c.emit(Op.ARRAY_SPREAD); c.site(a.arg) } else { expr(a); c.emit(Op.ARRAY_PUSH) } }
    }

    private fun objectLiteral(e: ObjectLit) {
        c.emit(Op.OBJECT)
        for (p in e.props) {
            when (p.kind) {
                "spread" -> { expr(p.value!!); c.emit(Op.OBJECT_SPREAD) }
                "proto" -> { expr(p.value!!); c.emit(Op.SET_PROTO_LIT) }
                "init" -> {
                    if (p.computed) { expr(p.key); c.emit(Op.TO_PROPKEY); expr(p.value!!); c.emit(Op.DEFINE_ELEM) }
                    else { val nm = (p.key as StrLit).value; expr(p.value!!); nameAnon(p.value, nm); c.emit(Op.DEFINE_PROP, c.const(nm), c.ic()) }
                }
                "method", "get", "set" -> {
                    if (p.computed) { expr(p.key); c.emit(Op.TO_PROPKEY) } else c.emit(Op.PUSH_CONST, c.const((p.key as StrLit).value))
                    expr(p.value!!)
                    c.emit(when (p.kind) { "get" -> Op.DEFINE_GETTER; "set" -> Op.DEFINE_SETTER; else -> Op.DEFINE_METHOD }, 1)
                }
            }
        }
    }

    private fun unary(e: Unary) {
        when (e.op) {
            "typeof" -> { val a = e.arg; if (a is Ident) load(a, typeofMode = true) else expr(a); c.emit(Op.TYPEOF) }
            "delete" -> {
                val a = e.arg
                when {
                    a is Member && a.obj !is SuperExpr -> { expr(a.obj); if (a.computed) { expr(a.prop); c.emit(Op.DELETE_ELEM, if (strict()) 1 else 0) } else c.emit(Op.DELETE_PROP, c.const((a.prop as Ident).name), if (strict()) 1 else 0) }
                    a is OptChain -> { val exits = ArrayList<Int>(); val m = a.expr; if (m is Member) { chainObj(m, exits); if (m.computed) { expr(m.prop); c.emit(Op.DELETE_ELEM, if (strict()) 1 else 0) } else c.emit(Op.DELETE_PROP, c.const((m.prop as Ident).name), if (strict()) 1 else 0); val over = c.jump(Op.JUMP); val short = c.n; for (x in exits) c.patchTo(x, short); c.emit(Op.POP); c.emit(Op.PUSH_TRUE); c.patch(over) } else { expr(a); c.emit(Op.POP); c.emit(Op.PUSH_TRUE) } }
                    a is Ident -> { val r = resolution(a); if (r.kind == 2 || r.kind == 1) c.emit(Op.DELETE_NAME, c.const(a.name)) else c.emit(Op.PUSH_FALSE) }
                    a is Member && a.obj is SuperExpr -> { c.emit(Op.THROW_REF, c.const("Unsupported reference to 'super'")) }
                    else -> { expr(a); c.emit(Op.POP); c.emit(Op.PUSH_TRUE) }
                }
            }
            "void" -> { expr(e.arg); c.emit(Op.POP); c.emit(Op.PUSH_UNDEF) }
            "!" -> { expr(e.arg); c.emit(Op.NOT) }
            "-" -> { if (e.arg is NumLit) c.emit(Op.PUSH_CONST, c.const(-(e.arg as NumLit).value)) else { expr(e.arg); c.emit(Op.NEG) } }
            "+" -> { expr(e.arg); c.emit(Op.POS) }
            "~" -> { expr(e.arg); c.emit(Op.BNOT) }
        }
    }

    private fun update(e: Update) {
        val op = if (e.op == "++") Op.INC else Op.DEC
        val a = e.arg
        when (a) {
            is Ident -> {
                load(a)
                if (e.prefix) { c.emit(op); c.emit(Op.DUP) } else { c.emit(Op.TO_NUMERIC); c.emit(Op.DUP); c.emit(op) }
                storeBinding(a.name, c.scope, false, a)
            }
            is Member -> {
                // obj [key] -> old -> new
                if (a.obj is SuperExpr) { compoundSuper(a) { if (e.prefix) { c.emit(op) } else { c.emit(Op.TO_NUMERIC) } }; if (!e.prefix) {}; return }
                val tmp = c.temp()
                expr(a.obj)
                if (a.prop is PrivateName) {
                    load(Ident("#" + (a.prop as PrivateName).name))
                    c.emit(Op.DUP2); c.emit(Op.GET_PRIVATE)
                    if (e.prefix) { c.emit(op); c.emit(Op.DUP); c.emit(Op.STORE_REG, tmp) } else { c.emit(Op.TO_NUMERIC); c.emit(Op.DUP); c.emit(Op.STORE_REG, tmp); c.emit(op) }
                    c.emit(Op.SET_PRIVATE); c.emit(Op.POP); c.emit(Op.LOAD_REG, tmp); return
                }
                if (a.computed) { expr(a.prop); c.emit(Op.TO_PROPKEY_ELEM); c.emit(Op.DUP2); c.emit(Op.GET_ELEM) } else { c.emit(Op.DUP); emitGet(c.const((a.prop as Ident).name)) }
                if (e.prefix) { c.emit(op); c.emit(Op.DUP); c.emit(Op.STORE_REG, tmp) } else { c.emit(Op.TO_NUMERIC); c.emit(Op.DUP); c.emit(Op.STORE_REG, tmp); c.emit(op) }
                if (a.computed) c.emit(Op.SET_ELEM, if (strict()) 1 else 0) else c.emit(Op.SET_PROP, c.const((a.prop as Ident).name), if (strict()) 1 else 0, c.ic())
                c.emit(Op.POP); c.emit(Op.LOAD_REG, tmp)
            }
            else -> { expr(a); c.emit(Op.POP); c.emit(Op.THROW_REF, c.const("Invalid left-hand side expression in update operation")) }
        }
    }

    private fun compoundSuper(m: Member, apply: () -> Unit) {
        val tmp = c.temp()
        loadHome(m.obj); loadSuperThis(m.obj)
        if (m.computed) {
            expr(m.prop); c.emit(Op.TO_PROPKEY)
            val k = c.temp(); c.emit(Op.STORE_REG, k)
            c.emit(Op.DUP2); c.emit(Op.LOAD_REG, k); c.emit(Op.GET_SUPER_ELEM)
            apply(); c.emit(Op.DUP); c.emit(Op.STORE_REG, tmp)
            val v = c.temp(); c.emit(Op.STORE_REG, v); c.emit(Op.LOAD_REG, k); c.emit(Op.LOAD_REG, v); c.emit(Op.SET_SUPER_ELEM)
        } else {
            val nm = c.const((m.prop as Ident).name)
            c.emit(Op.DUP2); c.emit(Op.GET_SUPER, nm)
            apply(); c.emit(Op.DUP); c.emit(Op.STORE_REG, tmp)
            c.emit(Op.SET_SUPER, nm)
        }
        c.emit(Op.POP); c.emit(Op.LOAD_REG, tmp)
    }

    /**
     * `x += value;` as a statement, where x is a `var`, `let` or parameter that lives in a register: APPEND_REG keeps a long string as a builder in
     * that register (see [StrAcc]) so that building a string piece by piece is linear. Only when [value] cannot assign (so reading x after it, as the
     * op does, is the same as reading it before) and cannot run code that sees x (no closure captured it).
     */
    private fun tryAppendStmt(e: Node): Boolean {
        if (e !is Assign || e.op != "+=" || e.target !is Ident) return false
        val id = e.target
        val r = resolution(id)
        val v = r.v ?: return false
        if (r.kind != 0 || v.captured || (v.kind != "var" && v.kind != "let" && v.kind != "param") || !cannotAssign(e.value)) return false
        if (v.lexical) c.emit(Op.CHECK_REG_TDZ, v.slot, c.const(id.name))
        expr(e.value)
        c.emit(Op.APPEND_REG, v.slot)
        return true
    }
    /** An expression made only of reads, calls, operators and literals (a call cannot assign an uncaptured local; a direct `eval` makes the variable captured). */
    private fun cannotAssign(n: Node?): Boolean = when (n) {
        null -> true
        is Ident, is NumLit, is StrLit, is BoolLit, is NullLit, is ThisExpr -> true
        is TemplateLit -> n.exprs.all { cannotAssign(it) }
        is Member -> cannotAssign(n.obj) && (!n.computed || cannotAssign(n.prop))
        is Call -> cannotAssign(n.callee) && n.args.all { cannotAssign(it) }
        is Binary -> cannotAssign(n.left) && cannotAssign(n.right)
        is Logical -> cannotAssign(n.left) && cannotAssign(n.right)
        is Unary -> n.op != "delete" && cannotAssign(n.arg)
        is Cond -> cannotAssign(n.test) && cannotAssign(n.cons) && cannotAssign(n.alt)
        else -> false
    }

    private fun binOp(op: String): Int = when (op) {
        "+=" -> Op.ADD; "-=" -> Op.SUB; "*=" -> Op.MUL; "/=" -> Op.DIV; "%=" -> Op.MOD; "**=" -> Op.EXP
        "<<=" -> Op.SHL; ">>=" -> Op.SHR; ">>>=" -> Op.USHR; "&=" -> Op.BAND; "|=" -> Op.BOR; "^=" -> Op.BXOR
        else -> throw IllegalStateException(op)
    }

    private fun assign(e: Assign) {
        val t = e.target
        val logical = e.op == "&&=" || e.op == "||=" || e.op == "??="
        if (e.op == "=") {
            when (t) {
                is Ident -> { expr(e.value); nameAnon(e.value, t.name); c.emit(Op.DUP); storeBinding(t.name, c.scope, false, t) }
                is Member -> {
                    if (t.obj is SuperExpr) {
                        loadHome(t.obj); loadSuperThis(t.obj)
                        if (t.computed) { expr(t.prop); c.emit(Op.TO_PROPKEY); expr(e.value); c.emit(Op.SET_SUPER_ELEM) } else { expr(e.value); c.emit(Op.SET_SUPER, c.const((t.prop as Ident).name)) }
                        return
                    }
                    expr(t.obj)
                    when {
                        t.prop is PrivateName -> { load(Ident("#" + (t.prop as PrivateName).name)); expr(e.value); c.emit(Op.SET_PRIVATE) }
                        t.computed -> { expr(t.prop); expr(e.value); c.emit(Op.SET_ELEM, if (strict()) 1 else 0) }
                        else -> { expr(e.value); c.emit(Op.SET_PROP, c.const((t.prop as Ident).name), if (strict()) 1 else 0, c.ic()) }
                    }
                }
                is ArrayPattern, is ObjectPattern -> { expr(e.value); c.emit(Op.DUP); assignPattern(t) }
                else -> { expr(e.value); c.emit(Op.THROW_REF, c.const("Invalid left-hand side in assignment")) }
            }
            return
        }
        // compound
        when (t) {
            is Ident -> {
                load(t)
                if (logical) {
                    val j = c.jump(if (e.op == "&&=") Op.JUMP_FALSE_KEEP else if (e.op == "||=") Op.JUMP_TRUE_KEEP else Op.JUMP_NOT_NULLISH_KEEP)
                    c.emit(Op.POP); expr(e.value); nameAnon(e.value, t.name); c.emit(Op.DUP); storeBinding(t.name, c.scope, false, t)
                    c.patch(j)
                } else { expr(e.value); c.emit(binOp(e.op)); c.emit(Op.DUP); storeBinding(t.name, c.scope, false, t) }
            }
            is Member -> {
                if (t.obj is SuperExpr) { compoundSuper(t) { expr(e.value); c.emit(binOp(if (logical) "+=" else e.op)) }; return }
                expr(t.obj)
                if (t.prop is PrivateName) {
                    load(Ident("#" + (t.prop as PrivateName).name))
                    c.emit(Op.DUP2); c.emit(Op.GET_PRIVATE)
                    if (logical) {
                        val j = c.jump(if (e.op == "&&=") Op.JUMP_FALSE_KEEP else if (e.op == "||=") Op.JUMP_TRUE_KEEP else Op.JUMP_NOT_NULLISH_KEEP)
                        c.emit(Op.POP); expr(e.value); c.emit(Op.SET_PRIVATE); val k = c.jump(Op.JUMP)
                        c.patch(j); c.emit(Op.ROT3); c.emit(Op.POP); c.emit(Op.POP)
                        c.patch(k)
                    } else { expr(e.value); c.emit(binOp(e.op)); c.emit(Op.SET_PRIVATE) }
                    return
                }
                if (t.computed) { expr(t.prop); c.emit(Op.TO_PROPKEY_ELEM); c.emit(Op.DUP2); c.emit(Op.GET_ELEM) } else { c.emit(Op.DUP); emitGet(c.const((t.prop as Ident).name)) }
                if (logical) {
                    val j = c.jump(if (e.op == "&&=") Op.JUMP_FALSE_KEEP else if (e.op == "||=") Op.JUMP_TRUE_KEEP else Op.JUMP_NOT_NULLISH_KEEP)
                    c.emit(Op.POP); expr(e.value)
                    if (t.computed) c.emit(Op.SET_ELEM, if (strict()) 1 else 0) else c.emit(Op.SET_PROP, c.const((t.prop as Ident).name), if (strict()) 1 else 0, c.ic())
                    val k = c.jump(Op.JUMP)
                    c.patch(j)
                    // stack: obj [key] value -> value
                    if (t.computed) { c.emit(Op.ROT3); c.emit(Op.POP); c.emit(Op.POP) } else { c.emit(Op.SWAP); c.emit(Op.POP) }
                    c.patch(k)
                } else {
                    expr(e.value); c.emit(binOp(e.op))
                    if (t.computed) c.emit(Op.SET_ELEM, if (strict()) 1 else 0) else c.emit(Op.SET_PROP, c.const((t.prop as Ident).name), if (strict()) 1 else 0, c.ic())
                }
            }
            else -> { expr(e.value); c.emit(Op.THROW_REF, c.const("Invalid left-hand side in assignment")) }
        }
    }

    /** Member access; if exits != null we are inside an optional chain. */
    private fun member(m: Member, exits: ArrayList<Int>?) {
        if (m.obj is SuperExpr) {
            loadHome(m.obj); loadSuperThis(m.obj)
            if (m.computed) { expr(m.prop); c.emit(Op.TO_PROPKEY); c.emit(Op.GET_SUPER_ELEM) } else c.emit(Op.GET_SUPER, c.const((m.prop as Ident).name))
            return
        }
        if (exits != null) chainExprInner(m.obj, exits) else expr(m.obj)
        if (m.optional && exits != null) exits.add(c.jump(Op.JUMP_NULLISH_UNDEF))
        memberTail(m)
    }
    /** A named property read; `.length` has its own op (arrays and strings answer without a lookup). */
    private fun emitGet(nameConst: Int) { if (c.consts[nameConst] == "length") c.emit(Op.GET_LENGTH, nameConst, c.ic()) else c.emit(Op.GET_PROP, nameConst, c.ic()) }
    private fun memberTail(m: Member) {
        when {
            m.prop is PrivateName -> { load(Ident("#" + (m.prop as PrivateName).name)); c.emit(Op.GET_PRIVATE) }
            m.computed -> { expr(m.prop); c.line(m); c.emit(Op.GET_ELEM) }
            else -> { c.line(m.prop); emitGet(c.const((m.prop as Ident).name)) }
        }
    }

    private fun chainExpr(e: Node, exits: ArrayList<Int>) = chainExprInner(e, exits)
    private fun chainExprInner(e: Node, exits: ArrayList<Int>) {
        when (e) {
            is Member -> member(e, exits)
            is Call -> call(e, exits)
            else -> expr(e)
        }
    }
    private fun chainObj(m: Member, exits: ArrayList<Int>) {
        chainExprInner(m.obj, exits)
        if (m.optional) exits.add(c.jump(Op.JUMP_NULLISH_UNDEF))
    }

    /** Pushes [fn, this] for a call. */
    private fun calleeAndThis(callee: Node, exits: ArrayList<Int>? = null) {
        when {
            callee is Member && callee.obj is SuperExpr -> {
                loadHome(callee.obj); loadSuperThis(callee.obj)
                if (callee.computed) { expr(callee.prop); c.emit(Op.TO_PROPKEY); c.emit(Op.GET_SUPER_ELEM) } else c.emit(Op.GET_SUPER, c.const((callee.prop as Ident).name))
                loadSuperThis(callee.obj)
            }
            callee is Member -> {
                if (exits != null) chainExprInner(callee.obj, exits) else expr(callee.obj)
                if (callee.optional && exits != null) exits.add(c.jump(Op.JUMP_NULLISH_UNDEF))
                if (!callee.computed && callee.prop !is PrivateName) { c.line(callee.prop); c.emit(Op.GET_METHOD, c.const((callee.prop as Ident).name), c.ic()) }
                else { c.emit(Op.DUP); memberTail(callee); c.emit(Op.SWAP) }
            }
            callee is Ident && resolution(callee).kind == 2 -> c.emit(Op.LOAD_NAME_CALLEE, c.const(callee.name))
            else -> {
                if (exits != null) chainExprInner(callee, exits) else expr(callee)
                c.emit(Op.PUSH_UNDEF)
            }
        }
    }

    private fun call(e: Call, exits: ArrayList<Int>?) {
        if (e.callee is SuperExpr) {
            if (e.args.any { it is Spread }) { argsArray(e.args); c.emit(Op.SUPER_CALL_ARRAY) }
            else { for (a in e.args) expr(a); c.emit(Op.SUPER_CALL, e.args.size) }
            // bind this
            val thisRes = an.superThis[e.callee]?.let { an.resolutions[it] }
            c.emit(Op.DUP)
            if (thisRes != null && thisRes.v != null && thisRes.kind == 0) {
                val v = thisRes.v
                if (v.captured) c.emit(Op.CHECK_THIS_INIT, 1, hops(v.scope), v.slot) else c.emit(Op.CHECK_THIS_INIT, 0, v.slot, 0)
                if (v.captured) c.emit(Op.STORE_SCOPE, hops(v.scope), v.slot) else c.emit(Op.STORE_REG, v.slot)
            } else c.emit(Op.BIND_THIS)
            c.emit(Op.INIT_FIELDS)
            return
        }
        // direct eval
        if (!e.optional && e.callee is Ident && (e.callee as Ident).name == "eval" && resolution(e.callee as Ident).let { it.kind != 0 || it.v == null }) {
            calleeAndThis(e.callee)
            for (a in e.args) expr(a)
            c.line(e.callee)
            c.emit(Op.CALL_EVAL, e.args.size, c.const(c.scope), if (strict()) 1 else 0)
            return
        }
        calleeAndThis(e.callee, exits)
        if (e.optional && exits != null) {
            // stack: fn this ; jump if fn nullish
            exits.add(c.jump(Op.JUMP_NULLISH_CALLEE))
        }
        val at = (e.callee as? Member)?.takeIf { !it.computed }?.prop ?: e.callee
        if (e.args.any { it is Spread }) { argsArray(e.args); c.line(at); c.emit(Op.CALL_ARRAY) }
        else { for (a in e.args) expr(a); c.line(at); c.emit(Op.CALL, e.args.size) }
        c.site(e.callee)
    }

    // ================================================================== classes
    private fun classDef(cls: ClassNode) {
        val cs = cls.scope!!
        val outerScope = c.scope
        // superclass evaluated in the class scope (TDZ for class name)
        enterScope(cs)
        if (cls.superClass != null) expr(cls.superClass) else c.emit(Op.PUSH_TDZ)  // TDZ marker = no heritage
        // private names
        for (m in cls.members) if (m.isPrivate) {
            val nm = "#" + (m.key as PrivateName).name
            val v = cs.vars[nm]!!
            if (v.slot >= 0) {
                // only create once per name (getter+setter pairs share)
                c.emit(Op.NEW_PRIVATE_NAME, c.const((m.key as PrivateName).name))
                if (v.captured) c.emit(Op.STORE_SCOPE, 0, v.slot) else c.emit(Op.STORE_REG, v.slot)
            }
        }
        // constructor
        val ctorMember = cls.members.firstOrNull { it.kind == "constructor" }
        val ctorFn: FuncNode = (ctorMember?.value as? FuncExpr)?.fn ?: syntheticCtor(cls)
        ctorFn.name = cls.name ?: cls.ctorName ?: ""
        val ctorCode = compileFunction(ctorFn)
        ctorCode.isClassConstructor = true
        ctorCode.derived = cls.superClass != null
        if (cls.srcStart >= 0) { ctorCode.srcStart = cls.srcStart; ctorCode.srcEnd = cls.srcEnd }   // a class's text is the whole class
        c.emit(Op.CLOSURE, c.const(ctorCode))
        c.emit(Op.CLASS_INIT, c.const(cls.name ?: cls.ctorName ?: ""))       // [heritage, ctor] -> [ctor, proto]
        // methods & accessors, field keys
        val statics = ArrayList<Pair<ClassMember, Int>>()   // static fields & blocks with key regs
        for (m in cls.members) {
            if (m.kind == "constructor") continue
            when (m.kind) {
                "method", "get", "set" -> {
                    // target: ctor (static) or proto
                    if (m.isStatic) c.emit(Op.OVER) else c.emit(Op.DUP)
                    if (m.isPrivate) {
                        load(Ident("#" + (m.key as PrivateName).name))
                        expr(m.value!!)
                        if (m.isStatic) c.emit(when (m.kind) { "get" -> Op.DEFINE_PRIVATE_GETTER; "set" -> Op.DEFINE_PRIVATE_SETTER; else -> Op.DEFINE_PRIVATE_METHOD })
                        else c.emit(Op.ADD_PRIVATE_METHOD, when (m.kind) { "get" -> 1; "set" -> 2; else -> 0 })
                        c.emit(Op.POP)
                        continue
                    }
                    if (m.computed) { expr(m.key); c.emit(Op.TO_PROPKEY) } else c.emit(Op.PUSH_CONST, c.const((m.key as StrLit).value))
                    expr(m.value!!)
                    c.emit(when (m.kind) { "get" -> Op.DEFINE_CLASS_GETTER; "set" -> Op.DEFINE_CLASS_SETTER; else -> Op.DEFINE_CLASS_METHOD })
                    c.emit(Op.POP)
                }
                "field" -> {
                    // evaluate key now
                    val keyReg = c.temp()
                    if (m.isPrivate) load(Ident("#" + (m.key as PrivateName).name))
                    else if (m.computed) { expr(m.key); c.emit(Op.TO_PROPKEY) } else c.emit(Op.PUSH_CONST, c.const((m.key as StrLit).value))
                    c.emit(Op.STORE_REG, keyReg)
                    if (m.isStatic) statics.add(m to keyReg)
                    else {
                        // ctor key init -> register field on the constructor
                        c.emit(Op.OVER); c.emit(Op.LOAD_REG, keyReg)
                        if (m.value != null) expr(m.value) else c.emit(Op.PUSH_UNDEF)
                        c.emit(Op.ADD_FIELD); c.emit(Op.POP)
                    }
                }
                "static-block" -> statics.add(m to -1)
            }
        }
        c.emit(Op.POP)  // drop proto; ctor remains
        // inner class name binding
        cls.name?.let { nm -> cs.vars[nm]?.let { v -> c.emit(Op.DUP); if (v.captured) c.emit(Op.STORE_SCOPE, 0, v.slot) else c.emit(Op.STORE_REG, v.slot) } }
        // static fields and blocks in order
        for ((m, keyReg) in statics) {
            c.emit(Op.DUP)
            if (m.kind == "static-block") { expr(m.value!!); c.emit(Op.CALL_STATIC_INIT, 0); c.emit(Op.POP); continue }
            c.emit(Op.LOAD_REG, keyReg)
            if (m.value != null) expr(m.value) else c.emit(Op.PUSH_UNDEF)
            c.emit(Op.CALL_STATIC_INIT, if (m.isPrivate) 2 else 1)
            c.emit(Op.POP)
        }
        exitScope(cs)
        c.scope = outerScope
    }

    private fun syntheticCtor(cls: ClassNode): FuncNode {
        val derived = cls.superClass != null
        val body: List<Node> = if (derived) listOf(ExprStmt(Call(SuperExpr(), listOf(Spread(Ident("args"))), false))) else emptyList()
        val params: List<Node> = if (derived) listOf(Spread(Ident("args"))) else emptyList()
        val fn = FuncNode(cls.name, params, body, null, false, false, false, true, if (derived) "derivedConstructor" else "constructor")
        fn.source = "class ${cls.name ?: ""} { }"
        // analyze synthetic function in class scope
        val sub = Program(listOf(FuncDecl(fn)), false, true, "")
        SyntheticAnalyzer.analyze(fn, cls.scope!!, an)
        return fn
    }
}

/** Analyzes compiler-synthesized functions (default constructors). */
object SyntheticAnalyzer {
    fun analyze(fn: FuncNode, outer: ScopeInfo, an: Analyzer) {
        an.analyzeFunction(fn, outer)
    }
}
