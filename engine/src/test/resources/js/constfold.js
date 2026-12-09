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
