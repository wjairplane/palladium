// Language-level behaviour of modules that need no module graph, checked against Node 22 (run as .mjs).
const log = (...a) => console.log(...a);
const g = globalThis;

// strict mode
log('strict', (function () { return this === undefined })());
try { undeclaredAssign = 1; log('assign undeclared: no error') } catch (e) { log('assign undeclared', e.name) }
try { Object.freeze({ a: 1 }).a = 2; log('frozen: no error') } catch (e) { log('frozen write', e.name) }
try { delete Object.prototype; log('delete: no error') } catch (e) { log('delete', e.name) }

// top-level this
log('this', this === undefined, typeof this);
log('arrow this', (() => this)() === undefined);
log('nested arrow this', (() => (() => this)())() === undefined);
log('method this', { m() { return this === undefined }, a: () => this }.a() === undefined);

// declarations stay in the module
var topVar = 1; let topLet = 2; const topConst = 3; function topFn() { return 4 } class TopClass {}
log('on global', 'topVar' in g, 'topLet' in g, 'topConst' in g, 'topFn' in g, 'TopClass' in g);
log('typeof', typeof topVar, typeof topLet, typeof topFn, typeof TopClass, typeof g.topVar);
// globals are shared, both ways
g.shared = 'from module';
log('read global', typeof shared, shared);
g.shared = 'changed';
log('bare read', shared);
shared = 'bare write';
log('bare write', g.shared);
// a module binding may shadow a global
var Array2 = 1;
const parseInt = 7;
log('shadow', parseInt, g.parseInt === globalThis.parseInt, typeof g.parseInt);

// hoisting and TDZ inside the module
log('hoisted fn', hoisted());
function hoisted() { return 'ok' }
try { tdz; log('tdz: no error') } catch (e) { log('tdz', e.name) }
let tdz = 1;
log('var hoisted', typeof later, later); var later = 5;
try { topConst = 9 } catch (e) { log('const assign', e.name) }

// closures over module bindings
let counter = 0;
const inc = () => ++counter;
inc(); inc();
log('closure', counter, (function () { return counter })());
const fns = []; for (var vi = 0; vi < 3; vi++) fns.push(() => vi); log('var loop', fns.map(f => f()).join());

// export declarations are plain declarations when nobody imports them
export const exported = 'x';
export let mutable = 1;
export function exportedFn() { return exported + mutable }
export class ExportedClass { static v = 3 }
export { topVar as renamed, topLet };
export default function () { return 'default' }
mutable++;
log('exports used locally', exportedFn(), ExportedClass.v, renamed2());
function renamed2() { return exported }

// import.meta
log('meta', typeof import.meta, typeof import.meta.url, Object.getPrototypeOf(import.meta) === null, import.meta === import.meta);
log('meta url string', import.meta.url.length > 0);
// dynamic import of nothing rejects or resolves, either way a promise
log('import() is a promise', import('data:text/javascript,export default 1').constructor === Promise);
// no `arguments`, no `module`, no `require`
log('no arguments', typeof arguments, typeof module, typeof require, typeof exports);
// eval and Function
log('indirect eval var leaks', (0, eval)('var evalLeak = 1; typeof evalLeak'), typeof g.evalLeak);
log('new Function this', new Function('return this')() === g);
// async functions at top level work, await only inside
(async () => { await 0; log('async after await', this === undefined) })();
log('sync end');
