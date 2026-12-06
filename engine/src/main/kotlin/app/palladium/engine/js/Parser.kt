package app.palladium.engine.js

/** Recursive-descent ECMAScript parser (ES2023 syntax, sloppy and strict, scripts and modules). */
/** What code run by a direct `eval` may use because of the function around the call (`super`, `new.target`, private names, a class field's ban on `arguments`). */
class EvalCtx(val superProp: Boolean, val superCall: Boolean, val newTarget: Boolean, val inField: Boolean, val privateNames: Set<String>)

class Parser(private val src: String, private val isModule: Boolean = false, strictCode: Boolean = false, private val ctx: EvalCtx? = null) {
    private val lx = Lexer(src)
    private var cur: Token = lx.next(true)
    private var prev: Token? = null
    private var peeked: Token? = null

    // context
    private var strict = isModule || strictCode
    private var inFunction = false
    private var inGenerator = false
    private var inAsync = isModule
    /** Not inside any function, static block or class field: an `await` here is a module's top-level await. */
    private var atTop = true
    /** A module used top-level `await` (or `for await`): a loader that can't wait for modules must not run it. */
    var topLevelAwait = false; private set
    private var inClassField = ctx?.inField ?: false
    private var inStaticBlock = false
    private var superPropOk = ctx?.superProp ?: false
    private var superCallOk = ctx?.superCall ?: false
    private var newTargetOk = ctx?.newTarget ?: false
    private class PrivScope { val declared = HashMap<String, String>(); val refs = ArrayList<Pair<String, Token>>() }
    private val privStack = ArrayList<PrivScope>()

    private fun privateRef(name: String, t: Token) {
        if (privStack.isNotEmpty()) privStack.last().refs.add(name to t)
        else if (ctx == null || "#$name" !in ctx.privateNames) error("Private field '#$name' must be declared in an enclosing class", t)
    }

    /** Early errors for an identifier used as a reference or binding: reserved words (also written with escapes), `yield` and `await` where they are keywords. */
    private fun checkIdent(t: Token) {
        if (t.type != T.IDENT) return
        val n = t.value
        if (t.escaped && n in ESC_RESERVED) error("Keyword must not contain escaped characters", t)
        if (n == "yield") { if (strict) error("Unexpected strict mode reserved word", t); if (inGenerator) error("Unexpected identifier 'yield'", t) }
        else if (n == "await") { if (inAsync || inStaticBlock || isModule) error("Unexpected reserved word", t) }
        else if (strict && n in STRICT_RESERVED) error("Unexpected strict mode reserved word", t)
    }
    private var loopDepth = 0
    private var switchDepth = 0
    private val loopLabels = HashSet<String>()

    private fun varNamesOf(n: Node?, out: MutableList<String>, forOf: MutableList<String>? = null) {
        when (n) {
            is VarDecl -> if (n.kind == "var") n.decls.forEach { boundNames(it.target, out) }
            is If -> { varNamesOf(n.cons, out, forOf); varNamesOf(n.alt, out, forOf) }
            is For -> { varNamesOf(n.init, out, forOf); varNamesOf(n.body, out, forOf) }
            is ForIn -> { varNamesOf(n.left, out, forOf); varNamesOf(n.body, out, forOf) }
            is ForOf -> { val before = out.size; varNamesOf(n.left, out, forOf); if (forOf != null && n.left is VarDecl) forOf.addAll(out.subList(before, out.size)); varNamesOf(n.body, out, forOf) }
            is While -> varNamesOf(n.body, out, forOf)
            is DoWhile -> varNamesOf(n.body, out, forOf)
            is Labeled -> varNamesOf(n.body, out, forOf)
            is With -> varNamesOf(n.body, out, forOf)
            is Try -> { varNamesOf(n.block, out, forOf); varNamesOf(n.handler, out, forOf); varNamesOf(n.finalizer, out, forOf) }
            is Switch -> n.cases.forEach { c -> c.body.forEach { varNamesOf(it, out, forOf) } }
            is Block -> n.body.forEach { varNamesOf(it, out, forOf) }
            else -> {}
        }
    }
    /** let/const/class names declared directly in a statement list. */
    private fun lexicalNamesOf(body: List<Node>): List<String> {
        val out = ArrayList<String>()
        for (st in body) { var n = st; while (n is Labeled) n = n.body; if (n is VarDecl && n.kind != "var") n.decls.forEach { boundNames(it.target, out) } else if (n is ClassDecl) n.cls.name?.let { out.add(it) } }
        return out
    }
    /** Redeclaration early errors of one statement list: duplicate lexical names, a lexical name that is also a var name. [funcTop]: a function or script body, where function declarations count as vars. */
    private fun checkStatementList(body: List<Node>, funcTop: Boolean, at: Node? = null) {
        var lex: HashMap<String, Boolean>? = null   // name -> plain function declaration; made when the list declares anything lexical
        fun dup(name: String, n: Node): Nothing = throw SyntaxErrorEx("Identifier '$name' has already been declared", n.line, n.col)
        var topFuncs: ArrayList<String>? = null
        for (st in body) {
            var n = st; while (n is Labeled) n = n.body
            when (n) {
                is VarDecl -> if (n.kind != "var") {
                    val names = ArrayList<String>(); n.decls.forEach { boundNames(it.target, names) }
                    val m = lex ?: HashMap<String, Boolean>().also { lex = it }
                    for (nm in names) { if (nm == "let") throw SyntaxErrorEx("let is disallowed as a lexically bound name", n.line, n.col); if (m.containsKey(nm)) dup(nm, n); m[nm] = false }
                }
                is ClassDecl -> { val nm = n.cls.name; if (nm != null) { val m = lex ?: HashMap<String, Boolean>().also { lex = it }; if (m.containsKey(nm)) dup(nm, n); m[nm] = false } }
                is FuncDecl -> { val nm = n.fn.name; if (nm != null) { if (funcTop) (topFuncs ?: ArrayList<String>().also { topFuncs = it }).add(nm) else {
                    val m = lex ?: HashMap<String, Boolean>().also { lex = it }
                    val plain = !n.fn.isAsync && !n.fn.isGenerator
                    if (m.containsKey(nm) && !(m[nm] == true && plain && !strict)) dup(nm, n)
                    m[nm] = plain } } }
                else -> {}
            }
        }
        val m = lex ?: return
        // a lexical name that is also a var name (a `var` anywhere below, a function at the top of a function body)
        val vars = ArrayList<String>(); topFuncs?.let { vars.addAll(it) }
        for (st in body) { var n = st; while (n is Labeled) n = n.body; if (n !is FuncDecl && !(n is VarDecl && n.kind != "var") && n !is ClassDecl) varNamesOf(n, vars) }
        for (v in vars) if (m.containsKey(v)) dup(v, body.first())
    }
    private fun boundNames(n: Node?, out: MutableList<String>) {
        when (n) {
            is Ident -> out.add(n.name)
            is AssignPattern -> boundNames(n.target, out)
            is Spread -> boundNames(n.arg, out)
            is ArrayPattern -> { n.elements.forEach { boundNames(it, out) }; boundNames(n.rest, out) }
            is ObjectPattern -> { n.props.forEach { boundNames(it.value, out) }; boundNames(n.rest, out) }
            else -> {}
        }
    }
    /** Early errors of a parameter list once its body is known: duplicates, strict-only names, "use strict" with a non-simple list. */
    private fun checkParams(params: List<Node>, bodyStrict: Boolean, isStrict: Boolean, noDuplicates: Boolean, at: Token) {
        val simple = params.all { it is Ident }
        if (bodyStrict && !simple) error("Illegal 'use strict' directive in function with non-simple parameter list", at)
        val names = ArrayList<String>(); for (p in params) boundNames(p, names)
        if (isStrict || !simple || noDuplicates) { val seen = HashSet<String>(); for (n in names) if (!seen.add(n)) error("Duplicate parameter name not allowed in this context", at) }
        if (isStrict) for (n in names) if (n == "eval" || n == "arguments" || n in STRICT_RESERVED) error("Unexpected eval or arguments in strict mode", at)
    }
    private val labels = ArrayList<String>()
    private var funcStack = ArrayList<FuncNode?>()

    private fun error(msg: String, t: Token = cur): Nothing = throw SyntaxErrorEx(msg, t.line, t.col)
    /** The SyntaxError V8 throws at a token the grammar doesn't allow there. */
    private fun unexpected(t: Token = cur): Nothing = error(when (t.type) {
        T.EOF -> "Unexpected end of input"
        T.IDENT -> if (strict && t.value in STRICT_RESERVED) "Unexpected strict mode reserved word" else "Unexpected identifier '${t.value}'"
        T.NUM, T.BIGINT -> "Unexpected number"
        T.STRING -> "Unexpected string"
        T.TEMPLATE -> "Unexpected template string"
        T.REGEX -> "Unexpected regular expression"
        T.PUNCT -> if (t.value == "@" || t.value == "\\" || t.value == "`") "Invalid or unexpected token" else "Unexpected token '${t.value}'"
        else -> "Unexpected token '${t.value}'"
    }, t)

    private fun advance(): Token {
        prev = cur
        cur = peeked ?: lx.next(false)
        peeked = null
        return prev!!
    }
    private fun peek(): Token { if (peeked == null) { val save = lx.pos; val sl = lx.line; peeked = lx.next(false) }; return peeked!! }
    private fun rescanRegex() {
        // current token is '/' or '/=' : re-lex from its start as a regex
        peeked = null
        lx.pos = cur.start; lx.line = cur.line
        cur = lx.next(true)
    }
    private fun isP(v: String) = cur.type == T.PUNCT && cur.value == v
    private fun isK(v: String) = cur.type == T.KEYWORD && cur.value == v
    private fun isId(v: String) = cur.type == T.IDENT && cur.value == v && !cur.escaped
    private fun eat(v: String): Boolean { if ((cur.type == T.PUNCT || cur.type == T.KEYWORD) && cur.value == v) { advance(); return true }; return false }
    private fun expect(v: String): Token { if ((cur.type == T.PUNCT || cur.type == T.KEYWORD) && cur.value == v) return advance(); unexpected() }
    private fun expectId(v: String) { if (isId(v)) advance() else error("Expected '$v'") }
    private fun semi() {
        if (eat(";")) return
        if (isP("}") || cur.type == T.EOF || cur.nlBefore) return
        if (!inAsync && prev?.type == T.IDENT && prev?.value == "await") error("await is only valid in async functions and the top level bodies of modules")
        unexpected()
    }
    private fun <N : Node> at(n: N, t: Token): N { n.line = t.line; n.col = t.col; n.start = t.start; n.end = prev?.end ?: t.end; return n }

    // ------------------------------------------------------------------ program
    fun parseProgram(): Program {
        val t = cur
        val body = ArrayList<Node>()
        var directives = true
        while (cur.type != T.EOF) {
            if (directives && cur.type == T.STRING) {
                val raw = src.substring(cur.start + 1, cur.end - 1)
                if (raw == "use strict") strict = true
                else if (peekIsDirectiveEnd()) {} else directives = false
            } else directives = false
            body.add(if (isModule) moduleItem() else statementListItem())
        }
        checkStatementList(body, !isModule)
        return at(Program(body, isModule, strict, src), t).also { if (isModule) { it.topLevelAwait = topLevelAwait } }
    }
    private fun peekIsDirectiveEnd() = true

    private fun moduleItem(): Node {
        if (isK("import") && !(peek().type == T.PUNCT && (peek().value == "(" || peek().value == "."))) return importDecl()
        if (isK("export")) return exportDecl()
        return statementListItem()
    }

    /** A name in an import/export list: an identifier, a keyword (`default`, `as` ...) or a string literal (well-formed Unicode). */
    private fun moduleSpecifierName(): String {
        if (cur.type == T.STRING) {
            val s = advance().cooked!!
            for (i in s.indices) { val c = s[i]; if (Character.isHighSurrogate(c)) { if (i + 1 >= s.length || !Character.isLowSurrogate(s[i + 1])) error("Invalid module export name: contains unpaired surrogate", prev!!) } else if (Character.isLowSurrogate(c) && (i == 0 || !Character.isHighSurrogate(s[i - 1]))) error("Invalid module export name: contains unpaired surrogate", prev!!) }
            return s
        }
        if (cur.type == T.IDENT || cur.type == T.KEYWORD) return advance().value
        unexpected()
    }

    /** A binding introduced by an import: an identifier that isn't reserved. */
    private fun importBinding(): String {
        if (cur.type == T.KEYWORD && cur.value != "yield" && cur.value != "await") error("Unexpected reserved word '${cur.value}'")
        if (cur.type == T.IDENT && (cur.value == "eval" || cur.value == "arguments")) error("Unexpected eval or arguments in strict mode")
        if (cur.type == T.IDENT && cur.value == "await") error("Unexpected reserved word 'await'")
        return identName()
    }

    private fun importDecl(): Node {
        val t = expect("import")
        val specs = ArrayList<ImportSpec>()
        if (cur.type == T.STRING) { val s = advance().cooked!!; val ty = importAttributes(); semi(); return at(ImportDecl(s, specs, ty), t) }
        if (cur.type == T.IDENT) { val n = importBinding(); specs.add(ImportSpec("default", n)); if (!eat(",")) { expectId("from"); val s = expectString(); val ty = importAttributes(); semi(); return at(ImportDecl(s, specs, ty), t) } }
        if (eat("*")) { expectId("as"); specs.add(ImportSpec("*", importBinding())) }
        else if (eat("{")) {
            while (!isP("}")) {
                val plain = cur.type == T.IDENT
                val imported = moduleSpecifierName()
                val local = if (isId("as")) { advance(); importBinding() } else { if (!plain) error("Unexpected token '${imported}'", prev!!); if (imported == "eval" || imported == "arguments") error("Unexpected eval or arguments in strict mode", prev!!); imported }
                specs.add(ImportSpec(imported, local))
                if (!eat(",")) break
            }
            expect("}")
        } else unexpected()
        expectId("from")
        val s = expectString(); val ty = importAttributes(); semi()
        return at(ImportDecl(s, specs, ty), t)
    }
    /** `with { type: 'json' }` (or the older `assert`): returns the `type` attribute (the only one with a meaning), null if none. Other attributes are ignored. */
    private fun importAttributes(): String? {
        if (!((isK("with") || isId("assert")) && !cur.nlBefore)) return null
        advance(); expect("{")
        var type: String? = null
        val seen = HashSet<String>()
        while (!isP("}")) {
            val key = if (cur.type == T.STRING) advance().cooked!! else if (cur.type == T.IDENT || cur.type == T.KEYWORD) advance().value else unexpected()
            if (!seen.add(key)) error("Import attribute has duplicate key '$key'", prev!!)
            expect(":")
            val v = expectString()
            if (key == "type") type = v
            if (!eat(",")) break
        }
        expect("}")
        return type
    }
    private fun expectString(): String { if (cur.type != T.STRING) unexpected(); return advance().cooked!! }

    private fun exportDecl(): Node {
        val t = expect("export")
        if (eat("*")) {
            val exported = if (isId("as")) { advance(); moduleSpecifierName() } else null
            expectId("from"); val s = expectString(); importAttributes().let { ty -> semi(); return at(ExportAll(s, exported, ty), t) }
        }
        if (eat("default")) {
            if (isK("function") || (isId("async") && peek().type == T.KEYWORD && peek().value == "function" && !peek().nlBefore)) {
                val f = functionDecl(allowAnonymous = true)
                return at(ExportDefault(f), t)
            }
            if (isK("class")) { val c = classDecl(allowAnonymous = true); return at(ExportDefault(c), t) }
            val e = assignment(); semi()
            return at(ExportDefault(e), t)
        }
        if (eat("{")) {
            val specs = ArrayList<ExportSpec>()
            var badLocal: Token? = null
            while (!isP("}")) {
                if (cur.type != T.IDENT && badLocal == null) badLocal = cur
                val local = moduleSpecifierName()
                val exported = if (isId("as")) { advance(); moduleSpecifierName() } else local
                specs.add(ExportSpec(local, exported))
                if (!eat(",")) break
            }
            expect("}")
            var type: String? = null
            val source = if (isId("from")) { advance(); expectString().also { type = importAttributes() } } else null
            if (source == null && badLocal != null) error("Unexpected token '${badLocal.value}'", badLocal)   // `export { default }` and `export { "a" }` need `from`
            semi()
            return at(ExportNamed(null, specs, source, type), t)
        }
        if (!(isK("var") || isK("const") || isK("function") || isK("class") || isId("let") || (isId("async") && peek().type == T.KEYWORD && peek().value == "function" && !peek().nlBefore))) unexpected()
        val decl = statementListItem()
        return at(ExportNamed(decl, emptyList(), null, null), t)
    }

    // ------------------------------------------------------------------ statements
    private fun isLetDecl(): Boolean {
        if (!isId("let")) return false
        val p = peek()
        return p.type == T.IDENT || (p.type == T.PUNCT && (p.value == "[" || p.value == "{")) || (p.type == T.KEYWORD && p.value in SET_PARSER_1) || (p.type == T.IDENT)
    }

    private fun statementListItem(): Node = when {
        isK("function") -> functionDecl()
        isId("async") && peek().type == T.KEYWORD && peek().value == "function" && !peek().nlBefore -> functionDecl()
        isK("class") -> classDecl()
        isK("const") -> { val d = varDecl("const", true); semi(); d }
        isLetDecl() -> { val d = varDecl("let", true); semi(); d }
        else -> statement(true)
    }

    private fun statement(listItem: Boolean = false): Node {
        val t = cur
        when (cur.type) {
            T.PUNCT -> when (cur.value) {
                "{" -> return block()
                ";" -> { advance(); return at(Empty(), t) }
            }
            T.KEYWORD -> when (cur.value) {
                "var" -> { val d = varDecl("var", true); semi(); return d }
                "if" -> { advance(); expect("("); val test = expression(); expect(")"); val cons = subStatement(); val alt = if (eat("else")) subStatement() else null; return at(If(test, cons, alt), t) }
                "for" -> return forStatement()
                "while" -> { advance(); expect("("); val test = expression(); expect(")"); val body = loopBody(); return at(While(test, body), t) }
                "do" -> { advance(); val body = loopBody(); expect("while"); expect("("); val test = expression(); expect(")"); eat(";"); return at(DoWhile(body, test), t) }
                "return" -> { if (!inFunction) error("Illegal return statement"); advance(); val arg = if (isP(";") || isP("}") || cur.type == T.EOF || cur.nlBefore) null else expression(); semi(); return at(Return(arg), t) }
                "break", "continue" -> {
                    val isBreak = cur.value == "break"; advance()
                    val label = if (cur.type == T.IDENT && !cur.nlBefore) advance().value else null
                    if (label != null) { if (label !in labels) error("Undefined label '$label'", prev!!); if (!isBreak && label !in loopLabels) error("Illegal continue statement: '$label' does not denote an iteration statement", prev!!) }
                    else if (isBreak && loopDepth == 0 && switchDepth == 0) error("Illegal break statement", t)
                    else if (!isBreak && loopDepth == 0) error("Illegal continue statement: no surrounding iteration statement", t)
                    semi()
                    return at(if (isBreak) Break(label) else Continue(label), t)
                }
                "throw" -> { advance(); if (cur.nlBefore) error("Illegal newline after throw"); val arg = expression(); semi(); return at(Throw(arg), t) }
                "try" -> return tryStatement()
                "switch" -> return switchStatement()
                "debugger" -> { advance(); semi(); return at(Debugger(), t) }
                "with" -> { if (strict) error("Strict mode code may not include a with statement"); advance(); expect("("); val o = expression(); expect(")"); val b = statement(); return at(With(o, b), t) }
                "function" -> error(if (strict) "In strict mode code, functions can only be declared at top level or inside a block." else "In non-strict mode code, functions can only be declared at top level, inside a block, or as the body of an if statement.")
                "import" -> if (!(peek().type == T.PUNCT && (peek().value == "(" || peek().value == "."))) error("Cannot use import statement outside a module")
                "class" -> unexpected()
                "const" -> unexpected()
            }
            T.IDENT -> {
                if (peek().type == T.PUNCT && peek().value == ":" && !(cur.value == "yield" && inGenerator) && !(cur.value == "await" && inAsync)) {
                    val labTok = cur
                    checkIdent(cur)
                    val label = advance().value; advance()
                    if (label in labels) error("Label '$label' has already been declared", labTok)
                    labels.add(label)
                    val loopy = isK("for") || isK("while") || isK("do") || (cur.type == T.IDENT && peek().type == T.PUNCT && peek().value == ":")
                    val addedLoop = loopy && loopLabels.add(label)
                    val body = if (isK("function")) { if (!listItem) error("Labelled function declarations are not allowed here"); if (strict) error("In strict mode code, functions can only be declared at top level or inside a block."); if (peek().type == T.PUNCT && peek().value == "*") error("Generators can only be declared at the top level or inside a block."); functionDecl() } else statement(listItem)
                    labels.removeAt(labels.size - 1); if (addedLoop) loopLabels.remove(label)
                    return at(Labeled(label, body), t)
                }
                if (isLetDecl() && (peek().value == "[" || !peek().nlBefore)) error("Lexical declaration cannot appear in a single-statement context")
                if (isId("async") && peek().type == T.KEYWORD && peek().value == "function" && !peek().nlBefore) error("Async functions can only be declared at the top level or inside a block.")
            }
            else -> {}
        }
        val e = expression()
        semi()
        return at(ExprStmt(e), t)
    }
    private fun subStatement(): Node = if (isK("function") && !strict) { if (peek().type == T.PUNCT && peek().value == "*") error("Generators can only be declared at the top level or inside a block."); functionDecl() } else statement()
    private fun loopBody(): Node { loopDepth++; try { return statement() } finally { loopDepth-- } }

    private fun block(): Block {
        val t = expect("{")
        val body = ArrayList<Node>()
        while (!isP("}")) { if (cur.type == T.EOF) error("Unexpected end of input"); body.add(statementListItem()) }
        advance()
        checkStatementList(body, false)
        return at(Block(body), t)
    }

    private fun varDecl(kind: String, allowIn: Boolean): VarDecl {
        val t = advance()
        val decls = ArrayList<Declarator>()
        do {
            val dt = cur
            val target = bindingTarget()
            val init = if (eat("=")) assignment(allowIn) else null
            if (init == null && allowIn) {
                if (kind == "const") error("Missing initializer in const declaration")
                if (target is ArrayPattern || target is ObjectPattern) error("Missing initializer in destructuring declaration")
            }
            decls.add(at(Declarator(target, init), dt))
        } while (eat(","))
        return at(VarDecl(kind, decls), t)
    }

    private fun identName(): String {
        if (cur.type == T.IDENT) return advance().value
        if (cur.type == T.KEYWORD && (cur.value == "yield" || cur.value == "await")) return advance().value
        unexpected()
    }

    private fun bindingIdent(): Ident {
        val t = cur
        if (cur.type == T.IDENT) {
            if (strict && (cur.value == "eval" || cur.value == "arguments")) error("Unexpected eval or arguments in strict mode")
            checkIdent(cur)
            val n = advance().value; return at(Ident(n), t)
        }
        if (cur.type == T.KEYWORD && cur.value in SET_PARSER_1 ) return at(Ident(advance().value), t)
        unexpected()
    }

    private fun bindingTarget(): Node {
        val t = cur
        if (isP("[")) {
            advance()
            val els = ArrayList<Node?>(); var rest: Node? = null
            while (!isP("]")) {
                if (isP(",")) { advance(); els.add(null); continue }
                if (eat("...")) { rest = bindingTarget(); if (isP(",")) error("Rest element must be last element"); break }
                els.add(bindingElement())
                if (!isP("]")) expect(",")
            }
            expect("]")
            return at(ArrayPattern(els, rest), t)
        }
        if (isP("{")) {
            advance()
            val props = ArrayList<PatProp>(); var rest: Node? = null
            while (!isP("}")) {
                val pt = cur
                if (eat("...")) { rest = bindingIdent(); eat(","); break }
                val (key, computed) = propertyKey()
                val value: Node = if (eat(":")) bindingElement() else {
                    val id = at(Ident((key as? StrLit)?.value ?: (key as Ident).name), pt)
                    if (eat("=")) at(AssignPattern(id, assignment()), pt) else id
                }
                props.add(at(PatProp(key, computed, value), pt))
                if (!isP("}")) expect(",")
            }
            expect("}")
            return at(ObjectPattern(props, rest), t)
        }
        return bindingIdent()
    }
    private fun bindingElement(): Node { val t = cur; val target = bindingTarget(); return if (eat("=")) at(AssignPattern(target, assignment()), t) else target }

    /** Returns key node (Ident for identifiers -> converted to StrLit for non-computed) and computed flag. */
    private fun propertyKey(allowPrivate: Boolean = false): Pair<Node, Boolean> {
        val t = cur
        return when (cur.type) {
            T.STRING -> at(StrLit(advance().cooked!!), t) to false
            T.NUM -> at(StrLit(numberKey(advance().num)), t) to false
            T.BIGINT -> at(StrLit(advance().value), t) to false
            T.IDENT, T.KEYWORD -> at(StrLit(advance().value), t) to false
            T.PRIVATE -> if (allowPrivate) at(PrivateName(advance().value), t) to false else error("Unexpected private name")
            T.PUNCT -> if (isP("[")) { advance(); val e = allowIn { assignment() }; expect("]"); e to true } else unexpected()
            else -> error("Unexpected token")
        }
    }
    private fun numberKey(d: Double): String = JSNumber.toString(d)

    private fun checkForHead(kind: String, decls: List<Declarator>, body: Node, t: Token) {
        if (kind == "var") return
        val names = ArrayList<String>(); decls.forEach { boundNames(it.target, names) }
        val seen = HashSet<String>()
        for (n in names) { if (n == "let") error("let is disallowed as a lexically bound name", t); if (!seen.add(n)) error("Identifier '$n' has already been declared", t) }
        val vs = ArrayList<String>(); varNamesOf(body, vs)
        for (v in vs) if (v in seen) error("Identifier '$v' has already been declared", t)
    }

    private fun forStatement(): Node {
        val t = advance()
        val isAwait = if (isId("await") || isK("await")) { advance(); if (atTop) topLevelAwait = true; true } else false
        expect("(")
        var init: Node? = null; var initKind = "var"; var initDecls: List<Declarator> = emptyList(); var initTok = cur
        if (isP(";")) {}
        else if (isK("var") || isK("const") || isLetDecl()) {
            val kind = cur.value
            val dt = cur
            advance()
            val target = bindingTarget()
            if (isK("in") || isId("of")) {
                val of = isId("of"); advance()
                val right = if (of) assignment() else expression()
                expect(")")
                val decl = at(VarDecl(kind, listOf(at(Declarator(target, null), dt))), dt)
                val body = loopBody()
                checkForHead(kind, decl.decls, body, dt)
                return at(if (of) ForOf(decl, right, body, isAwait) else ForIn(decl, right, body), t)
            }
            val decls = ArrayList<Declarator>()
            val firstInit = if (eat("=")) assignment(false) else null
            decls.add(at(Declarator(target, firstInit), dt))
            // legacy `for (var x = 1 in obj)`
            if (isK("in") && kind == "var" && firstInit != null && !strict) { advance(); val right = expression(); expect(")"); val body = loopBody(); return at(ForIn(at(VarDecl(kind, decls), dt), right, body), t) }
            while (eat(",")) { val d2 = cur; val tg = bindingTarget(); val ini = if (eat("=")) assignment(false) else null; decls.add(at(Declarator(tg, ini), d2)) }
            init = at(VarDecl(kind, decls), dt)
            initKind = kind; initDecls = decls; initTok = dt
        } else {
            val startTok = cur
            val e = expressionNoIn()
            if (isK("in") || (isId("of") && !(startTok.type == T.IDENT && startTok.value == "async" && e is Ident))) {
                val of = isId("of"); advance()
                if (!(e is Ident || e is Member || e is ArrayLit || e is ObjectLit)) error("Invalid left-hand side in for-loop", startTok)
                val left = toPattern(e, assign = true)
                val right = if (of) assignment() else expression()
                expect(")")
                val body = loopBody()
                return at(if (of) ForOf(left, right, body, isAwait) else ForIn(left, right, body), t)
            }
            init = e
        }
        expect(";")
        val test = if (isP(";")) null else expression()
        expect(";")
        val update = if (isP(")")) null else expression()
        expect(")")
        val body = loopBody()
        checkForHead(initKind, initDecls, body, initTok)
        return at(For(init, test, update, body), t)
    }

    private fun tryStatement(): Node {
        val t = advance()
        val blk = block()
        var param: Node? = null; var handler: Block? = null; var fin: Block? = null
        if (eat("catch")) {
            if (eat("(")) { param = bindingTarget(); expect(")") }
            handler = block()
            if (param != null) {
                val ps = ArrayList<String>(); boundNames(param, ps)
                for (l in lexicalNamesOf(handler.body)) if (l in ps) throw SyntaxErrorEx("Identifier '$l' has already been declared", handler.line, handler.col)
                val vs = ArrayList<String>(); val fo = ArrayList<String>(); handler.body.forEach { varNamesOf(it, vs, fo) }
                if (param !is Ident) { for (v in vs) if (v in ps) throw SyntaxErrorEx("Identifier '$v' has already been declared", handler.line, handler.col) }
            }
        }
        if (eat("finally")) fin = block()
        if (handler == null && fin == null) error("Missing catch or finally after try")
        return at(Try(blk, param, handler, fin), t)
    }

    private fun switchStatement(): Node {
        val t = advance()
        expect("("); val d = expression(); expect(")"); expect("{")
        val cases = ArrayList<SwitchCase>()
        switchDepth++
        try { while (!isP("}")) {
            val ct = cur
            val test = if (eat("default")) null else { expect("case"); expression() }
            expect(":")
            val body = ArrayList<Node>()
            while (!isP("}") && !isK("case") && !isK("default")) body.add(statementListItem())
            cases.add(at(SwitchCase(test, body), ct))
        } } finally { switchDepth-- }
        advance()
        checkStatementList(cases.flatMap { it.body }, false)
        return at(Switch(d, cases), t)
    }

    // ------------------------------------------------------------------ functions & classes
    private fun functionDecl(allowAnonymous: Boolean = false): Node {
        val t = cur
        val isAsync = if (isId("async")) { advance(); true } else false
        expect("function")
        val gen = eat("*")
        if (strict && cur.type == T.IDENT && (cur.value == "eval" || cur.value == "arguments")) error("Unexpected eval or arguments in strict mode")
        val name = if (cur.type == T.IDENT || (cur.type == T.KEYWORD && cur.value in SET_PARSER_1)) advance().value else if (allowAnonymous) null else error("Function name expected")
        val fn = functionRest(t, name, isAsync, gen, false, "normal")
        return at(FuncDecl(fn), t)
    }

    private fun functionRest(t: Token, name: String?, isAsync: Boolean, isGen: Boolean, isArrow: Boolean, kind: String): FuncNode {
        val savedGen = inGenerator; val savedAsync = inAsync; val savedFn = inFunction; val savedStrict = strict; val savedLabels = ArrayList(labels); val savedField = inClassField
        inGenerator = isGen; inAsync = isAsync; inFunction = true; labels.clear(); inClassField = false; val savedTop = atTop; atTop = false
        val savedStatic = inStaticBlock; inStaticBlock = false
        val savedSP = superPropOk; val savedSC = superCallOk; val savedNT = newTargetOk
        superPropOk = kind != "normal" && kind != "classField"; superCallOk = kind == "derivedConstructor"; newTargetOk = true
        val savedLoop = loopDepth; val savedSw = switchDepth; val savedLL = HashSet(loopLabels); loopDepth = 0; switchDepth = 0; loopLabels.clear()
        expect("(")
        val params = formalParams()
        val (body, st) = functionBody()
        checkParams(params, st, st || strict, kind != "normal", t)
        run { val ps = ArrayList<String>(); for (pp in params) boundNames(pp, ps); if (ps.isNotEmpty()) for (l in lexicalNamesOf(body)) if (l in ps) throw SyntaxErrorEx("Identifier '$l' has already been declared", t.line, t.col) }
        if ((st || strict) && kind == "normal" && (name == "eval" || name == "arguments")) error("Unexpected eval or arguments in strict mode", t)
        inStaticBlock = savedStatic; superPropOk = savedSP; superCallOk = savedSC; newTargetOk = savedNT
        loopDepth = savedLoop; switchDepth = savedSw; loopLabels.clear(); loopLabels.addAll(savedLL)
        val fn = FuncNode(name, params, body, null, isArrow, isAsync, isGen, st || strict, kind)
        fn.srcStart = t.start; fn.srcEnd = prev!!.end
        inGenerator = savedGen; inAsync = savedAsync; inFunction = savedFn; strict = savedStrict; labels.clear(); labels.addAll(savedLabels); inClassField = savedField; atTop = savedTop
        return at(fn, t)
    }

    private fun formalParams(): List<Node> {
        val ps = ArrayList<Node>()
        while (!isP(")")) {
            if (eat("...")) { val pt = prev!!; ps.add(at(Spread(bindingTarget()), pt)); if (!isP(")")) error("Rest parameter must be last formal parameter"); break }
            ps.add(bindingElement())
            if (!isP(")")) expect(",")
        }
        expect(")")
        return ps
    }

    /** Parses `{ body }`; returns statements and whether it has a "use strict" directive. */
    private fun functionBody(): Pair<List<Node>, Boolean> = allowIn { functionBodyInner() }
    private fun functionBodyInner(): Pair<List<Node>, Boolean> {
        expect("{")
        val body = ArrayList<Node>()
        var directives = true; var st = false
        while (!isP("}")) {
            if (cur.type == T.EOF) error("Unexpected end of input")
            if (directives && cur.type == T.STRING) {
                val raw = src.substring(cur.start + 1, cur.end - 1)
                if (raw == "use strict") { st = true; strict = true }
            } else directives = false
            body.add(statementListItem())
        }
        advance()
        checkStatementList(body, true)
        return body to st
    }

    private fun classDecl(allowAnonymous: Boolean = false): Node {
        val t = cur
        val c = classNode(allowAnonymous || false, true)
        return at(ClassDecl(c), t)
    }

    private fun classNode(allowAnonymous: Boolean, isDecl: Boolean): ClassNode {
        val t = expect("class")
        val savedStrict = strict
        strict = true
        if (cur.type == T.IDENT && !isId("extends")) checkIdent(cur)
        val name = if (cur.type == T.IDENT && !isId("extends") || (cur.type == T.KEYWORD && cur.value in SET_PARSER_1)) advance().value else if (isDecl && !allowAnonymous) error("Class name expected") else null
        val sup = if (eat("extends")) lhsExpression() else null
        expect("{")
        val members = ArrayList<ClassMember>()
        val ps = PrivScope(); privStack.add(ps)
        while (!isP("}")) {
            if (eat(";")) continue
            val m = classMember(sup != null, ps)
            if (m.kind == "constructor" && members.any { it.kind == "constructor" }) error("A class may only have one constructor", t)
            members.add(m)
        }
        advance()
        privStack.removeAt(privStack.size - 1)
        for ((n, tk) in ps.refs) if (n !in ps.declared) { if (privStack.isNotEmpty()) privStack.last().refs.add(n to tk) else if (ctx == null || "#$n" !in ctx.privateNames) error("Private field '#$n' must be declared in an enclosing class", tk) }
        strict = savedStrict
        val c = at(ClassNode(name, sup, members), t)
        c.srcStart = t.start; c.srcEnd = prev!!.end
        return c
    }

    private fun classMember(derived: Boolean, ps: PrivScope): ClassMember {
        val t = cur
        var isStatic = false
        if (isId("static") && !(peek().type == T.PUNCT && (peek().value == "(" || peek().value == "=" || peek().value == ";" || peek().value == "}"))) {
            advance(); isStatic = true
            if (isP("{")) {
                // static initialization block
                val bt = cur
                val savedFn = inFunction; val savedAsync = inAsync; val savedGen = inGenerator; val savedStatic = inStaticBlock
                val savedSP = superPropOk; val savedSC = superCallOk; val savedNT = newTargetOk; val savedField = inClassField
                superPropOk = true; superCallOk = false; newTargetOk = true; inClassField = true
                inFunction = true; inAsync = false; inGenerator = false; inStaticBlock = true; val savedTop = atTop; atTop = false
                val savedLabels = ArrayList(labels); labels.clear()
                val savedLoop = loopDepth; val savedSw = switchDepth; val savedLL = HashSet(loopLabels); loopDepth = 0; switchDepth = 0; loopLabels.clear()
                val (body, _) = functionBody()
                labels.addAll(savedLabels); loopDepth = savedLoop; switchDepth = savedSw; loopLabels.addAll(savedLL)
                inFunction = savedFn; inAsync = savedAsync; inGenerator = savedGen; atTop = savedTop; inStaticBlock = savedStatic
                superPropOk = savedSP; superCallOk = savedSC; newTargetOk = savedNT; inClassField = savedField
                val fn = at(FuncNode("static", emptyList(), body, null, false, false, false, true, "method"), bt)
                return at(ClassMember("static-block", at(StrLit(""), bt), false, true, at(FuncExpr(fn), bt), false), t)
            }
        }
        var kind = "method"; var isAsync = false; var isGen = false
        val modTok = cur
        if (isId("async") && !peek().nlBefore && !(peek().type == T.PUNCT && peek().value in setOf("(", "=", ";", "}"))) { advance(); isAsync = true }
        if (eat("*")) isGen = true
        if ((isId("get") || isId("set")) && !(peek().type == T.PUNCT && peek().value in setOf("(", "=", ";", "}"))) { kind = advance().value }
        val keyTok = cur
        val (key, computed) = propertyKey(true)
        val isPrivate = key is PrivateName
        val keyName = if (!computed && key is StrLit && keyTok.type != T.PRIVATE) key.value else null
        if (key is PrivateName) {
            if (key.name == "constructor") error("Classes may not have a private field named '#constructor'", keyTok)
            val kindTag = (if (isStatic) "s" else "i") + (if (isP("(")) kind else "field")
            val old = ps.declared[key.name]
            if (old != null && !(old.drop(1) == "get" && kindTag.drop(1) == "set" && old[0] == kindTag[0]) && !(old.drop(1) == "set" && kindTag.drop(1) == "get" && old[0] == kindTag[0])) error("Identifier '#${key.name}' has already been declared", keyTok)
            ps.declared[key.name] = if (old != null) "$old+$kindTag" else kindTag
            if (old != null) ps.declared[key.name] = "done"
        }
        if (keyName == "constructor" && !isStatic) {
            if (!isP("(")) error("Classes may not have a field named 'constructor'", keyTok)
            if (kind != "method") error("Class constructor may not be an accessor", keyTok)
            if (isGen) error("Class constructor may not be a generator", keyTok)
            if (isAsync) error("Class constructor may not be an async method", keyTok)
        }
        if (isStatic && keyName == "prototype") error("Classes may not have a static property named 'prototype'", keyTok)
        if (isStatic && keyName == "constructor" && !isP("(")) error("Classes may not have a static field named 'constructor'", keyTok)
        if (isP("(")) {
            val isCtor = !isStatic && !computed && key is StrLit && key.value == "constructor" && kind == "method"
            val fkind = when { isCtor -> if (derived) "derivedConstructor" else "constructor"; kind == "get" -> "getter"; kind == "set" -> "setter"; else -> "method" }
            val fn = functionRest(keyTok, ((key as? StrLit)?.value ?: (key as? PrivateName)?.let { "#" + it.name })?.let { if (kind == "get" || kind == "set") "$kind $it" else it }, isAsync, isGen, false, fkind)
            fn.srcStart = modTok.start
            if (kind == "get" && fn.params.isNotEmpty()) error("Getter must not have any formal parameters.", keyTok)
            if (kind == "set" && (fn.params.size != 1 || fn.params[0] is Spread)) error("Setter must have exactly one formal parameter.", keyTok)
            return at(ClassMember(if (isCtor) "constructor" else kind, key, computed, isStatic, at(FuncExpr(fn), keyTok), isPrivate), t)
        }
        // field
        var value: Node? = null
        if (eat("=")) {
            val savedField = inClassField; val savedFn = inFunction; val savedAsync = inAsync; val savedGen = inGenerator
            val savedSP = superPropOk; val savedSC = superCallOk; val savedNT = newTargetOk
            superPropOk = true; superCallOk = false; newTargetOk = true
            inClassField = true; inFunction = true; inAsync = false; inGenerator = false; val savedTop = atTop; atTop = false
            val vt = cur
            val e = assignment()
            val fn = FuncNode(null, emptyList(), listOf(at(Return(e), vt)), null, false, false, false, true, "classField")
            fn.srcStart = vt.start; fn.srcEnd = prev!!.end
            value = at(FuncExpr(at(fn, vt)), vt)
            inClassField = savedField; inFunction = savedFn; inAsync = savedAsync; inGenerator = savedGen; atTop = savedTop
            superPropOk = savedSP; superCallOk = savedSC; newTargetOk = savedNT
        }
        semi()
        return at(ClassMember("field", key, computed, isStatic, value, isPrivate), t)
    }

    // ------------------------------------------------------------------ expressions
    fun expression(): Node {
        val t = cur
        val e = assignment()
        if (!isP(",")) return e
        val list = arrayListOf(e)
        while (eat(",")) list.add(assignment())
        return at(Seq(list), t)
    }
    private var noIn = false
    /** `in` is an operator again inside brackets and function bodies, even within a for-statement's head. */
    private inline fun <T> allowIn(f: () -> T): T { val s = noIn; noIn = false; try { return f() } finally { noIn = s } }
    private fun expressionNoIn(): Node { val s = noIn; noIn = true; try { return expression() } finally { noIn = s } }

    fun assignment(allowIn: Boolean = true): Node {
        val saved = noIn
        if (!allowIn) noIn = true
        try { return assignmentInner() } finally { noIn = saved }
    }

    private fun isAssignOp(v: String) = v in SET_PARSER_2

    private fun assignmentInner(): Node {
        val t = cur
        // yield
        if (inGenerator && (isK("yield") || isId("yield"))) {
            advance()
            if (cur.nlBefore || isP(")") || isP("]") || isP("}") || isP(",") || isP(";") || isP(":") || cur.type == T.EOF || (isK("in"))) return at(Yield(null, false), t)
            val delegate = eat("*")
            return at(Yield(assignment(!noIn), delegate), t)
        }
        // async arrow: async x => ..., async (a) => ...
        if (isId("async") && !peek().nlBefore) {
            val p = peek()
            if (p.type == T.IDENT && p.value != "function") {
                advance(); val param = bindingIdent()
                if (isP("=>") && !cur.nlBefore) return arrowRest(t, listOf(param), true)
                error("Unexpected token")
            }
        }
        // plain arrow x => ...
        if ((cur.type == T.IDENT || (cur.type == T.KEYWORD && cur.value in SET_PARSER_1 && !inAsync)) && peek().type == T.PUNCT && peek().value == "=>") {
            val id = bindingIdent()
            return arrowRest(t, listOf(id), false)
        }
        val left = conditional()
        if (left is CoverParens) {
            if (isP("=>")) { if (cur.nlBefore) unexpected(); return arrowRest(t, left.items.map { toParam(it) }, left.async) }
            if (left.async) {
                // it was a call to a function named async
                return finishCover(left)
            }
            return finishCover(left)
        }
        if (cur.type == T.PUNCT && isAssignOp(cur.value)) {
            val op = advance().value
            if (!(left is Ident || left is Member || (op == "=" && (left is ArrayLit || left is ObjectLit))) || (left is Member && left.optional)) error("Invalid left-hand side in assignment", prev!!)
            val target = if (op == "=") toPattern(left, assign = true) else left
            if (strict && target is Ident && (target.name == "eval" || target.name == "arguments")) error("Unexpected eval or arguments in strict mode", prev!!)
            val value = assignment(!noIn)
            if (value is FuncExpr && value.fn.name == null && target is Ident) { value.fn.name = target.name; value.fn.nameInferred = true }
            if (value is ClassExpr && value.cls.name == null && target is Ident) value.cls.ctorName = target.name
            return at(Assign(op, target, value), t)
        }
        return left
    }

    private fun finishCover(c: CoverParens): Node {
        if (c.async) {
            return at(Call(at(Ident("async"), c.tok), c.items, false), c.tok)
        }
        if (c.items.isEmpty() || c.items.any { it is Spread && c.restPos }) error("Unexpected token ')'")
        val e = if (c.items.size == 1) c.items[0] else at(Seq(c.items), c.tok)
        return e
    }

    private fun toParam(n: Node): Node = when (n) {
        is Spread -> Spread(toPattern(n.arg, false)).also { it.line = n.line }
        else -> toPattern(n, false)
    }

    /** Convert a parsed expression to a destructuring/assignment pattern. */
    private fun toPattern(n: Node, assign: Boolean): Node = when (n) {
        is Ident -> { if (strict && (n.name == "eval" || n.name == "arguments")) error("Unexpected eval or arguments in strict mode"); n }
        is Member -> if (assign) n else error("Invalid destructuring target")
        is ArrayLit -> {
            val els = ArrayList<Node?>(); var rest: Node? = null
            if (n.commaAfterSpread) error("Rest element must be last element")
            for ((i, e) in n.elements.withIndex()) {
                if (e is Spread && i == n.elements.size - 1) { if (e.arg is Assign || e.arg is AssignPattern) error("Invalid destructuring assignment target"); rest = toPattern(e.arg, assign) }
                else els.add(e?.let { toPattern(it, assign) })
            }
            ArrayPattern(els, rest).also { it.line = n.line; it.col = n.col }
        }
        is ObjectLit -> {
            val props = ArrayList<PatProp>(); var rest: Node? = null
            if (n.commaAfterSpread) error("Rest element must be last element")
            for ((pi, p) in n.props.withIndex()) {
                when (p.kind) {
                    "spread" -> { if (pi != n.props.size - 1) error("Rest element must be last element"); val a = p.value!!; if (a is ArrayLit || a is ObjectLit || a is Assign || (!assign && a !is Ident) || !(a is Ident || a is Member)) error("`...` must be followed by an assignable reference in assignment contexts"); rest = toPattern(a, assign) }
                    "init", "proto" -> props.add(PatProp(p.key, p.computed, toPattern(p.value!!, assign)))
                    else -> error("Invalid destructuring assignment target")
                }
            }
            ObjectPattern(props, rest).also { it.line = n.line; it.col = n.col }
        }
        is Assign -> if (n.op == "=") AssignPattern(toPattern(n.target, assign), n.value).also { it.line = n.line } else error("Invalid destructuring target")
        is AssignPattern -> n
        is ArrayPattern, is ObjectPattern -> n
        else -> error("Invalid destructuring assignment target")
    }

    private fun arrowRest(t: Token, params: List<Node>, isAsync: Boolean): Node {
        expect("=>")
        val arrowTok = prev!!
        val savedGen = inGenerator; val savedAsync = inAsync; val savedStrict = strict; val savedLabels = ArrayList(labels)
        inGenerator = false; inAsync = isAsync; labels.clear(); val savedTop = atTop; atTop = false
        val savedStatic = inStaticBlock; inStaticBlock = false
        val savedLoop = loopDepth; val savedSw = switchDepth; val savedLL = HashSet(loopLabels); loopDepth = 0; switchDepth = 0; loopLabels.clear()
        val fn: FuncNode
        if (isP("{")) {
            val savedFn = inFunction; inFunction = true
            val (body, st) = functionBody()
            inFunction = savedFn
            checkParams(params, st, st || strict, true, arrowTok)
            run { val ps = ArrayList<String>(); for (pp in params) boundNames(pp, ps); if (ps.isNotEmpty()) for (l in lexicalNamesOf(body)) if (l in ps) throw SyntaxErrorEx("Identifier '$l' has already been declared", arrowTok.line, arrowTok.col) }
            fn = FuncNode(null, params, body, null, true, isAsync, false, st || strict, "normal")
        } else {
            checkParams(params, false, strict, true, arrowTok)
            val e = assignment(!noIn)
            fn = FuncNode(null, params, listOf(at(Return(e), t)), e, true, isAsync, false, strict, "normal")
        }
        fn.srcStart = t.start; fn.srcEnd = prev!!.end
        inGenerator = savedGen; inAsync = savedAsync; strict = savedStrict; labels.clear(); labels.addAll(savedLabels); atTop = savedTop; inStaticBlock = savedStatic
        loopDepth = savedLoop; switchDepth = savedSw; loopLabels.clear(); loopLabels.addAll(savedLL)
        return at(FuncExpr(at(fn, t)), t)
    }

    private fun conditional(): Node {
        val t = cur
        val test = binary(0)
        if (test is CoverParens) return test
        if (!isP("?")) return test
        advance()
        val cons = assignment(true)
        expect(":")
        val alt = assignment(!noIn)
        return at(Cond(test, cons, alt), t)
    }

    private fun prec(t: Token): Int {
        if (t.type == T.KEYWORD) return when (t.value) { "in" -> if (noIn) -1 else 7; "instanceof" -> 7; else -> -1 }
        if (t.type != T.PUNCT) return -1
        return when (t.value) {
            "??" -> 1; "||" -> 1; "&&" -> 2; "|" -> 3; "^" -> 4; "&" -> 5
            "==", "!=", "===", "!==" -> 6
            "<", ">", "<=", ">=" -> 7
            "<<", ">>", ">>>" -> 8
            "+", "-" -> 9
            "*", "/", "%" -> 10
            "**" -> 11
            else -> -1
        }
    }

    private fun binary(minPrec: Int): Node {
        val t = cur
        var left: Node
        // private name `#x in obj`
        if (cur.type == T.PRIVATE && peek().type == T.KEYWORD && peek().value == "in") {
            if (minPrec > 7) unexpected()
            privateRef(cur.value, cur)
            val name = advance().value; advance()
            left = at(PrivateIn(name, binary(8)), t)
        } else left = unary()
        if (left is CoverParens) return left
        while (true) {
            val p = prec(cur)
            if (p < 0 || p < minPrec) break
            val op = advance().value
            val right = if (op == "**") binary(p) else binary(p + 1)
            left = if (op == "&&" || op == "||" || op == "??") at(Logical(op, left, right), t) else at(Binary(op, left, right), t)
        }
        return left
    }

    private fun unary(): Node {
        val t = cur
        if (cur.type == T.PUNCT && cur.value in SET_PARSER_3) {
            val op = advance().value
            val arg = unary()
            if (op == "++" || op == "--") { if (!(arg is Ident || arg is Member)) error("Invalid left-hand side expression in prefix operation"); if (strict && arg is Ident && (arg.name == "eval" || arg.name == "arguments")) error("Unexpected eval or arguments in strict mode"); return at(Update(op, true, arg), t) }
            if (isP("**")) error("Unary operator used immediately before exponentiation expression")
            return at(Unary(op, arg), t)
        }
        if (cur.type == T.KEYWORD && cur.value in SET_PARSER_4) {
            val op = advance().value
            val arg = unary()
            if (isP("**")) error("Unary operator used immediately before exponentiation expression")
            if (op == "delete" && strict && arg is Ident) error("Delete of an unqualified identifier in strict mode.", t)
            if (op == "delete") { val m = if (arg is OptChain) arg.expr else arg; if (m is Member && m.prop is PrivateName) error("Private fields can not be deleted", t) }
            return at(Unary(op, arg), t)
        }
        if (inAsync && (isId("await") || isK("await"))) {
            advance()
            if (atTop) topLevelAwait = true
            val arg = unary()
            return at(Await(arg), t)
        }
        val e = postfix()
        return e
    }

    private fun postfix(): Node {
        val t = cur
        val e = lhsExpression()
        if (e is CoverParens) return e
        if (cur.type == T.PUNCT && (cur.value == "++" || cur.value == "--") && !cur.nlBefore) {
            if (!(e is Ident || e is Member)) error("Invalid left-hand side expression in postfix operation"); if (strict && e is Ident && (e.name == "eval" || e.name == "arguments")) error("Unexpected eval or arguments in strict mode")
            val op = advance().value
            return at(Update(op, false, e), t)
        }
        return e
    }

    /** Call / member / new expressions. */
    private fun lhsExpression(): Node {
        val t = cur
        var e: Node
        var chain = false
        if (isK("new")) e = newExpression()
        else if (isK("super")) {
            advance()
            if (isP("(")) { if (!superCallOk) error("'super' keyword unexpected here", t) }
            else if (isP(".") || isP("[")) { if (!superPropOk) error("'super' keyword unexpected here", t) }
            else error("'super' keyword unexpected here", t)
            e = at(SuperExpr(), t)
            funcStack.lastOrNull()?.usesSuper = true
        } else if (isK("import")) {
            advance()
            if (eat(".")) { expectId("meta"); if (!isModule) error("Cannot use 'import.meta' outside a module", t); e = at(MetaProp("import", "meta"), t) }
            else { expect("("); val src = assignment(); if (eat(",")) { if (!isP(")")) assignment(); eat(",") }; expect(")"); e = at(ImportCall(src), t) }
        } else e = primary()
        if (e is CoverParens && !e.async) {
            if (isP("=>")) return e
            e = finishCover(e)
        } else if (e is CoverParens && e.async) {
            if (isP("=>") && !cur.nlBefore) return e
            e = finishCover(e)
        }
        while (true) {
            if (isP(".")) {
                advance()
                if (cur.type == T.PRIVATE) { val pt = cur; if (e is SuperExpr) error("Unexpected private field", pt); privateRef(pt.value, pt); e = at(Member(e, at(PrivateName(advance().value), pt), false, false), t) }
                else { val pt = cur; val name = if (cur.type == T.IDENT || cur.type == T.KEYWORD) advance().value else unexpected(); e = at(Member(e, at(Ident(name), pt), false, false), t) }
            } else if (isP("?.")) {
                advance(); chain = true
                if (isP("(")) { advance(); val args = arguments(); e = at(Call(e, args, true), t) }
                else if (eat("[")) { val p = expression(); expect("]"); e = at(Member(e, p, true, true), t) }
                else if (cur.type == T.PRIVATE) { val pt = cur; privateRef(pt.value, pt); e = at(Member(e, at(PrivateName(advance().value), pt), false, true), t) }
                else { val pt = cur; val name = if (cur.type == T.IDENT || cur.type == T.KEYWORD) advance().value else error("Unexpected token"); e = at(Member(e, at(Ident(name), pt), false, true), t) }
            } else if (isP("[")) {
                advance(); val p = expression(); expect("]"); e = at(Member(e, p, true, false), t)
            } else if (isP("(")) {
                advance(); val args = arguments(); e = at(Call(e, args, false), t)
            } else if (cur.type == T.TEMPLATE) {
                if (chain) error("Invalid tagged template on optional chain")
                val q = template(tagged = true)
                e = at(TaggedTemplate(e, q), t)
            } else break
        }
        return if (chain) at(OptChain(e), t) else e
    }

    private fun newExpression(): Node {
        val t = expect("new")
        if (eat(".")) { expectId("target"); if (!newTargetOk) error("new.target expression is not allowed here", t); return at(MetaProp("new", "target"), t) }
        var callee: Node = if (isK("new")) newExpression() else if (isK("import")) error("Cannot use new with import") else if (isK("super")) { advance(); if (!(isP(".") || isP("[")) || !superPropOk) error("'super' keyword unexpected here", t); at(SuperExpr(), t) } else primary()
        if (callee is CoverParens) callee = finishCover(callee)
        while (true) {
            if (isP(".")) { advance(); val pt = cur; if (cur.type == T.PRIVATE) { privateRef(pt.value, pt); callee = at(Member(callee, at(PrivateName(advance().value), pt), false, false), t) } else { val name = advance().value; callee = at(Member(callee, at(Ident(name), pt), false, false), t) } }
            else if (isP("[")) { advance(); val p = expression(); expect("]"); callee = at(Member(callee, p, true, false), t) }
            else if (cur.type == T.TEMPLATE) { val q = template(true); callee = at(TaggedTemplate(callee, q), t) }
            else break
        }
        val args = if (eat("(")) arguments() else emptyList()
        return at(New(callee, args), t)
    }

    private fun arguments(): List<Node> = allowIn { argumentsInner() }
    private fun argumentsInner(): List<Node> {
        val args = ArrayList<Node>()
        while (!isP(")")) {
            val st = cur
            if (eat("...")) args.add(at(Spread(assignment()), st)) else args.add(assignment())
            if (!isP(")")) { if (!isP(",")) error("missing ) after argument list"); advance() }
        }
        expect(")")
        return args
    }

    /** Parenthesized cover grammar node (expression list or arrow params). */
    private class CoverParens(val items: List<Node>, val tok: Token, val async: Boolean, val restPos: Boolean) : Node()

    private fun primary(): Node {
        val t = cur
        when (cur.type) {
            T.NUM -> { if (strict && t.legacyOctal) error("Octal literals are not allowed in strict mode."); advance(); return at(NumLit(t.num), t) }
            T.BIGINT -> { advance(); return at(BigIntLit(java.math.BigInteger(t.value)), t) }
            T.STRING -> { advance(); return at(StrLit(t.cooked!!), t) }
            T.TEMPLATE -> return template(false)
            T.REGEX -> {
                try { RegexEngine.validate(t.value, t.regexFlags) } catch (e: RegexSyntaxError) { error("Invalid regular expression: /${t.value}/${t.regexFlags}: ${e.message}", t) }
                advance(); return at(RegexLit(t.value, t.regexFlags), t)
            }
            T.PRIVATE -> error("Unexpected private name")
            T.IDENT -> {
                if (isId("async") && peek().type == T.KEYWORD && peek().value == "function" && !peek().nlBefore) {
                    advance(); advance()
                    val gen = eat("*")
                    val name = if (cur.type == T.IDENT || (cur.type == T.KEYWORD && cur.value in SET_PARSER_1)) advance().value else null
                    val fn = functionRest(t, name, true, gen, false, "normal"); fn.isExpression = true
                    return at(FuncExpr(fn), t)
                }
                if (isId("async") && peek().type == T.PUNCT && peek().value == "(" && !peek().nlBefore) {
                    advance(); advance()
                    val items = ArrayList<Node>()
                    var rest = false
                    while (!isP(")")) { val st = cur; if (eat("...")) { items.add(at(Spread(assignment()), st)); rest = true } else items.add(assignment()); if (!isP(")")) expect(",") }
                    expect(")")
                    return CoverParens(items, t, true, rest).also { it.line = t.line }
                }
                checkIdent(t)
                if (inClassField && t.value == "arguments") error("'arguments' is not allowed in class field initializer or static initialization block", t)
                advance()
                if (t.value == "arguments") funcStack.lastOrNull()?.usesArguments = true
                return at(Ident(t.value), t)
            }
            T.KEYWORD -> when (t.value) {
                "this" -> { advance(); return at(ThisExpr(), t) }
                "null" -> { advance(); return at(NullLit(), t) }
                "true" -> { advance(); return at(BoolLit(true), t) }
                "false" -> { advance(); return at(BoolLit(false), t) }
                "function" -> {
                    advance()
                    val gen = eat("*")
                    val name = if (cur.type == T.IDENT || (cur.type == T.KEYWORD && cur.value in SET_PARSER_1)) advance().value else null
                    val fn = functionRest(t, name, false, gen, false, "normal"); fn.isExpression = true
                    return at(FuncExpr(fn), t)
                }
                "class" -> { val c = classNode(true, false); return at(ClassExpr(c), t) }
                "yield", "await" -> { advance(); return at(Ident(t.value), t) }
                "new" -> return newExpression()
            }
            T.PUNCT -> when (t.value) {
                "(" -> {
                    advance()
                    val items = ArrayList<Node>(); var rest = false
                    val savedNoIn = noIn; noIn = false
                    while (!isP(")")) {
                        val st = cur
                        if (eat("...")) { items.add(at(Spread(bindingTarget()), st)); rest = true; eat(","); break }
                        items.add(assignment())
                        if (!isP(")")) expect(",")
                    }
                    noIn = savedNoIn
                    expect(")")
                    return CoverParens(items, t, false, rest).also { it.line = t.line }
                }
                "[" -> return arrayLiteral()
                "{" -> return objectLiteral()
                "/", "/=" -> { rescanRegex(); return primary() }
            }
            else -> {}
        }
        error(if (t.type == T.EOF) "Unexpected end of input" else "Unexpected token '${t.value}'")
    }

    private fun arrayLiteral(): Node = allowIn { arrayLiteralInner() }
    private fun arrayLiteralInner(): Node {
        val t = expect("[")
        val els = ArrayList<Node?>(); var commaAfter = false
        while (!isP("]")) {
            if (isP(",")) { advance(); els.add(null); continue }
            val st = cur
            if (eat("...")) els.add(at(Spread(assignment()), st)) else els.add(assignment())
            if (!isP("]")) expect(",") else break
            if (isP("]") && els.lastOrNull() is Spread) commaAfter = true
        }
        expect("]")
        return at(ArrayLit(els), t).also { it.commaAfterSpread = commaAfter }
    }

    private fun objectLiteral(): Node = allowIn { objectLiteralInner() }
    private fun objectLiteralInner(): Node {
        val t = expect("{")
        val props = ArrayList<PropNode>(); var commaAfterSpread = false
        while (!isP("}")) {
            val pt = cur
            if (eat("...")) { props.add(at(PropNode("spread", at(StrLit(""), pt), false, assignment()), pt)); if (!isP("}")) { expect(","); if (isP("}")) commaAfterSpread = true }; continue }
            var isAsync = false; var isGen = false; var kind = "init"
            if (isId("async") && !(peek().type == T.PUNCT && peek().value in setOf(",", ":", "(", "}", "=")) && !peek().nlBefore) { advance(); isAsync = true }
            if (eat("*")) isGen = true
            if ((isId("get") || isId("set")) && !(peek().type == T.PUNCT && peek().value in setOf(",", ":", "(", "}", "="))) kind = advance().value
            val keyTok = cur
            val (key, computed) = propertyKey()
            if (isP("(")) {
                val fkind = when (kind) { "get" -> "getter"; "set" -> "setter"; else -> "method" }
                val fn = functionRest(keyTok, (key as? StrLit)?.value?.let { if (kind == "get" || kind == "set") "$kind $it" else it }, isAsync, isGen, false, fkind)
                fn.srcStart = pt.start   // V8: a method's text starts at its async / * / get / set
                if (kind == "get" && fn.params.isNotEmpty()) error("Getter must not have any formal parameters.", keyTok)
                if (kind == "set" && (fn.params.size != 1 || fn.params[0] is Spread)) error("Setter must have exactly one formal parameter.", keyTok)
                props.add(at(PropNode(if (kind == "init") "method" else kind, key, computed, at(FuncExpr(fn), keyTok)), pt))
            } else if (kind != "init" || isAsync || isGen) error("Unexpected token")
            else if (eat(":")) {
                val v = assignment()
                if (v is FuncExpr && v.fn.name == null && !computed && key is StrLit) { v.fn.name = key.value; v.fn.nameInferred = true }
                if (v is ClassExpr && v.cls.name == null && !computed && key is StrLit) v.cls.ctorName = key.value
                val isProto = !computed && key is StrLit && key.value == "__proto__" && keyTok.type != T.PUNCT
                props.add(at(PropNode(if (isProto) "proto" else "init", key, computed, v), pt))
            } else {
                // shorthand (possibly with default for patterns)
                if (keyTok.type != T.IDENT && !(keyTok.type == T.KEYWORD && keyTok.value in SET_PARSER_1)) error("Unexpected token")
                checkIdent(keyTok)
                val id = at(Ident((key as StrLit).value), keyTok)
                if (id.name == "arguments") funcStack.lastOrNull()?.usesArguments = true
                if (isP("=")) { advance(); val d = assignment(); props.add(at(PropNode("init", key, false, at(AssignPattern(id, d), keyTok), true), pt)) }
                else props.add(at(PropNode("init", key, false, id, true), pt))
            }
            if (!isP("}")) expect(",")
        }
        expect("}")
        return at(ObjectLit(props), t).also { it.commaAfterSpread = commaAfterSpread }
    }

    private fun template(tagged: Boolean): TemplateLit {
        val t = cur
        val cooked = ArrayList<String?>(); val raw = ArrayList<String>(); val exprs = ArrayList<Node>()
        var tok = cur
        while (true) {
            if (tok.type != T.TEMPLATE) error("Unterminated template")
            if (tok.cooked == null && !tagged) error("Invalid escape sequence in template")
            cooked.add(tok.cooked); raw.add(tok.raw)
            if (tok.templateTail) { advance(); break }
            advance()
            exprs.add(expression())
            if (!isP("}")) error("Expected '}' in template")
            // continue template from after '}'
            peeked = null
            lx.pos = cur.end; lx.line = cur.line
            tok = lx.templateContinue()
            cur = tok
        }
        return at(TemplateLit(cooked, raw, exprs), t)
    }

    companion object {
        fun parse(src: String, module: Boolean = false): Program = Parser(src, module).parseProgram()
        /** Parse a standalone function from parameters and body (for `new Function`). */
        fun parseFunctionParts(params: String, body: String, kind: String = "function"): Program = Parser("($kind anonymous($params\n) {\n$body\n})").parseProgram()
    }
}

// sets the hot paths test against, built once
private val ESC_RESERVED = setOf("break", "case", "catch", "class", "const", "continue", "debugger", "default", "delete", "do", "else", "export", "extends", "finally", "for", "function", "if", "import", "in", "instanceof", "new", "return", "super", "switch", "this", "throw", "try", "typeof", "var", "void", "while", "with", "null", "true", "false", "enum")
private val SET_PARSER_1 = setOf("yield", "await")
private val STRICT_RESERVED = setOf("implements", "interface", "let", "package", "private", "protected", "public", "static", "yield")
private val SET_PARSER_2 = setOf("=", "+=", "-=", "*=", "/=", "%=", "**=", "<<=", ">>=", ">>>=", "&=", "|=", "^=", "&&=", "||=", "??=")
private val SET_PARSER_3 = setOf("!", "~", "+", "-", "++", "--")
private val SET_PARSER_4 = setOf("typeof", "void", "delete")
