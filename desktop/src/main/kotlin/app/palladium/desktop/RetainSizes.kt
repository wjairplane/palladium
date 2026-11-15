package app.palladium.desktop

import java.lang.reflect.Modifier
import java.util.IdentityHashMap

/**
 * Debug aid: walks the object graph from [root] breadth-first by reflection (needs the --add-opens flags of [RefPath]), gives every object to the
 * field chain (first [depth] steps) that reached it first, and prints approximate bytes by chain and by class. A tree, not a dominator analysis,
 * but good enough to see which part of a page (DOM, realm, compiled code, styles) holds the memory.
 */
object RetainSizes {
    private fun shallow(o: Any, fields: List<java.lang.reflect.Field>): Long {
        val c = o.javaClass
        if (c.isArray) { val n = java.lang.reflect.Array.getLength(o); val es = when (c.componentType) { java.lang.Byte.TYPE, java.lang.Boolean.TYPE -> 1; java.lang.Short.TYPE, java.lang.Character.TYPE -> 2; java.lang.Integer.TYPE, java.lang.Float.TYPE -> 4; java.lang.Long.TYPE, java.lang.Double.TYPE -> 8; else -> 4 }; return 16L + n.toLong() * es }
        var b = 12L; for (f in fields) b += when (f.type) { java.lang.Byte.TYPE, java.lang.Boolean.TYPE -> 1; java.lang.Short.TYPE, java.lang.Character.TYPE -> 2; java.lang.Long.TYPE, java.lang.Double.TYPE -> 8; else -> 4 }
        return (b + 7) / 8 * 8
    }
    /**
     * What a JS object is, for [report]'s "by JS owner" table (SOAK_JSLABELS=1): its class and constructor name, or for a plain object its first
     * keys; closures by their function's name; null for anything that is not a script object.
     */
    private fun jsLabel(o: Any): String? {
        if (o !is app.palladium.engine.js.JSObject) return null
        try {
            if (o is app.palladium.engine.js.Closure) return "fn " + o.code.name.ifEmpty { "(anon)" }.take(30)
            if (o is app.palladium.engine.js.NativeFunction) return "native fn"
            val ctor = ((o.proto?.ownProp("constructor")?.value as? app.palladium.engine.js.JSObject)?.ownProp("name")?.value as? String)?.takeIf { it.isNotEmpty() }
            if (ctor != null && ctor != "Object") return o.className + " " + ctor.take(40)
            if (o is app.palladium.engine.js.JSArray) return "Array"
            val d = o.dict
            val keys = if (d != null) d.keys.take(4).map { it.toString() } else (0 until minOf(4, o.shape.count)).map { o.shape.keys[it].toString() }
            return "{" + keys.joinToString(",").take(60) + "}"
        } catch (e: Throwable) { return "?" }
    }

    fun report(root: Any, depth: Int = 4, top: Int = 30) {
        val labels = System.getenv("SOAK_JSLABELS") == "1"
        val owner = IdentityHashMap<Any, String>(); val byOwner = HashMap<String, Long>(); val ownerCount = HashMap<String, Int>()
        val strCount = HashMap<String, Int>(); var strN = 0; var strBytes = 0L
        val srcSeen = IdentityHashMap<Any, Boolean>(); var srcBytes = 0L; var srcFns = 0; var srcDistinct = 0L
        val seen = IdentityHashMap<Any, Boolean>()
        val chainOf = IdentityHashMap<Any, String>()
        val byChain = HashMap<String, Long>(); val byClass = HashMap<String, Long>()
        val q = ArrayDeque<Any>(); seen[root] = true; chainOf[root] = root.javaClass.simpleName; q.addLast(root)
        val fieldCache = HashMap<Class<*>, List<java.lang.reflect.Field>>()
        fun fieldsOf(c: Class<*>): List<java.lang.reflect.Field> = fieldCache.getOrPut(c) {
            val l = ArrayList<java.lang.reflect.Field>(); var k: Class<*>? = c
            while (k != null && k != Any::class.java) { for (f in k.declaredFields) if (!Modifier.isStatic(f.modifiers) && !(f.declaringClass == java.lang.ref.Reference::class.java)) { try { f.isAccessible = true; l.add(f) } catch (e: Throwable) {} }; k = k.superclass }
            l
        }
        var total = 0L
        while (q.isNotEmpty()) {
            val o = q.removeFirst(); val c = o.javaClass; val chain = chainOf[o]!!
            val fs = if (c.isArray) emptyList() else fieldsOf(c)
            val sz = shallow(o, fs); total += sz
            byChain.merge(chain, sz, Long::plus); byClass.merge(c.simpleName.ifEmpty { c.name }, sz, Long::plus)
            if (o is String) { strN++; val len = o.length.toLong(); strBytes += len; strCount.merge(o, 1, Int::plus) }
            if (labels) {
                val own = jsLabel(o) ?: owner[o] ?: "(not script)"
                byOwner.merge(own, sz, Long::plus); if (jsLabel(o) != null) ownerCount.merge(own, 1, Int::plus)
                if (o is app.palladium.engine.js.FunctionCode) { srcFns++; srcBytes += o.source.length; if (srcSeen.put(o.source, true) == null) srcDistinct += o.source.length }
                owner[o] = own
            }
            fun push(x: Any?, via: String) { if (labels && x != null && !owner.containsKey(x)) owner[x] = owner[o] ?: "(not script)"; if (x == null || x is Class<*> || x is Thread || x is ClassLoader || seen.put(x, true) != null) return; val n = chain.count { it == '.' }; chainOf[x] = if (n + 1 >= depth) chain else "$chain.$via"; q.addLast(x) }
            if (c.isArray) { if (!c.componentType.isPrimitive) for (x in o as Array<*>) push(x, "[]") }
            else for (f in fs) if (!f.type.isPrimitive) try { push(f.get(o), f.name) } catch (e: Throwable) {}
        }
        println("retained from ${root.javaClass.simpleName}: ${total shr 20} MB in ${seen.size} objects")
        println("  by chain:"); byChain.entries.sortedByDescending { it.value }.take(top).forEach { println("    ${it.value shr 20} MB  ${it.key}") }
        run {
            var distinct = 0L; var dupBytes = 0L; var dupObjs = 0L
            for ((k, n) in strCount) { distinct += k.length; dupBytes += (n - 1).toLong() * k.length; dupObjs += n - 1 }
            println("  strings: $strN objects, ${strBytes shr 20} MB of chars, ${strCount.size} distinct values (${distinct shr 20} MB); duplicates would save about ${dupBytes shr 20} MB of chars and $dupObjs objects (~${dupObjs * 24 shr 20} MB of String headers)")
            strCount.entries.sortedByDescending { (it.value - 1).toLong() * it.key.length }.take(12).forEach { println("    x${it.value} len ${it.key.length}: ${it.key.take(50).replace('\n', ' ')}") }
        }
        if (labels) {
            println("  by JS owner (an object, its slots and what only it reached; count of such objects):")
            byOwner.entries.sortedByDescending { it.value }.take(top).forEach { println("    ${it.value shr 20} MB  ${it.key}  x${ownerCount[it.key] ?: 0}") }
            println("  function source text: $srcFns functions hold ${srcBytes shr 20} MB of chars (distinct strings ${srcDistinct shr 20} MB)")
        }
        println("  by class:"); byClass.entries.sortedByDescending { it.value }.take(top).forEach { println("    ${it.value shr 20} MB  ${it.key}") }
    }
}
