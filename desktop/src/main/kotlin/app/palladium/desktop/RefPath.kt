package app.palladium.desktop

import java.lang.reflect.Modifier
import java.util.IdentityHashMap

/**
 * Debug aid for memory leaks: breadth-first search by reflection from the static fields of every engine class (and any extra roots)
 * to objects that satisfy [isTarget], returning the chain of fields that keeps the first one alive. Needs
 * --add-opens java.base/java.util=ALL-UNNAMED (and java.util.concurrent, java.lang, java.lang.ref, java.util.concurrent.atomic).
 */
object RefPath {
    fun find(extraRoots: List<Pair<String, Any?>>, isTarget: (Any) -> Boolean, limit: Int = 3_000_000, skipVia: Set<String> = emptySet()): List<String>? {
        val seen = IdentityHashMap<Any, Boolean>()
        val parent = IdentityHashMap<Any, Pair<Any?, String>>()
        val queue = ArrayDeque<Any>()
        fun push(o: Any?, from: Any?, via: String) { if (o == null || seen.put(o, true) != null) return; parent[o] = from to via; queue.addLast(o) }
        val jar = java.util.jar.JarFile(java.io.File(app.palladium.engine.page.Page::class.java.protectionDomain.codeSource.location.toURI()))
        for (en in jar.entries()) {
            if (!en.name.endsWith(".class")) continue
            val cn = en.name.removeSuffix(".class").replace('/', '.')
            val c = try { Class.forName(cn, false, app.palladium.engine.page.Page::class.java.classLoader) } catch (e: Throwable) { continue }
            for (f in c.declaredFields) if (Modifier.isStatic(f.modifiers) && !f.type.isPrimitive) try { f.isAccessible = true; push(f.get(null), null, "static ${c.name}.${f.name}") } catch (e: Throwable) {}
        }
        for (t in Thread.getAllStackTraces().keys) push(t, null, "thread ${t.name}")   // thread locals, runnables
        for ((n, o) in extraRoots) push(o, null, n)
        var n = 0
        while (queue.isNotEmpty() && n++ < limit) {
            val o = queue.removeFirst()
            if (isTarget(o)) { val path = ArrayList<String>(); var cur: Any? = o; while (cur != null) { val (p, via) = parent[cur]!!; path.add(via + " : " + cur.javaClass.name); cur = p }; return path.reversed() }
            val c = o.javaClass
            if (c.isArray) { if (!c.componentType.isPrimitive) { val a = o as Array<*>; for (i in a.indices) push(a[i], o, "[$i]") }; continue }
            var k: Class<*>? = c
            while (k != null && k != Any::class.java) {
                for (f in k.declaredFields) {
                    if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                    if (f.declaringClass == java.lang.ref.Reference::class.java && f.name == "referent") continue   // weak references don't keep their target
                    try { f.isAccessible = true; val via = "." + k.simpleName + "." + f.name; if (via !in skipVia) push(f.get(o), o, via) } catch (e: Throwable) {}
                }
                k = k.superclass
            }
        }
        return null
    }
}
