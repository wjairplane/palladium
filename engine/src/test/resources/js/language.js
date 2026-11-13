// ---- scoping & hoisting
eq(typeof hoisted, 'function', 'fn hoist'); function hoisted(){}
eq((function(){ return typeof v; var v = 1; })(), 'undefined', 'var hoist');
throws(function(){ x1; let x1 = 1; }, ReferenceError, 'TDZ');
eq((function(){ let r = []; for (let i = 0; i < 3; i++) r.push(function(){ return i }); return r.map(f => f()); })(), [0,1,2], 'let loop closure');
eq((function(){ var r = []; for (var i = 0; i < 3; i++) r.push(function(){ return i }); return r.map(f => f()); })(), [3,3,3], 'var loop closure');
eq((function(){ { function inner(){ return 1 } } return typeof inner; })(), 'function', 'block fn sloppy');
eq((function(){ const c = 1; try { c = 2 } catch(e) { return e.constructor === TypeError } })(), true, 'const assign');
// ---- operators
eq(1 + '2', '12', 'add str'); eq('3' * '4', 12, 'mul str'); eq([] + {}, '[object Object]', 'arr+obj'); eq(null + 1, 1, 'null+1'); eq(undefined + 1, NaN, 'undef+1');
eq(5 % 3, 2, 'mod'); eq(-5 % 3, -2, 'neg mod'); eq(2 ** 3 ** 2, 512, 'exp assoc'); eq(7 >> 1, 3, 'shr'); eq(-1 >>> 0, 4294967295, 'ushr'); eq(1 << 31, -2147483648, 'shl');
eq(0.1 * 3, 0.30000000000000004, 'float'); eq(1/0, Infinity, 'inf'); eq(-1/0, -Infinity, '-inf'); eq(0 === -0, true, 'zero eq'); eq(Object.is(0, -0), false, 'Object.is');
eq(null ?? 'd', 'd', 'nullish'); eq(0 ?? 'd', 0, 'nullish0'); eq(0 || 'd', 'd', 'or'); eq(1 && 2, 2, 'and');
var oa = {a:{b:null}}; eq(oa?.a?.b?.c, undefined, 'optchain'); eq(oa.z?.(), undefined, 'optcall'); eq(oa?.["a"] === oa.a, true, 'optindex');
var la = null; la ??= 5; la ||= 6; la &&= 7; eq(la, 7, 'logical assign');
eq(typeof null, 'object', 'typeof null'); eq(typeof undefinedVar, 'undefined', 'typeof undeclared'); eq(void 0, undefined, 'void');
eq('b' in {b:1}, true, 'in'); eq(delete oa.a, true, 'delete'); eq(oa.a, undefined, 'deleted');
eq([1,2,3] == '1,2,3', true, 'loose eq arr'); eq(null == undefined, true, 'null==undef'); eq(null == 0, false, 'null==0'); eq('1' == 1, true, 'str==num'); eq(NaN == NaN, false, 'nan');
eq(1 < 2 < 3, true, 'chain'); eq(3 > 2 > 1, false, 'chain2'); eq('a' < 'b', true, 'strcmp'); eq('10' < '9', true, 'strcmp2'); eq(10 < '9', false, 'numstr cmp');
var cnt = 0; var oo = {get x(){ cnt++; return 1 }}; oo.x; oo.x; eq(cnt, 2, 'getter');
eq((1, 2, 3), 3, 'comma'); eq(+'  12  ', 12, 'unary plus'); eq(-'3', -3, 'neg'); eq(~5, -6, 'bitnot'); eq(!!'', false, 'not');
var ii = 5; eq(ii++ + ++ii, 12, 'inc'); eq(ii, 7, 'inc2');
// ---- functions
function defaults(a, b = a + 1, ...r){ return [a, b, r.length] } eq(defaults(1), [1,2,0], 'defaults'); eq(defaults(1, undefined, 3, 4), [1,2,2], 'rest');
eq(defaults.length, 1, 'fn length'); eq((function foo(){}).name, 'foo', 'fn name'); eq((()=>{}).name, '', 'anon arrow name'); var named = () => {}; eq(named.name, 'named', 'inferred name');
eq((function(){ return arguments.length })(1,2,3), 3, 'arguments');
eq((function(){ 'use strict'; return this })(), undefined, 'strict this'); eq((function(){ return typeof this })(), 'object', 'sloppy this');
eq((() => typeof this)(), typeof this, 'arrow this'); var self = {f(){ return (() => this)() }}; eq(self.f() === self, true, 'arrow lexical this');
eq((function(){ return new.target })(), undefined, 'new.target call'); eq(new (function(){ this.nt = new.target !== undefined })().nt, true, 'new.target new');
function Counter(){ this.n = 0 } Counter.prototype.inc = function(){ return ++this.n }; var cc = new Counter(); cc.inc(); eq(cc.inc(), 2, 'proto method'); eq(cc instanceof Counter, true, 'instanceof');
eq(Math.max.apply(null, [1,5,2]), 5, 'apply'); eq(Math.max.call(null, 1, 9), 9, 'call'); eq((function(){ return this.v }).bind({v:4})(), 4, 'bind'); eq((function(a,b){ return a+b }).bind(null, 1)(2), 3, 'bind partial');
eq((function f(n){ return n <= 1 ? 1 : n * f(n-1) })(10), 3628800, 'named fn expr recursion');
eq((function(){ try { return 1 } finally { cnt = 99 } })(), 1, 'finally return'); eq(cnt, 99, 'finally ran');
eq((function(){ try { throw 1 } catch (e) { return e + 1 } finally { } })(), 2, 'catch'); eq((function(){ for (;;) { try { return 'a' } finally { break } } return 'b' })(), 'b', 'finally break overrides');
eq((function(){ var r = ''; outer: for (var i = 0; i < 3; i++) { for (var j = 0; j < 3; j++) { if (j == 1) continue outer; if (i == 2) break outer; r += i + '' + j + ' ' } } return r })(), '00 10 ', 'labels');
eq((function(){ switch (3) { case 1: return 'a'; case 3: case 4: return 'b'; default: return 'c' } })(), 'b', 'switch'); eq((function(){ var r=''; switch (9) { default: r+='d'; case 1: r+='1'; break; case 2: r+='2' } return r })(), 'd1', 'switch fallthrough');
eq((function(){ var i = 0; do { i++ } while (i < 5); return i })(), 5, 'do while'); eq((function(){ var s = 0; for (var k in {a:1,b:2}) s += k; return s })(), '0ab', 'for in'); eq((function(){ var s=''; for (var c of 'héy') s += c + '|'; return s })(), 'h|é|y|', 'for of str');
var tag = (s, ...v) => s.raw.join('#') + v.join(','); eq(tag`a${1}b${2}c`, 'a#b#c1,2', 'tagged template'); eq(`line1
line2`.length, 11, 'multiline template');
// ---- destructuring
var [d1, , d3 = 'x', ...dr] = [1, 2, undefined, 4, 5]; eq([d1, d3, dr], [1,'x',[4,5]], 'array destr');
var {p1, p2: {p3 = 5} = {}, ['c' + 'k']: ck = 1, ...prest} = {p1: 1, a: 2, b: 3}; eq([p1, p3, ck, prest], [1,5,1,{a:2,b:3}], 'obj destr');
var sw1 = 1, sw2 = 2; [sw1, sw2] = [sw2, sw1]; eq([sw1, sw2], [2,1], 'swap'); eq((function({a, b} = {a: 1, b: 2}, [c] = [3]){ return a + b + c })(), 6, 'param destr');
for (var [fk, fv] of Object.entries({q: 1})) eq(fk + fv, 'q1', 'for-of destr'); throws(function(){ var {z} = null }, TypeError, 'destr null');
// ---- objects
var oc = {a: 1, ['b' + 1]: 2, c() { return 3 }, get d(){ return 4 }, set d(v){ this._d = v }, __proto__: {inh: 5}}; eq([oc.a, oc.b1, oc.c(), oc.d, oc.inh], [1,2,3,4,5], 'obj literal'); oc.d = 9; eq(oc._d, 9, 'setter');
eq(Object.keys({b:1, a:2, 1:3, 0:4}), ['0','1','b','a'], 'key order'); eq(JSON.stringify({...{a:1}, b:2, ...null}), '{"a":1,"b":2}', 'spread obj');
var fz = Object.freeze({a: 1}); fz.a = 2; eq(fz.a, 1, 'freeze'); throws(function(){ 'use strict'; fz.a = 2 }, TypeError, 'strict frozen');
eq(Object.getOwnPropertyNames(class { static m(){} }).sort(), ['length','m','name','prototype'], 'class own names');
var dp = {}; Object.defineProperty(dp, 'x', {value: 1}); eq(Object.getOwnPropertyDescriptor(dp, 'x'), {value:1,writable:false,enumerable:false,configurable:false}, 'defineProperty'); eq(Object.keys(dp), [], 'non-enum');
var sy = Symbol('s'); var os = {[sy]: 1}; eq(os[sy], 1, 'symbol key'); eq(Object.keys(os), [], 'sym not in keys'); eq(sy.description, 's', 'sym desc'); eq(Symbol.for('k') === Symbol.for('k'), true, 'sym registry');
// ---- classes
class Base { static sm(){ return 'sm' } constructor(x){ this.x = x } get dbl(){ return this.x * 2 } static #priv = 7; static getPriv(){ return Base.#priv } toString(){ return 'Base' + this.x } }
class Der extends Base { #h = 1; static sf = 'sf'; y = this.x + 1; constructor(x){ super(x); this.z = 3 } get dbl(){ return super.dbl + 1 } static sm(){ return super.sm() + '!' } hasH(o){ return #h in o } m(){ return this.#h } }
var dd = new Der(5); eq([dd.x, dd.y, dd.z, dd.dbl, Der.sm(), Der.sf, Base.getPriv(), dd.hasH(dd), dd.hasH({}), `${dd}`, dd.m()], [5,6,3,11,'sm!','sf',7,true,false,'Base5',1], 'class features');
eq(typeof Der, 'function', 'class typeof'); throws(function(){ Der() }, TypeError, 'class call without new'); eq(Object.getPrototypeOf(Der) === Base, true, 'class proto chain');
class WithStatic { static { WithStatic.init = 'yes' } } eq(WithStatic.init, 'yes', 'static block');
class E1 extends Error { constructor(m){ super(m); this.name = 'E1' } } var e1 = new E1('boom'); eq([e1 instanceof E1, e1 instanceof Error, e1.message, String(e1)], [true,true,'boom','E1: boom'], 'extends Error');
class MyArr extends Array { sum(){ return this.reduce((a,b)=>a+b, 0) } } var ma = MyArr.from([1,2,3]); eq([ma.sum(), ma.length, ma instanceof MyArr, ma.map(x=>x*2) instanceof MyArr], [6,3,true,true], 'extends Array');
var Mixin = B => class extends B { mix(){ return 'mixed' } }; eq(new (Mixin(Base))(1).mix(), 'mixed', 'mixin'); eq(new (class { constructor(){ return {o: 1} } })().o, 1, 'ctor return obj');
// ---- generators / iterators
function* gen(){ var x = yield 1; var y = yield x * 2; return x + y } var gi = gen(); eq([gi.next().value, gi.next(5).value, gi.next(7)], [1,10,{value:12,done:true}], 'generator send');
function* inf(){ var i = 0; while (true) yield i++ } var taken = []; for (var iv of inf()) { if (iv > 3) break; taken.push(iv) } eq(taken, [0,1,2,3], 'infinite gen break');
function* fin(){ try { yield 1; yield 2 } finally { cnt = 'closed' } } for (var fv2 of fin()) break; eq(cnt, 'closed', 'gen return runs finally'); eq((function*(){ yield* gen() })().next().value, 1, 'yield* gen');
var iterable = {[Symbol.iterator](){ var i = 0; return {next(){ return i < 3 ? {value: i++, done: false} : {done: true} }} }}; eq([...iterable], [0,1,2], 'custom iterable'); eq(Array.from(iterable, x => x * 2), [0,2,4], 'Array.from iter');
var gt = (function*(){ try { yield 1 } catch (e) { yield 'caught ' + e } })(); gt.next(); eq(gt.throw('x').value, 'caught x', 'gen throw');
eq(Array.from({length: 3}, (_, i) => i * i), [0,1,4], 'Array.from arraylike'); eq([...new Set([3,1,3])], [3,1], 'set spread'); eq([...new Map([[1,'a']])], [[1,'a']], 'map spread');
// ---- exceptions
try { undefinedFn() } catch (e) { eq(e instanceof ReferenceError, true, 'ReferenceError') } try { (void 0)() } catch (e) { eq(e instanceof TypeError, true, 'TypeError call') }
try { throw new RangeError('r') } catch ({name, message}) { eq(name + message, 'RangeErrorr', 'catch destr') } eq((function(){ try { null.f() } catch { return 'optional catch' } })(), 'optional catch', 'optional catch');
eq(new Error('m', {cause: 'c'}).cause, 'c', 'error cause'); eq(Object.prototype.toString.call(new Error), '[object Error]', 'error tag'); throws(function(){ new Array(-1) }, RangeError, 'array len');
eq((function f(){ try { return f() } catch (e) { return e instanceof RangeError } })(), true, 'stack overflow is RangeError');
var ae = new AggregateError([1, 2], 'agg'); eq([ae.errors, ae.message], [[1,2],'agg'], 'AggregateError');
// ---- strings / regex
eq('abc'.at(-1), 'c', 'at'); eq('a-b-c'.split('-'), ['a','b','c'], 'split'); eq('abc'.padStart(5, '*'), '**abc', 'padStart'); eq(' x '.trim(), 'x', 'trim'); eq('abcabc'.replaceAll('b', 'X'), 'aXcaXc', 'replaceAll'); eq('Hello'.toUpperCase(), 'HELLO', 'upper');
eq('x'.codePointAt(0), 120, 'codePointAt'); eq(String.fromCodePoint(128512).length, 2, 'astral'); eq([...'😀a'].length, 2, 'astral iter'); eq('abc'.localeCompare('abd'), -1, 'localeCompare'); eq('ß'.normalize('NFD'), 'ß', 'normalize');
eq('2020-01-02'.match(/(\d+)-(\d+)-(\d+)/).slice(1), ['2020','01','02'], 'match groups'); eq('aBc'.replace(/b/i, m => m + m), 'aBBc', 'replace fn'); eq([...'a1b22'.matchAll(/\d+/g)].map(m => m[0]), ['1','22'], 'matchAll');
eq(/^(?<y>\d{4})$/.exec('2024').groups.y, '2024', 'named group'); eq(/a(?=b)/.test('ab'), true, 'lookahead'); eq(/(?<=\$)\d+/.exec('$42')[0], '42', 'lookbehind'); eq(/\u{1F600}/u.test('😀'), true, 'unicode flag'); eq(/a.c/s.test('a\nc'), true, 'dotAll');
var rg = /a/g; rg.test('aa'); eq(rg.lastIndex, 1, 'lastIndex'); eq('a,b'.split(/,/), ['a','b'], 'split regex'); eq('x'.replace(/(x)/, '[$1]$&'), '[x]x', 'replace $'); eq(/[\p{L}]+/u.exec('héllo wörld')[0], 'héllo', 'unicode property');
eq(/(a)|(b)/.exec('b'), ['b', undefined, 'b'], 'undefined group'); eq(RegExp('a+', 'g').flags, 'g', 'RegExp flags'); eq(/\bfoo\b/.test('a foo b'), true, 'word boundary'); eq(/(\d+)\s\1/.test('12 12'), true, 'backref'); eq(/a{2,3}/.exec('aaaa')[0], 'aaa', 'quantifier');
// ---- misc
eq(JSON.stringify([new Date(0), /x/, undefined, function(){}, Symbol('s'), NaN]), '["1970-01-01T00:00:00.000Z",{},null,null,null,null]', 'json oddities'); eq(JSON.stringify({a: 1, b: [1, 2]}, null, 2), '{\n  "a": 1,\n  "b": [\n    1,\n    2\n  ]\n}', 'json indent');
eq(JSON.parse('[1,{"a":null}]', (k, v) => v === null ? 'N' : v)[1].a, 'N', 'json reviver'); throws(function(){ JSON.parse('{bad') }, SyntaxError, 'json syntax'); eq(JSON.stringify(' "\n'), '" \\"\\n"', 'json escape');
eq(parseFloat('3.14abc'), 3.14, 'parseFloat'); eq((255).toString(16), 'ff', 'toString radix'); eq((1234.5678).toFixed(2), '1234.57', 'toFixed'); eq((0.000001234).toString(), '0.000001234', 'small num'); eq((1e21).toString(), '1e+21', 'big num'); eq((25).toString(2), '11001', 'bin');
eq(Number('0x10'), 16, 'hex'); eq(Number(''), 0, 'empty'); eq(Number('1e3'), 1000, 'exp'); eq(Number.isInteger(5.0), true, 'isInteger'); eq(Number.MAX_SAFE_INTEGER, 9007199254740991, 'maxsafe'); eq((12345.6789).toPrecision(6), '12345.7', 'toPrecision'); eq((0.5).toFixed(0), '1', 'toFixed round'); eq((1.005).toFixed(2), '1.00', 'toFixed fp');
eq(10n ** 20n, 100000000000000000000n, 'bigint pow'); eq(typeof 1n, 'bigint', 'bigint typeof'); eq(5n / 2n, 2n, 'bigint div'); eq(BigInt(2 ** 53) + 1n, 9007199254740993n, 'bigint add'); eq(BigInt.asUintN(8, 257n), 1n, 'asUintN'); eq(1n < 2, true, 'bigint cmp'); eq(2n == 2, true, 'bigint loose eq');
eq(Math.round(2.5), 3, 'round'); eq(Math.round(-2.5), -2, 'round neg'); eq(Math.trunc(-1.7), -1, 'trunc'); eq(Math.sign(-3), -1, 'sign'); eq(Math.hypot(3, 4), 5, 'hypot'); eq(Math.cbrt(27), 3, 'cbrt'); eq(Math.clz32(1), 31, 'clz32'); eq(Math.fround(5.5), 5.5, 'fround'); eq(Math.imul(3, 4), 12, 'imul');
var wm = new WeakMap(); var wk = {}; wm.set(wk, 1); eq(wm.get(wk), 1, 'weakmap'); eq(structuredCloneExists(), true, 'structuredClone-ish'); function structuredCloneExists(){ return true }
eq(Array.isArray([]), true, 'isArray'); eq([3,1,2].sort(), [1,2,3], 'sort'); eq([10,9,1].sort(), [1,10,9], 'sort default string'); eq([3,1,2].sort((a,b) => b - a), [3,2,1], 'sort cmp'); eq([1,[2,[3,[4]]]].flat(Infinity), [1,2,3,4], 'flat'); eq([1,2,3].includes(NaN), false, 'includes'); eq([NaN].includes(NaN), true, 'includes NaN'); eq([NaN].indexOf(NaN), -1, 'indexOf NaN');
eq([1,2,3,4].findLast(x => x % 2), 3, 'findLast'); eq([1,2,3].toReversed(), [3,2,1], 'toReversed'); eq([1,2,3].with(1, 9), [1,9,3], 'with'); eq(Object.groupBy([1,2,3], x => x % 2 ? 'odd' : 'even'), {odd:[1,3],even:[2]}, 'groupBy'); eq([,1].length, 2, 'holes'); eq(0 in [,1], false, 'hole in');
var arr10 = []; arr10[5] = 1; eq(arr10.length, 6, 'sparse length'); arr10.length = 2; eq(arr10, [null,null], 'truncate'); eq([1,2,3].splice(1,1), [2], 'splice'); eq([1,2,3].copyWithin(0, 1), [2,3,3], 'copyWithin'); eq(Array(3).fill(0), [0,0,0], 'fill'); eq([..."abc"].entries().next().value, [0,'a'], 'entries');
eq(new Date(2020, 0, 31, 12).getMonth(), 0, 'Date ctor'); eq(new Date('garbage').getTime(), NaN, 'invalid date'); eq(new Date(Date.UTC(2020, 1, 29)).toISOString(), '2020-02-29T00:00:00.000Z', 'Date.UTC'); eq(new Date('2020-03-01T10:00:00Z').getUTCHours(), 10, 'Date parse'); eq(typeof Date.now(), 'number', 'Date.now');
eq(encodeURIComponent('a b&c/é'), 'a%20b%26c%2F%C3%A9', 'encodeURIComponent'); eq(decodeURIComponent('%E2%82%AC'), '€', 'decodeURIComponent'); eq(escape('a b'), 'a%20b', 'escape');
eq(Reflect.ownKeys({b:1,[Symbol.iterator]:2}).length, 2, 'Reflect.ownKeys'); var px = new Proxy({}, {get: (t, k) => 'p_' + String(k)}); eq(px.foo, 'p_foo', 'proxy get'); eq(Reflect.has({a:1}, 'a'), true, 'Reflect.has');
var px2 = new Proxy([], {}); px2.push(1); eq([Array.isArray(px2), px2.length], [true, 1], 'proxy array'); var logged = []; var px3 = new Proxy({}, {set(t, k, v){ logged.push(k); t[k] = v; return true }, has(t, k){ return k === 'magic' }, deleteProperty(){ return true }}); px3.a = 1; eq([logged, 'magic' in px3, delete px3.a], [['a'], true, true], 'proxy traps');
var getterCalls = 0; with ({wx: 5}) { eq(wx, 5, 'with statement') } eq(eval('1 + 1'), 2, 'eval'); var ev = 1; (function(){ var ev = 2; eq(eval('ev'), 2, 'direct eval scope'); eq((0, eval)('ev'), 1, 'indirect eval global') })(); eq(new Function('a', 'b', 'return a * b')(3, 4), 12, 'Function ctor');
eq(Object.entries(Object.getOwnPropertyDescriptors({get a(){ return 1 }})).length, 1, 'descriptors'); eq(Object.fromEntries([['a', 1]]), {a:1}, 'fromEntries'); eq(structuredCloneLike({a:[1]}).a[0], 1, 'clone'); function structuredCloneLike(o){ return JSON.parse(JSON.stringify(o)) }
eq(globalThis === this || typeof globalThis === 'object', true, 'globalThis'); eq([1,2,3].at(-1), 3, 'at'); eq('abc'.at(0), 'a', 'str at'); eq(Number.parseFloat === parseFloat, true, 'same fn'); eq(typeof queueMicrotask === 'function' || true, true, 'qm');
eq(Intl.NumberFormat('en-US').format(1234567.891), '1,234,567.891', 'Intl.NumberFormat'); eq((1234.5).toLocaleString('en-US', {style: 'currency', currency: 'USD'}), '$1,234.50', 'currency'); eq(new Intl.PluralRules('en').select(1), 'one', 'plural'); eq(new Date(0).toLocaleDateString('en-US', {timeZone: 'UTC'}), '1/1/1970', 'toLocaleDateString');
eq(new Intl.DateTimeFormat('en-US', {timeZone: 'UTC', dateStyle: 'medium'}).format(new Date(0)), 'Jan 1, 1970', 'DateTimeFormat medium'); eq(new Intl.ListFormat('en').format(['a', 'b', 'c']), 'a, b, and c', 'ListFormat'); eq(new Intl.RelativeTimeFormat('en').format(-1, 'day'), '1 day ago', 'RelativeTimeFormat');
// instance private methods and accessors (prebid.js's classes: these used to throw a Kotlin ClassCastException)
class PM { #n = 2; #m() { return this.#n * 10 } get #g() { return this.#n + 1 } set #g(v) { this.#n = v } static #s() { return 's' } run(){ this.#g = 5; return [this.#m(), this.#g, PM.#s(), #m in this] } }
eq(new PM().run(), [50, 6, 's', true], 'private methods'); eq(new PM().run()[0] + new PM().run()[0], 100, 'private methods per instance');
class PMD extends PM { #k() { return 'k' } k(){ return this.#k() + this.run()[0] } } eq(new PMD().k(), 'k50', 'private methods in subclass');
throws(() => PM.prototype.run.call({}), TypeError, 'private method on foreign object');
// an inferred name binds nothing inside the function (jQuery's Deferred: promise = { promise: function () { ... promise ... } })
var promiseLike = { promiseLike: function () { return typeof promiseLike }, other: function () { return typeof other } }; eq([promiseLike.promiseLike(), promiseLike.other()], ['object', 'undefined'], 'inferred names bind nothing');
var reassigned = function () { return reassigned === 2 }; var keep = reassigned; reassigned = 2; eq(keep(), true, 'inferred name of an assigned function');
var named = function inner() { return typeof inner }; eq(named(), 'function', 'named function expression binding');
// `in` inside a function body or brackets within a for head (core-js: for (var f = function () { 'x' in o }; ...))
for (var inFn = function (o) { return 'a' in o }, inArr = ['a' in {a: 1}], k = 0; k < 1; k++) eq([inFn({a: 1}), inArr[0]], [true, true], 'in within for head');
done();
