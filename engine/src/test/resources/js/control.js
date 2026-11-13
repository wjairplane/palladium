// Differential conformance cases for control flow and integer semantics. Every case prints "name: result"; control.expected holds
// what Node 22 printed for the same file, and JsTest.control() compares our output with it line by line. Regenerate with:
//   node -e "global.print=console.log; eval(require('fs').readFileSync('control.js','utf8'))" > control.expected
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

// ---- loops with break/continue through switch
T('switch break in loop', function () { var r = []; for (var i = 0; i < 4; i++) { switch (i) { case 1: break; case 2: r.push('two'); break; default: r.push('d' + i); } r.push('after' + i); } return r; });
T('switch continue in loop', function () { var r = []; for (var i = 0; i < 4; i++) { switch (i) { case 1: continue; default: r.push(i); } r.push('after' + i); } return r; });
T('switch in while in switch', function () { var r = []; var i = 0; switch (1) { case 1: while (i < 3) { switch (i++) { case 0: continue; case 1: break; default: r.push('x'); break; } r.push('l' + i); } r.push('out'); break; case 2: r.push('bad'); } return r; });
T('labelled break out of switch in for', function () { var r = []; e: for (var i = 0; i < 5; i++) { switch (i) { case 3: break e; default: r.push(i); } } return r; });
T('labelled continue from switch', function () { var r = []; e: for (var i = 0; i < 4; i++) { for (var j = 0; j < 4; j++) { switch (j) { case 1: continue e; case 2: break e; } r.push(i + '' + j); } r.push('inner done'); } return r; });
T('labelled block break', function () { var r = []; a: { r.push(1); b: { r.push(2); break a; } r.push('no'); } r.push(3); return r; });
T('label on if', function () { var r = []; x: if (true) { r.push(1); break x; } r.push(2); return r; });
T('nested labels same loop', function () { var r = []; a: b: for (var i = 0; i < 3; i++) { if (i == 1) continue a; if (i == 2) break b; r.push(i); } return r; });
T('continue in do-while', function () { var i = 0, n = 0; do { i++; if (i % 2) continue; n += i; } while (i < 10); return [i, n]; });
T('do-while continue evaluates condition', function () { var i = 0, c = 0; do { c++; continue; } while (++i < 3); return [i, c]; });
T('do-while break', function () { var i = 0; do { if (i == 2) break; i++; } while (true); return i; });
T('while with assignment cond', function () { var a = [3, 2, 1], x, r = []; while ((x = a.pop()) !== undefined) r.push(x); return r; });
T('while comma cond', function () { var i = 0, r = []; while (r.push(i), i++ < 3); return r; });
T('for complex update', function () { var r = []; for (var i = 0, j = 10; i < j; i += 3, j -= 2) r.push(i + ':' + j); return r; });
T('for empty parts', function () { var i = 0; for (;;) { if (++i > 4) break; } return i; });
T('for continue runs update', function () { var r = []; for (var i = 0; i < 5; i++) { if (i % 2) continue; r.push(i); } return r; });
T('for init expression only', function () { var i; var n = 0; for (i = 5; i--;) n++; return [i, n]; });
T('for-in break', function () { var r = []; for (var k in { a: 1, b: 2, c: 3 }) { if (k == 'b') break; r.push(k); } return r; });
T('for-in continue', function () { var r = []; for (var k in { a: 1, b: 2, c: 3 }) { if (k == 'b') continue; r.push(k); } return r; });
T('for-in order', function () { var o = { b: 1, 2: 1, a: 1, 1: 1 }; var r = []; for (var k in o) r.push(k); return r; });
T('for-in inherited and shadowed', function () { var p = { a: 1, b: 2 }; var o = Object.create(p); o.b = 3; o.c = 4; var r = []; for (var k in o) r.push(k); return r; });
T('for-in delete during', function () { var o = { a: 1, b: 2, c: 3 }; var r = []; for (var k in o) { r.push(k); delete o.b; } return r; });
T('for-of break calls return', function () { var log = []; var it = { [Symbol.iterator]: function () { var i = 0; return { next: function () { return { value: i++, done: false }; }, return: function () { log.push('ret'); return {}; } }; } }; for (var v of it) { if (v == 2) break; log.push(v); } return log; });
T('for-of continue no return', function () { var log = []; var it = { [Symbol.iterator]: function () { var i = 0; return { next: function () { return { value: i++, done: i > 4 }; }, return: function () { log.push('ret'); return {}; } }; } }; for (var v of it) { if (v == 1) continue; log.push(v); } return log; });
T('for-of throw calls return', function () { var log = []; var it = { [Symbol.iterator]: function () { return { next: function () { return { value: 1, done: false }; }, return: function () { log.push('ret'); return {}; } }; } }; try { for (var v of it) throw 'x'; } catch (e) { log.push(e); } return log; });
T('for-of return in fn calls return', function () { var log = []; var it = { [Symbol.iterator]: function () { return { next: function () { return { value: 1, done: false }; }, return: function () { log.push('ret'); return {}; } }; } }; (function () { for (var v of it) return 5; })(); return log; });
T('for-of labelled continue outer calls return', function () { var log = []; function mk() { return { [Symbol.iterator]: function () { var i = 0; return { next: function () { return { value: i++, done: i > 3 }; }, return: function () { log.push('ret'); return {}; } }; } }; } o: for (var a of mk()) { for (var b of mk()) { if (b == 1) continue o; log.push(a + '' + b); } } return log; });
T('for-of destructure', function () { var r = []; for (var [a, b] of [[1, 2], [3, 4]]) r.push(a + b); for (var { x, y = 9 } of [{ x: 1 }, { x: 2, y: 3 }]) r.push(x + y); return r; });
T('for-of arrays mutated', function () { var a = [1, 2, 3], r = []; for (var v of a) { r.push(v); if (v == 1) a.push(4); } return r; });
T('for-of let closure', function () { var fs = []; for (let v of [1, 2, 3]) fs.push(function () { return v; }); return fs.map(function (f) { return f(); }); });
T('for-of string surrogate', function () { var r = []; for (var c of 'a😀b') r.push(c.length); return r; });
T('for-of map set', function () { var r = []; for (var [k, v] of new Map([[1, 2], [3, 4]])) r.push(k + v); for (var s of new Set([5, 5, 6])) r.push(s); return r; });

// ---- try / catch / finally
T('finally overrides return', function () { return (function () { try { return 1; } finally { return 2; } })(); });
T('finally overrides throw', function () { return (function () { try { throw 1; } finally { return 2; } })(); });
T('finally break overrides return', function () { return (function () { for (;;) { try { return 1; } finally { break; } } return 3; })(); });
T('finally continue overrides return', function () { var n = 0; return (function () { while (n < 3) { n++; try { return 'r'; } finally { continue; } } return 'end' + n; })(); });
T('finally continue overrides throw', function () { var n = 0; return (function () { while (n < 3) { n++; try { throw 1; } finally { continue; } } return 'end' + n; })(); });
T('finally runs on break', function () { var r = []; for (var i = 0; i < 3; i++) { try { if (i == 1) break; r.push('b' + i); } finally { r.push('f' + i); } } return r; });
T('finally runs on continue', function () { var r = []; for (var i = 0; i < 3; i++) { try { if (i == 1) continue; r.push('b' + i); } finally { r.push('f' + i); } } return r; });
T('finally order nested', function () { var r = []; (function () { try { try { return r.push('ret'); } finally { r.push('f1'); } } finally { r.push('f2'); } })(); return r; });
T('return value evaluated before finally', function () { var x = 1; var v = (function () { try { return x; } finally { x = 2; } })(); return [v, x]; });
T('catch binding scope', function () { var e = 'outer'; try { throw 'inner'; } catch (e) { var seen = e; } return [e, seen]; });
T('catch destructure', function () { try { throw { a: 1, b: [2, 3] }; } catch ({ a, b: [c, d] }) { return [a, c, d]; } });
T('catch without binding', function () { try { throw 1; } catch { return 'ok'; } });
T('rethrow in catch runs finally', function () { var r = []; try { try { throw 1; } catch (e) { r.push('c'); throw 2; } finally { r.push('f'); } } catch (e) { r.push('o' + e); } return r; });
T('throw in finally replaces', function () { try { try { throw 1; } finally { throw 2; } } catch (e) { return e; } });
T('nested loops try finally break label', function () { var r = []; o: for (var i = 0; i < 3; i++) { for (var j = 0; j < 3; j++) { try { if (j == 1) continue o; if (i == 2) break o; r.push(i + '' + j); } finally { r.push('f'); } } } return r; });
T('finally in loop with switch break', function () { var r = []; for (var i = 0; i < 3; i++) { try { switch (i) { case 1: break; default: r.push(i); } } finally { r.push('f'); } r.push('a'); } return r; });
T('try in generator finally on return', function () { var r = []; function* g() { try { yield 1; yield 2; } finally { r.push('cleanup'); } } var it = g(); it.next(); it.return(9); return r; });
T('generator finally yield', function () { function* g() { try { yield 1; } finally { yield 'f'; } } var it = g(); return [it.next().value, it.return(5).value, it.next().value]; });
T('try return in switch in loop', function () { return (function () { for (var i = 0; i < 3; i++) { switch (i) { case 1: try { return 'ret' + i; } finally { i = 10; } } } return 'none'; })(); });
T('exception from deep function', function () { function a() { b(); } function b() { c(); } function c() { throw new RangeError('deep'); } try { a(); } catch (e) { return [e.name, e.message, e instanceof RangeError]; } });
T('catch then loop continues', function () { var r = []; for (var i = 0; i < 4; i++) { try { if (i % 2) throw i; r.push('ok' + i); } catch (e) { r.push('c' + e); continue; } r.push('end' + i); } return r; });

// ---- switch
T('switch fallthrough default middle', function () { var r = []; function f(x) { switch (x) { case 1: r.push(1); default: r.push('d'); case 2: r.push(2); break; case 3: r.push(3); } } f(1); f(2); f(3); f(9); return r; });
T('switch default only', function () { switch (5) { default: return 'd'; } });
T('switch no match no default', function () { var r = 'unset'; switch (5) { case 1: r = 'one'; } return r; });
T('switch strict compare', function () { switch ('1') { case 1: return 'num'; case '1': return 'str'; } });
T('switch evaluates cases in order lazily', function () { var r = []; function c(x) { r.push(x); return x; } switch (2) { case c(1): case c(2): case c(3): r.push('hit'); } return r; });
T('switch let in case', function () { switch (1) { case 1: let x = 'a'; return x; case 2: let y = 'b'; return y; } });
T('switch tdz across cases', function () { switch (2) { case 1: let x = 1; case 2: return typeof x === 'undefined' ? 'undef' : x; } });
T('switch tdz throws', function () { switch (2) { case 1: let x = 1; case 2: return x; } });
T('switch function decl in case', function () { switch (1) { case 1: function f() { return 'f'; } return f(); } });
T('switch NaN', function () { switch (NaN) { case NaN: return 'nan'; default: return 'default'; } });
T('switch -0 +0', function () { switch (-0) { case 0: return 'zero'; default: return 'no'; } });
T('switch nested break targets inner', function () { var r = []; switch (1) { case 1: switch (2) { case 2: r.push('in'); break; } r.push('out'); break; case 3: r.push('bad'); } return r; });
T('switch string cases', function () { var f = function (s) { switch (s) { case 'a': case 'b': return 'ab'; case 'c': return 'c'; default: return '?'; } }; return [f('a'), f('b'), f('c'), f('d')]; });
T('switch with return in loop', function () { return (function () { for (var i = 0; ; i++) { switch (true) { case i > 2: return i; } } })(); });
T('switch discriminant side effect once', function () { var n = 0; switch (n++) { case 5: case 6: break; } return n; });
T('big switch dense', function () { var r = []; for (var i = 0; i < 12; i++) { switch (i) { case 0: r.push('a'); break; case 1: r.push('b'); case 2: r.push('c'); break; case 3: case 4: case 5: r.push('d'); break; case 7: r.push('e'); break; case 10: r.push('f'); break; default: r.push('-'); } } return r.join(''); });

// ---- comma, assignment, conditions, short circuit, nullish, optional chaining
T('assignment in condition', function () { var t, n = 0, o = { s: { s: null } }; for (var x = o; null !== (t = x.s); x = t) n++; return n; });
T('fiber traversal shape', function () {
  var root = { id: 'r', child: null, sibling: null, return: null }, mk = function (id, p) { var n = { id: id, child: null, sibling: null, return: p }; return n; };
  var a = mk('a', root), b = mk('b', root), c = mk('c', a), d = mk('d', a), e = mk('e', b);
  root.child = a; a.sibling = b; a.child = c; c.sibling = d; b.child = e;
  var order = [], node = root;
  for (;;) {
    order.push(node.id);
    if (node.child !== null) { node.child.return = node; node = node.child; continue; }
    if (node === root) break;
    while (node.sibling === null) { if (node.return === null || node.return === root) { return order; } node = node.return; }
    node.sibling.return = node.return; node = node.sibling;
  }
  return order;
});
T('react begin/complete loops', function () {
  var next = null, order = [];
  function mk(id, kids) { var f = { id: id, flags: kids.length ? 0 : 4, subtreeFlags: 0, child: null, sibling: null, return: null }; var prev = null; kids.forEach(function (k) { k.return = f; if (prev) prev.sibling = k; else f.child = k; prev = k; f.subtreeFlags |= k.flags | k.subtreeFlags; }); return f; }
  var tree = mk('r', [mk('a', [mk('c', []), mk('d', [])]), mk('b', [mk('e', [])])]);
  function complete(sub) { while (next !== null) { var f = next; if ((f.flags & 4) !== 0) order.push('eff:' + f.id); if (f === sub) { next = null; return; } var s = f.sibling; if (s !== null) { s.return = f.return; next = s; return; } next = f.return; } }
  function begin(sub) { while (next !== null) { var f = next, c = f.child; if ((f.subtreeFlags & 4) !== 0 && c !== null) { c.return = f; next = c; } else complete(sub); } }
  next = tree; begin(tree); return order;
});
T('comma in for', function () { var r = []; for (var i = 0, j = 5; i < j; i++, j--) r.push(i * 10 + j); return r; });
T('comma value', function () { var a = 1; var b = (a++, a++, a); return [a, b]; });
T('assign chain', function () { var a, b, c; a = b = c = 5; var o = {}; o.x = o.y = 3; return [a, b, c, o.x, o.y]; });
T('assignment returns rhs', function () { var o = { set v(x) { } }; return (o.v = 7); });
T('short-circuit side effects', function () { var r = []; function f(x, v) { r.push(x); return v; } f('a', 0) && f('b', 1); f('c', 1) && f('d', 2); f('e', 0) || f('f', 0); f('g', 1) || f('h', 0); f('i', null) ?? f('j', 1); f('k', 0) ?? f('l', 1); return r; });
T('logical assign short-circuit', function () { var n = 0, o = { get a() { n++; return 1; }, set a(v) { n += 10; } }; o.a ||= 5; o.a &&= 6; o.a ??= 7; return n; });
T('nullish chain', function () { return [null ?? undefined ?? 0 ?? 1, undefined ?? null ?? 'x', false ?? 1, '' ?? 1]; });
T('mixed nullish with parens', function () { var a = null, b = 0; return (a ?? b) || 'z'; });
T('optional chain call', function () { var o = { f: function () { return this === o; }, n: null }; return [o.f?.(), o.g?.(), o.n?.x, o.n?.[1], o?.f(), (o.n)?.x, o.n?.x.y.z]; });
T('optional chain short circuits whole chain', function () { var n = 0; var o = null; o?.a[n++].b(n++); return n; });
T('optional chain this', function () { var o = { a: { f: function () { return this === o.a; } } }; return [o.a?.f(), o?.a.f(), (o?.a).f(), o.a.f?.()]; });
T('optional call on undefined member of null', function () { var o = null; return o?.a?.(); });
T('delete optional', function () { var o = null; var p = { a: 1 }; return [delete o?.a, delete p?.a, p.a]; });
T('conditional chains', function () { var f = function (x) { return x < 0 ? 'neg' : x == 0 ? 'zero' : x < 10 ? 'small' : 'big'; }; return [f(-1), f(0), f(5), f(50)]; });
T('conditional assoc', function () { return true ? false ? 1 : 2 : 3; });
T('conditional with assignment', function () { var a, b = true ? (a = 1) : (a = 2); return [a, b]; });
T('in operator and instanceof', function () { function F() { } var f = new F; return ['x' in { x: 1 }, 0 in [1], 1 in [1], f instanceof F, f instanceof Object, [] instanceof F]; });
T('void and typeof', function () { return [void 0, typeof void 0, typeof null, typeof undeclaredName, typeof typeof 1, typeof function () { }, typeof Symbol(), typeof 1n, typeof class { }]; });
T('typeof tdz throws', function () { return typeof tdz; let tdz; });
T('exponent', function () { return [2 ** 10, 2 ** -1, (-2) ** 2, 2 ** 3 ** 2, (-8) ** (1 / 3), 0 ** 0, NaN ** 0]; });

// ---- ++/-- and compound assignment evaluation order
T('member ++ getter setter once', function () { var g = 0, s = 0, v = 5, o = { get x() { g++; return v; }, set x(n) { s++; v = n; } }; var a = o.x++; var b = ++o.x; var c = o.x--; return [a, b, c, v, g, s]; });
T('computed ++ key evaluated once', function () { var k = 0, o = { a: 1, b: 10 }, keys = ['a', 'b']; o[keys[k++]]++; return [o.a, o.b, k]; });
T('postfix returns old numeric', function () { var s = '5', o = { v: '7' }; var a = s++; var b = o.v++; return [a, s, b, o.v, typeof a]; });
T('compound index order', function () { var i = 0, a = [1, 2, 3], r = []; function f() { r.push('f' + i); return 10; } a[i++] += f(); return [a, i, r]; });
T('compound lhs value read before rhs', function () { var a = 1; function f() { a = 100; return 1; } a += f(); var o = { v: 1 }; o.v += (o.v = 50, 1); return [a, o.v]; });
T('compound object evaluated first', function () { var r = [], o = { p: 1 }; function g() { r.push('obj'); return o; } function k() { r.push('key'); return 'p'; } function v() { r.push('val'); return 2; } g()[k()] += v(); return [r, o.p]; });
T('assignment evaluates lhs ref first', function () { var r = [], o = {}; function g() { r.push('g'); return o; } function k() { r.push('k'); return 'p'; } function v() { r.push('v'); return 2; } g()[k()] = v(); return r; });
T('exp assign ops', function () { var x = 3; x **= 2; x <<= 1; x >>= 1; x >>>= 0; x |= 16; x &= 0x1f; x ^= 1; x %= 7; return x; });
T('string compound', function () { var s = 'a'; s += 1; s += null; s += undefined; s += [1, 2]; return s; });
T('increment on const throws', function () { const c = 1; c++; });
T('increment undefined is NaN', function () { var u; u++; var n = null; n++; return [u, n]; });
T('delete returns', function () { var o = { a: 1 }; return [delete o.a, delete o.a, delete o.zz, (function () { return delete this; }).call(undefined)]; });
T('postfix on array element in loop', function () { var a = [0, 0, 0], i = 0; while (i < 3) a[i++]++; return [a, i]; });
T('ops on getters from prototype', function () { var n = 0; var p = { get v() { n++; return 3; } }; var o = Object.create(p); o.v; var x = o.v + o.v; return [n, x, Object.keys(o).length]; });
T('setter on prototype used by assignment', function () { var log = []; var p = { set v(x) { log.push('set' + x); } }; var o = Object.create(p); o.v = 1; return [log, Object.keys(o).length]; });
T('readonly proto prop blocks assignment', function () { var p = Object.freeze({ v: 1 }); var o = Object.create(p); o.v = 2; return o.v; });

// ---- destructuring
T('array destructure defaults order', function () { var r = []; function d(x) { r.push(x); return x; } var [a = d('a'), b = d('b'), c = d('c')] = [1, undefined]; return [a, b, c, r]; });
T('object destructure order', function () { var r = []; var o = { get a() { r.push('ga'); return 1; }, get b() { r.push('gb'); return 2; } }; var { b, a } = o; return [a, b, r]; });
T('destructure defaults refer earlier', function () { var [a, b = a + 1, c = a + b] = [1]; return [a, b, c]; });
T('destructure null throws', function () { var { a } = null; });
T('destructure rest', function () { var [a, ...r] = [1, 2, 3]; var { x, ...o } = { x: 1, y: 2, z: 3 }; return [a, r, x, o]; });
T('destructure computed and nested', function () { var k = 'q'; var { [k]: v, n: { m = 5 } = {} } = { q: 1 }; return [v, m]; });
T('destructure assignment expr', function () { var a, b; [a, b] = [1, 2]; [a, b] = [b, a]; var o = {}; ({ x: o.p, y: o['q'] } = { x: 1, y: 2 }); return [a, b, o]; });
T('destructure params', function () { function f({ a, b = 2 } = {}, [c, d] = [3, 4], ...rest) { return [a, b, c, d, rest]; } return [f(), f({ a: 1 }, [5], 6, 7)]; });
T('destructure iterator closed', function () { var log = []; var it = { [Symbol.iterator]: function () { return { next: function () { return { value: 1, done: false }; }, return: function () { log.push('ret'); return {}; } }; } }; var [a] = it; return [a, log]; });
T('destructure string', function () { var [a, , b] = 'xyz'; var { length } = 'abcd'; return [a, b, length]; });
T('default param scope', function () { var x = 'outer'; function f(a = x, b = () => a) { var x = 'inner'; return [a, b()]; } return f(); });
T('default param evaluated each call', function () { var n = 0; function f(a = ++n) { return a; } return [f(), f(), f(7), f(undefined), n]; });
T('arguments length with defaults', function () { function f(a, b = 2, c) { return [arguments.length, f.length]; } return f(1); });

// ---- closures and per-iteration bindings
T('let per iteration', function () { var fs = []; for (let i = 0; i < 3; i++) fs.push(function () { return i; }); return fs.map(function (f) { return f(); }); });
T('let body modifies', function () { var fs = []; for (let i = 0; i < 6; i++) { fs.push(function () { return i; }); i++; } return fs.map(function (f) { return f(); }); });
T('let continue', function () { var fs = []; for (let i = 0; i < 5; i++) { if (i % 2) continue; fs.push(function () { return i; }); } return fs.map(function (f) { return f(); }); });
T('let closure in update', function () { var fs = []; for (let i = 0; i < 3; fs.push(function () { return i; }), i++); return fs.map(function (f) { return f(); }); });
T('let closure in init and cond', function () { var fs = []; for (let i = (fs.push(function () { return i; }), 0); i < 2; i++); return fs.map(function (f) { return f(); }); });
T('let closure mutated later', function () { var fs = []; for (let i = 0; i < 3; i++) { fs.push({ get: function () { return i; }, inc: function () { i += 10; } }); } fs[1].inc(); return fs.map(function (f) { return f.get(); }); });
T('var shared', function () { var fs = []; for (var i = 0; i < 3; i++) fs.push(function () { return i; }); return fs.map(function (f) { return f(); }); });
T('let in while body', function () { var fs = [], i = 0; while (i < 3) { let j = i * 2; fs.push(function () { return j; }); i++; } return fs.map(function (f) { return f(); }); });
T('let in for-in', function () { var fs = []; for (let k in { a: 1, b: 2 }) fs.push(function () { return k; }); return fs.map(function (f) { return f(); }); });
T('closure counter', function () { function mk() { var n = 0; return { inc: function () { return ++n; }, get: function () { return n; } }; } var a = mk(), b = mk(); a.inc(); a.inc(); b.inc(); return [a.get(), b.get()]; });
T('closure over catch param', function () { var fs = []; for (var i = 0; i < 2; i++) { try { throw i; } catch (e) { fs.push(function () { return e; }); } } return fs.map(function (f) { return f(); }); });
T('closure in labelled loops', function () { var fs = []; o: for (let i = 0; i < 3; i++) { for (let j = 0; j < 3; j++) { if (j > i) continue o; fs.push(function () { return i + '' + j; }); } } return fs.map(function (f) { return f(); }); });
T('closure captured in switch case', function () { var fs = []; for (let i = 0; i < 3; i++) { switch (i) { case 1: continue; default: fs.push(function () { return i; }); } } return fs.map(function (f) { return f(); }); });
T('closure captures loop var shadow', function () { var r = []; for (let i = 0; i < 2; i++) { let i = 'inner'; r.push(i); } return r; });

// ---- TDZ, hoisting, arguments
T('tdz let', function () { try { x; } catch (e) { var n = e.name; } let x = 1; return n; });
T('tdz in closure after init', function () { function f() { return x; } let x = 2; return f(); });
T('tdz closure before init', function () { function f() { return x; } try { f(); } catch (e) { var n = e.name; } let x = 2; return n; });
T('tdz class', function () { try { new C; } catch (e) { var n = e.name; } class C { } return n; });
T('tdz typeof inner', function () { { try { typeof y; } catch (e) { var n = e.name; } let y; } return n; });
T('var hoist through blocks', function () { var r = [typeof a, typeof b]; if (false) { var a = 1; } { { var b = 2; } } return r; });
T('var hoist in for', function () { for (var i = 0; i < 1; i++) { var inner = 'x'; } return [i, inner]; });
T('fn declarations hoisted', function () { var r = f(); function f() { return typeof g; } function g() { } return r; });
T('fn in block hoisting sloppy', function () { var r = typeof f; { function f() { } } return [r, typeof f]; });
T('fn decl in if', function () { if (true) { function f() { return 1; } } return typeof f; });
T('var redeclare keeps value', function () { var a = 1; var a; return a; });
T('fn and var same name', function () { var f = 1; function f() { } return typeof f; });
T('fn param and var same name', function () { function f(a) { var a; return a; } return f(5); });
T('fn param shadowed by fn decl', function () { function f(a) { function a() { } return typeof a; } return f(5); });
T('arguments aliasing missing arg', function () { function f(a, b) { b = 'y'; return [arguments[1], arguments.length]; } return f(1); });
T('arguments no alias strict', function () { function f(a) { 'use strict'; arguments[0] = 'x'; return a; } return f(1); });
T('arguments no alias with defaults', function () { function f(a, b = 1) { arguments[0] = 'x'; return a; } return f(1); });
T('arguments in arrow', function () { function f() { return (() => arguments[0])(); } return f('outer'); });
T('arguments length and spread', function () { function f() { return Array.prototype.slice.call(arguments, 1); } return [f(1, 2, 3), (function () { return [...arguments]; })(4, 5)]; });
T('arguments callee sloppy', function () { return (function () { return typeof arguments.callee; })(); });
T('this in functions', function () { function f() { return typeof this; } return [f(), f.call(1), f.call('s'), f.call(null), (function () { 'use strict'; return typeof this; }).call(1)]; });
T('named fn expr binding immutable', function () { var f = function g() { g = 1; return typeof g; }; return f(); });
T('getter on prototype chain this', function () { var p = { get me() { return this.name; } }; var o = Object.create(p); o.name = 'o'; return o.me; });
T('class getters and statics', function () { class A { static s = 1; #p = 2; get p() { return this.#p; } static get t() { return A.s + 1; } } return [new A().p, A.t]; });
T('class super call order', function () { var r = []; class A { constructor() { r.push('A' + new.target.name); } } class B extends A { constructor() { r.push('pre'); super(); r.push('post'); } } new B; return r; });
T('closures in class fields', function () { class A { x = 1; f = () => this.x; } var a = new A; var f = a.f; a.x = 2; return f(); });

// ---- integer and bitwise semantics
T('|0', function () { return [1.9 | 0, -1.9 | 0, 2147483648 | 0, 4294967296 | 0, 4294967295 | 0, -2147483649 | 0, 1e21 | 0, NaN | 0, Infinity | 0, -Infinity | 0, '12abc' | 0, '0x10' | 0, null | 0, undefined | 0, true | 0, [] | 0, [5] | 0, {} | 0, 2 ** 53 | 0, 2 ** 32 + 5 | 0, -(2 ** 31) | 0, 9007199254740993 | 0]; });
T('>>>0', function () { return [-1 >>> 0, 1 >>> 0, -2147483648 >>> 0, 2147483648 >>> 0, 4294967296 >>> 0, 4294967297 >>> 0, 1.9 >>> 0, -1.9 >>> 0, NaN >>> 0, Infinity >>> 0, 2 ** 32 - 1 >>> 0, -(2 ** 32) >>> 0, 1e10 >>> 0]; });
T('>> and >>> counts', function () { return [8 >> 1, -8 >> 1, -1 >> 31, -1 >> 32, -1 >> 33, 1 >> 32, 1 >> 33, -1 >>> 31, -1 >>> 32, -1 >>> 33, 16 >>> 32, 16 >>> 36, 16 >>> -28, 16 >> -28, 5 >> 0, 5 >>> 0, -5 >>> 0, 1 >> 2147483648, 1 << 2147483648]; });
T('<< counts', function () { return [1 << 31, 1 << 32, 1 << 33, 1 << 30, 1 << -1, 1 << -31, 1 << 31 << 1, 3 << 30, 0x7fffffff << 1, 0xffffffff << 0, 1 << 0, 2 << 31, -1 << 31, -1 << 32, 1 << 63, 1 << 64, 1 << '3', 1 << 1.9, 1 << NaN]; });
T('~', function () { return [~0, ~-1, ~1.9, ~-1.9, ~NaN, ~Infinity, ~2147483647, ~-2147483648, ~4294967295, ~'5', ~null, ~undefined, ~~3.7, ~~-3.7, ~~2147483648, ~~4294967296.5]; });
T('& | ^', function () { return [5 & 3, 5 | 3, 5 ^ 3, -1 & 0xff, -1 | 0, 0xffffffff & 0xffffffff, 0xffffffff ^ 0, 0x80000000 | 0, 0x80000000 & 0x80000000, 0x7fffffff + 1 | 0, (0x7fffffff + 1) & 0xffff, 1e10 & 1e10, -5 & -3, -5 | -3, -5 ^ -3, 2 ** 31 ^ 2 ** 31]; });
T('bit flags', function () { var f = 0; f |= 8772; f &= ~4; f |= 1 << 10; var l = (f & 8772) !== 0; f &= ~8192; return [f, l, 0 != (8772 & f), (f & 6) === 0, f & -f, f & (f - 1)]; });
T('31-bit lane masks', function () { var lanes = 0; var r = []; for (var i = 0; i < 31; i++) { var l = 1 << i; lanes |= l; r.push(31 - Math.clz32(l)); } return [lanes, r.join(), lanes === -1 ? 'neg1' : lanes, (lanes & -lanes), (1 << 30) | (1 << 29), 0x3fffffff, 1073741824 & -1073741824, 536870912 & -536870912, -536870912 & 1073741823]; });
T('lowest bit isolation', function () { var r = []; [0, 1, 2, 12, 0x40000000, -8, 0x7fffffff, -2147483648].forEach(function (n) { r.push(n & -n); }); return r; });
T('Math.clz32', function () { return [Math.clz32(0), Math.clz32(1), Math.clz32(2), Math.clz32(0x7fffffff), Math.clz32(0x80000000), Math.clz32(-1), Math.clz32(4294967295), Math.clz32(4294967296), Math.clz32(NaN), Math.clz32(Infinity), Math.clz32(0.5), Math.clz32(1.9), Math.clz32('8'), Math.clz32(), Math.clz32(-0), Math.clz32(2 ** 32 + 1), Math.clz32(1073741824)]; });
T('Math.imul', function () { return [Math.imul(2, 4), Math.imul(-1, 8), Math.imul(0xffffffff, 5), Math.imul(0x7fffffff, 0x7fffffff), Math.imul(65536, 65536), Math.imul(2147483647, 2), Math.imul(1.9, 2.9), Math.imul(NaN, 1), Math.imul(2 ** 32 + 3, 5), Math.imul(-2147483648, -1), Math.imul(0x12345678, 0x9abcdef0), Math.imul(), Math.imul(3)]; });
T('Math.trunc sign round', function () { return [Math.trunc(-0.5), Math.trunc(1.9), Math.trunc(-1.9), Math.sign(-0), Math.sign(-3), Math.sign(NaN), Math.round(-0.5), Math.round(2.5), Math.round(-2.5), Math.round(0.49999999999999994), Math.round(1.5), Math.round(-1.5), Math.floor(-0), Math.ceil(-0.5), Math.fround(5.5), Math.fround(5.05) === 5.05, Math.hypot(3, 4), Math.cbrt(27), Math.log2(8), Math.expm1(0), Math.max(), Math.min(), Math.max(-0, 0), Math.min(0, -0), Math.max(NaN, 1), Math.atan2(0, -0)]; });
T('2^31 boundaries', function () { var m = 2147483647; return [m + 1, (m + 1) | 0, m | 0, (m + 1) >> 0, (m + 1) >>> 0, -m - 1 | 0, -m - 2 | 0, m * 2 | 0, m * m | 0, (m * m) >>> 0, 65536 * 32768 | 0, 46341 * 46341 | 0, 0x7fffffff * 0x7fffffff, 2 ** 31 + 2 ** 31 | 0]; });
T('2^53 boundaries', function () { var m = 9007199254740991; return [m + 1, m + 2, m + 1 === m + 2, Number.MAX_SAFE_INTEGER === m, Number.isSafeInteger(m + 1), m % 2, (m + 1) % 2, 2 ** 53 + 1, 2 ** 53 | 0, 2 ** 53 + 2 | 0, 2 ** 64 | 0, 2 ** 64 >>> 0, -(2 ** 53) >>> 0, 1e300 | 0, 1e300 >>> 0]; });
T('negative zero', function () { var z = -0; return [Object.is(z, -0), Object.is(z, 0), z === 0, 1 / z, 0 * -1, Object.is(0 * -1, -0), -0 + 0, Object.is(-0 + 0, 0), Object.is(-0 - 0, -0), Object.is(-0 + -0, -0), Math.min(0, -0), Object.is(Math.round(-0.2), -0), Object.is(Math.ceil(-0.2), -0), Object.is(-5 % 5, -0), Object.is(5 % -5, 0), Object.is(-0 | 0, 0), Object.is(-0 >>> 0, 0), String(-0), (-0).toString(), `${-0}`, JSON.stringify(-0), JSON.stringify([-0]), [-0].includes(0), [-0].indexOf(0), new Set([-0]).has(0), Object.is(new Map([[-0, 1]]).keys().next().value, 0), -0 < 0, -0 <= 0, Object.is(Math.abs(-0), 0), Object.is(-0 * 5, -0), Object.is(0 / -5, -0), Object.is((-0) ** 2 * 1, 0)]; });
T('NaN comparisons', function () { var n = NaN; return [n == n, n === n, n != n, n !== n, n < 1, n > 1, n <= 1, n >= 1, 1 < n, 1 >= n, !(n < 1), !(n >= 1), n == 0, n < n, n <= n, Object.is(n, NaN), [n].includes(n), [n].indexOf(n), isNaN('x'), Number.isNaN('x'), isNaN(undefined), isNaN(null), isNaN(''), isNaN([]), isNaN({}), n ? 'y' : 'n', !n, n || 'f', n && 'a', n ?? 'z', typeof n, n + 1, n * 0, Math.max(n, 1), Math.min(1, n), n ** 0, 1 ** n, Number.isNaN(n ** 1), 0 * Infinity, Infinity - Infinity, Infinity / Infinity]; });
T('remainder', function () { return [5 % 3, -5 % 3, 5 % -3, -5 % -3, 5.5 % 2, -5.5 % 2, 5 % 0, 0 % 5, -0 % 5, 5 % Infinity, -5 % Infinity, Infinity % 5, 5 % NaN, 2 ** 31 % 7, -(2 ** 31) % 7, 4294967296 % 4294967295, 1e20 % 7, 0.3 % 0.1, 7 % 2.5, -7 % 2.5, 1 % 0.1, '7' % '4', 7 % 7, -7 % 7, 2147483648 % 2147483647, -2147483648 % -1, -2147483648 % 2147483647, 5e-324 % 5e-324]; });
T('division and multiplication', function () { return [1 / 3, 7 / 2, -7 / 2, 1 / 0, -1 / 0, 0 / 0, 2 ** 31 / 2, 4294967295 * 4294967295, 0.1 + 0.2, 0.1 * 3, 1e21 + 1, 123456789 * 987654321, 9.95.toFixed(1), (1e21).toString(), (1e-7).toString(), 100 .toString(2), (255).toString(16), (-255).toString(36), (0.5).toString(2), (2 ** 31).toString(2).length]; });
T('number to string', function () { return [String(1e21), String(123456789012345680000), String(1e-6), String(1e-7), String(0.000001234), String(-1e-7), String(1.5e300), String(2 ** 53), String(0.1 + 0.2), String(100), String(1e100), (25).toString(2), (0.1).toFixed(20), (1.005).toFixed(2), (1234.5678).toFixed(2), (0).toFixed(2), (-1.5).toFixed(0), (2.5).toFixed(0), (1e21).toFixed(2), (123.456).toPrecision(4), (0.00001).toPrecision(1), (123456).toExponential(2), 5e-324 + '', 1.7976931348623157e308 + '']; });
T('parse numbers', function () { return [parseInt('08'), parseInt('0x1f'), parseInt('1e3'), parseInt('  42px'), parseInt(''), parseInt('-0'), Object.is(parseInt('-0'), -0), parseInt('2147483648'), parseInt('4294967297'), parseInt('9007199254740993'), parseInt(1e21), parseInt(0.0000005), parseInt('z', 36), parseInt('10', 2), parseInt('10', 1), parseInt('10', 37), parseInt('10', 0), parseFloat('3.14abc'), parseFloat('.5'), parseFloat('-.5e1'), parseFloat('Infinityx'), parseFloat('1e'), Number(''), Number(' '), Number('0b101'), Number('0o17'), Number('1_000'), Number('1e3'), Number('-0x1'), Number('12px'), Number(null), Number(undefined), Number([]), Number([7]), Number([1, 2]), Number({}), Number(true), Number('Infinity'), Number('-Infinity'), Number('infinity'), +'  \n12\t', +'1 2']; });
T('== coercion table', function () {
  var vals = [0, 1, '', '0', '1', 'a', null, undefined, NaN, true, false, [], [0], [1], {}, -0, '\n', 'true'];
  var names = ['0', '1', "''", "'0'", "'1'", "'a'", 'null', 'undef', 'NaN', 'true', 'false', '[]', '[0]', '[1]', '{}', '-0', "'\\n'", "'true'"];
  var rows = []; for (var i = 0; i < vals.length; i++) { var row = ''; for (var j = 0; j < vals.length; j++) row += vals[i] == vals[j] ? '1' : '0'; rows.push(row); } return rows;
});
T('== objects and valueOf', function () { var o = { valueOf: function () { return 5; } }, p = { toString: function () { return '5'; } }, q = { valueOf: function () { return {}; }, toString: function () { return '7'; } }; return [o == 5, o == '5', p == 5, p == '5', q == 7, o + 1, p + 1, q + 1, `${o}`, o > 4, p < 6, [o] == '[object Object]', [5] == 5, [[5]] == 5, [[], []] == ',', new Number(5) == 5, new Number(5) === 5, new String('a') == 'a', new String('a') == new String('a'), null == false, undefined == false, null == null, undefined == null, 0 == null, '' == null, NaN != NaN, true == 1, true == '1', true == 'true', false == '', false == [], false == [0], false == {}, 1n == 1, 1n === 1, 2n > 1, '1' == 1n, 1n < 1.5, 0n == '', typeof (1n + 2n)]; });
T('== symbols and dates', function () { var s = Symbol('x'); var d = new Date(0); return [s == s, s == 'x', Object(s) == s, d == d.toString(), d == 0, d + 0 === d.toString() + '0', d - 0, +d]; });
T('relational coercion', function () { return ['a' < 'b', 'a' < 'B', '10' < '9', 10 < '9', '10' < 9, 'abc' < 'abd', 'a' < 'ab', null < 1, null >= 0, undefined < 1, undefined == 0, [] < 1, [2] > 1, [1, 2] > 1, {} < {}, {} <= {}, 'x' < 1, 'x' > 1, null <= null, undefined <= undefined, '' < 'a', 'é' > 'z', 'Z' < 'a', 1 < 2 < 3, 3 > 2 > 1, 3 > 2 >= 1]; });
T('plus operator', function () { return [1 + 2 + '3', '1' + 2 + 3, 1 + +'2', [] + [], [] + {}, ({}) + [], null + undefined, null + null, true + true, '5' - 2, '5' + 2, '5' * '2', 'a' - 1, [2] * [3], +[], +{}, +[[]], +[1, 2], +null, +undefined, +true, +'', +' ', +'0x10', +'1e3', -'-5', +new Date(5), 1 + new Date(5) === '1' + new Date(5).toString(), 1n + 2n, 2n ** 64n, -(2n ** 63n), 7n / 2n, -7n / 2n, -7n % 3n, 5n & 3n, -5n >> 1n, 1n << 70n, typeof (5n * 5n), BigInt(10) + 1n, BigInt.asUintN(8, 257n), BigInt.asIntN(8, 255n)]; });
T('typeof undeclared and delete', function () { return [typeof zzz, typeof zzz.y === 'x' ? 1 : 2]; });
T('typeof undeclared safe', function () { return [typeof zzz, typeof zzz === 'undefined', typeof (void 0), typeof undefined]; });
T('undeclared read throws', function () { return zzz; });
T('undeclared assign sloppy creates global', function () { undeclaredGlobal1 = 5; return [typeof undeclaredGlobal1, delete globalThis.undeclaredGlobal1, typeof undeclaredGlobal1]; });
T('Object.is', function () { return [Object.is(1, 1), Object.is(NaN, NaN), Object.is(0, -0), Object.is(-0, -0), Object.is('a', 'a'), Object.is({}, {}), Object.is(null, undefined), Object.is(undefined, undefined), Object.is(), Object.is(1), Object.is(1n, 1n), Object.is(Infinity, -Infinity), Object.is(2 ** 53, 2 ** 53 + 1)]; });
T('Number statics', function () { return [Number.isInteger(5.0), Number.isInteger(5.1), Number.isInteger('5'), Number.isInteger(2 ** 53), Number.isInteger(Infinity), Number.isSafeInteger(2 ** 53), Number.EPSILON > 0, Number.MIN_VALUE, Number.MAX_VALUE, Number.MAX_SAFE_INTEGER, Number.MIN_SAFE_INTEGER, Number.parseFloat === parseFloat, Number.isFinite('5'), isFinite('5'), isFinite(null), isFinite(Infinity)]; });
T('integer-keyed props', function () { var o = {}; o[1.0] = 'a'; o['1'] = 'b'; o[-0] = 'z'; o['01'] = 'f'; o[1.5] = 'g'; return Object.keys(o); });
T('array length semantics', function () { var a = [1, 2, 3]; a.length = 1; a[5] = 'x'; var r = [a.length, 3 in a, a.indexOf(undefined)]; try { a.length = -1; } catch (e) { r.push(e.name); } try { a.length = 1.5; } catch (e) { r.push(e.name); } return r; });
T('string to index', function () { var a = ['a', 'b']; return [a['1'], a['01'], a[1.0], a['1.0'], a[-0], a['-0'], 'ab'[1], 'ab'['1'], 'ab'[2], 'ab'[-1]]; });
T('Date integer math', function () { return [new Date(2 ** 31).getTime(), new Date(8.64e15).getTime(), new Date(8.64e15 + 1).getTime(), new Date(0).getUTCFullYear(), Date.UTC(1970, 0, 1), Date.UTC(2000, 1, 29), Date.UTC(1969, 11, 31, 23, 59, 59, 999), new Date(-1).getUTCMilliseconds(), Date.UTC(2024, 0, 31 + 29 + 1)]; });
T('toString radix large', function () { return [(2 ** 32).toString(2), (2 ** 32 - 1).toString(16), (-(2 ** 31)).toString(16), (0xdeadbeef).toString(36), (2 ** 53).toString(32), (1 / 3).toString(3).slice(0, 12), (255).toString(2).padStart(10, '0')]; });
T('typed array wrap', function () { var u8 = new Uint8Array(1), i8 = new Int8Array(1), u16 = new Uint16Array(1), i32 = new Int32Array(1), u32 = new Uint32Array(1), c = new Uint8ClampedArray(1), f32 = new Float32Array(1); var r = []; [255, 256, 257, -1, 128, 2 ** 31, 2 ** 32 + 5, 1.9, -1.9, NaN, Infinity, 1e10, 2 ** 53 + 2].forEach(function (v) { u8[0] = v; i8[0] = v; u16[0] = v; i32[0] = v; u32[0] = v; c[0] = v; r.push([u8[0], i8[0], u16[0], i32[0], u32[0], c[0]].join()); }); f32[0] = 16777217; r.push(f32[0]); f32[0] = 0.1; r.push(f32[0]); return r; });
T('DataView and shifts', function () { var dv = new DataView(new ArrayBuffer(8)); dv.setUint32(0, 0xdeadbeef); dv.setInt16(4, -2); dv.setFloat32(0, 1.5, true); return [dv.getUint8(0), dv.getUint8(3), dv.getInt16(4), dv.getUint16(4), dv.getUint16(4, true), dv.getInt32(0, true), dv.getFloat32(0, true)]; });
T('hash loop imul', function () { var h = 0x811c9dc5; var s = 'hello world'; for (var i = 0; i < s.length; i++) { h ^= s.charCodeAt(i); h = Math.imul(h, 0x01000193); } return [h, h >>> 0, (h >>> 0).toString(16)]; });
T('murmur like mix', function () { var h = 12345, k = 0x9e3779b9; for (var i = 0; i < 20; i++) { k = Math.imul(k ^ (k >>> 15), 0x85ebca6b); h = (h ^ k) + ((h << 6) | (h >>> 26)) | 0; } return [h, k]; });
T('xorshift', function () { var x = 2463534242; var r = []; for (var i = 0; i < 6; i++) { x ^= x << 13; x ^= x >>> 17; x ^= x << 5; r.push(x >>> 0); } return r; });
T('lane math', function () { function getHighest(l) { return 31 - Math.clz32(l); } function pick(l) { return l & -l; } var r = []; var lanes = 0b0000000000000000000000000010110; r.push(getHighest(lanes), pick(lanes), lanes & ~pick(lanes), (lanes >>> 0) >> 1, lanes | 0x40000000, (0x40000000 | lanes) & ~0x40000000, getHighest(0x40000000), getHighest(1073741824 | 1)); var t = -1; r.push(t >>> 1, t >>> 31, (t >>> 31) | 0, (t << 1) >>> 1, 1 << 31 >>> 31); return r; });

// ---- misc control-flow shapes
T('recursion depth', function () { function f(n) { return n === 0 ? 0 : 1 + f(n - 1); } return f(2000); });
T('stack overflow is RangeError', function () { function f() { return f() + 1; } try { f(); } catch (e) { return e instanceof RangeError; } });
T('getter throwing in loop condition', function () { var n = 0; var o = { get x() { if (++n > 2) throw new Error('stop'); return true; } }; try { while (o.x) { } } catch (e) { return [e.message, n]; } });
T('generator loop with finally', function () { var r = []; function* g() { for (var i = 0; i < 5; i++) { try { yield i; } finally { r.push('f' + i); } } } for (var v of g()) { if (v == 2) break; } return r; });
T('generator return inside for-of in generator', function () { function* inner() { try { yield 1; yield 2; } finally { log.push('inner fin'); } } var log = []; function* outer() { for (var v of inner()) { yield v; return 'done'; } } var it = outer(); return [it.next(), it.next(), log]; });
T('yield* delegation', function () { function* a() { var x = yield 1; return x * 2; } function* b() { var r = yield* a(); yield r; } var it = b(); it.next(); return [it.next(21).value, it.next().done]; });
T('async ordering', function () { return typeof Promise; });
T('labelled function body loops', function () { function f() { var r = []; outer: while (true) { inner: do { r.push('x'); if (r.length > 2) break outer; continue inner; } while (r.length < 10); } return r; } return f(); });
T('switch in for with let and closure and continue', function () { var fs = []; for (let i = 0; i < 4; i++) { switch (i % 2) { case 0: fs.push(() => i); continue; case 1: break; } fs.push(() => -i); } return fs.map(function (f) { return f(); }); });
T('deep nesting of break kinds', function () {
  var r = [];
  a: for (var i = 0; i < 3; i++) {
    switch (i) {
      case 0:
        for (var j = 0; j < 3; j++) { switch (j) { case 0: continue; case 1: break; case 2: continue a; } r.push('i0j' + j); }
        r.push('not reached');
        break;
      case 1:
        try { for (var k = 0; k < 2; k++) { try { if (k == 1) break a; r.push('k' + k); } finally { r.push('fin-k' + k); } } } finally { r.push('fin-case1'); }
        break;
    }
    r.push('end' + i);
  }
  return r;
});
T('do-while with switch continue', function () { var i = 0, r = []; do { i++; switch (i) { case 2: continue; case 4: break; default: r.push(i); } r.push('t' + i); } while (i < 5); return r; });
T('while true switch return', function () { var i = 0; function f() { while (true) { switch (i++) { case 0: continue; case 1: continue; case 2: return 'got2'; } } } return f(); });
T('for loop with closure and break in try', function () { var r = []; for (let i = 0; i < 5; i++) { try { if (i == 3) break; r.push(() => i); } finally { i += 0; } } return r.map(function (f) { return f(); }); });
T('while with continue and finally counters', function () { var i = 0, f = 0; while (i < 5) { try { i++; if (i < 3) continue; } finally { f++; } } return [i, f]; });
T('exception in switch case expression', function () { try { switch (1) { case (function () { throw 'c'; })(): } } catch (e) { return e; } });
T('string switch many', function () { var r = []; ['a', 'bb', 'ccc', 'dddd', 'x'].forEach(function (s) { switch (s.length) { case 1: r.push('one'); break; case 2: r.push('two'); case 3: r.push('three'); break; default: r.push('many'); } }); return r; });
T('empty statements and blocks', function () { var i = 0; for (; i < 3; i++); ; { } if (i) ; else ; while (false); return i; });
T('if else dangling', function () { var r = []; if (true) if (false) r.push('a'); else r.push('b'); return r; });
T('with statement', function () { var o = { a: 1 }; with (o) { a = 2; var b = a; } return [o.a, b]; });
T('eval-free new Function', function () { return new Function('a', 'b', 'return a + b')(1, 2); });
T('getter in destructuring default evaluation', function () { var n = 0; var { a = ++n, b = ++n } = { a: 5 }; return [a, b, n]; });
T('property enumeration order with numeric', function () { var o = { z: 1, 10: 1, 9: 1, a: 1, [Symbol('s')]: 1, '-1': 1, '01': 1 }; return Object.keys(o).concat(JSON.stringify(Object.getOwnPropertyNames(o))); });
T('array holes in loops', function () { var a = [1, , 3]; var r = []; a.forEach(function (v) { r.push(v); }); for (var i in a) r.push('k' + i); for (var v of a) r.push(v); r.push(a.map(function (x) { return x; }).length, 1 in a, a.indexOf(undefined), a.includes(undefined), a.findIndex(function (x) { return x === undefined; })); return r; });
T('sort stability and comparator', function () { var a = []; for (var i = 0; i < 30; i++) a.push({ k: i % 3, i: i }); a.sort(function (x, y) { return x.k - y.k; }); return a.map(function (x) { return x.k + ':' + x.i; }).join(' '); });
T('sort default string order', function () { return [[10, 9, 1, 100, undefined, 'a', null].sort(), [3, 1, 2].sort(function (a, b) { return b - a; }), ['b', undefined, 'a'].sort()]; });
T('splice and shift loops', function () { var a = [1, 2, 3, 4, 5, 6]; var r = []; while (a.length) { r.push(a.shift()); if (a.length) r.push(a.pop()); } var b = [1, 2, 3, 4]; b.splice(1, 2, 'x', 'y', 'z'); return [r, b, b.splice(-2), b]; });
T('string ops', function () { return ['abc'.slice(-2), 'abc'.substring(2, 0), 'abc'.substr(-2, 1), 'a-b-c'.split('-', 2), 'abc'.at(-1), 'abc'.padEnd(5, 'xy'), 'aXbX'.replaceAll('X', '$&$&'), 'abc'.localeCompare('abd'), 'a'.codePointAt(0), String.fromCharCode(65, 0x10041), 'x'.repeat(3), '  a '.trim().length, 'abc'.indexOf('c', -5), 'abc'.lastIndexOf('a', -5)]; });
T('regexp exec loop', function () { var re = /(\d+)/g, s = 'a1b22c333', r = [], m; while ((m = re.exec(s)) !== null) r.push(m[1] + '@' + m.index + '/' + re.lastIndex); return r; });
T('regexp lastIndex sticky', function () { var re = /a/y; re.lastIndex = 1; return ['bab'.match(re) !== null, re.lastIndex, re.test('bab'), re.lastIndex]; });
T('json roundtrip', function () { return [JSON.stringify({ a: [1, { b: 2 }], c: undefined, d: function () { }, e: NaN, f: -0, g: new Date(0), h: 1n === 1n }), JSON.parse('[1,2,{"a":null}]', function (k, v) { return typeof v === 'number' ? v * 2 : v; }), JSON.stringify('\ud800'), JSON.stringify({ a: 1, b: [1, 2] }, null, 2).length]; });
print('DONE');
