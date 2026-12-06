import * as m from './m.mjs';
console.log('main start');
const p1 = import('./m.mjs');
console.log(p1 instanceof Promise);
const ns1 = await p1;
console.log(ns1 === m, ns1.default.id, ns1.v);
const s = await import('./sub/s.mjs');
console.log(s.where, s.viaParent, (await s.lazy()).t);
const f = () => import('./sub/t.mjs');
console.log((await f()) === (await s.lazy()));
console.log(typeof (await import('./m.mjs')).then);
const spec = './' + 'm.mjs';
console.log((await import(spec)) === m);
try { await import({ toString() { throw new RangeError('tostring'); } }); } catch (e) { console.log(e.name); }
const results = await Promise.all([import('./sub/t.mjs'), import('./sub/t.mjs'), import('./m.mjs')]);
console.log(results[0] === results[1], results[2] === m);
import('./m.mjs').then(x => console.log('then', x === m));
console.log('main end');
