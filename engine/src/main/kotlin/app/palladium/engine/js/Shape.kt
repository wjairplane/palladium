package app.palladium.engine.js

/**
 * A hidden class: the ordered list of property names an object has, the attributes of each (writable, enumerable, configurable, and whether it
 * is an accessor: one byte per name in [flags], the bits of [PW]/[PE]/[PC] and 8) and where each one's value sits in the object's `slots`
 * array (a data property's slot is the value itself, an accessor's an [Accessor]). Objects made the same way (same literal, same constructor
 * adding the same names in the same order) share one Shape, so a property lookup is one comparison of the object's shape with the cached
 * one plus an array index (see [PropIC]), and a cache hit knows the attributes without reading anything. Changing an attribute (defineProperty
 * on an existing name, freeze, seal, accessor <-> data) moves the object to another shape, found by replaying its names with the new
 * attributes from the root ([withFlags], [reflag]); objects that would need more than [MAX_REFLAG] names replayed go to dictionary mode.
 *
 * Shapes form a tree from a per-realm root ([Realm.emptyShape]) by adding one name at a time, so the whole tree is garbage with its realm
 * and compiled code (shared between pages) never holds one. An object that deletes a property, has index-like names, more than [MAX_PROPS]
 * names, or whose shape already has [MAX_TRANSITIONS] children goes to dictionary mode (a LinkedHashMap in `JSObject.dict`, shape [DICT]) for
 * good; so do exotic objects whose own-property lookups are overridden (proxies, typed arrays, DOM wrappers). Dictionary objects are never
 * cached, so they are always correct, only slower. `-Dpalladium.js.noshapes=true` puts every object in dictionary mode and turns every cache
 * and fast path off: the reference behaviour the tests compare against.
 */
class Shape private constructor(@JvmField val keys: Array<Any?>, @JvmField val flags: ByteArray, @JvmField val count: Int, @JvmField val parent: Shape? = null) {
    /** A property site can remember a shape's identity without keeping its realm's transition tree alive. */
    @JvmField val cacheIdentity = Any()
    private val root: Shape = parent?.root ?: this
    private val maxTransitions = if (count == 0) ROOT_TRANSITIONS else MAX_TRANSITIONS
    private var lastKey: Any? = null
    private var lastFlags = 0
    private var lastChild: Shape? = null
    /** Children by name for the usual attributes ([PWEC]); the others in [otherTransitions]. */
    private var transitions: HashMap<Any, Shape>? = null
    private var otherTransitions: HashMap<TKey, Shape>? = null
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
        val i = t[key] ?: return -1
        return if (i < n) i else -1   // the table may be shared with later shapes of the same chain: a slot at or past [count] is a name added after this shape
    }

    private class TKey(val key: Any, val flags: Int) {
        override fun hashCode() = key.hashCode() * 31 + flags
        override fun equals(other: Any?) = other is TKey && other.flags == flags && other.key == key
    }

    /** Attribute bits of the name at slot [i]. */
    fun flagsAt(i: Int): Int = flags[i].toInt()

    /** The existing transition for adding an ordinary writable, enumerable and configurable data property. */
    internal fun defaultTransition(key: Any): Shape? {
        val last = lastKey
        if (lastFlags == PWEC && (last === key || last == key)) return lastChild
        return transitions?.get(key)
    }

    /** The shape with [key] added at slot [count] with attributes [f], or null when this shape may not grow (the object then goes to dictionary mode). */
    fun add(key: Any, f: Int): Shape? {
        if (count >= MAX_PROPS) return null
        val lk = lastKey
        if (lk != null && lastFlags == f && (lk === key || lk == key)) return lastChild
        if (f == PWEC) transitions?.get(key)?.let { return it } else otherTransitions?.get(TKey(key, f))?.let { return it }
        if (nTransitions >= maxTransitions) return null
        val ks = keys.copyOf(count + 1); ks[count] = key
        val fs = flags.copyOf(count + 1); fs[count] = f.toByte()
        val child = Shape(ks, fs, count + 1, this)
        if (lk == null) {
            lastKey = key; lastFlags = f; lastChild = child
            // the first child continues this shape's table instead of building its own: an object that grows one name at a time and is looked up after each
            // (a dictionary-like config, a lookup table) used to build a table per intermediate shape, n*n/2 entries for n names (3 million on nytimes.com)
            table?.let { it[key] = count; child.table = it }
        } else if (f == PWEC) (transitions ?: HashMap<Any, Shape>().also { transitions = it })[key] = child
        else (otherTransitions ?: HashMap<TKey, Shape>().also { otherTransitions = it })[TKey(key, f)] = child
        nTransitions++
        return child
    }

    /**
     * The shape this one becomes when the name at slot [index] is deleted: the last name goes back to the parent, any other is rebuilt from the
     * root without it (a page that deletes from String.prototype, as polyfills do, keeps shapes and caches). Null if the rebuilt path may not grow.
     */
    fun without(index: Int): Shape? {
        if (index == count - 1) return parent
        var s = root
        for (i in 0 until count) if (i != index) s = s.add(keys[i]!!, flags[i].toInt()) ?: return null
        return s
    }

    /** The shape with the same names whose attributes are [newFlags] (one byte per name), replayed from the root; null for too many names or a path that may not grow. */
    fun reflag(newFlags: ByteArray): Shape? {
        if (count > MAX_REFLAG) return null
        var s = root
        for (i in 0 until count) s = s.add(keys[i]!!, newFlags[i].toInt()) ?: return null
        return s
    }

    /** This shape with the attributes of the name at slot [index] replaced by [f]. */
    fun withFlags(index: Int, f: Int): Shape? {
        if (count > MAX_REFLAG) return null
        var s = root
        for (i in 0 until count) s = s.add(keys[i]!!, if (i == index) f else flags[i].toInt()) ?: return null
        return s
    }

    companion object {
        private val NO_FLAGS = ByteArray(0)
        const val MAX_PROPS = 128
        /** Most names replayed to change an attribute (freeze of a bigger object, or defineProperty on one, makes it a dictionary). */
        const val MAX_REFLAG = 128
        const val MAX_TRANSITIONS = 256
        /** The root has a child for every different first name of an object: far more than other shapes. */
        const val ROOT_TRANSITIONS = 4096
        /** Off switch for shapes, caches and fast paths, for tests: everything takes the dictionary path. */
        @JvmField val ENABLED = System.getProperty("palladium.js.noshapes") != "true"
        /** The shape of an object that has no realm's root yet (made by native code); the first added name moves it onto the current realm's tree. */
        @JvmField val EMPTY = Shape(arrayOfNulls(0), NO_FLAGS, 0)
        /** Marks dictionary mode: the properties are in `JSObject.dict`. Never matches a cache. */
        @JvmField val DICT = Shape(arrayOfNulls(0), NO_FLAGS, -1)
        fun newRoot() = Shape(arrayOfNulls(0), NO_FLAGS, 0)
        /** Names that are array indices keep their objects in dictionary mode (integer order is applied when listing keys). */
        fun isIndexName(key: Any) = key is String && key.isNotEmpty() && key[0] <= '9' && key[0] >= '0' && JS.arrayIndex(key) >= 0
    }
}
