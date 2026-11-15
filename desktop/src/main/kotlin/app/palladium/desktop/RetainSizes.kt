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
    fun report(root: Any, depth: Int = 4, top: Int = 30) {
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
            fun push(x: Any?, via: String) { if (x == null || x is Class<*> || x is Thread || x is ClassLoader || seen.put(x, true) != null) return; val n = chain.count { it == '.' }; chainOf[x] = if (n + 1 >= depth) chain else "$chain.$via"; q.addLast(x) }
            if (c.isArray) { if (!c.componentType.isPrimitive) for (x in o as Array<*>) push(x, "[]") }
            else for (f in fs) if (!f.type.isPrimitive) try { push(f.get(o), f.name) } catch (e: Throwable) {}
        }
        println("retained from ${root.javaClass.simpleName}: ${total shr 20} MB in ${seen.size} objects")
        println("  by chain:"); byChain.entries.sortedByDescending { it.value }.take(top).forEach { println("    ${it.value shr 20} MB  ${it.key}") }
        println("  by class:"); byClass.entries.sortedByDescending { it.value }.take(top).forEach { println("    ${it.value shr 20} MB  ${it.key}") }
    }
}
