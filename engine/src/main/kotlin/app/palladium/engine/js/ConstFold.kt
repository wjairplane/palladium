package app.palladium.engine.js

/**
 * Compile-time evaluation of literal-only expressions, with the engine's own operators (so ToInt32, -0, NaN, string and number coercion
 * give exactly what running the code would). A value is a [Double] or a [String]; null means "not a constant".
 *
 * Folded: number and string literals; unary `-`, `+`, `~` on a number; binary `+ - * / % ** & | ^ << >> >>>` on two numbers; `+` on two strings or a
 * string and a number (a string result stays under [MAX_STRING] characters, so a folded loop-built string can never bloat the constant table);
 * `"literal".length`; `(function-or-arrow-literal).length` (the closure is brand new, so its own `length` cannot have been changed: obfuscators write
 * `(a=>a).length + 893194719` to hide a number); and identifiers that [identValue] says are constants (see [Analyzer.markConstVars]).
 * Never folded: anything that can throw, call, or read mutable state (comparisons, `typeof`, `!`, calls, member reads of variables, BigInt, mixed
 * string arithmetic such as `"5" - 1`).
 */
class ConstFold(private val identValue: (Ident) -> Any?) {
    private val memo = java.util.IdentityHashMap<Node, Any>()

    /** The constant [n] always evaluates to, or null. Memoised per node: a left-deep chain of 1000 operators costs 1000 steps, not 500,000. */
    fun eval(n: Node): Any? {
        when (n) {
            is NumLit -> return n.value
            is StrLit -> return n.value
            is Ident -> return identValue(n)
            is Unary, is Binary, is Member -> {}
            else -> return null
        }
        val m = memo[n]
        if (m != null) return if (m === NONE) null else m
        val r: Any? = when (n) {
            is Unary -> { val a = eval(n.arg); if (a == null) null else unary(n.op, a) }
            is Binary -> { val a = eval(n.left); if (a == null) null else { val b = eval(n.right); if (b == null) null else binary(n.op, a, b) } }
            is Member -> member(n)
            else -> null
        }
        memo[n] = r ?: NONE
        return r
    }

    private fun member(n: Member): Any? {
        if (n.computed || n.optional) return null
        val p = n.prop as? Ident ?: return null
        if (p.name != "length") return null
        val o = n.obj
        if (o is StrLit) return o.value.length.toDouble()
        if (o is FuncExpr && o.fn.kind == "normal") return o.fn.params.indexOfFirst { it is AssignPattern || it is Spread }.let { if (it < 0) o.fn.params.size else it }.toDouble()
        return null
    }

    companion object {
        private val NONE = Any()
        const val MAX_STRING = 4096

        fun unary(op: String, a: Any): Any? {
            if (a !is Double) return null
            return when (op) {
                "-" -> -a
                "+" -> a
                "~" -> JS.toInt32(a).inv().toDouble()
                else -> null
            }
        }

        fun binary(op: String, a: Any, b: Any): Any? {
            if (a is Double && b is Double) {
                val code = when (op) {
                    "+" -> return a + b
                    "-" -> Op.SUB; "*" -> Op.MUL; "/" -> Op.DIV; "%" -> Op.MOD; "**" -> Op.EXP
                    "&" -> Op.BAND; "|" -> Op.BOR; "^" -> Op.BXOR; "<<" -> Op.SHL; ">>" -> Op.SHR; ">>>" -> Op.USHR
                    else -> return null
                }
                return Ops.arith(code, a, b)
            }
            if (op != "+") return null
            val sa = if (a is String) a else if (a is Double) JS.toString(a) else return null
            val sb = if (b is String) b else if (b is Double) JS.toString(b) else return null
            if (sa.length + sb.length > MAX_STRING) return null
            return sa + sb
        }
    }
}
