package app.palladium.engine

import app.palladium.engine.js.Dbl
import app.palladium.engine.js.Realm
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class JsAllocationTest {
    @Test fun reuseBoxesWithoutLosingSpecialValues() {
        val r = Realm()
        r.evalScript("function add(x,y){return x+y} function sub(x,y){return x-y} function inc(x){return ++x}")
        for (expr in listOf("add(3,4)", "sub(12,5)", "inc(6)", "new Uint8Array([7])[0]")) {
            assertSame(Dbl.of(7), r.evalScript(expr), expr)
        }
        assertEquals(true, r.evalScript("""
            Object.is(add(-0,-0),-0) && Object.is(sub(-0,0),-0) && Object.is(sub(1,1),0)
              && Number.isNaN(sub(Infinity,Infinity)) && add(Infinity,1) === Infinity
              && add(1,0.25) === 1.25 && sub(-2147483648,1) === -2147483649
        """))
    }

    @Test fun copiesUseViewOffsetsAndPreserveBits() {
        assertEquals(true, Realm().evalScript("""
            let a = new Uint8Array([0,1,2,3,4,5]);
            a.subarray(1).set(a.subarray(1,4),1);
            let bits = new Uint32Array([0,0x7fc01234,0x80000000]);
            let view = new Float32Array(bits.buffer,4);
            let clone = new Float32Array(view);
            let dst = new Float32Array(3);
            dst.set(clone,1);
            bits[1] = 0;
            a.join() === "0,1,1,2,3,5" && new Uint32Array(dst.buffer)[1] === 0x7fc01234
              && Number.isNaN(clone[0]) && Object.is(dst[2],-0)
        """))
    }

    @Test fun conversionsSnapshotOverlappingInput() {
        assertEquals(true, Realm().evalScript("""
            let bytes = new Uint8Array([1,2,3,4,5,6,7,8]);
            let words = new Uint16Array(bytes.buffer);
            words.set(bytes.subarray(1,4),1);
            let clamped = new Uint8ClampedArray(new Float64Array([-3,0.5,1.5,300]));
            let rejected = false;
            try { bytes.set(new BigInt64Array(1)); } catch (e) { rejected = e instanceof TypeError; }
            rejected && words.subarray(1).join() === "2,3,4" && clamped.join() === "0,0,2,255"
        """))
    }

    @Test fun arrayLikeSetChecksLengthBeforeReadingAndWritesInOrder() {
        assertEquals(true, Realm().evalScript("""
            let dst = new Uint8Array(2), reads = 0, rejected = false;
            try { dst.set({length:3, get 0(){reads++; return 1}}); } catch (e) { rejected = e instanceof RangeError; }
            dst.set({length:2, 0:12, get 1(){return dst[0]+1}});
            rejected && reads === 0 && dst[1] === 13
        """))
    }
}
