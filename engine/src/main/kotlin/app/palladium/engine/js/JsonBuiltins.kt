package app.palladium.engine.js

object JsonBuiltins {
    fun install(r: Realm) = with(r) {
        val J = JSObject(objectProto); global.defineData("JSON", J, PWC); J.defineData(symToStringTag, "JSON", PC)
        method(J, "parse", 2) { _, a, _ ->
            val text = JS.toString(a.arg(0))
            val v = JsonParser(r, text).parseTop()
            val reviver = a.arg(1)
            if (JS.isCallable(reviver)) { val root = JSObject(objectProto); root.defineData("", v, PWEC); internalize(r, root, "", reviver as JSObject) } else v
        }
        method(J, "stringify", 3) { _, a, _ -> stringify(r, a.arg(0), a.arg(1), a.arg(2)) }
        method(J, "rawJSON", 1) { _, a, _ -> val o = JSObject(null); o.defineData("rawJSON", JS.toString(a.arg(0)), PE); o.preventExtensions(); o }
        method(J, "isRawJSON", 1) { _, _, _ -> false }
    }

    private fun internalize(r: Realm, holder: JSObject, key: String, reviver: JSObject): Any? {
        val v = holder.get(key, holder)
        if (v is JSObject) {
            if (ArrayBuiltins.isArray(v)) {
                val len = r.lengthOf(v)
                for (i in 0 until len) { val nv = internalize(r, v, i.toString(), reviver); if (nv === Undefined) v.delete(i.toString()) else v.defineOwnProperty(i.toString(), Desc(nv, writable = true, enumerable = true, configurable = true)) }
            } else {
                for (k in v.ownKeys().filterIsInstance<String>().filter { v.getOwnProperty(it)?.enumerable == true }) { val nv = internalize(r, v, k, reviver); if (nv === Undefined) v.delete(k) else v.defineOwnProperty(k, Desc(nv, writable = true, enumerable = true, configurable = true)) }
            }
        }
        return r.call(reviver, holder, arrayOf(key, v))
    }

    class JsonParser(val r: Realm, val s: String) {
        var i = 0
        fun err(): Nothing = throw r.syntaxError(if (i >= s.length) "Unexpected end of JSON input" else "Unexpected token '${s[i]}', \"${s.take(30)}\" is not valid JSON")
        fun ws() { while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++ }
        fun parseTop(): Any? { ws(); val v = value(); ws(); if (i < s.length) err(); return v }
        fun value(): Any? {
            if (i >= s.length) err()
            return when (s[i]) {
                '{' -> obj(); '[' -> arr(); '"' -> str()
                't' -> lit("true", true); 'f' -> lit("false", false); 'n' -> lit("null", JSNull)
                else -> num()
            }
        }
        fun lit(w: String, v: Any?): Any? { if (!s.startsWith(w, i)) err(); i += w.length; return v }
        fun num(): Double {
            val st = i
            if (i < s.length && s[i] == '-') i++
            if (i < s.length && s[i] == '0') i++ else { if (i >= s.length || !s[i].isDigit()) err(); while (i < s.length && s[i].isDigit()) i++ }
            if (i < s.length && s[i] == '.') { i++; if (i >= s.length || !s[i].isDigit()) err(); while (i < s.length && s[i].isDigit()) i++ }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) { i++; if (i < s.length && (s[i] == '+' || s[i] == '-')) i++; if (i >= s.length || !s[i].isDigit()) err(); while (i < s.length && s[i].isDigit()) i++ }
            return s.substring(st, i).toDouble()
        }
        fun str(): String {
            i++
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) err()
                val c = s[i]
                if (c == '"') { i++; return sb.toString() }
                if (c < ' ') err()
                if (c == '\\') {
                    i++; if (i >= s.length) err()
                    when (s[i]) {
                        '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000c'); 'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t')
                        'u' -> { if (i + 5 > s.length) err(); val h = s.substring(i + 1, i + 5).toIntOrNull(16) ?: err(); sb.append(h.toChar()); i += 4 }
                        else -> err()
                    }
                    i++; continue
                }
                // fast run
                val st = i
                while (i < s.length && s[i] != '"' && s[i] != '\\' && s[i] >= ' ') i++
                sb.append(s, st, i)
            }
        }
        fun arr(): JSArray {
            i++; val a = r.newArray(); ws()
            if (i < s.length && s[i] == ']') { i++; return a }
            while (true) { ws(); a.dense.add(value()); ws(); if (i >= s.length) err(); if (s[i] == ',') { i++; continue }; if (s[i] == ']') { i++; return a }; err() }
        }
        fun obj(): JSObject {
            i++; val o = JSObject(r.objectProto); ws()
            if (i < s.length && s[i] == '}') { i++; return o }
            while (true) {
                ws(); if (i >= s.length || s[i] != '"') err()
                val k = str(); ws(); if (i >= s.length || s[i] != ':') err(); i++; ws()
                val v = value()
                if (k == "__proto__") o.defineOwnProperty(k, Desc(v, writable = true, enumerable = true, configurable = true)) else { val ai = JS.arrayIndex(k); o.ownProp(k)?.let { it.value = v } ?: o.defineOwnProperty(k, Desc(v, writable = true, enumerable = true, configurable = true)) }
                ws(); if (i >= s.length) err()
                if (s[i] == ',') { i++; continue }
                if (s[i] == '}') { i++; return o }
                err()
            }
        }
    }

    fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2); sb.append('"')
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '"' -> sb.append("\\\""); c == '\\' -> sb.append("\\\\")
                c == '\b' -> sb.append("\\b"); c == '\u000c' -> sb.append("\\f"); c == '\n' -> sb.append("\\n"); c == '\r' -> sb.append("\\r"); c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append("\\u").append("%04x".format(c.code))
                Character.isHighSurrogate(c) -> if (i + 1 < s.length && Character.isLowSurrogate(s[i + 1])) { sb.append(c).append(s[i + 1]); i++ } else sb.append("\\u").append("%04x".format(c.code))
                Character.isLowSurrogate(c) -> sb.append("\\u").append("%04x".format(c.code))
                else -> sb.append(c)
            }
            i++
        }
        sb.append('"')
        return sb.toString()
    }

    fun stringify(r: Realm, value: Any?, replacer: Any?, space: Any?): Any? {
        var replacerFn: JSObject? = null
        var propList: List<String>? = null
        if (JS.isCallable(replacer)) replacerFn = replacer as JSObject
        else if (ArrayBuiltins.isArray(replacer)) {
            val l = LinkedHashSet<String>()
            val arr = replacer as JSObject
            for (k in 0 until r.lengthOf(arr)) {
                val v = arr.get(k.toString(), arr)
                val item = when (v) { is String -> v; is Double -> JSNumber.toString(v); is JSBoxed -> if (v.value is String || v.value is Double) JS.toString(v) else null; else -> null }
                if (item != null) l.add(item)
            }
            propList = l.toList()
        }
        var sp = space
        if (sp is JSBoxed && (sp.value is Double || sp.value is String)) sp = if (sp.value is Double) JS.toNumber(sp) else JS.toString(sp)
        val gap = when (sp) { is Double -> " ".repeat(minOf(10, maxOf(0, JS.toIntegerOrInfinity(sp).toInt()))); is String -> sp.take(10); else -> "" }
        val stack = java.util.IdentityHashMap<JSObject, Boolean>()
        fun ser(holder: JSObject, key: String, v0: Any?, indent: String): String? {
            var v = v0
            if (v is JSObject || v is java.math.BigInteger) {
                val tj = r.vm.getProp(v, "toJSON")
                if (JS.isCallable(tj)) v = r.call(tj, v, arrayOf(key))
            }
            if (replacerFn != null) v = r.call(replacerFn, holder, arrayOf(key, v))
            if (v is JSBoxed) v = when (v.value) { is Double -> JS.toNumber(v); is String -> JS.toString(v); is Boolean -> v.value; is java.math.BigInteger -> v.value; else -> v }
            return when (v) {
                JSNull -> "null"; true -> "true"; false -> "false"
                is String -> quote(v)
                is Double -> if (v.isFinite()) JSNumber.toString(v) else "null"
                is java.math.BigInteger -> throw r.typeError("Do not know how to serialize a BigInt")
                is JSObject -> {
                    if (v.isCallable) return null
                    if (v.getOwnProperty("rawJSON") != null && !v.isExtensible() && v.proto == null) return JS.toString(v.get("rawJSON", v))
                    if (stack.containsKey(v)) throw r.typeError("Converting circular structure to JSON")
                    if (stack.size >= 5000) throw r.rangeError("Maximum call stack size exceeded")   // like engines with a real stack; also keeps the nested string building from going quadratic
                    stack[v] = true
                    val stepback = indent; val ind = indent + gap
                    val res = if (ArrayBuiltins.isArray(v)) {
                        val len = r.lengthOf(v)
                        val parts = ArrayList<String>()
                        for (i in 0 until len) { r.poll(); parts.add(ser(v, i.toString(), v.get(i.toString(), v), ind) ?: "null") }
                        if (parts.isEmpty()) "[]" else if (gap.isEmpty()) "[" + parts.joinToString(",") + "]" else "[\n$ind" + parts.joinToString(",\n$ind") + "\n$stepback]"
                    } else {
                        val keys = propList ?: v.ownKeys().filterIsInstance<String>().filter { v.getOwnProperty(it)?.enumerable == true }
                        val parts = ArrayList<String>()
                        for (k in keys) { val s = ser(v, k, v.get(k, v), ind) ?: continue; parts.add(quote(k) + (if (gap.isEmpty()) ":" else ": ") + s) }
                        if (parts.isEmpty()) "{}" else if (gap.isEmpty()) "{" + parts.joinToString(",") + "}" else "{\n$ind" + parts.joinToString(",\n$ind") + "\n$stepback}"
                    }
                    stack.remove(v)
                    res
                }
                else -> null
            }
        }
        val wrapper = JSObject(r.objectProto); wrapper.defineData("", value, PWEC)
        return ser(wrapper, "", value, "") ?: Undefined
    }
}
