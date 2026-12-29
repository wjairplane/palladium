package app.palladium.engine

import app.palladium.engine.js.CompiledScripts
import app.palladium.engine.js.Realm
import app.palladium.engine.js.Shape
import java.lang.ref.WeakReference
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompiledScriptShapeLifetimeTest {
    @Test fun cachedCodeDoesNotRetainShapesOfEarlierRealms() {
        assumeTrue(Shape.ENABLED)
        val source = """
            var total = 0;
            for (var i = 0; i < 2; i++) {
                var obj = { x: 1 };
                obj.y = 2;
                total += obj.x + obj.y;
            }
            total;
            //
        """.trimIndent() + " ".repeat(CompiledScripts.MIN_CHARS)
        val name = "shape-lifetime-test.js"
        val oldRoot = execute(source, name)
        val compiled = CompiledScripts.get(name, source) { error("expected compiled script in cache") }
        assertTrue(compiled.ics.any { it?.idx == -1 }, "the script did not fill a transition cache")
        for (attempt in 1..40) {
            System.gc()
            if (oldRoot.get() == null) break
            Thread.sleep(25)
        }
        assertNull(oldRoot.get(), "property caches in a shared script retained the realm's shape tree")
        assertEquals(6.0, Realm().evalScript(source, name))
        assertTrue(compiled === CompiledScripts.get(name, source) { error("script was evicted") })
    }

    private fun execute(source: String, name: String): WeakReference<Shape> {
        val realm = Realm()
        assertEquals(6.0, realm.evalScript(source, name))
        return WeakReference(realm.emptyShape)
    }
}
