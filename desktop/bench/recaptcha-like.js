// Shapes of reCAPTCHA's worker computation (obfuscated string decoding): UTF-8 encode into a plain array, base64 decode through a
// closure + char lookup table, XOR-decrypt with a PRNG closure + fromCharCode, byte-wise xor into an array.
(function () {
  var N = 60000, text = ''; for (var i = 0; i < N; i++) text += String.fromCharCode(32 + (i * 7) % 90) + (i % 97 == 0 ? 'é' : '');
  function utf8(k) {
    var G = [], S, I = 0, F, R = 63, O = [240, 12, 128], C = ['charCodeAt', 25, 4];
    for (S = 0; S < k.length; S++) F = k[C[0]](S), F < O[2] ? G[I++] = F : (F < 2048 ? G[I++] = F >> 6 | 192 : ((F & 64512) == 55296 && S + 1 < k.length && (k[C[0]](S + 1) & 64512) == 56320 ? (F = 65536 + ((F & 1023) << 10) + (k[C[0]](++S) & 1023), G[I++] = F >> 18 | O[0], G[I++] = F >> O[1] & R | O[2]) : G[I++] = F >> O[1] | 224, G[I++] = F >> 6 & R | O[2]), G[I++] = F & R | O[2]);
    return G;
  }
  var alpha = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=', Bn = {}; for (var i = 0; i < alpha.length; i++) Bn[alpha.charAt(i)] = i;
  function b64enc(bytes) { var out = ''; for (var i = 0; i < bytes.length; i += 3) { var a = bytes[i], b = bytes[i + 1] || 0, c = bytes[i + 2] || 0; out += alpha.charAt(a >> 2) + alpha.charAt((a & 3) << 4 | b >> 4) + alpha.charAt((b & 15) << 2 | c >> 6) + alpha.charAt(c & 63) } return out }
  function b64dec(S) {
    var I = 0, out = [], N = function (d, x, K) { for (; I < S.length;) { if (K = (x = S.charAt(I++), Bn[x]), K != null) return K; if (!Bn.hasOwnProperty(x)) throw Error('bad ' + x) } return d }, F, C, Z, O, G = [64, 6, 0], J = 0;
    for (;;) { F = (C = N(-1), Z = N(G[2]), O = N(G[2]), N(G[2])); if (C == -1) break; out[J++] = C << 2 | Z >> 4; if (O != 64) out[J++] = (Z & 15) << 4 | O >> 2; }
    return out;
  }
  function prng(seed) { var s = seed | 0; return function () { s = (s * 1103515245 + 12345) & 0x7fffffff; return s >> 16 & 255 } }
  function decrypt(F, seed) { var O = prng(seed), I = ''; for (var G = 0; G < F.length; G++) I += String.fromCharCode(F.charCodeAt(G) ^ O()); return I }
  function xorBytes(k, key) { var F = [], O; for (O = 0; O < k.length; O++) F['push'](k[O] ^ key[O % key.length]); return F }
  var t = 0, bytes, b, d, dec, T = {};
  function lap(n, t0) { T[n] = (T[n] || 0) + (Date.now() - t0) }
  for (var r = 0; r < 3; r++) {
    var t0 = Date.now(); bytes = utf8(text); t += bytes.length; lap('utf8', t0);
    t0 = Date.now(); b = b64enc(bytes); t += b.length; lap('b64enc', t0);
    t0 = Date.now(); dec = b64dec(b); t += dec.length; lap('b64dec', t0);
    t0 = Date.now(); d = decrypt(text, 7); t += d.length; lap('decrypt', t0);
    t0 = Date.now(); t += xorBytes(bytes, [1, 2, 3, 4, 5]).length; lap('xorBytes', t0);
  }
  console.log(JSON.stringify(T));
  return t;
})()
