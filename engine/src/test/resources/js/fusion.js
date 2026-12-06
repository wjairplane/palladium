// Differential cases for the interpreter's fused and specialised ops: operators with an integer constant, bit operators, constant array literals,
// constant indexes, runs of parameters. fusion.expected holds what Node 22 printed for the same file. Regenerate with:
//   node -e "global.print=console.log; eval(require('fs').readFileSync('fusion.js','utf8'))" > fusion.expected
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

var vals = [0, -0, 1, -1, 7, 255, 256, 1023, 1024, 65535, 65536, 2147483647, 2147483648, -2147483648, -2147483649, 4294967295, 4294967296, 1.5, -1.5, 1e10, -1e10, 0.1, NaN, Infinity, -Infinity,
  '5', '', 'abc', ' 12 ', null, undefined, true, false, [], [3], [1, 2], {}, { valueOf: function () { return 9 } }, { toString: function () { return '4' } }, new Date(5)];
function each(name, f) { for (var i = 0; i < vals.length; i++) { (function (v, i) { T(name + ' ' + i, function () { return f(v) }) })(vals[i], i) } }

// ---- integer constant on the right (PUSH_INT + operator), every operand kind
each('x & 7', function (x) { return x & 7 });
each('x | 1', function (x) { return x | 1 });
each('x ^ 255', function (x) { return x ^ 255 });
each('x << 3', function (x) { return x << 3 });
each('x << 35', function (x) { return x << 35 });
each('x >> 2', function (x) { return x >> 2 });
each('x >> 33', function (x) { return x >> 33 });
each('x >>> 1', function (x) { return x >>> 1 });
each('x >>> 0', function (x) { return x >>> 0 });
each('x >>> 31', function (x) { return x >>> 31 });
each('x + 5', function (x) { return x + 5 });
each('x + 0', function (x) { return x + 0 });
each('x - 3', function (x) { return x - 3 });
each('x % 7', function (x) { return x % 7 });
each('x % 1', function (x) { return x % 1 });
each('x & -1', function (x) { return x & -1 });
each('x | -2147483648', function (x) { return x | -2147483648 });
each('x & 1023', function (x) { return x & 1023 });
each('x & 1024', function (x) { return x & 1024 });
each('x >> -1', function (x) { return x >> -1 });
each('x >>> -1', function (x) { return x >>> -1 });
// ---- the same with both operands variable
var consts = [0, 1, 3, 31, 32, 33, -1, 255, 65536, 2147483647, 1.5, NaN, '3', null, true];
for (var ci = 0; ci < consts.length; ci++) (function (c, ci) {
  each('x & c' + ci, function (x) { return x & c });
  each('x | c' + ci, function (x) { return x | c });
  each('x ^ c' + ci, function (x) { return x ^ c });
  each('x << c' + ci, function (x) { return x << c });
  each('x >> c' + ci, function (x) { return x >> c });
  each('x >>> c' + ci, function (x) { return x >>> c });
})(consts[ci], ci);
T('bigint mix and', function () { return 5n & 3 });
T('bigint mix const', function () { var b = 5n; return b | 1 });
T('bigint const add', function () { var b = 5n; return b + 1 });
T('bigint ok', function () { return 5n & 3n });
T('bigint shift', function () { return 1n << 70n });
T('bigint ushr', function () { return 5n >>> 1n });
T('string plus int', function () { var s = 'a'; return s + 5 });
T('string minus int', function () { var s = '10'; return s - 5 });
T('symbol plus int', function () { var s = Symbol('q'); return s + 5 });
T('obj valueOf order', function () { var log = []; var a = { valueOf: function () { log.push('a'); return 6 } }; var r = (a & 3) + (a >> 1) + (a | 8); return [r, log.length] });
T('obj toPrimitive', function () { var a = { [Symbol.toPrimitive]: function (h) { return h === 'number' ? 12 : 'str' } }; return [a & 7, a + 1, a - 1, a >>> 1] });
T('throwing valueOf', function () { var a = { valueOf: function () { throw new RangeError('boom') } }; return a & 3 });
T('compound assign', function () { var a = 100; a &= 7; a |= 8; a ^= 3; a <<= 2; a >>= 1; a >>>= 1; a += 5; a -= 1; a %= 7; return a });
T('compound members', function () { var o = { n: 1000, a: [5, 6] }; o.n &= 255; o.a[1] ^= 3; o.n += 1; return [o.n, o.a[1]] });
T('negative zero results', function () { var z = -0; return [Object.is(z & 1, 0), Object.is(z % 5, -0), Object.is(z - 0, -0), Object.is(z + 0, 0), Object.is(-5 % 5, -0)] });
T('precision', function () { var big = 9007199254740993; return [big + 1, big - 1, (big | 0), big % 3] });

// ---- constant array literals are made anew each time
T('literal identity', function () { function f() { return [1, 'a', null, true, 2.5] } var a = f(), b = f(); a.push(9); a[0] = 'x'; return [a === b, b.length, b[0], a.length, f()[0]] });
T('literal shape', function () { var a = [1, 2, 3]; return [a.length, Array.isArray(a), Object.keys(a).join(), JSON.stringify(a), a.concat([4]).length] });
T('literal mutation in loop', function () { var out = []; for (var i = 0; i < 3; i++) { var t = [10, 20, 30]; t[i] += i; t.length = 2; out.push(t.join('-')) } return out });
T('literal strings', function () { var t = ['a', 'b']; t[0] += 'z'; var u = ['a', 'b']; return [t[0], u[0]] });
T('literal with negative and float', function () { var t = [-1, 1.5, -0, 0, 1e21]; return [t.map(function (x) { return Object.is(x, -0) ? '-0' : String(x) }).join(), t.length] });
T('literal holes and spread', function () { var t = [1, , 3]; var s = [...[1, 2], 3]; return [t.length, 1 in t, s.length] });
T('literal frozen copy', function () { function f() { return [1, 2] } var a = f(); Object.freeze(a); var b = f(); b[0] = 5; return [Object.isFrozen(a), Object.isFrozen(b), b[0], f()[0]] });
T('literal proto', function () { var a = [1, 2]; return [Object.getPrototypeOf(a) === Array.prototype, a instanceof Array, typeof a.map] });
T('literal in recursion', function () { function f(n) { var t = [n, 0]; if (n > 0) f(n - 1); return t[0] } return f(5) });

// ---- constant indexes
T('index array', function () { var a = [10, 20, 30]; return [a[0], a[2], a[3], a[-1], a[1.5]] });
T('index string', function () { var s = 'héllo'; return [s[0], s[1], s[4], s[5], s[-1]] });
T('index object', function () { var o = { 0: 'z', 1: 'y', '-1': 'neg' }; return [o[0], o[1], o[2], o[-1]] });
T('index typed array', function () { var u = new Uint8Array([5, 6, 7]); return [u[0], u[2], u[3], u[-1]] });
T('index holes and proto', function () { var a = [1, , 3]; Array.prototype[1] = 'p'; var r = [a[0], a[1], a[2]]; delete Array.prototype[1]; return r });
T('index arguments', function () { function f() { return [arguments[0], arguments[1], arguments[2]] } return f('a', 'b') });
T('index on null', function () { var n = null; return n[0] });
T('index on undefined', function () { var u; return u[1] });
T('index getter', function () { var o = { get 0() { return 'g' } }; return o[0] });
T('index proxy', function () { var p = new Proxy({}, { get: function (t, k) { return 'k' + String(k) } }); return [p[0], p[1]] });
T('index big', function () { var a = [1]; return [a[1000000], a[999999999]] });
T('index sparse', function () { var a = []; a[1000000] = 'far'; return [a[0], a[1000000], a.length] });

// ---- parameters: runs of them, fewer and more arguments than declared
function many(a, b, c, d, e, f, g, h, i, j, k, l) { return [a, b, c, d, e, f, g, h, i, j, k, l].map(function (x) { return x === undefined ? 'u' : x }).join('') }
T('params none', function () { return many() });
T('params fewer', function () { return many(1, 2, 3) });
T('params exact', function () { return many(1, 2, 3, 4, 5, 6, 7, 8, 9, 'a', 'b', 'c') });
T('params extra', function () { return many(1, 2, 3, 4, 5, 6, 7, 8, 9, 'a', 'b', 'c', 'd', 'e') });
T('params explicit undefined', function () { return many(1, undefined, 3, undefined) });
T('params reuse', function () { var r = []; r.push(many(1, 2, 3, 4)); r.push(many(9)); r.push(many()); r.push(many(1, 2, 3, 4, 5, 6, 7, 8, 9, 0, 1, 2)); r.push(many(5)); return r });
function withArgs(a, b, c) { return [arguments[0], arguments.length, b, c === undefined] }
T('params and arguments', function () { return withArgs(1, 2) });
function defaults(a, b = a + 1, c = b * 2, ...rest) { return [a, b, c, rest.length] }
T('params defaults', function () { return [defaults(1), defaults(1, 5), defaults(1, undefined, 3, 4, 5)] });
function thirty(p, R, k, S, F, O, I, G, Z, C, a, E, h, U, N, f, d, x, K, D, T, J, M, g, v, m, Y, V, t, B) { var loc = [0, 'S', 3]; return (p >> 1 & 7) + (R | 0) + (k ? 1 : 0) + (B === undefined ? 100 : 0) + loc[2] + (S & 3) }
T('params thirty', function () { var s = []; for (var i = 0; i < 40; i++) s.push(thirty(i, i * 3, i & 1, i + 1)); return s.join() });
T('params thirty recursion', function () { function w(p, R, k, S, F, O, I, G, Z, C, a, E, h, U, N, f, d, x, K, D, T, J, M, g, v, m, Y, V, t, B) { return p > 0 ? w(p - 1, R + 1, k, S, F, O, I, G, Z, C, a, E, h, U, N, f, d, x, K, D, T, J, M, g, v, m, Y, V, t, B) + (B === undefined ? 1 : 100) : R } return [w(50, 0), w(3, 1, 2, 3)] });
T('params after throw', function () { function g(a, b, c, d, e) { if (a) throw new Error('t'); return [a, b, c, d, e].join() } var r = []; for (var i = 0; i < 4; i++) { try { g(i & 1, 2, 3, 4, 5) } catch (e) { r.push('c') } r.push(g(0)) } return r });
T('closure capturing params', function () { function mk(a, b, c, d) { return function () { return [a, b, c, d].join() } } return [mk(1)(), mk(1, 2, 3, 4, 5)()] });
T('this and params', function () { function f(a, b, c) { return [typeof this, a, b, c].join() } return [f.call('s', 1), f.apply(null, [1, 2, 3, 4])] });
T('arrow params', function () { var f = (a, b, c, d) => [a, b, c, d].join(); return [f(1), f(1, 2, 3, 4, 5)] });
T('new with params', function () { function C(a, b, c, d) { this.s = [a, b, c, d].join() } return [new C(1).s, new C(1, 2, 3, 4, 5).s] });
T('operand stack depth', function () { var e = 'n + 1'; for (var i = 0; i < 24; i++) e = 'n + (' + e + ')'; var deep = new Function('n', 'return ' + e); return [deep(1), deep(2), deep(3)] });
T('deep expression repeated', function () { var e = '[a]'; for (var i = 0; i < 24; i++) e = '[a, ' + e + ']'; var f = new Function('a', 'return ' + e); var r = 0; for (var i = 0; i < 50; i++) r += JSON.stringify(f(i)).length; return r });
T('deep call arguments', function () { var e = 'a'; for (var i = 0; i < 20; i++) e = 'g(a, ' + e + ')'; var f = new Function('g', 'a', 'return ' + e); return f(function (x, y) { return x + y }, 1) });
print('DONE');
