package app.palladium.engine.js

import java.math.BigInteger

// ---------------------------------------------------------------- definition helpers
fun Realm.method(o: JSObject, name: String, len: Int, impl: NativeImpl): NativeFunction { val f = native(name, len, impl); o.defineData(name, f, PWC); return f }
fun Realm.method(o: JSObject, key: JSSymbol, name: String, len: Int, impl: NativeImpl): NativeFunction { val f = native(name, len, impl); o.defineData(key, f, PWC); return f }
fun Realm.getter(o: JSObject, name: Any, impl: NativeImpl) { val n = if (name is JSSymbol) "get [${name.description}]" else "get $name"; o.defineAccessor(name, native(n, 0, impl), Undefined, PC) }
fun Realm.accessor(o: JSObject, name: String, g: NativeImpl, s: NativeImpl) { o.defineAccessor(name, native("get $name", 0, g), native("set $name", 1, s), PC) }
fun Realm.ctor(name: String, len: Int, proto: JSObject, impl: NativeImpl): NativeFunction {
    val c = nativeCtor(name, len, impl)
    c.defineData("prototype", proto, 0)
    proto.defineData("constructor", c, PWC)
    global.defineData(name, c, PWC)
    return c
}
fun Realm.toObj(v: Any?, what: String): JSObject { if (JS.isNullish(v)) throw typeError("Cannot convert undefined or null to object"); return JS.toObject(v) }
fun Realm.fnArg(v: Any?, what: String): JSObject { if (!JS.isCallable(v)) throw typeError("${defaultCallSite(v)} is not a function"); return v as JSObject }
fun Realm.fromDescriptor(o: Any?): Desc {
    if (o !is JSObject) throw typeError("Property description must be an object: ${JS.toStringSafe(o)}")
    val d = Desc()
    if (o.hasProperty("enumerable")) d.enumerable = JS.toBoolean(o.get("enumerable", o))
    if (o.hasProperty("configurable")) d.configurable = JS.toBoolean(o.get("configurable", o))
    if (o.hasProperty("value")) d.value = o.get("value", o)
    if (o.hasProperty("writable")) d.writable = JS.toBoolean(o.get("writable", o))
    if (o.hasProperty("get")) { val g = o.get("get", o); if (g !== Undefined && !JS.isCallable(g)) throw typeError("Getter must be a function: ${JS.toStringSafe(g)}"); d.get = g }
    if (o.hasProperty("set")) { val s = o.get("set", o); if (s !== Undefined && !JS.isCallable(s)) throw typeError("Setter must be a function: ${JS.toStringSafe(s)}"); d.set = s }
    if ((d.get != null || d.set != null) && (d.value != null || d.writable != null)) throw typeError("Invalid property descriptor. Cannot both specify accessors and a value or writable attribute, #<Object>")
    return d
}
fun Realm.toDescriptorObject(p: Prop?): Any? {
    if (p == null) return Undefined
    val o = JSObject(objectProto)
    if (p.isAccessor) { o.put("get", p.getter ?: Undefined); o.put("set", p.setter ?: Undefined) }
    else { o.put("value", p.value); o.put("writable", p.writable) }
    o.put("enumerable", p.enumerable); o.put("configurable", p.configurable)
    return o
}
fun Realm.createListFromArrayLike(v: Any?): Array<Any?> {
    if (v is JSArray && v.sparseLength < 0) return Array(v.dense.size) { val x = v.dense[it]; if (x === Hole) Undefined else x }
    if (v !is JSObject) throw typeError("CreateListFromArrayLike called on non-object")
    val n = JS.toLength(v.get("length", v)).toInt()
    return Array(n) { v.get(it.toString(), v) }
}
fun Realm.lengthOf(o: JSObject): Long = if (o is JSArray) o.length else JS.toLength(o.get("length", o))

object Builtins {
    fun install(r: Realm) {
        with(r) {
            installObject(r)
            installFunction(r)
            installSymbol(r)
            installErrors(r)
            installGlobals(r)
            installBoolean(r)
            installIterators(r)
            ArrayBuiltins.install(r)
            StringBuiltins.install(r)
            NumberBuiltins.install(r)
            JsonBuiltins.install(r)
            DateBuiltins.install(r)
            RegExpBuiltins.install(r)
            CollectionBuiltins.install(r)
            PromiseBuiltins.install(r)
            ProxyReflect.install(r)
            TypedArrays.install(r)
            IntlBuiltins.install(r)
            global.defineData("globalThis", global, PWC)
        }
    }

    private fun installObject(r: Realm) = with(r) {
        val proto = objectProto
        val O = ctor("Object", 1, proto) { _, a, nt ->
            if (nt != null && nt !== objectCtor) ordinaryCreateFromConstructor(nt, objectProto)
            else { val v = a.arg(0); if (JS.isNullish(v)) JSObject(objectProto) else JS.toObject(v) }
        }
        objectCtor = O
        method(proto, "hasOwnProperty", 1) { t, a, _ -> val k = JS.toPropertyKey(a.arg(0)); toObj(t, "Object.prototype.hasOwnProperty").hasOwn(k) }
        method(proto, "isPrototypeOf", 1) { t, a, _ -> val v = a.arg(0); if (v !is JSObject) false else { val o = toObj(t, "isPrototypeOf"); var p = v.getProto(); var res = false; while (p != null) { if (p === o) { res = true; break }; p = p.getProto() }; res } }
        method(proto, "propertyIsEnumerable", 1) { t, a, _ -> toObj(t, "propertyIsEnumerable").isEnumerableOwn(JS.toPropertyKey(a.arg(0))) }
        method(proto, "toString", 0) { t, _, _ -> objectToString(r, t) }
        method(proto, "toLocaleString", 0) { t, _, _ -> val o = toObj(t, "toLocaleString"); call(o.get("toString", t), t, NO_ARGS) }
        method(proto, "valueOf", 0) { t, _, _ -> toObj(t, "valueOf") }
        accessor(proto, "__proto__", { t, _, _ -> toObj(t, "__proto__").getProto() ?: JSNull }, { t, a, _ -> val v = a.arg(0); if (t is JSObject && (v is JSObject || v === JSNull)) { if (!t.setProto(v as? JSObject)) throw typeError("Object.prototype.__proto__ setter failed") }; Undefined })
        method(proto, "__defineGetter__", 2) { t, a, _ -> toObj(t, "").defineOwnProperty(JS.toPropertyKey(a.arg(0)), Desc(get = fnArg(a.arg(1), ""), enumerable = true, configurable = true), true); Undefined }
        method(proto, "__defineSetter__", 2) { t, a, _ -> toObj(t, "").defineOwnProperty(JS.toPropertyKey(a.arg(0)), Desc(set = fnArg(a.arg(1), ""), enumerable = true, configurable = true), true); Undefined }
        method(proto, "__lookupGetter__", 1) { t, a, _ -> var o: JSObject? = toObj(t, ""); val k = JS.toPropertyKey(a.arg(0)); var res: Any? = Undefined; while (o != null) { val p = o.getOwnProperty(k); if (p != null) { if (p.isAccessor) res = p.getter; break }; o = o.getProto() }; res }
        method(proto, "__lookupSetter__", 1) { t, a, _ -> var o: JSObject? = toObj(t, ""); val k = JS.toPropertyKey(a.arg(0)); var res: Any? = Undefined; while (o != null) { val p = o.getOwnProperty(k); if (p != null) { if (p.isAccessor) res = p.setter; break }; o = o.getProto() }; res }

        method(O, "keys", 1) { _, a, _ -> newArray(enumerableOwn(r, toObj(a.arg(0), "Object.keys"), 0)) }
        method(O, "values", 1) { _, a, _ -> newArray(enumerableOwn(r, toObj(a.arg(0), "Object.values"), 1)) }
        method(O, "entries", 1) { _, a, _ -> newArray(enumerableOwn(r, toObj(a.arg(0), "Object.entries"), 2)) }
        method(O, "assign", 2) { _, a, _ ->
            val to = toObj(a.arg(0), "Object.assign")
            for (i in 1 until a.size) {
                val src = a[i]; if (JS.isNullish(src)) continue
                val from = JS.toObject(src)
                for (k in from.ownKeys()) { if (from.isEnumerableOwn(k)) { if (!to.set(k, from.get(k, from), to)) throw typeError("Cannot assign to read only property '${JS.toStringSafe(k)}'") } }
            }
            to
        }
        method(O, "create", 2) { _, a, _ ->
            val p = a.arg(0); if (p !is JSObject && p !== JSNull) throw typeError("Object prototype may only be an Object or null: ${JS.toStringSafe(p)}")
            val o = JSObject(p as? JSObject)
            val props = a.arg(1); if (props !== Undefined) defineProperties(r, o, props)
            o
        }
        method(O, "defineProperty", 3) { _, a, _ -> val o = a.arg(0); if (o !is JSObject) throw typeError("Object.defineProperty called on non-object"); o.defineOwnProperty(JS.toPropertyKey(a.arg(1)), fromDescriptor(a.arg(2)), true); o }
        method(O, "defineProperties", 2) { _, a, _ -> val o = a.arg(0); if (o !is JSObject) throw typeError("Object.defineProperties called on non-object"); defineProperties(r, o, a.arg(1)); o }
        method(O, "getOwnPropertyDescriptor", 2) { _, a, _ -> val o = JS.toObject(a.arg(0)); toDescriptorObject(o.getOwnProperty(JS.toPropertyKey(a.arg(1)))) }
        method(O, "getOwnPropertyDescriptors", 1) { _, a, _ -> val o = JS.toObject(a.arg(0)); val res = JSObject(objectProto); for (k in o.ownKeys()) { val d = toDescriptorObject(o.getOwnProperty(k)); if (d !== Undefined) res.defineOwnProperty(k, Desc(d, writable = true, enumerable = true, configurable = true)) }; res }
        method(O, "getOwnPropertyNames", 1) { _, a, _ -> newArray(JS.toObject(a.arg(0)).ownKeys().filter { it is String }) }
        method(O, "getOwnPropertySymbols", 1) { _, a, _ -> newArray(JS.toObject(a.arg(0)).ownKeys().filter { it is JSSymbol }) }
        method(O, "getPrototypeOf", 1) { _, a, _ -> JS.toObject(a.arg(0)).getProto() ?: JSNull }
        method(O, "setPrototypeOf", 2) { _, a, _ ->
            val o = a.arg(0); val p = a.arg(1)
            if (JS.isNullish(o)) throw typeError("Object.setPrototypeOf called on null or undefined")
            if (p !is JSObject && p !== JSNull) throw typeError("Object prototype may only be an Object or null: ${JS.toStringSafe(p)}")
            if (o is JSObject && !o.setProto(p as? JSObject)) throw typeError(if (o.extensible) "Cyclic __proto__ value" else "${objectLabel(o)} is not extensible")
            o
        }
        method(O, "freeze", 1) { _, a, _ -> val o = a.arg(0); if (o is JSObject) { if (o is TypedArrayLike && lengthOf(o) > 0) throw typeError("Cannot freeze array buffer views with elements"); freeze(o) }; o }
        method(O, "isFrozen", 1) { _, a, _ -> val o = a.arg(0); if (o !is JSObject) true else !o.isExtensible() && o.ownKeys().all { k -> val p = o.getOwnProperty(k)!!; !p.configurable && (p.isAccessor || !p.writable) } }
        method(O, "seal", 1) { _, a, _ -> val o = a.arg(0); if (o is JSObject) seal(o); o }
        method(O, "isSealed", 1) { _, a, _ -> val o = a.arg(0); if (o !is JSObject) true else !o.isExtensible() && o.ownKeys().all { k -> !o.getOwnProperty(k)!!.configurable } }
        method(O, "preventExtensions", 1) { _, a, _ -> val o = a.arg(0); if (o is JSObject && !o.preventExtensions()) throw typeError("Cannot prevent extensions"); o }
        method(O, "isExtensible", 1) { _, a, _ -> val o = a.arg(0); o is JSObject && o.isExtensible() }
        method(O, "is", 2) { _, a, _ -> JS.sameValue(a.arg(0), a.arg(1)) }
        method(O, "hasOwn", 2) { _, a, _ -> JS.toObject(a.arg(0)).hasOwn(JS.toPropertyKey(a.arg(1))) }
        method(O, "fromEntries", 1) { _, a, _ ->
            val o = JSObject(objectProto)
            vm.iterate(a.arg(0)) { e -> if (e !is JSObject) throw typeError("Iterator value ${JS.toStringSafe(e)} is not an entry object"); o.defineOwnProperty(JS.toPropertyKey(vm.getElem(e, 0.0)), Desc(vm.getElem(e, 1.0), writable = true, enumerable = true, configurable = true)); true }
            o
        }
        method(O, "groupBy", 2) { _, a, _ ->
            val fn = fnArg(a.arg(1), "callback"); val o = JSObject(null); var i = 0.0
            vm.iterate(a.arg(0)) { v -> val k = JS.toPropertyKey(call(fn, Undefined, arrayOf(v, i++))); val arr = (o.getOwnData(k) as? JSArray) ?: newArray().also { o.defineData(k, it, PWEC) }; arr.dense.add(v); true }
            o
        }
    }

    fun objectToString(r: Realm, t: Any?): String {
        if (t === Undefined) return "[object Undefined]"
        if (t === JSNull) return "[object Null]"
        val o = JS.toObject(t)
        val builtinTag = when (o) {
            is JSArray -> "Array"; is JSArguments -> "Arguments"; is JSFunctionBase -> "Function"; is JSError -> "Error"
            is JSBoxed -> when (o.value) { is String -> "String"; is Double -> "Number"; is Boolean -> "Boolean"; else -> "Object" }
            else -> if (o.className == "Date" || o.className == "RegExp") o.className else if (o.isCallable) "Function" else "Object"
        }
        val tag = o.get(r.symToStringTag, o)
        return "[object ${if (tag is String) tag else builtinTag}]"
    }

    /** kind 0 keys, 1 values, 2 entries */
    fun enumerableOwn(r: Realm, o: JSObject, kind: Int): List<Any?> {
        if (o is JSArray && o.sparseLength < 0 && o.propCount == 0) {
            val out = ArrayList<Any?>(o.dense.size)
            for ((i, v) in o.dense.withIndex()) if (v !== Hole) out.add(when (kind) { 0 -> i.toString(); 1 -> v; else -> r.newArray(listOf(i.toString(), v)) })
            return out
        }
        val out = ArrayList<Any?>()
        for (k in o.ownKeys()) {
            if (k !is String) continue
            if (!o.isEnumerableOwn(k)) continue
            out.add(when (kind) { 0 -> k; 1 -> o.get(k, o); else -> r.newArray(listOf(k, o.get(k, o))) })
        }
        return out
    }

    fun defineProperties(r: Realm, o: JSObject, props: Any?) {
        val p = JS.toObject(props)
        val descs = ArrayList<Pair<Any, Desc>>()
        for (k in p.ownKeys()) { if (p.isEnumerableOwn(k)) descs.add(k to r.fromDescriptor(p.get(k, p))) }
        for ((k, d) in descs) o.defineOwnProperty(k, d, true)
    }

    private fun installFunction(r: Realm) = with(r) {
        val fp = functionProto
        fp.defineData("length", 0.0, PC); fp.defineData("name", "", PC)
        val F = ctor("Function", 1, fp) { _, a, nt -> createDynamicFunction(r, a, "normal", nt) }
        // %ThrowTypeError%: the poison pill of strict functions' `caller`/`arguments` and strict arguments objects' `callee`
        val tte = native("", 0) { _, _, _ -> throw typeError("'caller', 'callee', and 'arguments' properties may not be accessed on strict mode functions or arguments objects for calls to them") }
        tte.defineData("length", 0.0, 0); tte.defineData("name", "", 0); tte.preventExtensions()
        slots["%ThrowTypeError%"] = tte
        // Function.prototype.caller / arguments: undefined for sloppy functions, a TypeError for strict ones, arrows, classes and builtins
        val callerGet = native("get", 0) { t, _, _ -> if (t is Closure && !t.code.strict && !t.code.isArrow && !t.code.isGenerator && !t.code.isAsync) Undefined else throw typeError("'caller', 'callee', and 'arguments' properties may not be accessed on strict mode functions or arguments objects for calls to them") }
        val callerSet = native("set", 1) { t, _, _ -> if (t is Closure && !t.code.strict && !t.code.isArrow && !t.code.isGenerator && !t.code.isAsync) Undefined else throw typeError("'caller', 'callee', and 'arguments' properties may not be accessed on strict mode functions or arguments objects for calls to them") }
        fp.defineAccessor("caller", callerGet, callerSet, PC); fp.defineAccessor("arguments", callerGet, callerSet, PC)
        method(fp, "call", 1) { t, a, _ -> call(t, a.arg(0), if (a.size > 1) a.copyOfRange(1, a.size) else NO_ARGS) }
        method(fp, "apply", 2) { t, a, _ -> val args = a.arg(1); call(t, a.arg(0), if (JS.isNullish(args)) NO_ARGS else createListFromArrayLike(args)) }
        method(fp, "bind", 1) { t, a, _ ->
            if (!JS.isCallable(t)) throw typeError("Bind must be called on a function")
            val target = t as JSObject
            val bf = BoundFunction(target.getProto(), target, a.arg(0), if (a.size > 1) a.copyOfRange(1, a.size) else NO_ARGS)
            bf.realm = r
            var len = 0.0
            if (target.getOwnProperty("length") != null) { val l = target.get("length", target); if (l is Double) len = if (l.isInfinite()) (if (l > 0) l else 0.0) else maxOf(0.0, JS.toIntegerOrInfinity(l) - (a.size - 1).coerceAtLeast(0)) }
            bf.defineData("length", len, PC)
            val nm = target.get("name", target)
            bf.defineData("name", "bound " + (if (nm is String) nm else ""), PC)
            bf
        }
        method(fp, "toString", 0) { t, _, _ ->
            when (t) {
                is Closure -> t.code.source.takeUnless { t.code.fileName.endsWith("-prelude.js") }.orEmpty().ifEmpty { "function ${t.debugName()}() { [native code] }" }
                is BoundFunction -> "function () { [native code] }"
                is JSFunctionBase -> "function ${(t.getOwnData("name") as? String) ?: ""}() { [native code] }".replace("function () {", "function () {")
                is JSObject -> if (t.isCallable) "function () { [native code] }" else throw typeError("Function.prototype.toString requires that 'this' be a Function")
                else -> throw typeError("Function.prototype.toString requires that 'this' be a Function")
            }
        }
        hasInstanceDefault = method(fp, symHasInstance, "[Symbol.hasInstance]", 1) { t, a, _ -> ordinaryHasInstance(t, a.arg(0)) }
        fp.setOwnFlags(symHasInstance, 0)
        // GeneratorFunction etc. constructors (not global)
        val gf = nativeCtor("GeneratorFunction", 1) { _, a, nt -> createDynamicFunction(r, a, "generator", nt) }
        gf.setProto(F); gf.defineData("prototype", generatorFunctionProto, 0); generatorFunctionProto.defineData("constructor", gf, PC)
        generatorFunctionProto.defineData("prototype", generatorProto, PC)
        generatorFunctionProto.defineData(symToStringTag, "GeneratorFunction", PC)
        val af = nativeCtor("AsyncFunction", 1) { _, a, nt -> createDynamicFunction(r, a, "async", nt) }
        af.setProto(F); af.defineData("prototype", asyncFunctionProto, 0); asyncFunctionProto.defineData("constructor", af, PC)
        asyncFunctionProto.defineData(symToStringTag, "AsyncFunction", PC)
        val agf = nativeCtor("AsyncGeneratorFunction", 1) { _, a, nt -> createDynamicFunction(r, a, "asyncgen", nt) }
        agf.setProto(F); agf.defineData("prototype", asyncGeneratorFunctionProto, 0); asyncGeneratorFunctionProto.defineData("constructor", agf, PC)
        asyncGeneratorFunctionProto.defineData("prototype", asyncGeneratorProto, PC)
        asyncGeneratorFunctionProto.defineData(symToStringTag, "AsyncGeneratorFunction", PC)
    }

    fun createDynamicFunction(r: Realm, a: Array<Any?>, kind: String, nt: JSObject?): Any? {
        val params = if (a.size > 1) a.copyOfRange(0, a.size - 1).joinToString(",") { JS.toString(it) } else ""
        val body = if (a.isNotEmpty()) JS.toString(a[a.size - 1]) else ""
        val head = when (kind) { "generator" -> "function*"; "async" -> "async function"; "asyncgen" -> "async function*"; else -> "function" }
        val src = "($head anonymous($params\n) {\n$body\n})"
        JsDebug.evalSource?.invoke(src)
        val prog = try { Parser(src).parseProgram() } catch (e: SyntaxErrorEx) { throw r.syntaxError(e.text) }
        val an = Analyzer(prog); an.run()
        val code = try { Compiler(an, r.vm.evalOrigin()).compileProgram(prog) } catch (e: IllegalStateException) { throw r.syntaxError(e.message ?: "Syntax error") }
        val fn = r.vm.runProgram(code, r.global)
        if (fn is Closure) {
            fn.code.let { }
            if (nt != null) { val p = r.protoFromCtor(nt, fn.getProto()!!); if (p !== fn.getProto()) fn.setProto(p) }
        }
        return fn
    }

    private fun installSymbol(r: Realm) = with(r) {
        val proto = symbolProto
        val S = ctor("Symbol", 0, proto) { _, a, nt -> if (nt != null) throw typeError("Symbol is not a constructor"); JSSymbol(if (a.arg(0) === Undefined) null else JS.toString(a.arg(0))) }
        for ((n, s) in listOf("iterator" to symIterator, "asyncIterator" to symAsyncIterator, "hasInstance" to symHasInstance, "toPrimitive" to symToPrimitive, "toStringTag" to symToStringTag, "unscopables" to symUnscopables, "species" to symSpecies, "isConcatSpreadable" to symIsConcatSpreadable, "match" to symMatch, "matchAll" to symMatchAll, "replace" to symReplace, "search" to symSearch, "split" to symSplit))
            S.defineData(n, s, 0)
        method(S, "for", 1) { _, a, _ -> val k = JS.toString(a.arg(0)); symbolRegistry.getOrPut(k) { JSSymbol(k, k) } }
        method(S, "keyFor", 1) { _, a, _ -> val s = a.arg(0) as? JSSymbol ?: throw typeError("${JS.toStringSafe(a.arg(0))} is not a symbol"); s.registryKey ?: Undefined }
        fun thisSym(t: Any?): JSSymbol = t as? JSSymbol ?: (t as? JSBoxed)?.value as? JSSymbol ?: throw typeError("Symbol.prototype.toString requires that 'this' be a Symbol")
        method(proto, "toString", 0) { t, _, _ -> thisSym(t).toString() }
        method(proto, "valueOf", 0) { t, _, _ -> thisSym(t) }
        getter(proto, "description") { t, _, _ -> thisSym(t).description ?: Undefined }
        method(proto, symToPrimitive, "[Symbol.toPrimitive]", 1) { t, _, _ -> thisSym(t) }
        proto.setOwnFlags(symToPrimitive, PC)
        proto.defineData(symToStringTag, "Symbol", PC)
    }

    private fun installErrors(r: Realm) = with(r) {
        fun mk(name: String, proto: JSObject, parentCtor: JSObject?): NativeFunction {
            lateinit var c: NativeFunction
            c = ctor(name, 1, proto) { _, a, nt ->
                val e = JSError(protoFromCtor(nt ?: c, proto))
                val msg = a.arg(0)
                if (msg === Undefined) JsDebug.emptyError?.invoke(name, vm.currentFrame)
                if (msg !== Undefined) e.defineData("message", JS.toString(msg), PWC)
                val opts = a.arg(1)
                if (opts is JSObject && opts.hasProperty("cause")) e.defineData("cause", opts.get("cause", opts), PWC)
                setStack(e, "$name${if (msg !== Undefined) ": " + JS.toString(msg) else ""}")
                e
            }
            proto.defineData("name", name, PWC)
            proto.defineData("message", "", PWC)
            if (parentCtor != null) c.setProto(parentCtor)
            return c
        }
        val E = mk("Error", errorProto, null)
        method(errorProto, "toString", 0) { t, _, _ ->
            if (t !is JSObject) throw typeError("Error.prototype.toString called on non-object")
            val n = t.get("name", t).let { if (it === Undefined) "Error" else JS.toString(it) }
            val m = t.get("message", t).let { if (it === Undefined) "" else JS.toString(it) }
            if (n.isEmpty()) m else if (m.isEmpty()) n else "$n: $m"
        }
        method(E, "captureStackTrace", 1) { _, a, _ -> val o = a.arg(0); if (o is JSObject) setStack(o, JSException.describe(o)); Undefined }
        method(E, "isError", 1) { _, a, _ -> a.arg(0) is JSError }
        E.defineData("stackTraceLimit", 10.0, PWEC)
        mk("TypeError", typeErrorProto, E); mk("RangeError", rangeErrorProto, E); mk("ReferenceError", referenceErrorProto, E)
        mk("SyntaxError", syntaxErrorProto, E); mk("EvalError", evalErrorProto, E); mk("URIError", uriErrorProto, E)
        lateinit var agg: NativeFunction
        agg = ctor("AggregateError", 2, aggregateErrorProto) { _, a, nt ->
            val e = JSError(protoFromCtor(nt ?: agg, aggregateErrorProto))
            if (a.arg(1) !== Undefined) e.defineData("message", JS.toString(a.arg(1)), PWC)
            val list = ArrayList<Any?>(); vm.iterate(a.arg(0)) { list.add(it); true }
            e.defineData("errors", newArray(list), PWC)
            e
        }
        agg.setProto(E)
        aggregateErrorProto.defineData("name", "AggregateError", PWC); aggregateErrorProto.defineData("message", "", PWC)
    }

    private fun installGlobals(r: Realm) = with(r) {
        val g = global
        g.defineData("NaN", Double.NaN, 0); g.defineData("Infinity", Double.POSITIVE_INFINITY, 0); g.defineData("undefined", Undefined, 0)
        evalFn = method(g, "eval", 1) { _, a, _ ->
            // a Trusted Types TrustedScript (platform-prelude.js) is accepted as its text
            val src = a.arg(0).let { if (it is JSObject && ((it.get("constructor", it) as? JSObject)?.get("name", it) == "TrustedScript")) JS.toStringSafe(it) else it }
            if (src !is String) src
            else vm.indirectEval(src)
        }
        method(g, "parseInt", 2) { _, a, _ -> parseInt(JS.toString(a.arg(0)), a.arg(1)) }
        method(g, "parseFloat", 1) { _, a, _ -> parseFloat(JS.toString(a.arg(0))) }
        method(g, "isNaN", 1) { _, a, _ -> JS.toNumber(a.arg(0)).isNaN() }
        method(g, "isFinite", 1) { _, a, _ -> JS.toNumber(a.arg(0)).isFinite() }
        method(g, "encodeURIComponent", 1) { _, a, _ -> UriCodec.encode(JS.toString(a.arg(0)), "-_.!~*'()", r) }
        method(g, "encodeURI", 1) { _, a, _ -> UriCodec.encode(JS.toString(a.arg(0)), "-_.!~*'();/?:@&=+$,#", r) }
        method(g, "decodeURIComponent", 1) { _, a, _ -> UriCodec.decode(JS.toString(a.arg(0)), "", r) }
        method(g, "decodeURI", 1) { _, a, _ -> UriCodec.decode(JS.toString(a.arg(0)), ";/?:@&=+$,#", r) }
        method(g, "escape", 1) { _, a, _ -> val s = JS.toString(a.arg(0)); val sb = StringBuilder(); for (ch in s) { if (ch.isLetterOrDigit() && ch.code < 128 || ch in "@*_+-./") sb.append(ch) else if (ch.code < 256) sb.append("%" + "%02X".format(ch.code)) else sb.append("%u" + "%04X".format(ch.code)) }; sb.toString() }
        method(g, "unescape", 1) { _, a, _ -> val s = JS.toString(a.arg(0)); val sb = StringBuilder(); var i = 0; while (i < s.length) { val ch = s[i]; if (ch == '%' && i + 5 < s.length + 0 && s[i + 1] == 'u' && s.substring(i + 2, minOf(i + 6, s.length)).toIntOrNull(16) != null && i + 6 <= s.length) { sb.append(s.substring(i + 2, i + 6).toInt(16).toChar()); i += 6 } else if (ch == '%' && i + 3 <= s.length && s.substring(i + 1, i + 3).toIntOrNull(16) != null) { sb.append(s.substring(i + 1, i + 3).toInt(16).toChar()); i += 3 } else { sb.append(ch); i++ } }; sb.toString() }
    }

    fun parseInt(s0: String, radixV: Any?): Double {
        var s = s0.trim { it.isWhitespace() || it == ' ' || it == '﻿' || Character.isSpaceChar(it) }
        var sign = 1
        if (s.startsWith("-")) { sign = -1; s = s.substring(1) } else if (s.startsWith("+")) s = s.substring(1)
        var radix = JS.toInt32(radixV)
        var stripPrefix = true
        if (radix != 0) { if (radix < 2 || radix > 36) return Double.NaN; if (radix != 16) stripPrefix = false } else radix = 10
        if (stripPrefix && (s.startsWith("0x") || s.startsWith("0X"))) { s = s.substring(2); radix = 16 }
        var end = 0
        while (end < s.length && Character.digit(s[end], radix) >= 0 && s[end].code < 128) end++
        if (end == 0) return Double.NaN
        val digits = s.substring(0, end)
        val v = if (radix == 10 && digits.length > 15) digits.toDouble() else if (digits.length <= 10) digits.toLong(radix).toDouble() else BigInteger(digits, radix).toDouble()
        return sign * v
    }
    fun parseFloat(s0: String): Double {
        val s = s0.trimStart { it.isWhitespace() || it == ' ' || it == '﻿' || Character.isSpaceChar(it) }
        val n = s.length; var i = 0
        if (i < n && (s[i] == '+' || s[i] == '-')) i++
        if (s.startsWith("Infinity", i)) return if (s[0] == '-') Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
        val d0 = i; while (i < n && s[i] in '0'..'9') i++
        if (i > d0) { if (i < n && s[i] == '.') { i++; while (i < n && s[i] in '0'..'9') i++ } }
        else if (i + 1 < n && s[i] == '.' && s[i + 1] in '0'..'9') { i++; while (i < n && s[i] in '0'..'9') i++ }
        else return Double.NaN
        if (i < n && (s[i] == 'e' || s[i] == 'E')) { var j = i + 1; if (j < n && (s[j] == '+' || s[j] == '-')) j++; val e0 = j; while (j < n && s[j] in '0'..'9') j++; if (j > e0) i = j }
        return s.substring(0, i).toDouble()
    }

    private fun installBoolean(r: Realm) = with(r) {
        val B = ctor("Boolean", 1, booleanProto) { _, a, nt -> val v = JS.toBoolean(a.arg(0)); if (nt != null) JSBoxed(protoFromCtor(nt, booleanProto), v) else v }
        fun thisBool(t: Any?): Boolean = t as? Boolean ?: (t as? JSBoxed)?.value as? Boolean ?: throw typeError("Boolean.prototype method called on incompatible receiver")
        method(booleanProto, "toString", 0) { t, _, _ -> thisBool(t).toString() }
        method(booleanProto, "valueOf", 0) { t, _, _ -> thisBool(t) }
    }

    private fun installIterators(r: Realm) = with(r) {
        method(iteratorProto, symIterator, "[Symbol.iterator]", 0) { t, _, _ -> t }
        method(asyncIteratorProto, symAsyncIterator, "[Symbol.asyncIterator]", 0) { t, _, _ -> t }
        // Iterator global with helpers
        lateinit var iterCtorRef: NativeFunction
        val iterCtor = ctor("Iterator", 0, iteratorProto) { _, _, nt -> if (nt == null || nt === iterCtorRef) throw typeError("Abstract class Iterator not directly constructable"); ordinaryCreateFromConstructor(nt, iteratorProto) }
        iterCtorRef = iterCtor
        IteratorHelpers.install(r, iterCtor)
        // generators
        fun gen(t: Any?): JSGenerator = t as? JSGenerator ?: throw typeError("next method called on incompatible receiver ${JS.toStringSafe(t)}")
        method(generatorProto, "next", 1) { t, a, _ -> vm.resumeGenerator(gen(t), 0, a.arg(0)) }
        method(generatorProto, "return", 1) { t, a, _ -> vm.resumeGenerator(gen(t), 2, a.arg(0)) }
        method(generatorProto, "throw", 1) { t, a, _ -> vm.resumeGenerator(gen(t), 1, a.arg(0)) }
        generatorProto.defineData(symToStringTag, "Generator", PC)
        AsyncGenerators.install(r)
    }
}

object UriCodec {
    fun encode(s: String, unreserved: String, r: Realm): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c.code < 128 && (c.isLetterOrDigit() || c in unreserved)) { sb.append(c); i++; continue }
            val cp: Int
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length || !Character.isLowSurrogate(s[i + 1])) throw r.makeException(r.uriErrorProto, "URI malformed")
                cp = Character.toCodePoint(c, s[i + 1]); i += 2
            } else if (Character.isLowSurrogate(c)) throw r.makeException(r.uriErrorProto, "URI malformed")
            else { cp = c.code; i++ }
            for (b in String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)) sb.append('%').append("%02X".format(b.toInt() and 0xFF))
        }
        return sb.toString()
    }
    fun decode(s: String, reserved: String, r: Realm): String {
        val sb = StringBuilder(); var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '%') { sb.append(c); i++; continue }
            val bytes = java.io.ByteArrayOutputStream()
            val start = i
            fun hex(at: Int): Int { if (at + 2 >= s.length + 0 && at + 2 > s.length) throw r.makeException(r.uriErrorProto, "URI malformed"); val h = s.substring(at + 1, minOf(at + 3, s.length)); if (h.length < 2) throw r.makeException(r.uriErrorProto, "URI malformed"); return h.toIntOrNull(16) ?: throw r.makeException(r.uriErrorProto, "URI malformed") }
            val b0 = hex(i); i += 3
            if (b0 < 0x80) { val ch = b0.toChar(); if (ch in reserved) sb.append(s, start, i) else sb.append(ch); continue }
            val n = when { b0 and 0xE0 == 0xC0 -> 1; b0 and 0xF0 == 0xE0 -> 2; b0 and 0xF8 == 0xF0 -> 3; else -> throw r.makeException(r.uriErrorProto, "URI malformed") }
            bytes.write(b0)
            for (k in 0 until n) { if (i >= s.length || s[i] != '%') throw r.makeException(r.uriErrorProto, "URI malformed"); val b = hex(i); if (b and 0xC0 != 0x80) throw r.makeException(r.uriErrorProto, "URI malformed"); bytes.write(b); i += 3 }
            val str = String(bytes.toByteArray(), Charsets.UTF_8)
            if (str.contains('�')) throw r.makeException(r.uriErrorProto, "URI malformed")
            sb.append(str)
        }
        return sb.toString()
    }
}
