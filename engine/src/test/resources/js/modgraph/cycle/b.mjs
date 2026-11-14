import { a, afn, late } from './a.mjs';
console.log('b start', typeof afn, afn());
try { console.log(a); } catch (e) { console.log('b tdz', e.name, e.message); }
try { console.log(late); } catch (e) { console.log('b tdz late', e.name); }
try { console.log(typeof late); } catch (e) { console.log('b typeof tdz', e.name); }
export const b = 'B';
export function bfn() { return 'bfn sees ' + a; }
export function readA() { return a + late; }
console.log('b end');
