package app.palladium.engine.js

object Op {
    const val NOP = 0
    const val PUSH_UNDEF = 1; const val PUSH_NULL = 2; const val PUSH_TRUE = 3; const val PUSH_FALSE = 4; const val PUSH_CONST = 5; const val PUSH_TDZ = 6; const val PUSH_INT = 7
    const val POP = 8; const val DUP = 9; const val DUP2 = 10; const val SWAP = 11; const val ROT3 = 12; const val ROT4 = 13; const val OVER = 14
    const val LOAD_REG = 15; const val STORE_REG = 16; const val LOAD_REG_TDZ = 17; const val CHECK_REG_TDZ = 18
    const val LOAD_SCOPE = 19; const val STORE_SCOPE = 20; const val LOAD_SCOPE_TDZ = 21; const val CHECK_SCOPE_TDZ = 22
    const val LOAD_GLOBAL = 23; const val LOAD_GLOBAL_TYPEOF = 24; const val STORE_GLOBAL = 25; const val DECLARE_GLOBAL_VAR = 26; const val DECLARE_GLOBAL_FUNC = 27; const val DECLARE_GLOBAL_LEX = 28; const val INIT_GLOBAL_LEX = 29
    const val LOAD_NAME = 30; const val LOAD_NAME_TYPEOF = 31; const val STORE_NAME = 32; const val DELETE_NAME = 33; const val LOAD_NAME_CALLEE = 34; const val DECLARE_NAME_VAR = 35; const val INIT_NAME = 36
    const val PUSH_SCOPE = 37; const val POP_SCOPE = 38; const val COPY_SCOPE = 39; const val PUSH_WITH = 40
    const val GET_PROP = 41; const val SET_PROP = 42; const val GET_ELEM = 43; const val SET_ELEM = 44; const val DELETE_PROP = 45; const val DELETE_ELEM = 46
    const val GET_SUPER = 47; const val SET_SUPER = 48; const val GET_SUPER_ELEM = 49; const val SET_SUPER_ELEM = 50
    const val GET_PRIVATE = 51; const val SET_PRIVATE = 52; const val HAS_PRIVATE = 53; const val NEW_PRIVATE_NAME = 54
    const val CALL = 55; const val CALL_ARRAY = 56; const val NEW = 57; const val NEW_ARRAY = 58; const val SUPER_CALL = 59; const val SUPER_CALL_ARRAY = 60; const val CALL_EVAL = 61
    const val RETURN = 62; const val THROW = 63; const val THROW_REF = 64; const val THROW_TYPE = 65; const val RETURN_VIA_FINALLY = 66
    const val JUMP = 67; const val JUMP_FALSE = 68; const val JUMP_TRUE = 69; const val JUMP_FALSE_KEEP = 70; const val JUMP_TRUE_KEEP = 71; const val JUMP_NOT_NULLISH_KEEP = 72; const val JUMP_NULLISH_UNDEF = 73; const val JUMP_NOT_UNDEF = 74; const val JUMP_NULLISH = 75
    const val ADD = 76; const val SUB = 77; const val MUL = 78; const val DIV = 79; const val MOD = 80; const val EXP = 81
    const val BAND = 82; const val BOR = 83; const val BXOR = 84; const val SHL = 85; const val SHR = 86; const val USHR = 87
    const val EQ = 88; const val NE = 89; const val SEQ = 90; const val SNE = 91; const val LT = 92; const val GT = 93; const val LE = 94; const val GE = 95; const val IN = 96; const val INSTANCEOF = 97
    const val NEG = 98; const val POS = 99; const val NOT = 100; const val BNOT = 101; const val TYPEOF = 102; const val INC = 103; const val DEC = 104; const val TO_NUMERIC = 105
    const val OBJECT = 106; const val ARRAY = 107; const val ARRAY_PUSH = 108; const val ARRAY_HOLE = 109; const val ARRAY_SPREAD = 110
    const val DEFINE_PROP = 111; const val DEFINE_ELEM = 112; const val DEFINE_GETTER = 113; const val DEFINE_SETTER = 114; const val OBJECT_SPREAD = 115; const val SET_PROTO_LIT = 116; const val DEFINE_METHOD = 117
    const val CLOSURE = 118; const val CLASS_INIT = 119; const val ADD_FIELD = 120; const val DEFINE_CLASS_METHOD = 121; const val DEFINE_CLASS_GETTER = 122; const val DEFINE_CLASS_SETTER = 123
    const val TEMPLATE = 124; const val REGEXP = 125
    const val GET_ITER = 126; const val GET_ASYNC_ITER = 127; const val ITER_STEP = 128; const val ITER_CLOSE = 129; const val FOR_IN_INIT = 130; const val FOR_IN_NEXT = 131
    const val TRY_PUSH = 132; const val TRY_POP = 133; const val END_FINALLY = 134; const val JUMP_VIA_FINALLY = 135; const val FINALLY_NORMAL = 136; const val ITER_PUSH = 137
    const val YIELD = 138; const val YIELD_DELEGATE = 139; const val AWAIT = 140; const val GEN_START = 141
    const val CREATE_ARGUMENTS = 142; const val LOAD_ARG = 143; const val LOAD_REST = 144
    const val LOAD_THIS_RAW = 145; const val LOAD_NEW_TARGET_RAW = 146; const val LOAD_FUNC = 147; const val LOAD_HOME_RAW = 148
    const val INIT_FIELDS = 149; const val TO_PROPKEY = 150; const val TO_STRING = 151; const val REQUIRE_OBJECT_COERCIBLE = 152
    const val COPY_DATA_PROPS = 153; const val IMPORT_DYNAMIC = 154; const val IMPORT_META = 155; const val DEBUGGER = 156
    const val SET_FUNC_NAME = 157; const val ITER_VALUE = 158; const val ARRAY_FROM_ITER = 159; const val DEFINE_PRIVATE = 160; const val DEFINE_PRIVATE_METHOD = 161
    const val DEFINE_PRIVATE_GETTER = 162; const val DEFINE_PRIVATE_SETTER = 163; const val ADD_PRIVATE_METHOD = 164; const val CALL_STATIC_INIT = 165; const val BIND_THIS = 166
    const val LOAD_IMPORT = 167; const val TO_OBJECT = 168; const val DUP_UNDER = 169; const val SET_HOME = 170; const val ASYNC_ITER_STEP = 171; const val CHECK_THIS_INIT = 172
    const val ARRAY_SET_LENGTH = 173; const val SET_CLASS_BINDING = 174; const val GET_ITER_SYNC_FOR_ASYNC = 175; const val AWAIT_RESULT = 176; const val THROW_CONST = 177; const val JUMP_NULLISH_CALLEE = 178; const val LOAD_GLOBAL_THIS = 179
    /** [obj] -> [fn, obj]: the property read of a method call (replaces DUP, GET_PROP, SWAP). Operands: name, cache slot. */
    const val GET_METHOD = 180
    /** `.length` of anything: arrays and strings answer without a lookup. Operands: name, cache slot. */
    const val GET_LENGTH = 181
    /** Merged by the compiler's peephole (see Ctx.fuse): LOAD_ARG+STORE_REG, two LOAD_REGs, LOAD_REG+GET_PROP/GET_METHOD, comparison+JUMP_FALSE (jump when the comparison is false). */
    const val ARG_REG = 182; const val LOAD_REG2 = 183; const val GET_PROP_REG = 184; const val GET_METHOD_REG = 185
    /** `x += value;` on an uncaptured local string (see [StrAcc]): [value] -> []. Operand: register. */
    const val APPEND_REG = 192
    /** `ARG_RUN first-arg first-reg count`: a run of parameters copied to consecutive registers (arguments not passed leave the registers undefined, as they start). Replaces ARG_REG. */
    const val ARG_RUN = 193
    /** `x OP imm` with an integer constant on the right (PUSH_INT + the operator): operand is the constant. */
    const val BAND_I = 194; const val BOR_I = 195; const val BXOR_I = 196; const val SHL_I = 197; const val SHR_I = 198; const val USHR_I = 199; const val ADD_I = 200; const val SUB_I = 201; const val MOD_I = 202
    /** An array literal of constants only: operand is a constant-pool entry, an `Array<Any?>` copied into a new array. */
    const val ARRAY_CONST = 203
    /** `obj[imm]` with an integer constant (PUSH_INT + GET_ELEM). */
    const val GET_ELEM_I = 204
    /** `switch` whose case labels are all numbers or strings: [disc] -> [], jumps through a [SwitchTable] (operand: constant-pool entry) instead of testing the labels one by one. */
    const val SWITCH_TABLE = 205
    /** An array literal of 1..8 plain elements (no holes, no spread): the elements are on the stack, one op builds the array. Operand: the count. */
    const val ARRAY_N = 206
    /** TO_PROPKEY for the key of `a[k] op= v` and `a[k]++`, which GET_ELEM and SET_ELEM take as any value: a number is left alone (converting it has no effect a script can see, and made a string per access, parsed back to an index), objects and the like are converted once as before. */
    const val TO_PROPKEY_ELEM = 207
    /** Merged by the peephole: `r[imm]` (LOAD_REG + GET_ELEM_I; operands: register, index), `a === b` + JUMP_TRUE (jump when equal), and `STORE_REG r` + `LOAD_REG r` (stores the top of the stack and keeps it). */
    const val GET_ELEM_REG_I = 208; const val JSEQ_T = 209; const val STORE_REG_KEEP = 210
    const val JLT_F = 186; const val JGT_F = 187; const val JLE_F = 188; const val JGE_F = 189; const val JSEQ_F = 190; const val JSNE_F = 191
}

/** The jump table of a `switch` with constant case labels (strict equality: numbers by value with -0 == 0 and NaN matching nothing, strings by content; the first of equal labels wins). Filled in once the case bodies are placed. */
class SwitchTable {
    @JvmField val targets = HashMap<Any, Int>()
    @JvmField var default = 0
    fun target(v: Any?): Int {
        val k: Any = if (v is Double) { if (v == 0.0) ZERO else if (v.isNaN()) return default else v } else if (v is String) v else return default
        return targets[k] ?: default
    }
    companion object { @JvmField val ZERO: Any = 0.0 }
}

class FunctionCode(
    val name: String, val length: Int, val code: IntArray, val consts: Array<Any?>, val nRegs: Int,
    val strict: Boolean, val isArrow: Boolean, val isAsync: Boolean, val isGenerator: Boolean,
    val kind: String, val lines: IntArray, private val sourceText: String,
) {
    /** Range of this function's text in [script] (-1: [sourceText] is the text). */
    /** The operand-stack size the deepest frame of this code needed so far (it only grows): new frames start with that much, so deep expressions don't regrow the stack on every call. */
    @JvmField var stackHint = 0
    @JvmField var srcStart = -1
    @JvmField var srcEnd = -1
    /** The function's source text (`Function.prototype.toString`), cut from the script's shared text when asked. */
    val source: String get() = if (srcStart >= 0 && script != null) script!!.substring(srcStart, srcEnd) else sourceText
    /** Inline caches of this code's property sites. Entries are immutable and hold only shapes (per-realm, no pages' objects), so compiled code shared between pages stays safe; see [PropIC]. */
    @JvmField var ics: Array<PropIC?> = NO_ICS
    var isClassConstructor = false
    private var ctorState = 0
    /** [Closure.isConstructor] without the string comparison each time (kind and isClassConstructor are final once the code is built). */
    fun canConstruct(c: Closure): Boolean { var s = ctorState; if (s == 0) { s = if (c.isConstructor) 1 else 2; ctorState = s }; return s == 1 }
    var derived = false
    var hasSimpleParams = true
    var usesThis = false
    var fileName = "script"
    /** The whole script's source text (shared, not copied) and call sites as (pc after the call op, callee start, callee end) in it: error messages only. */
    var script: String? = null
    var callSites: IntArray = EMPTY
    /** Set on a module's top-level code ([Modules.compile]): what the source says about its graph. Null for scripts and functions. */
    var module: ModuleInfo? = null
    override fun toString() = "FunctionCode($name)"
    /** [lines] holds (pc, line, col) triples in pc order: the source position of the code from that pc on. Read only for error reports. */
    private fun posIndex(pc: Int): Int { var lo = 0; var hi = lines.size / 3 - 1; var best = -1; while (lo <= hi) { val m = (lo + hi) ushr 1; if (lines[m * 3] <= pc) { best = m; lo = m + 1 } else hi = m - 1 }; return best }
    fun lineAt(pc: Int): Int = posIndex(pc).let { if (it < 0) 0 else lines[it * 3 + 1] }
    fun colAt(pc: Int): Int = posIndex(pc).let { if (it < 0) 0 else lines[it * 3 + 2] }
    /** Source text of the callee of the call op ending at [pcAfter] ("el.replaceChildren"), shortened; null if unknown. */
    fun calleeText(pcAfter: Int, stripNew: Boolean = false): String? {
        val src = script ?: return null
        var i = 0
        while (i + 2 < callSites.size) {
            if (callSites[i] == pcAfter) {
                val a = callSites[i + 1]; val b = callSites[i + 2]
                if (a < 0 || b > src.length || a >= b) return null
                val raw = src.substring(a, b).let { if (stripNew) it.removePrefix("new ") else it }
                return CallPrinter.print(raw) ?: app.palladium.engine.css.Scan.collapseWs(raw).let { if (it.length > 60) it.take(57) + "..." else it }
            }
            i += 3
        }
        return null
    }
    companion object { private val EMPTY = IntArray(0); private val NO_ICS = arrayOfNulls<PropIC>(0) }
}

/** A tagged template's strings; its template object is made once per realm and kept by the realm ([Realm.templateObject]): compiled code is shared between pages ([CompiledScripts]) and must not point at a page's realm. */
class TemplateSite(val cooked: List<String?>, val raw: List<String>)
class RegexSite(val pattern: String, val flags: String)

/**
 * Opcode histogram of the interpreter loop. [OP_PROFILE] is a compile-time constant: flip it to true and rebuild to profile (a dump of the
 * counts goes to stderr at exit); with false the branch in [VM.loop] is removed by the compiler, so the shipped loop pays nothing.
 */
const val OP_PROFILE = false
object OpProfile {
    @JvmField val counts = LongArray(256)
    /** Set by a worker's task while it runs: its ops are counted again in [wcounts] (a worker's computation as a repeatable number of ops). */
    @JvmField var worker = false
    @JvmField val wcounts = LongArray(256)
    @JvmField var cold = 0L
    @JvmField var runNanos = 0L
    @JvmField var calls = LongArray(8)   // 0 closure inline, 1 native, 2 bound, 3 other; 4 args total for closure calls
    @JvmField var props = LongArray(8)   // 0 get own hit, 1 get proto hit depth 1, 2 depth 2+, 3 miss, 4 set existing, 5 set new, 6 get on primitive
    @JvmField val natives = HashMap<String, Long>()
    @JvmField val nativeNanos = HashMap<String, Long>()
    @JvmField val pairs = LongArray(256 * 256)
    @JvmField val triples = HashMap<Int, Long>()
    private var prev = 0; private var prev2 = 0
    fun count(op: Int) { counts[op]++; if (worker) wcounts[op]++; pairs[prev * 256 + op]++; if (prev2 != 0) triples.merge((prev2 shl 16) or (prev shl 8) or op, 1L, Long::plus); prev2 = prev; prev = op }
    init { if (OP_PROFILE) Runtime.getRuntime().addShutdownHook(Thread { dump() }) }
    fun dump() {
        val names = Op::class.java.declaredFields.filter { it.type == Int::class.javaPrimitiveType }.associate { it.getInt(null) to it.name }
        val total = counts.sum()
        System.err.println("---- opcode histogram: $total ops, cold-dispatched $cold; time inside outermost VM.run (JS incl. natives called, nested layouts): ${runNanos / 1_000_000} ms")
        val wt = wcounts.sum()
        if (wt > 0) { System.err.println("---- worker tasks: $wt ops"); wcounts.withIndex().filter { it.value > 0 }.sortedByDescending { it.value }.take(30).forEach { System.err.println("w %5.1f%% %12d %s".format(it.value * 100.0 / wt, it.value, names[it.index] ?: it.index)) } }
        counts.withIndex().filter { it.value > 0 }.sortedByDescending { it.value }.take(45).forEach { System.err.println("%5.1f%% %12d %s".format(it.value * 100.0 / total, it.value, names[it.index] ?: it.index)) }
        pairs.withIndex().filter { it.value > 0 }.sortedByDescending { it.value }.take(40).forEach { System.err.println("pair %5.1f%% %s %s".format(it.value * 100.0 / total, names[it.index / 256], names[it.index % 256])) }
        triples.entries.sortedByDescending { it.value }.take(30).forEach { System.err.println("triple %5.1f%% %s %s %s".format(it.value * 100.0 / total, names[(it.key shr 16) and 255], names[(it.key shr 8) and 255], names[it.key and 255])) }
        nativeNanos.entries.sortedByDescending { it.value }.take(25).forEach { System.err.println("nativetime %7d ms %s".format(it.value / 1_000_000, it.key)) }
        natives.entries.sortedByDescending { it.value }.take(25).forEach { System.err.println("native %9d %s".format(it.value, it.key)) }
        System.err.println("calls: closure=${calls[0]} native=${calls[1]} bound=${calls[2]} other=${calls[3]} closureArgs=${calls[4]}")
        System.err.println("get: icHit=${props[0]} icMiss=${props[3]} (dictionary receiver ${props[1]}, primitive ${props[2]}, site had entries ${props[7]}); set: icHitExisting=${props[4]} icHitAdd=${props[5]} icMiss=${props[6]}")
    }
}
