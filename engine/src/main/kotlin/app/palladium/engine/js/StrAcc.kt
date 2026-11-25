package app.palladium.engine.js

/**
 * A string being built by `x += piece` statements, kept in the register of a local variable instead of a new `String` per step: Java strings are
 * flat, so a loop that appends one character at a time to a long string copied the whole string each time (quadratic: reCAPTCHA's worker decrypts
 * 100,000 characters this way, 12 GB of copying, where V8 uses ropes). The compiler emits [Op.APPEND_REG] only for an expression statement
 * `x += value` where x is an uncaptured `var`/`let`/parameter and `value` cannot assign (see Compiler.tryAppendStmt); every op that reads a register
 * turns a StrAcc back into a String ([rv], [flat]), so one never escapes the frame's registers.
 */
class StrAcc private constructor(private val sb: StringBuilder) {
    private var flat: String? = null
    fun flat(): String = flat ?: sb.toString().also { flat = it }

    companion object {
        /** Below this length a plain concatenation is as cheap as the builder. */
        const val MIN = 1024

        /** A register's value as every reader sees it. */
        @JvmStatic fun rv(x: Any?): Any? = if (x is StrAcc) x.flat() else x

        /** The new value of a register holding [cur] after `+= b` (the same value `Ops.add(cur, b)` gives, as a builder when the string is long). */
        @JvmStatic fun append(cur: Any?, b: Any?): Any? {
            if (cur is StrAcc) {
                val s = when (b) {
                    is String -> b
                    is Double, is Boolean -> JS.toString(b)
                    Undefined, JSNull -> JS.toString(b)
                    else -> return Ops.add(cur.flat(), b)   // an object (valueOf/toString run now) or a symbol (throws): the result is a String again
                }
                if (cur.sb.length.toLong() + s.length > JS.MAX_STRING) throw Realm.current().rangeError("Invalid string length")
                cur.sb.append(s); cur.flat = null
                return cur
            }
            if (cur is String && b is String && cur.length + b.length >= MIN) {
                if (cur.length.toLong() + b.length > JS.MAX_STRING) throw Realm.current().rangeError("Invalid string length")
                return StrAcc(StringBuilder((cur.length + b.length) * 2).append(cur).append(b))
            }
            return Ops.add(cur, b)
        }
    }
}
