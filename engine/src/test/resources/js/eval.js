// Differential cases for eval / Function scoping (BotGuard builds closures with nested direct eval). eval.expected is what Node 22 printed; regenerate with:
//   node -e "global.print=console.log; require('vm').runInThisContext(require('fs').readFileSync('eval.js','utf8'))" > eval.expected
function show(v) {
  if (v === undefined) return 'undefined';
  if (typeof v === 'number') return Object.is(v, -0) ? '-0' : String(v);
  if (typeof v === 'function') return 'function';
  if (v === null || typeof v !== 'object') return typeof v === 'string' ? JSON.stringify(v) : String(v);
  if (Array.isArray(v)) return '[' + v.map(show).join(',') + ']';
  return '{' + Object.keys(v).map(function (k) { return k + ':' + show(v[k]); }).join(',') + '}';
}
function T(name, fn) {
  var r;
  try { r = show(fn()); } catch (e) { r = 'threw ' + (e && e.constructor && e.constructor.name) + ': ' + (e && e.message); }
  print(name + ': ' + r);
}
var gv = 'global-gv';
var ge = eval; // indirect alias

// ---- basics: reads, writes, closures
T('read local', function () { var a = 1; return eval('a + 1'); });
T('write local', function () { var a = 1; eval('a = 5'); return a; });
T('read param', function (p) { return eval('p'); }.bind(null, 7));
T('read arguments', function () { return eval('arguments.length + ":" + arguments[1]'); }.bind(null, 1, 2, 3));
T('arguments in arrow in function', function () { return (function () { var f = () => eval('arguments[0]'); return f(); })('arg0'); });
T('this in method', function () { var o = { m: function () { return eval('this === o'); } }; return o.m(); });
T('this in arrow', function () { var o = { m: function () { return (() => eval('this === o'))(); } }; return o.m(); });
T('new.target in eval', function () { function F() { return eval('new.target === F'); } return [new F() instanceof F, typeof F()]; });
T('eval completion value', function () { return [eval('1;2;3'), eval('var q=1'), eval('if(1){5}'), eval('for(var i=0;i<3;i++) i'), eval('')]; });
T('closure from eval captures local', function () { var a = 1; var f = eval('(function(){ return a })'); a = 2; return f(); });
T('closure from eval can write local', function () { var a = 1; var f = eval('(function(v){ a = v })'); f(9); return a; });
T('closure from eval outlives frame', function () { function mk() { var c = 0; return eval('(function(){ return ++c })'); } var f = mk(); f(); return f(); });
T('arrow from eval captures this', function () { var o = { m: function () { return eval('() => this'); } }; return o.m()() === o; });
T('let in eval is local to eval', function () { eval('let x = 1; var y = x + 1'); return [typeof x, y]; });
T('const in eval', function () { eval('const k = 3'); return typeof k; });
T('class in eval', function () { eval('class C {}'); return typeof C; });
T('function decl in eval -> caller var', function () { eval('function f1(){return 11}'); return f1(); });
T('function decl hoisted in eval', function () { return eval('f2(); function f2(){return 12}'); });
T('var redeclare param', function (a) { eval('var a = 5'); return a; }.bind(null, 1));
T('var existing local keeps one binding', function () { var a = 1; var g = function () { return a; }; eval('var a = 2'); return [a, g()]; });
T('eval var visible to closures made before', function () { function g() { return typeof late; } eval('var late = 1'); return g(); });
T('eval var visible to closures made later via eval', function () { eval('var v1 = 4'); return eval('(function(){ return v1 })')(); });
T('eval var deletable', function () { eval('var dv = 1'); var r = [delete dv]; r.push(typeof dv); return r; });
T('plain var not deletable', function () { var pv = 1; return [delete pv, typeof pv]; });
T('eval var in loop of calls', function () { var out = []; for (var i = 0; i < 3; i++) { eval('var t' + i + ' = ' + i); } return [typeof t0, t1, t2]; });
T('eval assigns undeclared -> global', function () { eval('undecl1 = 3'); var r = typeof undecl1; delete globalThis.undecl1; return r; });
T('strict eval var local', function () { 'use strict'; eval('var s1 = 1'); return typeof s1; });
T('strict eval can read/write caller', function () { 'use strict'; var a = 1; eval('a = 2'); return a; });
T('eval("use strict") var local', function () { eval('"use strict"; var s2 = 1'); return typeof s2; });
T('strict eval function local', function () { 'use strict'; eval('function sf(){}'); return typeof sf; });
T('strict this in eval', function () { 'use strict'; return eval('this'); });
T('sloppy this in function', function () { return eval('this') === globalThis; });
T('strict eval assign undeclared', function () { 'use strict'; eval('undecl2 = 1'); });
T('strict eval arguments assign', function () { 'use strict'; return eval('arguments = 1'); });

// ---- nesting
T('nested eval reads outer', function () { var a = 1; return eval('eval("a + 1")'); });
T('nested eval writes outer', function () { var a = 1; eval('eval("a = 3")'); return a; });
T('nested eval var -> function', function () { eval('eval("var n1 = 2")'); return n1; });
T('triple nested var', function () { eval('eval("eval(\\"var n2 = 5\\")")'); return n2; });
T('eval in closure in eval reads outer', function () { var a = 1; var f = eval('(function(){ return eval("a") })'); a = 4; return f(); });
T('eval in closure in eval declares in closure', function () { var f = eval('(function(){ eval("var inner=1"); return typeof inner })'); return [f(), typeof inner]; });
T('eval closure chain', function () { var x = 'X'; var f = eval('(function(y){ return eval("(function(){ return x + y })") })'); return f('Y')(); });
T('eval creates generator of closures', function () { var arr = []; for (var i = 0; i < 3; i++) { var k = i; arr.push(eval('(function(){ return k })')); } return arr.map(function (f) { return f(); }); });
T('let per-iteration with eval closure', function () { var arr = []; for (let i = 0; i < 3; i++) arr.push(eval('() => i')); return arr.map(function (f) { return f(); }); });
T('eval inside block sees block let', function () { { let b = 2; return eval('b * 2'); } });
T('eval var in block hoists to function', function () { { eval('var hb = 1'); } return typeof hb; });
T('eval let shadow in block', function () { let a = 1; { let a = 2; var r = eval('a'); } return [r, a]; });
T('eval sees catch param', function () { try { throw 5; } catch (e) { return eval('e'); } });
T('eval var in catch with same name', function () { try { throw 5; } catch (e) { eval('var e = 6'); return e; } });
T('eval var in catch other name', function () { try { throw 5; } catch (e) { eval('var ce = 6'); } return ce; });
T('eval sees TDZ', function () { eval('tdz1'); let tdz1 = 1; });
T('eval declares let conflicting', function () { let cf = 1; eval('var cf = 2'); });
T('eval declares var conflicting with outer let in block', function () { { let cf2 = 1; { eval('var cf2 = 2'); } } });
T('eval var vs param default scope', function () { function f(a, b = eval('var pd = 1; a')) { return [b, typeof pd]; } return f(3); });
T('eval in param default sees params', function () { function f(a, b = eval('a + 1')) { return b; } return f(3); });
T('eval closure in default', function () { function f(a, b = eval('(function(){ return a })')) { a = 9; return b(); } return f(3); });

// ---- indirect eval
T('indirect eval global scope', function () { var gv = 'local'; return (0, eval)('gv'); });
T('indirect alias', function () { var gv = 'local'; return ge('gv'); });
T('indirect var global', function () { (0, eval)('var ind1 = 1'); return [typeof ind1, globalThis.ind1]; });
T('indirect function global', function () { (0, eval)('function indf(){return 1}'); return typeof globalThis.indf; });
T('indirect this global', function () { return (0, eval)('this') === globalThis; });
T('indirect strict', function () { return (0, eval)('"use strict"; var ind2 = 1; typeof ind2') + typeof globalThis.ind2; });
T('indirect let', function () { (0, eval)('let il = 1'); return typeof il; });
T('indirect from strict is sloppy', function () { 'use strict'; return (0, eval)('(function(){ return this === globalThis })()'); });
T('window.eval', function () { var gv = 'local'; return globalThis.eval('gv'); });
T('eval?.() is indirect', function () { var gv = 'local'; return eval?.('gv'); });
T('(eval)() is direct', function () { var a = 1; return (eval)('a'); });
T('eval.call is indirect', function () { var gv = 'local'; return eval.call(null, 'gv'); });
T('new Function scope', function () { var gv = 'local'; return new Function('return gv')(); });
T('Function params', function () { return Function('a', 'b', 'return a+b')(1, 2); });
T('Function params combined', function () { return Function('a, b', 'c', 'return a+b+c')(1, 2, 3); });
T('Function this is global', function () { return Function('return this')() === globalThis; });
T('Function strict body', function () { return Function('"use strict"; return this')(); });
T('Function name and toString', function () { var f = Function('a', 'return a'); return [f.name, f.toString()]; });
T('Function no vars leak', function () { Function('var fl = 1')(); return typeof fl; });
T('Function arguments', function () { return Function('return arguments.length')(1, 2); });
T('Function nested eval', function () { return Function('var q = 1; return eval("q + 1")')(); });
T('Function with eval var', function () { return Function('eval("var z = 3"); return z')(); });
T('Function closure of eval', function () { return Function('var a = 2; return eval("(function(){return a})")')()(); });
T('Function syntax err', function () { Function('a', 'return ]'); });
T('Function default param', function () { return Function('a = 3', 'return a')(); });
T('Function rest', function () { return Function('...r', 'return r.length')(1, 2, 3); });

// ---- shadowing eval
T('var eval shadows', function () { var eval = function (s) { return 'mine:' + s; }; return eval('1'); });
T('var eval in eval-string', function () { return eval('var eval = "x"; eval'); });
T('var eval = in eval then eval is not function', function () { eval('var eval = 1'); return typeof eval; });
T('param named eval', function (eval) { return eval('1'); }.bind(null, function (s) { return 'p' + s; }));
T('eval rebound to other fn is not direct', function () { var a = 1; var e = eval; return e('typeof a'); });
T('eval assigned in with', function () { var a = 1; var o = { eval: function (s) { return 'w' + s; } }; with (o) { return eval('a'); } });
T('with + direct eval var', function () { var o = { wv: 1 }; with (o) { eval('var wv = 2'); } return [o.wv, typeof wv]; });
T('with + direct eval read', function () { var o = { wr: 1 }; with (o) { return eval('wr'); } });
T('with + eval closure', function () { var o = { wc: 1 }; var f; with (o) { f = eval('(function(){ return wc })'); } o.wc = 2; return f(); });
T('with + eval fn decl', function () { var o = {}; with (o) { eval('function wf(){}'); } return [typeof wf, 'wf' in o]; });
T('with unscopables', function () { var o = { u: 1, [Symbol.unscopables]: { u: true } }; var u = 'outer'; with (o) { return eval('u'); } });
T('eval in with + this', function () { var o = { m: function () { return this === o; } }; with (o) { return eval('m()'); } });

// ---- function declaration semantics (sloppy / strict / annex B)
T('block function sloppy hoist', function () { { function bf() { return 1 } } return typeof bf; });
T('block function before block', function () { var r = typeof bf2; { function bf2() {} } return r; });
T('block function in if', function () { if (true) { function bf3() { return 3 } } return bf3(); });
T('block function in eval', function () { eval('{ function ebf(){ return 1 } }'); return typeof ebf; });
T('block function strict', function () { 'use strict'; { function sbf() {} } return typeof sbf; });
T('block function let conflict', function () { let bf4 = 1; { function bf4() {} } return bf4; });
T('function declared twice', function () { function d() { return 1 } function d() { return 2 } return d(); });
T('eval fn decl overrides', function () { function d() { return 1 } eval('function d(){ return 2 }'); return d(); });
T('eval fn decl param', function (p) { eval('function p(){}'); return typeof p; }.bind(null, 1));
T('function in switch case', function () { switch (1) { case 1: function sw() { return 's' } } return sw(); });
T('eval switch fn', function () { eval('switch (1) { case 1: function esw(){} }'); return typeof esw; });
T('labelled function', function () { l: function lf() {} return typeof lf; });
T('eval hoists var from nested block', function () { eval('if (1) { var nb = 5 } for (var fi = 0; fi < 1; fi++) {}'); return [nb, fi]; });
T('eval var in for-in', function () { eval('for (var k in {a:1}) {}'); return k; });
T('eval var undefined init', function () { eval('var u1'); return typeof u1 + ':' + ('u1' in globalThis); });
T('eval var does not override existing value', function () { var a = 4; eval('var a'); return a; });
T('eval global var then redeclare', function () { var r = (0, eval)('var rg = 1; var rg; rg'); return r; });

// ---- global-level direct eval
var topv = 'top';
T('global direct eval reads', function () { return eval('topv'); });
eval('var evtop = 1');
T('global direct eval var is global property', function () { return [typeof evtop, Object.getOwnPropertyDescriptor(globalThis, 'evtop').configurable]; });
eval('function evfn(){ return 1 }');
T('global direct eval fn', function () { return [typeof evfn, Object.getOwnPropertyDescriptor(globalThis, 'evfn').configurable]; });
T('global var not configurable', function () { return Object.getOwnPropertyDescriptor(globalThis, 'topv').configurable; });
eval('let evlet = 1');
T('global eval let is local', function () { return typeof evlet; });
T('indirect var configurable', function () { (0, eval)('var icf = 1'); return Object.getOwnPropertyDescriptor(globalThis, 'icf').configurable; });

// ---- BotGuard shapes
T('bg: generator closure builder', function () {
  var T = 0, u = { V: 3 };
  function S(Z) { return eval(Z); }
  var m = S('0,function(a){return a.V}'), tt = S('0,function(a){return a+T}');
  T = 5;
  return [m(u), tt(1)];
});
T('bg: eval inside closure created by eval', function () {
  var u = { V: 2 };
  function mk(code) { return eval(code); }
  var outer = mk('(function(R){ var T = {V: R}; return eval("(function(){ return T.V + u.V })") })');
  return outer(10)();
});
T('bg: comma expr var assignment', function () {
  var T, u, f;
  function g(Z) { return eval(Z); }
  f = (T = { V: 1 }, u = { V: 2 }, g('0,function(){return T.V + u.V}'));
  return f();
});
T('bg: closure sees var assigned later', function () {
  function g(Z) { return eval(Z); }
  var h = g('0,function(){return later}');
  var later = 7;
  return h();
});
T('bg: eval var inside function used by sibling evals', function () {
  function run(a) { eval('var z = ' + a); return eval('(function(){ return z })')(); }
  return [run(1), run(2)];
});
T('bg: this in eval-made function', function () {
  var o = { f: eval('0,function(){ return this }') };
  return o.f() === o;
});
T('bg: eval with arguments of outer', function () {
  function g() { return eval('(function(){ return arguments.length })')(1, 2, 3) + eval('arguments.length'); }
  return g(1);
});
T('bg: eval inside eval inside method with local arrays', function () {
  var A = [1, 2, 3];
  var f = eval('(function(i){ return eval("A[i]") })');
  return [f(0), f(2)];
});
T('bg: function declared via eval uses caller locals', function () {
  function outer() { var secret = 's'; eval('function reveal(){ return secret }'); return reveal(); }
  return outer();
});
T('bg: Function and eval mixed', function () {
  var a = 1;
  var f = Function('return function(){ return typeof a }')();
  return [f(), eval('typeof a')];
});
T('bg: eval string with var and fn same name', function () { return eval('var dd = 1; function dd(){}; typeof dd'); });
T('bg: eval returns function expression statement', function () { return typeof eval('(function(){})'); });
T('bg: eval of function statement returns undefined', function () { return typeof eval('function fs(){}'); });
T('bg: eval completion of try/finally', function () { return [eval('try { 1 } finally { 2 }'), eval('do { 3; break; } while(0)'), eval('l: { 4; break l; }')]; });
T('bg: eval completion switch', function () { return eval('switch(1){ case 1: 5; case 2: 6; break; default: 7 }'); });
T('bg: eval in deep recursion scopes', function () { function r(n) { var v = n; if (n == 0) return eval('v'); return r(n - 1) + eval('v'); } return r(4); });
T('bg: eval var in generator', function () { function* g() { eval('var gg = 1'); yield gg; } return g().next().value; });
T('bg: eval in async-ish arrow', function () { var f = () => { eval('var af = 1'); return af; }; return f(); });
T('bg: eval var in arrow does not leak', function () { var f = () => { eval('var af2 = 1'); }; f(); return typeof af2; });
T('bg: eval in method of class', function () { class C { m() { var q = 1; return eval('q + 1'); } } return new C().m(); });
T('bg: eval in static block / field', function () { class C { f = eval('1 + 1'); } return new C().f; });
T('bg: eval super', function () { class A { m() { return 'A' } } class B extends A { m() { return eval('super.m()') + 'B' } } return new B().m(); });
T('bg: eval new.target arrow', function () { function F() { return (() => eval('new.target'))(); } return new F() === F; });
T('bg: typeof undeclared in eval', function () { return eval('typeof nopeNope'); });
T('bg: undeclared read in eval', function () { return eval('nopeNope2'); });
T('bg: eval SyntaxError', function () { return eval('var 1a'); });
T('bg: eval SyntaxError 2', function () { return eval('a b'); });
T('bg: eval SyntaxError caught is SyntaxError', function () { try { eval('{'); } catch (e) { return e instanceof SyntaxError; } });
T('bg: eval non-string', function () { var o = {}; return [eval(o) === o, eval(5), eval(null), eval()]; });
T('bg: eval String object', function () { return eval(new String('1+1')) instanceof String; });
T('bg: eval length/name', function () { return [eval.length, eval.name]; });
T('bg: eval.toString', function () { return eval.toString(); });
T('bg: Function.prototype.toString eval-made', function () { return eval('(function  (a,b) { return 1 })').toString(); });
T('bg: eval in finally and labels', function () { var r = []; a: for (var i = 0; i < 2; i++) { try { eval('r.push(i)'); } finally { r.push('f'); } } return r; });
T('bg: eval break out of loop not allowed', function () { for (var i = 0; i < 1; i++) { eval('break'); } });
T('bg: eval return not allowed', function () { eval('return 1'); });
T('bg: eval with comments and newlines', function () { return eval('// c\n1 + /* x */ 2\n'); });
T('bg: eval object literal needs parens', function () { return [eval('{a:1}'), eval('({a:1})').a]; });
T('bg: eval hoisted var visible before', function () { var r = typeof hv; eval('var hv = 1'); return [r, hv]; });
T('bg: two evals same var', function () { eval('var tv = 1'); eval('var tv = tv + 1'); return tv; });
T('bg: eval var shadows outer fn var', function () { var x = 'outer'; function f() { var r = x; eval('var x = "inner"'); return [r, x]; } return f(); });
T('bg: eval closure refs eval var before init', function () { return eval('var ev = function(){ return ev2 }; var ev2 = 3; ev()'); });
T('bg: eval in nested function declared in eval', function () {
  var base = 100;
  eval('function outerF(){ var loc = 1; return eval("function innerF(){ return base + loc } innerF()") }');
  return outerF();
});
T('bg: indirect eval cannot see locals but sees globals made by eval', function () { var loc = 1; (0, eval)('var gmade = 1'); return [(0, eval)('typeof loc'), (0, eval)('gmade')]; });
T('bg: fn expr name immutable', function () { var f = function fe() { eval('fe = 1'); return typeof fe; }; return f(); });
T('bg: eval lexical redeclare', function () { eval('let a1 = 1'); eval('let a1 = 2'); return 'ok'; });
T('bg: arguments var from eval', function () { function f() { eval('var arguments = 3'); return arguments; } return f(1); });
T('bg: eval declares function named arguments', function () { function f() { eval('function arguments(){}'); return typeof arguments; } return f(); });
print('DONE');
