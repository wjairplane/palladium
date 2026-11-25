package app.palladium.engine.js

/**
 * The text V8 puts in "x is not a function" / "x is not iterable" / "Cannot destructure property 'a' of 'x'": its CallPrinter prints the
 * expression from the syntax tree, not from the source ("o['f']()" says `o.f`, "o.g()()" says `o.g(...)`, "(void 0)()" says `(void 0)`,
 * and what it can't print is "(intermediate value)"). Pages read these messages.
 */
object CallPrinter {
    private const val IV = "(intermediate value)"

    /** [src] is a slice of the program holding one expression; null if it doesn't parse as one. */
    fun print(src: String): String? {
        val n = try { Parser(src).assignment() } catch (e: Exception) { return null }
        return try { text(n) } catch (e: Exception) { null }
    }

    private fun text(n: Node): String = when (n) {
        is Ident -> n.name
        is ThisExpr -> "this"
        is StrLit -> "\"" + n.value + "\""
        is NumLit -> numText(n.value)
        is BoolLit -> n.value.toString()
        is NullLit -> "null"
        is RegexLit -> "/" + n.pattern + "/" + n.flags
        is Member -> {
            val o = text(n.obj)
            val dot = if (n.optional) "?." else "."
            when {
                !n.computed -> o + dot + ((n.prop as? Ident)?.name ?: (n.prop as? PrivateName)?.let { "#" + it.name } ?: text(n.prop))
                n.prop is StrLit -> o + dot + n.prop.value
                n.prop is TemplateLit && n.prop.exprs.isEmpty() -> o + dot + (n.prop.cooked.firstOrNull() ?: "")
                else -> o + (if (n.optional) "?." else "") + "[" + text(n.prop) + "]"
            }
        }
        is OptChain -> text(n.expr)
        is Call -> text(n.callee) + "(...)"
        is Unary -> "(" + n.op + (if (n.op.length > 1 && n.op[0].isLetter()) " " else "") + text(n.arg) + ")"
        is Binary -> "(" + text(n.left) + " " + n.op + " " + text(n.right) + ")"
        is Logical -> "(" + text(n.left) + " " + n.op + " " + text(n.right) + ")"
        is Seq -> "(" + n.exprs.joinToString(" , ") { text(it) } + ")"
        is Cond -> IV + IV + IV
        is ArrayLit -> "[" + n.elements.joinToString(",") { if (it == null) "" else text(it) } + "]"
        is ObjectLit -> "{" + n.props.joinToString(",") { IV } + "}"
        is Spread -> "..." + text(n.arg)
        else -> IV
    }

    private fun numText(d: Double): String = if (d == Math.rint(d) && Math.abs(d) < 1e15) d.toLong().toString() else d.toString()
}
