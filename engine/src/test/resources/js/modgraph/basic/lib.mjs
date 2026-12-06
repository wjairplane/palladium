export const a = 1, b = 2;
export let counter = 0;
export function inc() { counter++; }
export default class Thing { static kind = 'thing' }
export { a as "string name", b as renamedB };
const hidden = 'h';
export { hidden as "with space" };
export var v = 'var';
export function* gen() { yield 1; yield 2; }
export async function af() { return 'af'; }
