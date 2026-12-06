package app.palladium.engine.js

class JSProxy(var target: JSObject?, var handler: JSObject?, private val callable: Boolean, private val ctorLike: Boolean) : JSObject(null) {
    init { exotic = true; toDict() }   // own-property lookups are overridden: never shape-cached, base-class code asks getOwnProperty
    private val r get() = Realm.current()
    override val className get() = "Object"
    override val isCallable get() = callable
    override val isConstructor get() = ctorLike

    private fun tgt(): JSObject = target ?: throw r.typeError("Cannot perform operation on a revoked proxy")
    private fun trap(name: String): Any? {
        val h = handler ?: throw r.typeError("Cannot perform '$name' on a proxy that has been revoked")
        val t = h.get(name, h)
        if (JS.isNullish(t)) return null
        if (!JS.isCallable(t)) throw r.typeError("${JS.toStringSafe(t)} is not a function")
        return t
    }
    private fun keyVal(k: Any): Any? = k

    fun isArrayTarget(): Boolean { val t = tgt(); return t is JSArray || (t is JSProxy && t.isArrayTarget()) }

    override fun getProto(): JSObject? {
        val t = tgt(); val tr = trap("getPrototypeOf") ?: return t.getProto()
        val p = r.call(tr, handler, arrayOf(t))
        if (p !is JSObject && p !== JSNull) throw r.typeError("'getPrototypeOf' on proxy: trap returned neither object nor null")
        if (!t.isExtensible() && p !== (t.getProto() ?: JSNull)) throw r.typeError("'getPrototypeOf' on proxy: proxy target is non-extensible but the trap did not return its actual prototype")
        return p as? JSObject
    }
    override fun setProto(p: JSObject?): Boolean {
        val t = tgt(); val tr = trap("setPrototypeOf") ?: return t.setProto(p)
        val ok = JS.toBoolean(r.call(tr, handler, arrayOf(t, p ?: JSNull)))
        if (ok && !t.isExtensible() && p !== t.getProto()) throw r.typeError("'setPrototypeOf' on proxy: trap returned truish for setting a new prototype on the non-extensible proxy target")
        return ok
    }
    override fun isExtensible(): Boolean {
        val t = tgt(); val tr = trap("isExtensible") ?: return t.isExtensible()
        val res = JS.toBoolean(r.call(tr, handler, arrayOf(t)))
        if (res != t.isExtensible()) throw r.typeError("'isExtensible' on proxy: trap result does not reflect extensibility of proxy target (which is '${t.isExtensible()}')")
        return res
    }
    override fun preventExtensions(): Boolean {
        val t = tgt(); val tr = trap("preventExtensions") ?: return t.preventExtensions()
        val res = JS.toBoolean(r.call(tr, handler, arrayOf(t)))
        if (res && t.isExtensible()) throw r.typeError("'preventExtensions' on proxy: trap returned truish but the proxy target is extensible")
        return res
    }

    override fun getOwnProperty(key: Any): Prop? {
        val t = tgt(); val tr = trap("getOwnPropertyDescriptor") ?: return t.getOwnProperty(key)
        val res = r.call(tr, handler, arrayOf(t, keyVal(key)))
        if (res !is JSObject && res !== Undefined) throw r.typeError("'getOwnPropertyDescriptor' on proxy: trap returned neither object nor undefined for property '${JS.toStringSafe(key)}'")
        val targetDesc = t.getOwnProperty(key)
        if (res === Undefined) {
            if (targetDesc != null && (!targetDesc.configurable || !t.isExtensible())) throw r.typeError("'getOwnPropertyDescriptor' on proxy: trap returned undefined for property '${JS.toStringSafe(key)}' which is non-configurable in the proxy target")
            return null
        }
        val d = r.fromDescriptor(res)
        val flags = (if (d.writable == true) PW else 0) or (if (d.enumerable == true) PE else 0) or (if (d.configurable == true) PC else 0)
        val p = if (d.isAccessor) Prop.accessor(d.get, d.set, flags and PW.inv()) else Prop(d.value ?: Undefined, flags)
        if (!p.configurable && (targetDesc == null || targetDesc.configurable)) throw r.typeError("'getOwnPropertyDescriptor' on proxy: trap reported non-configurability for property '${JS.toStringSafe(key)}' which is either non-existent or configurable in the proxy target")
        return p
    }

    override fun defineOwnProperty(key: Any, d: Desc, throwOnFail: Boolean): Boolean {
        val t = tgt(); val tr = trap("defineProperty") ?: return t.defineOwnProperty(key, d, throwOnFail)
        val o = JSObject(r.objectProto)
        d.value?.let { o.put("value", it) }; d.writable?.let { o.put("writable", it) }
        d.get?.let { o.put("get", it) }; d.set?.let { o.put("set", it) }
        d.enumerable?.let { o.put("enumerable", it) }; d.configurable?.let { o.put("configurable", it) }
        val ok = JS.toBoolean(r.call(tr, handler, arrayOf(t, keyVal(key), o)))
        if (!ok) return fail(throwOnFail, "'defineProperty' on proxy: trap returned falsish for property '${JS.toStringSafe(key)}'")
        val td = t.getOwnProperty(key)
        if (td == null && !t.isExtensible()) throw r.typeError("'defineProperty' on proxy: trap returned truish for adding property '${JS.toStringSafe(key)}'  to the non-extensible proxy target")
        if (d.configurable == false && (td == null || td.configurable)) throw r.typeError("'defineProperty' on proxy: trap returned truish for defining non-configurable property '${JS.toStringSafe(key)}' which is either non-existent or configurable in the proxy target")
        return true
    }

    override fun hasProperty(key: Any): Boolean {
        val t = tgt(); val tr = trap("has") ?: return t.hasProperty(key)
        val res = JS.toBoolean(r.call(tr, handler, arrayOf(t, keyVal(key))))
        if (!res) {
            val td = t.getOwnProperty(key)
            if (td != null && (!td.configurable || !t.isExtensible())) throw r.typeError("'has' on proxy: trap returned falsish for property '${JS.toStringSafe(key)}' which exists in the proxy target as non-configurable")
        }
        return res
    }

    override fun get(key: Any, receiver: Any?): Any? {
        val t = tgt(); val tr = trap("get") ?: return t.get(key, receiver)
        val v = r.call(tr, handler, arrayOf(t, keyVal(key), receiver))
        val td = t.getOwnProperty(key)
        if (td != null && !td.configurable) {
            if (!td.isAccessor && !td.writable && !JS.sameValue(v, td.value)) throw r.typeError("'get' on proxy: property '${JS.toStringSafe(key)}' is a read-only and non-configurable data property on the proxy target but the proxy did not return its actual value")
            if (td.isAccessor && td.getter === Undefined && v !== Undefined) throw r.typeError("'get' on proxy: property '${JS.toStringSafe(key)}' is a non-configurable accessor property on the proxy target and does not have a getter function, but the trap did not return 'undefined'")
        }
        return v
    }

    override fun set(key: Any, value: Any?, receiver: Any?): Boolean {
        val t = tgt(); val tr = trap("set") ?: return t.set(key, value, receiver)
        val ok = JS.toBoolean(r.call(tr, handler, arrayOf(t, keyVal(key), value, receiver)))
        if (!ok) return false
        val td = t.getOwnProperty(key)
        if (td != null && !td.configurable) {
            if (!td.isAccessor && !td.writable && !JS.sameValue(value, td.value)) throw r.typeError("'set' on proxy: trap returned truish for property '${JS.toStringSafe(key)}' which exists in the proxy target as a non-configurable and non-writable data property with a different value")
            if (td.isAccessor && td.setter === Undefined) throw r.typeError("'set' on proxy: trap returned truish for property '${JS.toStringSafe(key)}' which exists in the proxy target as a non-configurable and non-writable accessor property without a setter")
        }
        return true
    }

    override fun delete(key: Any): Boolean {
        val t = tgt(); val tr = trap("deleteProperty") ?: return t.delete(key)
        val ok = JS.toBoolean(r.call(tr, handler, arrayOf(t, keyVal(key))))
        if (!ok) return false
        val td = t.getOwnProperty(key)
        if (td != null && !td.configurable) throw r.typeError("'deleteProperty' on proxy: trap returned truish for property '${JS.toStringSafe(key)}' which is non-configurable in the proxy target")
        if (td != null && !t.isExtensible()) throw r.typeError("'deleteProperty' on proxy: trap returned truish for property '${JS.toStringSafe(key)}' but the proxy target is non-extensible")
        return true
    }

    override fun ownKeys(): List<Any> {
        val t = tgt(); val tr = trap("ownKeys") ?: return t.ownKeys()
        val res = r.call(tr, handler, arrayOf(t)) as? JSObject ?: throw r.typeError("CreateListFromArrayLike called on non-object")
        val list = r.createListFromArrayLike(res)
        val out = ArrayList<Any>(list.size); val seen = HashSet<Any>()
        for (k in list) {
            if (k !is String && k !is JSSymbol) throw r.typeError("${JS.toStringSafe(k)} is not a valid property name")
            if (!seen.add(k)) throw r.typeError("'ownKeys' on proxy: trap returned duplicate entries")
            out.add(k)
        }
        val tkeys = t.ownKeys()
        for (k in tkeys) {
            val td = t.getOwnProperty(k)
            if (td != null && (!td.configurable || !t.isExtensible()) && !seen.contains(k)) throw r.typeError("'ownKeys' on proxy: trap result did not include '${JS.toStringSafe(k)}'")
        }
        if (!t.isExtensible() && out.size != tkeys.size) throw r.typeError("'ownKeys' on proxy: trap returned extra keys but proxy target is non-extensible")
        return out
    }

    fun callProxy(thisArg: Any?, args: Array<Any?>): Any? {
        val t = tgt(); val tr = trap("apply") ?: return r.call(t, thisArg, args)
        return r.call(tr, handler, arrayOf(t, thisArg, r.newArray(args.toList())))
    }
    fun constructProxy(args: Array<Any?>, newTarget: JSObject): Any? {
        val t = tgt(); val tr = trap("construct") ?: return r.construct(t, args, if (newTarget === this) t else newTarget)
        val res = r.call(tr, handler, arrayOf(t, r.newArray(args.toList()), newTarget))
        if (res !is JSObject) throw r.typeError("proxy [[Construct]] must return an object")
        return res
    }
}

object ProxyReflect {
    fun install(r: Realm) = with(r) {
        fun create(a: Array<Any?>): JSProxy {
            val t = a.arg(0); val h = a.arg(1)
            if (t !is JSObject || h !is JSObject) throw typeError("Cannot create proxy with a non-object as target or handler")
            return JSProxy(t, h, t.isCallable, t.isConstructor)
        }
        val P = nativeCtor("Proxy", 2) { _, a, nt -> if (nt == null) throw typeError("Constructor Proxy requires 'new'"); create(a) }
        global.defineData("Proxy", P, PWC)
        method(P, "revocable", 2) { _, a, _ ->
            val p = create(a)
            val res = JSObject(objectProto)
            res.put("proxy", p)
            res.put("revoke", native("", 0) { _, _, _ -> p.target = null; p.handler = null; Undefined })
            res
        }

        val R = JSObject(objectProto)
        global.defineData("Reflect", R, PWC)
        R.defineData(symToStringTag, "Reflect", PC)
        fun tobj(v: Any?, m: String): JSObject = v as? JSObject ?: throw typeError("Reflect.$m called on non-object")
        method(R, "apply", 3) { _, a, _ -> fnArg(a.arg(0), "apply"); call(a.arg(0), a.arg(1), createListFromArrayLike(a.arg(2))) }
        method(R, "construct", 2) { _, a, _ ->
            val c = a.arg(0); if (!JS.isConstructor(c)) throw typeError("${JS.toStringSafe(c)} is not a constructor")
            val nt = if (a.size > 2) a[2] else c
            if (!JS.isConstructor(nt)) throw typeError("${JS.toStringSafe(nt)} is not a constructor")
            construct(c as JSObject, createListFromArrayLike(a.arg(1)), nt as JSObject)
        }
        method(R, "defineProperty", 3) { _, a, _ -> tobj(a.arg(0), "defineProperty").defineOwnProperty(JS.toPropertyKey(a.arg(1)), fromDescriptor(a.arg(2)), false) }
        method(R, "deleteProperty", 2) { _, a, _ -> tobj(a.arg(0), "deleteProperty").delete(JS.toPropertyKey(a.arg(1))) }
        method(R, "get", 2) { _, a, _ -> val o = tobj(a.arg(0), "get"); o.get(JS.toPropertyKey(a.arg(1)), if (a.size > 2) a[2] else o) }
        method(R, "getOwnPropertyDescriptor", 2) { _, a, _ -> toDescriptorObject(tobj(a.arg(0), "getOwnPropertyDescriptor").getOwnProperty(JS.toPropertyKey(a.arg(1)))) }
        method(R, "getPrototypeOf", 1) { _, a, _ -> tobj(a.arg(0), "getPrototypeOf").getProto() ?: JSNull }
        method(R, "has", 2) { _, a, _ -> tobj(a.arg(0), "has").hasProperty(JS.toPropertyKey(a.arg(1))) }
        method(R, "isExtensible", 1) { _, a, _ -> tobj(a.arg(0), "isExtensible").isExtensible() }
        method(R, "ownKeys", 1) { _, a, _ -> newArray(tobj(a.arg(0), "ownKeys").ownKeys()) }
        method(R, "preventExtensions", 1) { _, a, _ -> tobj(a.arg(0), "preventExtensions").preventExtensions() }
        method(R, "set", 3) { _, a, _ -> val o = tobj(a.arg(0), "set"); o.set(JS.toPropertyKey(a.arg(1)), a.arg(2), if (a.size > 3) a[3] else o) }
        method(R, "setPrototypeOf", 2) { _, a, _ ->
            val p = a.arg(1); if (p !is JSObject && p !== JSNull) throw typeError("Object prototype may only be an Object or null: ${JS.toStringSafe(p)}")
            tobj(a.arg(0), "setPrototypeOf").setProto(p as? JSObject)
        }
    }
}
