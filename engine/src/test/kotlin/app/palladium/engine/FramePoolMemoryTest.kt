package app.palladium.engine

import app.palladium.engine.js.Frame
import app.palladium.engine.js.JSObject
import app.palladium.engine.js.Realm
import app.palladium.engine.js.Undefined
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FramePoolMemoryTest {
    @Test fun longScriptClearsInactiveFramesBeforeReturning() {
        val realm = Realm()
        lateinit var retired: Frame
        fun native(name: String, body: () -> Unit) {
            realm.global.defineData(name, realm.native(name, 0) { _, _, _ -> body(); Undefined })
        }
        native("rememberFrame") { retired = checkNotNull(realm.vm.currentFrame) }
        native("discard") {}
        native("pause") {
            val payload = retired.argBuf[0]
            assertTrue(payload is JSObject && retired.stack.any { it === payload })
            Thread.sleep(120)
        }
        native("checkFrame") {
            assertTrue(retired.stack.all { it == null })
            assertTrue(retired.argBuf.all { it == null })
        }

        val result = realm.runScript("""
            function retire(payload) { rememberFrame(); discard(payload); }
            function exercise() { retire({}); }
            function sweep() {
                exercise();
                pause();
                for (let i = 0; i < 2048; i++) {}
                checkFrame();
                return 0;
            }
            [{ value: 42 }, sweep()][0].value;
        """.trimIndent())
        assertEquals(42.0, result)
    }

    @Test fun unusuallyLargeArgumentBufferIsNotKeptInThePool() {
        val realm = Realm()
        lateinit var retired: Frame
        realm.global.defineData("rememberFrame", realm.native("rememberFrame", 0) { _, _, _ ->
            retired = checkNotNull(realm.vm.currentFrame)
            assertEquals(512, retired.argBuf.size)
            Undefined
        })

        val args = (1..512).joinToString()
        val result = realm.runScript("function retire() { rememberFrame(); return arguments[511]; } retire($args);")

        assertEquals(512.0, result)
        assertTrue(retired.pooled)
        assertTrue(retired.argBuf.isEmpty())
    }
}
