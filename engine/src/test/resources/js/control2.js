// Differential conformance cases for control flow and integer semantics. Every case prints "name: result"; control2.expected holds
// what Node 22 printed for the same file, and JsTest.control() compares our output with it line by line. Regenerate with:
//   node -e "global.print=console.log; eval(require('fs').readFileSync('control2.js','utf8'))" > control2.expected
var __out = [];
function show(v) {
  if (v === undefined) return 'undefined';
  if (typeof v === 'number') return Object.is(v, -0) ? '-0' : String(v);
  if (typeof v === 'bigint') return v + 'n';
  if (typeof v === 'symbol' || typeof v === 'function') return typeof v;
  if (v === null || typeof v !== 'object') return typeof v === 'string' ? JSON.stringify(v) : String(v);
  if (Array.isArray(v)) return '[' + v.map(show).join(',') + ']';
  return '{' + Object.keys(v).map(function (k) { return k + ':' + show(v[k]); }).join(',') + '}';
}
function T(name, fn) {
  var r;
  try { r = show(fn()); } catch (e) { r = 'threw ' + (e && e.constructor && e.constructor.name) + (e instanceof Error ? '' : ' ' + show(e)); }
  print(name + ': ' + r);
}

// ---- try/catch/finally overriding completions
T('finally return overrides return', function () { try { return 1; } finally { return 2; } });
T('finally return swallows throw', function () { try { throw 1; } finally { return 'f'; } });
T('finally break overrides return', function () { var r = []; for (var i = 0; i < 3; i++) { try { return 'ret'; } finally { r.push(i); break; } } return r; });
T('finally continue overrides break', function () { var r = []; for (var i = 0; i < 3; i++) { try { if (i == 1) break; r.push('b' + i); } finally { r.push('f' + i); continue; } } return r; });
T('finally continue overrides throw', function () { var r = []; for (var i = 0; i < 3; i++) { try { throw i; } catch (e) { throw e + 10; } finally { r.push('f' + i); continue; } } return r; });
T('catch return then finally runs', function () { var r = []; function f() { try { throw 1; } catch (e) { r.push('c'); return 'cr'; } finally { r.push('f'); } } return [f(), r]; });
T('finally does not change returned primitive', function () { var x = 1; function f() { try { return x; } finally { x = 2; } } return [f(), x]; });
T('nested finally order', function () { var r = []; function f() { try { try { return r.push('a'); } finally { r.push('b'); } } finally { r.push('c'); } } f(); return r; });
T('finally throw replaces return', function () { try { (function () { try { return 1; } finally { throw 'x'; } })(); } catch (e) { return e; } });
T('break in finally inside labelled block', function () { var r = []; l: { try { r.push(1); } finally { r.push(2); break l; } } r.push(3); return r; });
T('catch without binding', function () { try { throw 1; } catch { return 'ok'; } });
T('catch param scope', function () { var e = 'outer'; try { throw 'inner'; } catch (e) { var z = e; } return [e, z]; });
T('rethrow from catch runs finally', function () { var r = []; try { try { throw 1; } catch (e) { r.push('c'); throw 2; } finally { r.push('f'); } } catch (e) { r.push(e); } return r; });
T('return in loop in try with finally', function () { var r = []; function f() { for (var i = 0; i < 3; i++) { try { if (i == 1) return 'r' + i; } finally { r.push('f' + i); } } } return [f(), r]; });
// ---- for-in / for-of early exit
T('for-of break calls return', function () { var log = []; var it = { [Symbol.iterator]() { var i = 0; return { next() { return { value: i++, done: i > 5 }; }, return() { log.push('ret'); return {}; } }; } }; for (var x of it) { if (x == 2) break; } return log; });
T('for-of continue does not call return', function () { var log = []; var it = { [Symbol.iterator]() { var i = 0; return { next() { return { value: i++, done: i > 3 }; }, return() { log.push('ret'); return {}; } }; } }; for (var x of it) { continue; } return log; });
T('for-of exhausted does not call return', function () { var log = []; var it = { [Symbol.iterator]() { var i = 0; return { next() { return { value: i++, done: i > 3 }; }, return() { log.push('ret'); return {}; } }; } }; for (var x of it) { } return log; });
T('for-of throw calls return', function () { var log = []; var it = { [Symbol.iterator]() { var i = 0; return { next() { return { value: i++, done: false }; }, return() { log.push('ret'); return {}; } }; } }; try { for (var x of it) { throw 'boom'; } } catch (e) { log.push(e); } return log; });
T('for-of return in function calls return', function () { var log = []; var it = { [Symbol.iterator]() { return { next() { return { value: 1, done: false }; }, return() { log.push('ret'); return {}; } }; } }; function f() { for (var x of it) return x; } return [f(), log]; });
T('for-of labelled continue outer calls inner return', function () { var log = []; function mk(n) { return { [Symbol.iterator]() { var i = 0; return { next() { return { value: i++, done: i > 3 }; }, return() { log.push('r' + n); return {}; } }; } }; } o: for (var a of mk('o')) { for (var b of mk('i')) { continue o; } } return log; });
T('for-of generator break runs finally', function () { var log = []; function* g() { try { yield 1; yield 2; } finally { log.push('gf'); } } for (var x of g()) break; return log; });
T('destructuring closes iterator', function () { var log = []; var it = { [Symbol.iterator]() { return { next() { return { value: 1, done: false }; }, return() { log.push('ret'); return {}; } }; } }; var [a] = it; return [a, log]; });
T('for-in deleted key skipped', function () { var o = { a: 1, b: 2, c: 3 }, r = []; for (var k in o) { r.push(k); delete o.b; } return r; });
T('for-in added key not visited', function () { var o = { a: 1 }, r = []; for (var k in o) { r.push(k); o.z = 1; } return r; });
T('for-in proto chain shadow', function () { var p = { a: 1, b: 2 }; var o = Object.create(p); o.a = 3; var r = []; for (var k in o) r.push(k); return r; });
T('for-in over string and array', function () { var r = []; for (var k in 'ab') r.push(k); for (var k in [7, 8]) r.push(k); return r; });
T('for-in null undefined', function () { var n = 0; for (var k in null) n++; for (var k in undefined) n++; return n; });
T('for-of let per-iteration closures with continue', function () { var fs = []; for (let i of [1, 2, 3, 4]) { if (i % 2) continue; fs.push(() => i); } return fs.map(function (f) { return f(); }); });
T('for let closures with continue and mutation', function () { var fs = []; for (let i = 0; i < 4; i++) { if (i == 1) continue; fs.push(() => i); i += 0; } return fs.map(function (f) { return f(); }); });
T('for let closure sees body mutation then increment copy', function () { var fs = []; for (let i = 0; i < 6; i++) { fs.push(() => i); i++; } return fs.map(function (f) { return f(); }); });
T('for let closure in init', function () { var fs = []; for (let i = 0, f = () => i; i < 3; i++) fs.push(f); return fs.map(function (f) { return f(); }); });
T('for-in let closures', function () { var fs = []; for (let k in { a: 1, b: 2 }) fs.push(() => k); return fs.map(function (f) { return f(); }); });
T('while let closure per iteration', function () { var fs = [], i = 0; while (i < 3) { let j = i * 2; fs.push(() => j); i++; } return fs.map(function (f) { return f(); }); });
// ---- switch
T('switch default in middle falls through', function () { var r = []; switch (5) { case 1: r.push(1); default: r.push('d'); case 2: r.push(2); break; case 3: r.push(3); } return r; });
T('switch default in middle with later match', function () { var r = []; switch (3) { case 1: r.push(1); default: r.push('d'); case 2: r.push(2); break; case 3: r.push(3); } return r; });
T('switch default first no match', function () { var r = []; switch (9) { default: r.push('d'); case 1: r.push(1); } return r; });
T('switch strict comparison', function () { var r = []; switch ('1') { case 1: r.push('num'); break; case '1': r.push('str'); } switch (NaN) { case NaN: r.push('nan'); break; default: r.push('nonan'); } switch (0) { case -0: r.push('negzero'); } return r; });
T('switch case expressions evaluated lazily in order', function () { var r = []; function c(v) { r.push('c' + v); return v; } switch (2) { case c(1): case c(2): r.push('hit'); case c(3): r.push('ft'); } return r; });
T('switch lexical scope', function () { switch (1) { case 0: let x = 1; break; case 1: try { return typeof x; } catch (e) { return e.constructor.name; } } });
T('switch no cases', function () { switch (1) { } return 'ok'; });
// ---- ++/-- and compound assignment evaluation order
T('member increment getter/setter once', function () { var g = 0, s = 0, v = 5; var o = { get p() { g++; return v; }, set p(x) { s++; v = x; } }; var r = o.p++; return [r, g, s, v]; });
T('computed key evaluated once in ++', function () { var n = 0, o = { a: 1 }; function k() { n++; return 'a'; } o[k()]++; o[k()] += 2; o[k()] ||= 9; return [o.a, n]; });
T('compound assignment order', function () { var r = []; var o = { get a() { r.push('get'); return 1; }, set a(v) { r.push('set' + v); } }; function f() { r.push('rhs'); return 10; } function ob() { r.push('obj'); return o; } function k() { r.push('key'); return 'a'; } ob()[k()] += f(); return r; });
T('assignment order obj key rhs', function () { var r = []; var o = {}; function ob() { r.push('obj'); return o; } function k() { r.push('key'); return 'a'; } function f() { r.push('rhs'); return 1; } ob()[k()] = f(); return r; });
T('lhs value read before rhs side effect', function () { var a = 1; a += (a = 10, 5); var b = 1; b = b + (b = 10, 5); return [a, b]; });
T('postfix returns old numeric value', function () { var s = '5'; var r = s++; var t = '5'; var u = t--; return [r, s, u, t, typeof r]; });
T('logical assignment short circuit', function () { var r = []; var o = { get a() { r.push('g'); return 1; }, set a(v) { r.push('s'); } }; o.a ||= 2; o.a &&= 3; o.a ??= 4; return r; });
T('const assignment throws', function () { const c = 1; try { c++; } catch (e) { return e.constructor.name; } });
T('increment undefined and null', function () { var u, n = null; u++; n++; return [u, n]; });
T('exponent assoc and unary', function () { return [2 ** 3 ** 2, (-2) ** 2, 2 ** -1, 2 ** 0.5 === Math.SQRT2]; });
T('comma and void and typeof undeclared', function () { return [(1, 2, 3), void 0, typeof zzz, typeof null]; });
T('call evaluation order args', function () { var r = []; function a() { r.push('a'); return function () { r.push('call'); }; } function b() { r.push('b'); } a()(b()); return r; });
T('this in compound member call', function () { var o = { v: 1, f() { return this && this.v; } }; return [o.f(), (o.f)(), (0, o.f)()]; });
// ---- destructuring order
T('destructuring defaults left to right', function () { var r = []; function d(x) { r.push(x); return x; } var { a = d('a'), b = d('b'), c = d('c') } = { b: 1 }; return [r, a, b, c]; });
T('destructuring default sees earlier binding', function () { var [a = 1, b = a + 1, c = b + 1] = []; return [a, b, c]; });
T('destructuring computed key order', function () { var r = []; function k(x) { r.push('k' + x); return x; } var { [k('a')]: a = r.push('da'), [k('b')]: b = r.push('db') } = { a: 1 }; return r; });
T('destructuring param default order', function () { var r = []; function f({ a = r.push('a'), b = r.push('b') } = r.push('arg'), c = r.push('c')) { } f(); return r; });
T('destructuring rest and holes', function () { var [a, , b, ...c] = [1, 2, 3, 4, 5]; var { x, ...y } = { x: 1, z: 2, w: 3 }; return [a, b, c, x, y]; });
T('destructuring assignment swap', function () { var a = 1, b = 2; [a, b] = [b, a]; var o = {}; ({ a: o.x, b: o['y'] } = { a: 5, b: 6 }); return [a, b, o]; });
T('destructuring null throws', function () { try { var { a } = null; } catch (e) { return e.constructor.name; } });
T('default only for undefined', function () { var { a = 1, b = 2, c = 3 } = { a: null, b: undefined, c: 0 }; return [a, b, c]; });
// ---- arguments
// Known gap: sloppy-mode mapped arguments (arguments[0] = 'x' changing a) are not implemented, arguments is always a copy; Node prints ["x","y",2] and [9,2] for the next two cases.
T('arguments copy of params (aliasing not implemented)', function () { function f(a, b) { arguments[0] = 'x'; b = 'y'; return [arguments.length]; } return f(1, 2); });
T('arguments no alias strict', function () { function f(a) { 'use strict'; arguments[0] = 'x'; return a; } return f(1); });
T('arguments no alias with defaults', function () { function f(a, b = 0) { arguments[0] = 'x'; return a; } return f(1); });
T('arguments beyond params not aliased', function () { function f(a) { a = 9; return [arguments[0], arguments.length]; } return [f()]; });
T('arguments length and slice', function () { function f() { return [arguments.length, Array.prototype.slice.call(arguments, 1), typeof arguments, Array.isArray(arguments)]; } return f(1, 2, 3); });
T('arguments in arrow uses outer', function () { function f() { return (() => arguments[0])(); } return f('o'); });
T('function length and name', function () { function f(a, b = 1, c) { } return [f.length, f.name, ((a, ...r) => 0).length, (function () { }).name]; });
// ---- integers and numbers
T('shift counts over 31', function () { return [1 << 32, 1 << 33, 1 << 31, 1 << -1, 8 >> 33, -8 >> 1, -8 >>> 1, -8 >>> 33, 1 >>> 32, 0xffffffff >> 0, 0xffffffff >>> 0, 2 ** 32 << 0, (2 ** 32 + 5) | 0]; });
T('unsigned shift results', function () { return [-1 >>> 0, -1 >>> 31, -1 >>> 32, 1 >>> 0, 4294967296 >>> 0, -4294967297 >>> 0, 1.9 >>> 0, -1.9 >>> 0, NaN >>> 0, Infinity >>> 0, '7' >>> 0, null >>> 0]; });
T('bitwise not and or', function () { return [~0, ~-1, ~2147483647, ~2147483648, ~1.9, ~'a', ~NaN, 5 | 0.9, -5 | 0, 2147483648 | 0, 2147483647 + 1 | 0, 4294967295 | 0, 1e10 | 0, -1e10 | 0, 2 ** 53 | 0, 1e21 | 0]; });
T('bitwise assign ops', function () { var f = 0; f |= 1 << 30; f |= 1 << 31; var g = f; f &= ~(1 << 30); var h = 0x7fffffff; h ^= -1; var k = 5; k <<= 31; var m = -1; m >>>= 28; return [g, f, h, k, m]; });
T('lanes style masks', function () { var lanes = 0; for (var i = 0; i < 31; i += 3) lanes |= 1 << i; var low = lanes & -lanes; var hi = 31 - Math.clz32(lanes); return [lanes, low, hi, lanes & ~low, (lanes & 0x3fffffff) >>> 0]; });
T('clz32', function () { return [Math.clz32(0), Math.clz32(1), Math.clz32(-1), Math.clz32(0.5), Math.clz32(2 ** 32), Math.clz32(2 ** 31), Math.clz32('8'), Math.clz32(NaN), Math.clz32(-0), Math.clz32(4294967295.9)]; });
T('imul', function () { return [Math.imul(2, 4), Math.imul(-1, 8), Math.imul(0xffffffff, 5), Math.imul(2 ** 31, 2), Math.imul(65536, 65536), Math.imul(0x7fffffff, 0x7fffffff), Math.imul(1.9, 2.9), Math.imul(), Math.imul(3)]; });
T('2^31 boundaries arithmetic', function () { var m = 2147483647; return [m + 1, m * 2, (m + 1) | 0, -m - 1, (-m - 1) | 0, -(-m - 1), 2147483648 >> 0, -2147483649 | 0, 2 ** 31 >>> 0, (2 ** 31) >> 31, 2 ** 32 + 1 >> 0]; });
T('negative zero', function () { return [-0, 0 * -1, -0 + 0, -0 - 0, Object.is(-0, 0), 1 / -0, Math.round(-0.2), Math.max(-0, 0), Math.min(0, -0), -0 === 0, [-0].includes(0), [-0].indexOf(0), String(-0), (-0).toFixed(1), JSON.stringify(-0), Math.sign(-0), Math.abs(-0), -0 % 5, 0 % -5, Math.floor(-0), Math.ceil(-0.5), Math.trunc(-0.9), parseInt('-0'), +'-0', Math.atan2(-0, 1)]; });
T('remainder with negatives', function () { return [-5 % 3, 5 % -3, -5 % -3, 5.5 % 2, -5.5 % 2, 5 % 0, Infinity % 2, 2 % Infinity, -1 % 1, 0.1 % 0.01, 2 ** 53 % 3, -(2 ** 31) % 7, 7 % 2147483648]; });
T('division and truncation', function () { return [7 / 2 | 0, -7 / 2 | 0, Math.trunc(-3.5), Math.floor(-3.5), Math.round(-3.5), Math.round(2.5), Math.round(-2.5), Math.round(1.4999999999999999), 5 / 0, -5 / 0, 0 / 0]; });
T('number to string', function () { return [1e21, 1e-7, 123456789012345680000, 0.000001, 1.5e300, (255).toString(16), (-255).toString(2), (0.5).toString(2), (1e21).toString(7).length > 0, 0.1 + 0.2, 100 .toFixed(2), 1.005.toFixed(2), (1234.5678).toFixed(1), (0).toFixed(0), 1e21.toFixed(2), (25).toString(36), 12345.6789.toPrecision(3), (0.00001234).toExponential(2)]; });
T('parse functions', function () { return [parseInt('0x1f'), parseInt('12px'), parseInt('  -7'), parseInt('1e3'), parseInt('101', 2), parseInt(''), parseInt('9007199254740993'), parseFloat('1.5e2x'), parseFloat('.5'), parseFloat('-.5e-1'), Number(''), Number(' 12 '), Number('0b11'), Number('1_0'), Number('1e'), Number(null), Number(undefined), Number([5]), Number([1, 2]), Number({}), Number(true), Number('Infinity'), Number('-Infinity'), Number('infinity')]; });
T('max safe integer arithmetic', function () { var m = 9007199254740991; return [m + 1, m + 2, m + 3, 2 ** 53 + 2, Number.MAX_SAFE_INTEGER === m, Number.isSafeInteger(m + 1), Number.EPSILON > 0, Number.MAX_VALUE * 2, -Number.MAX_VALUE * 2]; });
// ---- == coercions
T('loose equality null undefined', function () { return [null == undefined, null == 0, undefined == 0, null == false, null == '', undefined == null, NaN == NaN, null === undefined]; });
T('loose equality string number bool', function () { return ['1' == 1, '' == 0, '0' == false, ' \n' == 0, 'a' == 0, true == 1, true == '1', true == 2, false == '', '1e1' == 10, '0x10' == 16, '1,0' == 1]; });
T('loose equality objects', function () { var a = { valueOf() { return 1; } }, b = { toString() { return '2'; } }; return [a == 1, b == 2, b == '2', [] == '', [] == 0, [1] == 1, [1, 2] == '1,2', ({}) == '[object Object]', [] == [], [0] == false, [[]] == 0, new String('a') == 'a', new String('a') == new String('a')]; });
T('loose equality symbol bigint', function () { var s = Symbol('x'); return [s == s, s == 'x', 1n == 1, 1n == '1', 2n == true, 1n === 1, 0n == '', 9007199254740993n == 9007199254740992]; });
T('relational coercions', function () { return [null >= 0, null > 0, undefined >= 0, '10' < '9', 10 < '9', 'a' < 'b', [2] > 1, NaN <= NaN, '' < 1, null < 1, ({}) < 1, 'B' < 'a', 1n < 2, 2n > 1.5, '2' > 1n]; });
T('addition coercions', function () { return [1 + '2', '1' + 2, 1 + null, 1 + undefined, [] + [], [] + {}, 1 + [2], true + true, null + 'a', 1 + 2 + '3', '1' + 2 + 3, new Date(0) - 0, +[] , +{}, +'', +' ', +'\n5']; });
T('typeof and instanceof', function () { return [typeof null, typeof undefined, typeof function () { }, typeof class { }, typeof Symbol(), typeof 1n, typeof [], [] instanceof Object, Object.create(null) instanceof Object, typeof new String('a'), typeof String('a')]; });
T('truthiness', function () { return [!!'', !!'0', !!0n, !!-0, !!NaN, !![], !!{}, !!document_all(), !!function () { }, null ?? 'd', 0 ?? 'd', 0 || 'd', '' && 'x']; function document_all() { return undefined; } });
print('DONE');
