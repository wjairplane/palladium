import { b, bfn, readA } from './b.mjs';
console.log('a start', typeof bfn, b);
export const a = 'A';
export function afn() { return 'afn'; }
export let late = 1;
console.log('a calls bfn', bfn());
console.log('a end', readA());
