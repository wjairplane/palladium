package app.palladium.engine

import kotlin.test.*

/** `crypto.subtle.digest`: what libraries hash with (NYT's Apollo persisted-query ids, content hashes). */
class CryptoSubtleTest {
    private val hex = "function hex(b) { return Array.prototype.map.call(new Uint8Array(b), function (x) { return ('0' + x.toString(16)).slice(-2); }).join(''); }"

    @Test fun sha256OfAStringMatchesTheKnownValue() {
        val out = PageRun.lines("""
            $hex
            crypto.subtle.digest('SHA-256', new TextEncoder().encode('abc')).then(function (b) { print(b instanceof ArrayBuffer); print(hex(b)); });
        """)
        assertEquals(listOf("true", "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"), out)
    }

    @Test fun otherShaSizesAndObjectAlgorithmNames() {
        val out = PageRun.lines("""
            $hex
            var d = new TextEncoder().encode('abc');
            crypto.subtle.digest({ name: 'sha-1' }, d).then(function (b) { print(hex(b)); });
            crypto.subtle.digest('SHA-512', d.buffer).then(function (b) { print(b.byteLength); });
            crypto.subtle.digest('SHA-384', d).then(function (b) { print(b.byteLength); });
        """)
        assertEquals(listOf("a9993e364706816aba3e25717850c26c9cd0d89d", "64", "48"), out)
    }

    @Test fun anUnknownAlgorithmRejects() {
        val out = PageRun.lines("""
            crypto.subtle.digest('MD5', new Uint8Array(1)).then(function () { print('resolved'); }, function (e) { print(e.name); });
            crypto.subtle.digest('SHA-256', 'text').then(function () { print('resolved'); }, function (e) { print(e instanceof TypeError); });
        """)
        assertEquals(listOf("NotSupportedError", "true"), out)
    }
}
