package app.palladium.engine.js

/**
 * A hidden class: the ordered list of property names an object has and where each one's [Prop] sits in its `slots` array. Objects made the same
 * way (same literal, same constructor adding the same names in the same order) share one Shape, so a property lookup is one comparison of
 * the object's shape with the cached one plus an array index (see [PropCache]). Attributes are not part of a shape: they live in the Prop,
 * which is shared by reference with whoever got it from `getOwnProperty`, so changing an attribute or an accessor needs no shape change.
 *
 * Shapes form a tree from a per-realm root ([Realm.emptyShape]) by adding one name at a time, so the whole tree is garbage with its realm
 * and compiled code (shared between pages) never holds one. An object that deletes a property, has index-like names, more than [MAX_PROPS]
 * names, or whose shape already has [MAX_TRANSITIONS] children goes to dictionary mode (a LinkedHashMap in `JSObject.dict`, shape [DICT]) for
 * good; so do exotic objects whose own-property lookups are overridden (proxies, typed arrays, DOM wrappers). Dictionary objects are never
 * cached, so they are always correct, only slower. `-Dpalladium.js.noshapes=true` puts every object in dictionary mode and turns every cache
 * and fast path off: the reference behaviour the tests compare against.
 */
class Shape private constructor(@JvmField val keys: Array<Any?>, @JvmField val count: Int) {
    private var lastKey: Any? = null
    private var lastChild: Shape? = null
    private var transitions: HashMap<Any, Shape>? = null
    private var nTransitions = 0
    private var table: HashMap<Any, Int>? = null

    /** Slot of [key], or -1. */
    fun indexOf(key: Any): Int {
        val n = count
        if (n <= 8) {
            val ks = keys
            for (i in 0 until n) { val k = ks[i]; if (k === key || (k is String && key is String && k.hashCode() == key.hashCode() && k == key)) return i }
            return -1
        }
        var t = table
        if (t == null) { t = HashMap(n * 2); for (i in 0 until n) t[keys[i]!!] = i; table = t }
        return t[key] ?: -1
    }

    /** The shape with [key] added at slot [count], or null when this shape may not grow (the object then goes to dictionary mode). */
    fun add(key: Any): Shape? {
        if (count >= MAX_PROPS) return null
        val lk = lastKey
        if (lk != null && (lk === key || lk == key)) return lastChild
        transitions?.get(key)?.let { return it }
        if (nTransitions >= MAX_TRANSITIONS) return null
        val ks = keys.copyOf(count + 1); ks[count] = key
        val child = Shape(ks, count + 1)
        if (lk == null) { lastKey = key; lastChild = child } else (transitions ?: HashMap<Any, Shape>().also { transitions = it })[key] = child
        nTransitions++
        return child
    }

    companion object {
        const val MAX_PROPS = 64
        const val MAX_TRANSITIONS = 64
        /** Off switch for shapes, caches and fast paths, for tests: everything takes the dictionary path. */
        @JvmField val ENABLED = System.getProperty("palladium.js.noshapes") != "true"
        /** The shape of an object that has no realm's root yet (made by native code); the first added name moves it onto the current realm's tree. */
        @JvmField val EMPTY = Shape(arrayOfNulls(0), 0)
        /** Marks dictionary mode: the properties are in `JSObject.dict`. Never matches a cache. */
        @JvmField val DICT = Shape(arrayOfNulls(0), -1)
        fun newRoot() = Shape(arrayOfNulls(0), 0)
    }
}
