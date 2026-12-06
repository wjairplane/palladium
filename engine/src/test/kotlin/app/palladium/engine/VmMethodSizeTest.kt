package app.palladium.engine

import java.io.DataInputStream
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * HotSpot never compiles a method with more than 8000 bytes of bytecode (-XX:+DontCompileHugeMethods): VM.loop at 8385 bytes ran 9 times slower
 * than at 7974 (measured), with no error anywhere. ART also handles huge methods badly. This reads the compiled class and fails when the
 * interpreter loop or its cold-op companion grows past the limit; move ops into helper methods instead (see VM.call, VM.construct).
 */
class VmMethodSizeTest {
    private fun codeLengths(cls: String): Map<String, Int> {
        val inp = DataInputStream(VmMethodSizeTest::class.java.getResourceAsStream("/" + cls.replace('.', '/') + ".class")!!)
        inp.readInt(); inp.readUnsignedShort(); inp.readUnsignedShort()
        val n = inp.readUnsignedShort()
        val utf = arrayOfNulls<String>(n)
        var i = 1
        while (i < n) {
            when (val tag = inp.readUnsignedByte()) {
                1 -> utf[i] = inp.readUTF()
                3, 4, 9, 10, 11, 12, 17, 18 -> inp.skipBytes(4)
                5, 6 -> { inp.skipBytes(8); i++ }
                7, 8, 16, 19, 20 -> inp.skipBytes(2)
                15 -> inp.skipBytes(3)
                else -> error("constant pool tag $tag")
            }
            i++
        }
        inp.skipBytes(6)
        inp.skipBytes(2 * inp.readUnsignedShort())
        fun skipAttrs() { repeat(inp.readUnsignedShort()) { inp.skipBytes(2); inp.skipBytes(inp.readInt()) } }
        repeat(inp.readUnsignedShort()) { inp.skipBytes(6); skipAttrs() }
        val out = HashMap<String, Int>()
        repeat(inp.readUnsignedShort()) {
            inp.skipBytes(2); val name = utf[inp.readUnsignedShort()]!!; inp.skipBytes(2)
            repeat(inp.readUnsignedShort()) {
                val an = utf[inp.readUnsignedShort()]; val len = inp.readInt()
                if (an == "Code") { inp.skipBytes(4); out[name] = maxOf(out[name] ?: 0, inp.readInt()); inp.skipBytes(len - 8) } else inp.skipBytes(len)
            }
        }
        return out
    }

    @Test fun interpreterMethodsStayUnderHotSpotsJitLimit() {
        val sizes = codeLengths("app.palladium.engine.js.VM")
        for (m in listOf("loop", "coldOp")) {
            val s = sizes[m] ?: error("no method $m")
            assertTrue(s < 8000, "VM.$m is $s bytes of bytecode; HotSpot does not JIT methods of 8000 or more")
        }
    }
}
