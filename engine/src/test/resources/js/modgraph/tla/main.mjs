console.log('main start');
import './dep.mjs';
import './sync.mjs';
import { readC1 } from './cyc2.mjs';
console.log('main body', readC1());
try { await import('./rejdep.mjs'); } catch (e) { console.log('caught', e.message); }
try { await import('./rejdep.mjs'); } catch (e) { console.log('caught again', e.message); }
const order = [];
await Promise.all([import('./slow.mjs').then(() => order.push('slow')), import('./fast.mjs').then(() => order.push('fast'))]);
console.log(order.join());
for await (const x of [1, 2]) console.log('for await', x);
console.log('main end');
