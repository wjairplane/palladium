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
        // SOAK_OBJSTATS=1: how the script objects use their storage (slot arrays, dictionaries, dense arrays, boxed numbers)
        val st = System.getenv("SOAK_OBJSTATS") == "1"
        var nShape = 0L; var slotLen = 0L; var slotUsed = 0L; var nDict = 0L; var dictEntries = 0L; var nEmpty = 0L; var nArr = 0L; var arrSize = 0L; var arrCap = 0L; var arrEmpty = 0L
        val byUsed = LongArray(20); val byLen = LongArray(20); val arrBySize = LongArray(12)
        var nAb = 0L; var abBytes = 0L; val abBySize = java.util.TreeMap<Int, Int>(); var nStrB = 0L; var strBBytes = 0L; var otherB = 0L; var nOtherB = 0L
        var nDouble = 0L; var nIntDouble = 0L; var nSmallDouble = 0L; var nClosure = 0L; var nClosureProto = 0L
        val capField = try { java.util.ArrayList::class.java.getDeclaredField("elementData").also { it.isAccessible = true } } catch (e: Throwable) { null }
        val parentOf = IdentityHashMap<Any, Pair<Any, String>>()
        var total = 0L
        while (q.isNotEmpty()) {
            val o = q.removeFirst(); val c = o.javaClass; val chain = chainOf[o]!!
            val fs = if (c.isArray) emptyList() else fieldsOf(c)
            val sz = shallow(o, fs); total += sz
            byChain.merge(chain, sz, Long::plus); byClass.merge(c.simpleName.ifEmpty { c.name }, sz, Long::plus)
            if (st) {
                if (o is app.palladium.engine.js.JSObject) {
                    if (o.dict != null) { nDict++; dictEntries += o.dict!!.size } else { nShape++; slotLen += o.slots.size; slotUsed += o.shape.count; if (o.slots.isEmpty()) nEmpty++; byUsed[minOf(19, o.shape.count)]++; byLen[minOf(19, o.slots.size)]++ }
                    if (o is app.palladium.engine.js.Closure) { nClosure++; if (o.shape.count >= 3) nClosureProto++ }
                    if (o is app.palladium.engine.js.JSArray) { nArr++; val d = o.dense; arrSize += d.size; val cap = try { (capField?.get(d) as? Array<*>)?.size ?: 0 } catch (e: Throwable) { 0 }; arrCap += cap; if (cap == 0) arrEmpty++; arrBySize[minOf(11, d.size)]++ }
                }
                if (o is app.palladium.engine.js.JSArrayBuffer) { nAb++; abBytes += o.data.size; if (o.data.size >= (1 shl 20)) { val sb = StringBuilder(); var cur: Any? = o; var n = 0; while (cur != null && n++ < 30) { val pr = parentOf[cur]; sb.append((jsLabel(cur) ?: cur.javaClass.simpleName)).append(" <-").append(pr?.second ?: "").append("- "); cur = pr?.first }; println("    big ArrayBuffer ${o.data.size shr 10} KB: $sb") }; abBySize.merge(Integer.highestOneBit(maxOf(1, o.data.size)), 1, Int::plus) }
                if (o is ByteArray && o.size >= (192 shl 10)) { val sb = StringBuilder(); var cur: Any? = o; var n = 0; while (cur != null && n++ < 14) { val pr = parentOf[cur]; sb.append((jsLabel(cur) ?: cur.javaClass.simpleName)).append(" <-").append(pr?.second ?: "").append("- "); cur = pr?.first }; println("    big byte[] ${o.size shr 10} KB: $sb") }
                if (o is Double) { nDouble++; if (o == Math.rint(o) && Math.abs(o) < 1e9) { nIntDouble++; if (o >= -1 && o <= 255) nSmallDouble++ } }
            }
            if (o is String) { strN++; val len = o.length.toLong(); strBytes += len; strCount.merge(o, 1, Int::plus) }
            if (labels) {
                val own = jsLabel(o) ?: owner[o] ?: "(not script)"
                byOwner.merge(own, sz, Long::plus); if (jsLabel(o) != null) ownerCount.merge(own, 1, Int::plus)
                if (o is app.palladium.engine.js.FunctionCode) { srcFns++; srcBytes += o.source.length; if (srcSeen.put(o.source, true) == null) srcDistinct += o.source.length }
                owner[o] = own
            }
            fun push(x: Any?, via: String) { if (st && x != null && !parentOf.containsKey(x)) parentOf[x] = Pair(o, via); if (labels && x != null && !owner.containsKey(x)) owner[x] = owner[o] ?: "(not script)"; if (x == null || x is Class<*> || x is Thread || x is ClassLoader || seen.put(x, true) != null) return; val n = chain.count { it == '.' }; chainOf[x] = if (n + 1 >= depth) chain else "$chain.$via"; q.addLast(x) }
            if (c.isArray) { if (!c.componentType.isPrimitive) for (x in o as Array<*>) push(x, "[]") }
            else for (f in fs) if (!f.type.isPrimitive) try { push(f.get(o), f.name) } catch (e: Throwable) {}
        }
        println("retained from ${root.javaClass.simpleName}: ${total shr 20} MB in ${seen.size} objects")
        println("  by chain:"); byChain.entries.sortedByDescending { it.value }.take(top).forEach { println("    ${it.value shr 20} MB  ${it.key}") }
        run {
            var distinct = 0L; var dupBytes = 0L; var dupObjs = 0L
            for ((k, n) in strCount) { distinct += k.length; dupBytes += (n - 1).toLong() * k.length; dupObjs += n - 1 }
            println("  strings: $strN objects, ${strBytes shr 20} MB of chars, ${strCount.size} distinct values (${distinct shr 20} MB); duplicates would save about ${dupBytes shr 20} MB of chars and $dupObjs objects (~${dupObjs * 24 shr 20} MB of String headers)")
            val dupByLen = LongArray(8)  // duplicate objects by length: 0-1, 2-3, 4-7, 8-15, 16-31, 32-63, 64-255, 256+
            for ((k, n) in strCount) if (n > 1) { val l = k.length; dupByLen[when { l < 2 -> 0; l < 4 -> 1; l < 8 -> 2; l < 16 -> 3; l < 32 -> 4; l < 64 -> 5; l < 256 -> 6; else -> 7 }] += (n - 1).toLong() }
            println("    duplicate string objects by length (0-1, 2-3, 4-7, 8-15, 16-31, 32-63, 64-255, 256+): " + dupByLen.joinToString(" "))
            println("    most repeated short strings (under 32 chars):")
            strCount.entries.filter { it.key.length < 32 }.sortedByDescending { it.value }.take(25).forEach { println("      x${it.value} \"${it.key.replace('\n', ' ')}\"") }
            strCount.entries.sortedByDescending { (it.value - 1).toLong() * it.key.length }.take(12).forEach { println("    x${it.value} len ${it.key.length}: ${it.key.take(50).replace('\n', ' ')}") }
        }
        if (labels) {
            println("  by JS owner (an object, its slots and what only it reached; count of such objects):")
            byOwner.entries.sortedByDescending { it.value }.take(top).forEach { println("    ${it.value shr 20} MB  ${it.key}  x${ownerCount[it.key] ?: 0}") }
            println("  function source text: $srcFns functions hold ${srcBytes shr 20} MB of chars (distinct strings ${srcDistinct shr 20} MB)")
        }
        if (st) {
            println("  objstats: shape-mode objects $nShape (slots length total $slotLen, names used $slotUsed, no slot array $nEmpty), dictionary objects $nDict ($dictEntries entries)")
            println("    by names used (0..19+): " + byUsed.joinToString(" "))
            println("    by slots length (0..19+): " + byLen.joinToString(" "))
            println("    closures $nClosure (with a prototype property: $nClosureProto)")
            println("    arrays $nArr: elements $arrSize, ArrayList capacity $arrCap, never allocated $arrEmpty; by size (0..10, 11+): " + arrBySize.joinToString(" "))
            println("    ArrayBuffers $nAb: ${abBytes shr 20} MB; by size class (bytes: count): " + abBySize.entries.joinToString(" ") { "${it.key}:${it.value}" })
            println("    Doubles $nDouble: integral under 1e9: $nIntDouble, of those -1..255: $nSmallDouble")
        }
        println("  by class:"); byClass.entries.sortedByDescending { it.value }.take(top).forEach { println("    ${it.value shr 20} MB  ${it.key}") }
    }
}
