export let n = 0;
export let obj = { v: 1 };
export function bump() { n += 1; obj = { v: obj.v + 1 }; }
export function setN(x) { n = x; }
export default function dflt() { return 'dflt1'; }
export { n as alias };
export var hoisted = typeof dflt;
