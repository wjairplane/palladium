package app.palladium.engine.js

import java.lang.ref.WeakReference

/**
 * One immutable inline-cache entry of a property site (GET_PROP, GET_METHOD, SET_PROP, DEFINE_PROP). Shape identities let shared compiled
 * code check guards without retaining a realm's transition tree. The cached transition target is weak because the matching receiver's
 * shape normally still holds it. A site holds a chain of up to [MAX_ENTRIES] guards. Replacing that chain is one reference write, so
 * threads sharing the code never see a partially built entry.
 *
 * What an entry promises, given that the receiver's shape is [shape] (shapes are never DICT or exotic here: those objects are not cached):
 *  - get, [depth] 0: the property is at slot [idx] of the receiver. Depth n > 0: it is not an own property, the receiver's prototype has shape
 *    [h1] (and its prototype [h2], then [h3], up to n objects), and the nth of them has it at [idx]. The shapes of the objects in between
 *    say the name is absent from them, so a later add, delete or attribute-independent change anywhere on the chain changes a shape and
 *    misses; a changed prototype link fails the shape check of the new prototype or is caught because [proto] is read on each use.
 *    [idx] -1: the name is on no object of the chain, which ends [depth] objects up (the last one has no prototype): the answer is undefined.
 *  - [accessor]: the slot at [idx] holds an [Accessor] (the holder's shape says so: attributes are part of a shape, so a hit reads no flags).
 *  - set, [newShape] null: own writable data property at [idx] (the receiver's shape says it is writable, so a hit just stores; freeze,
 *    defineProperty and the like move the object to another shape and miss).
 *  - set/define with [newShape]: the name is new: the receiver (extensible, for sets) moves to [newShape], and for sets the chain of [depth]
 *    objects has the shapes [h1..h3] (no setter or read-only property of that name) and ends at a null prototype.
 * Attributes are part of every shape, so changing a property's attributes (or making it an accessor) changes the shape of the object that has
 * it and misses every entry that was filled before. Only data properties are cached for sets; an accessor on the chain keeps the slow path.
 * Whether the object is extensible is not part of the shape: an add entry checks it on each hit.
 */
class PropIC private constructor(
    @JvmField val shape: Any, @JvmField val idx: Int, @JvmField val depth: Int,
    @JvmField val h1: Any?, @JvmField val h2: Any?, @JvmField val h3: Any?,
    @JvmField val newShape: WeakReference<Shape>?, @JvmField val accessor: Boolean, @JvmField val next: PropIC?,
) {
    companion object {
        const val MAX_ENTRIES = 4
        /** [entry] added in front of [old], keeping at most [MAX_ENTRIES]. */
        fun chain(old: PropIC?, shape: Shape, idx: Int, depth: Int, h1: Shape?, h2: Shape?, h3: Shape?, newShape: Shape?, accessor: Boolean = false): PropIC {
            val id = shape.cacheIdentity
            val id1 = h1?.cacheIdentity
            val id2 = h2?.cacheIdentity
            val id3 = h3?.cacheIdentity
            // receivers of one shape can sit on different prototype chains (two classes' constructors both start from an empty object),
            // so entries differ by the whole chain, not the receiver shape alone; an identical entry is not added twice
            val kept = ArrayList<PropIC>(MAX_ENTRIES)
            var e = old
            while (e != null && kept.size < MAX_ENTRIES - 1) {
                if (!(e.shape === id && e.idx == idx && e.depth == depth && e.h1 === id1 && e.h2 === id2 && e.h3 === id3 && e.newShape?.get() === newShape && e.accessor == accessor)) kept.add(e)
                e = e.next
            }
            var keep: PropIC? = null   // the chain is immutable: copy the entries that stay
            for (i in kept.indices.reversed()) { val k = kept[i]; keep = PropIC(k.shape, k.idx, k.depth, k.h1, k.h2, k.h3, k.newShape, k.accessor, keep) }
            return PropIC(id, idx, depth, id1, id2, id3, newShape?.let { WeakReference(it) }, accessor, keep)
        }
    }
}
