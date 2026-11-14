import * as ns from './counter.mjs';
import { n, obj, bump, setN, alias } from './counter.mjs';
import dflt, { hoisted } from './counter.mjs';
console.log(n, obj.v, alias, ns.n, hoisted, dflt());
bump(); bump();
console.log(n, obj.v, alias, ns.n, ns.obj.v);
setN(10);
console.log(n, alias, ns.n);
const read = () => n;
setN(11); console.log(read());
try { n = 5; } catch (e) { console.log(e.name, e.message); }
try { n++; } catch (e) { console.log(e.name, e.message); }
try { ns.n = 5; } catch (e) { console.log(e.name); }
try { ns.zzz = 5; } catch (e) { console.log(e.name); }
try { delete ns.n; } catch (e) { console.log(e.name); }
console.log(delete ns.zzz, Reflect.set(ns, 'n', 1), Reflect.deleteProperty(ns, 'n'));
try { 'use strict'; Object.defineProperty(ns, 'n', { value: 99 }); } catch (e) { console.log(e.name); }
console.log(typeof n, typeof ns, n === ns.n);
console.log(JSON.stringify(Object.getOwnPropertyDescriptor(ns, "n")));
console.log(Reflect.ownKeys(ns).map(String).join());
console.log(Object.isFrozen(ns), Object.isSealed(ns), Object.isExtensible(ns), Object.getPrototypeOf(ns));
console.log(Reflect.defineProperty(ns, 'n', { value: 11 }), Reflect.defineProperty(ns, 'n', { value: 12 }));
console.log('n' in ns, 'q' in ns, Object.hasOwn(ns, 'n'));
console.log(JSON.stringify(ns), Object.entries(ns).map(([k, v]) => k + '=' + typeof v).join());
for (const k in ns) console.log('key', k);
console.log(JSON.stringify(Object.getOwnPropertyDescriptor(ns, Symbol.toStringTag)));
try { Object.setPrototypeOf(ns, {}); } catch (e) { console.log(e.name); }
console.log(Object.setPrototypeOf(ns, null) === ns);
try { Object.preventExtensions(ns); console.log('pe ok'); } catch (e) { console.log(e.name); }
