package app.palladium.engine.js.dom

import app.palladium.engine.js.*

/** A `DOMException` (the page's own class, from the net prelude) with this [name], ready to throw; a plain TypeError if the class is missing. */
internal fun Realm.domError(message: String, name: String): JSException {
    val ctor = global.get("DOMException", global)
    return JSException(if (ctor is JSObject) construct(ctor, arrayOf(message, name)) else typeError(message))
}
