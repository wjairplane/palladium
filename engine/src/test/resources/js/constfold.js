// Differential cases for compile-time constant folding and effectively-constant variables (Compiler/ConstFold/Analyzer.markConstVars): literal-only
// trees must give exactly what running them gives, and every variable that is NOT provably constant must keep reading its live value.
// constfold.expected is what Node 22 printed for this file. Regenerate with:
//   node -e "global.print=console.log; eval(require('fs').readFileSync('constfold.js','utf8'))" > constfold.expected
function show(v) {
  if (typeof v === 'number') return Object.is(v, -0) ? '-0' : String(v);
  if (Array.isArray(v)) return '[' + v.map(show).join(',') + ']';
  return typeof v === 'string' ? JSON.stringify(v) : String(v);
}
function T(name, fn) { var r; try { r = show(fn()); } catch (e) { r = 'threw ' + (e && e.constructor && e.constructor.name); } print(name + ': ' + r); }

// ---- literal trees
T('shifts', function () { return [1 << 31, 1 << 32, 1 << 33, -1 >>> 0, -1 >>> 31, -1 >> 31, 1 >>> 32, 2147483648 | 0, 4294967296 >> 0, 4294967297 | 0, -2147483649 | 0, 1e10 | 0, -1e10 >>> 0, 1.9 | 0, -1.9 | 0, NaN | 0, Infinity | 0]; });
T('arithmetic', function () { return [5 / 0, -5 / 0, 0 / 0, -5 % 5, 5 % -3, -5 % 3, 5.5 % 2, 0 * -1, 1 / 3 * 3, 0.1 + 0.2, 2 ** 31, 2 ** -1, 2 ** 0.5, (-8) ** (1 / 3), 1 ** Infinity, 2 ** 1024, 7 % 0, 1e21 + 1, 9007199254740993 + 0, 5 % Infinity]; });
T('unary', function () { return [-0, +0, ~5.7, ~-1, ~~(2 ** 32 + 5), ~4294967295, - -3, -(-0), ~"7", -"3", +"4", ~null, -true]; });
T('zero sign', function () { return [Object.is(0 * -1, -0), Object.is(-0 + 0, 0), Object.is(-0 - 0, -0), Object.is(0 / -5, -0), Object.is(-0 | 0, 0), Object.is(-(0), -0), Object.is(-5 % 5, -0), Object.is(-0 * 1, -0)]; });
T('strings', function () { return ['a' + 1 + 2, 1 + 2 + 'a', 'x' + 0.1 + 0.2, 'x' + 1e21, 'x' + -0, 'x' + NaN, 'x' + Infinity, 'x' + 1e-7, 'x' + 123456789012345680000, 1 + 'x' + 1, 'a' + 'b' + 'c', 'é' + '\u{1F600}', '' + 0.000001, '' + 1 / 3]; });
T('mixed arithmetic left alone', function () { return ['5' - 1, '5' * '2', '3' / 2, 'a' - 1, '8' | 1, '8' << '1', '2' ** '3', true + 1, null + 1, undefined + 1, [] + 1, {} + 1]; });
T('length', function () { return ['abc'.length, ''.length, '\u{1F600}'.length, (a => a).length, ((a, b) => 1).length, (function (a, b = 1, c) {}).length, ((...r) => 1).length, (function () {}).length, ((a, b, c) => 0).length + 5, ((a) => 0).length + 893194719 ^ 5, (async function (a, b) {}).length, (function* (a) {}).length]; });
T('long chain', function () { return 1 ^ 2 ^ 3 ^ 4 ^ 5 ^ 6 ^ 7 ^ 8 ^ 9 ^ 10 ^ 11 ^ 12 ^ 13 ^ 14 ^ 15 ^ 16 ^ 17 ^ 18 ^ 19 ^ 20 ^ 21 ^ 22 ^ 23 ^ 24 ^ 25 ^ 26 ^ 27 ^ 28 ^ 29 ^ 30 ^ 31 ^ 32 ^ 33 ^ 34 ^ 35; });
T('precedence', function () { return [1 + 2 * 3 - 4 / 2, (1 + 2) * 3, 1 << 2 + 1, 6 & 3 | 8 ^ 1, 2 ** 3 ** 2, 10 - 2 - 3, 2 * 3 % 4, 1 + 2 + '3' + 4 + 5]; });
T('big strings', function () { var s = 'abcdefghij'; return ('0123456789'.length + s.length) + 'x'; });
T('const in case labels', function () { var k = 3 ^ 1, out = []; for (var v = 0; v < 6; v++) switch (v) { case k: out.push('k'); break; case 1 + 1: out.push('two'); break; case 'a' + 1: out.push('never'); break; default: out.push('d'); } return out; });

// ---- effectively constant variables (these may fold)
T('opaque constant', function () { return (function () { ; function f(x) { return (x & g0) | (x & g1); }; var k = (a => a).length + 893194719; ; var g0 = (893194727 ^ k), g1 = ~g0; var a2, a3; return [k, g0, g1, f(12345), (function () { return k ^ g0 ^ 5; })(), a2, a3]; })(); });
T('chained constants', function () { return (function () { var a = 5, b = a * 2, c = 'v' + b, d = c + a; return [a, b, c, d, a + b + c]; })(); });
T('const and let', function () { return (function () { const a = 6; let b = a + 1; const c = 'x' + b; return [a, b, c, (function () { return a * b; })()]; })(); });
T('used by closures before the statement runs', function () { return (function () { var get = function () { return k; }; var k = 42; return [get(), k]; })(); });
T('typeof and templates', function () { return (function () { var k = 7; return [typeof k, `${k}`, k + '', [k], { k: k }.k, k in [1, 2, 3, 4, 5, 6, 7, 8], k === 7, delete k]; })(); });
T('negative zero kept', function () { return (function () { var z = -0, m = 0 * -1; return [Object.is(z, -0), Object.is(m, -0), 1 / z, 1 / m]; })(); });
T('NaN and Infinity', function () { return (function () { var n = 0 / 0, i = 1 / 0; return [n !== n, i, -i, n + 1, i - i]; })(); });
T('large numbers', function () { return (function () { var b = 2 ** 53 + 2, c = 4294967295, d = c | 0, e = c >>> 0; return [b, c, d, e, b + c, d ^ 65535]; })(); });
T('in a generator and async function', function () { return (function () { var out = []; function* g() { var k = 3; yield k; yield k + 1; } for (var v of g()) out.push(v); return out; })(); });
T('arrow functions', function () { return (() => { var k = 9; return [k, (() => k + 1)()]; })(); });
T('strict mode', function () { return (function () { 'use strict'; var k = 10; return [k, (function () { return k * 2; })()]; })(); });
T('module-like nesting', function () { return (function () { var a = 1; return (function () { var b = a + 1; return (function () { var c = b + 1; return [a, b, c]; })(); })(); })(); });

// ---- must NOT fold: any other write, a read that can come first, or a way to reach the name
T('assigned again', function () { return (function () { var x = 5; x = 6; return [x, (function () { return x; })()]; })(); });
T('compound assignment', function () { return (function () { var x = 5; x += 1; var y = 1; y++; var z = 8; --z; return [x, y, z]; })(); });
T('redeclared', function () { return (function () { var x = 1; var x = 2; return x; })(); });
T('declared in a loop', function () { return (function () { var out = []; for (var i = 0; i < 3; i++) { var x = i; out.push(x); } return out; })(); });
T('for-in and for-of targets', function () { return (function () { var k = 1; for (k in { a: 1 }); var j = 2; for (j of [7, 8]); return [k, j]; })(); });
T('destructuring targets', function () { return (function () { var a = 1, b = 2; [a, b] = [b, a]; var c = 3; ({ c } = { c: 4 }); return [a, b, c]; })(); });
T('read before the declaration', function () { return (function () { var r = g(); var x = 5; function g() { return typeof x; } return [r, x]; })(); });
T('read in an earlier initialiser', function () { return (function () { var a = b + 1, b = 2; return [a, b]; })(); });
T('read after a call', function () { return (function () { var log = []; function f() { log.push(typeof k); } f(); var k = 1; f(); return log; })(); });
T('hoisted function reads it', function () { return (function () { function h() { return x; } var before = h(); var x = 5; return [before, h()]; })(); });
T('parameter of the same name', function () { return (function (x) { var x = 5; return x; })(1); });
T('parameter reassigned', function () { return (function (x) { var x = 5; x = 7; return x; })(1); });
T('function of the same name', function () { return (function () { var f = 5; function f() {} return typeof f; })(); });
T('Annex B block function', function () { return (function () { var q = 1; { function q() {} } return typeof q; })(); });
T('catch parameter', function () { return (function () { var x = 5; try { throw 1; } catch (x) { var x = 7; } return x; })(); });
T('direct eval writes', function () { return (function () { var x = 5; eval('x = 7'); return x; })(); });
T('direct eval in a nested function', function () { return (function () { var x = 5; function w() { eval('x = 8'); } w(); return x; })(); });
T('direct eval reads', function () { return (function () { var x = 5; return eval('x + 1'); })(); });
T('with', function () { return (function () { var x = 5; with ({ x: 9 }) { var inside = x; } return [x, inside]; })(); });
T('with writes', function () { return (function () { var x = 5; var o = { x: 1 }; with (o) { x = 2; } return [x, o.x]; })(); });
T('let in a block', function () { return (function () { var out = []; for (var i = 0; i < 3; i++) { let x = i * 2; out.push(x); } return out; })(); });
T('conditional declaration', function () { return (function (c) { if (c) { var x = 5; } return x; })(false); });
T('declared after a statement', function () { return (function () { var y = Math.max(1, 2); var x = 5; return [y, x]; })(); });
T('uninitialised', function () { return (function () { var x; var r = x; x = 3; return [r, x]; })(); });
T('TDZ', function () { return (function () { var r; try { r = typeof k; } catch (e) { r = e.constructor.name; } let k = 3; return r; })(); });
T('closure counter', function () { return (function () { var n = 0; function inc() { return ++n; } inc(); inc(); return n; })(); });
T('arguments object', function () { return (function () { var x = 3; return arguments.length + x; })(1, 2); });
T('a name shadowed in a nested function', function () { return (function () { var x = 5; return (function (x) { x = 1; return x; })(9) + x; })(); });

// ---- top level: a classic script's var is a property of the global object; const may fold, let and var may not
var GV = 5;
function readGV() { return GV; }
GV = 9;
T('global var changed later', function () { return [readGV(), GV, globalThis.GV]; });
var GV2 = 6;
T('global var through the global object', function () { var before = GV2; globalThis.GV2 = 7; return [before, GV2]; });
let GL = 3;
function readGL() { return GL; }
GL = 4;
T('global let changed later', function () { return [readGL(), GL]; });
const GC = 11;
function readGC() { return GC + 1; }
T('global const', function () { return [readGC(), GC, GC ^ 3]; });
T('global const reassign throws', function () { try { GC = 1; } catch (e) { return e.constructor.name + ' ' + GC; } });

// ---- switch with constant labels (a jump table): strict equality, order, fall through, default anywhere
function sw(v) {
  var out = [];
  switch (v) {
    case 1: out.push('one');
    case 2: out.push('two'); break;
    case 'a': out.push('str a'); break;
    case 0: out.push('zero'); break;
    default: out.push('default');
    case 3: out.push('three'); break;
    case 'b' + 'c': out.push('bc'); break;
    case 1: out.push('dup one'); break;
    case NaN: out.push('nan'); break;
    case 2 ** 40: out.push('big'); break;
    case -5: out.push('minus five'); break;
  }
  return out.join(',');
}
T('switch table values', function () { return [1, 2, 3, 0, -0, 'a', 'bc', 'b', '1', 1.0, 2 ** 40, -5, 5, NaN, undefined, null, true, false, {}, [], [1], 'A', '', 1n, Symbol.iterator ? 7 : 7].map(sw); });
T('switch table coercions never apply', function () { return [{ valueOf: function () { return 1; } }, { toString: function () { return 'a'; } }, new Number(1), new String('a'), [2], [3]].map(sw); });
T('switch table without default', function () { function f(v) { switch (v) { case 'x': return 1; case 'y': return 2; case 3: return 3; case 4 + 4: return 8; } return 'none'; } return ['x', 'y', 3, 8, 'z', 4, undefined, 3.5].map(f); });
T('switch table with default first', function () { function f(v) { var r = ''; switch (v) { default: r += 'd'; case 1: r += '1'; break; case 2: r += '2'; case 3: r += '3'; } return r; } return [0, 1, 2, 3, 4, 'x'].map(f); });
T('switch table in loops', function () { var out = []; for (var i = 0; i < 8; i++) { switch (i & 3) { case 0: continue; case 1: out.push('a'); break; case 2: out.push('b'); case 3: out.push('c'); } out.push('|'); } return out.join(''); });
T('switch table nested and labelled', function () { var out = []; outer: for (var i = 0; i < 4; i++) { switch (i) { case 0: out.push('z'); break; case 1: switch ('q') { case 'p': out.push('p'); break; case 'q': out.push('q'); continue outer; case 'r': out.push('r'); } out.push('no'); break; case 2: out.push('two'); break outer; case 3: out.push('three'); } } return out; });
T('switch table scopes and closures', function () { var fns = []; for (var i = 0; i < 4; i++) { switch (i) { case 0: let a = 'A'; fns.push(function () { return a; }); break; case 1: fns.push(function () { return typeof a; }); break; case 2: function g() { return 'g'; } fns.push(g); break; case 3: fns.push(function () { return 3; }); } } return fns.map(function (f) { try { return f(); } catch (e) { return e.constructor.name; } }); });
T('switch table with constant variables as labels', function () { return (function () { var k = 3, m = k + 1, s = 'a' + k; function f(v) { switch (v) { case k: return 'k'; case m: return 'm'; case s: return 's'; case k * m: return 'km'; default: return '-'; } } return [3, 4, 'a3', 12, 5].map(f); })(); });
T('switch table with a non-constant label stays sequential', function () { var n = 2, log = []; function lab(x) { log.push(x); return x; } function f(v) { switch (v) { case 1: return 'one'; case lab(2): return 'two'; case 3: return 'three'; case lab(n + 1): return 'n+1'; } return 'none'; } return [f(1), f(2), f(3), f(4), log.join('')]; });
T('switch table in a generator', function () { function* g(v) { switch (v) { case 'a': yield 1; case 'b': yield 2; break; case 'c': yield 3; default: yield 4; } } return [Array.from(g('a')), Array.from(g('b')), Array.from(g('c')), Array.from(g('z'))]; });
T('switch table in try finally', function () { function f(v) { try { switch (v) { case 1: return 'a'; case 2: throw 'b'; case 3: break; case 4: return 'd'; } return 'after'; } catch (e) { return 'caught ' + e; } finally { out.push(v); } } var out = []; return [f(1), f(2), f(3), f(4), f(5), out]; });

// ---- comma expressions with leading constants, small array literals built from the stack
T('comma with leading constants', function () { var o = { x: 5, f: function () { return this === o ? 'obj' : typeof this; } }; var k = 4; return [(0, o.f)(), (1, 2, 3), ('a', k, 'b'), (0, o.f).call(o), (0, 1 + 2), (k, 0), (0, eval)('typeof o'), eval('0, 7')]; });
T('array literals', function () { var a = 1, b = 'x', n = 0; function side() { return ++n; } var r = [[a, b], [a], [side(), side(), side()], [a, [b, a], side()], [a, b, a, b, a, b, a, b, a, b], [, a], [a, ...[b, b]], [a + 1, b + 2], [(0, a), (1, b)]]; return [r, n, r[2] === r[2], r[0].length, Array.isArray(r[0]), r[3][1][0]]; });
T('array literal order and throw', function () { var log = []; function t(x) { log.push(x); return x; } var arr = [t(1), t(2), t(3)]; try { [t(4), (function () { throw 'boom'; })(), t(5)]; } catch (e) { log.push(e); } return [arr, log]; });
T('array literal in generator', function () { function* g(a) { var r = [a, yield a, a + 1]; return r; } var it = g(1); var x = it.next(); var y = it.next('sent'); return JSON.stringify([x, y]); });

// ---- a[k] op= v and a[k]++ with number keys (no string made from the key)
T('element compound assignment with number keys', function () {
  var a = [1, 2, 3], o = {}, ta = new Uint8Array(3), n = 0, log = [];
  var key = { toString: function () { log.push('key'); return '1'; }, valueOf: function () { log.push('valueOf'); return 7; } };
  a[0]++; ++a[1]; a[2] ^= 5; a[-0] += 10; a[1.5] = 4; a[1.5] += 1; a[NaN] = 1; a[NaN] *= 3; a[2 ** 32] = 9; a[2 ** 32]++;
  o[3] = 1; o[3] += 4; o[-1] = 2; o[-1]--; o[1e21] = 1; o[1e21]++;
  ta[0] += 300; ta[1]++; ta[5]++; ta[2] |= 255;
  a[key]++; o[key] += 2; var r = [a.join(), a[1.5], a[NaN], a[2 ** 32], Object.keys(o).join(), o[3], o[-1], o[1e21], ta.join(), log.length > 0];
  var s = 'abc', i = 1; s[i] += 'x'; r.push(s);
  try { null[0]++; } catch (e) { r.push(e.constructor.name); }
  try { var u; u[2] += 1; } catch (e) { r.push(e.constructor.name); }
  var m = [5, 6, 7]; for (var j = 0; j < 3; j++) { m[j] <<= 2; m[j] += j; } r.push(m.join());
  var big = [0]; big[5] = 1; big[5] += 2; big[4] |= 1; r.push(big.length, big.join());
  return r;
});

// ---- merged ops: r[imm], a === b jumping when equal, store then load of the same variable
T('constant index of a local', function () {
  var a = [10, 20, 30], h = [1, , 3], s = 'xyz', u, n = null, o = { 0: 'zero', 1: 'one' }, ta = new Int16Array([5, -6]), big = [];
  var r = [a[0], a[2], a[3], h[1], h[2], s[1], s[5], o[0], o[1], ta[1], ta[2], big[0], a[-1 + 1], a[893194719]];
  try { u[0]; } catch (e) { r.push(e.constructor.name + ' ' + e.message); }
  try { n[1]; } catch (e) { r.push(e.constructor.name + ' ' + e.message); }
  return r;
});
T('constant index in loops and closures', function () { var t = [1, 2, 3, 4], sum = 0; for (var i = 0; i < 100; i++) { sum += t[i & 3] + t[2]; } return [sum, (function () { return t[1] + t[3]; })()]; });
T('equality jump', function () {
  var out = [], i = 0, v = 3, w = '3', x = NaN, y = -0, z = 0;
  if (v === 3) out.push('a'); if (v === w) out.push('b'); if (x === x) out.push('c'); if (y === z) out.push('d');
  do { i++; } while (i === 1 || i === 3); out.push(i);
  while (v === 3 && i < 9) { i += 2; if (i === 6) break; } out.push(i);
  out.push(v === 3 ? 'yes' : 'no', w === '3' || 'x', [1, 2].length === 2 && 'ok');
  return out;
});
T('store then load of the same variable', function () {
  var a, b, o = { p: 5 }; a = o; b = a.p; var c = [a, a.p]; var s = 'q'; s = s + 'r'; s = s + 's'; var d = s.length;
  var f = function () { return 7; }; var g = f(); g = g + 1; var h = g * 2;
  var u; u = 5; var k = u + 1; u = u + 1;
  return [b, c.length, s, d, g, h, k, u];
});
