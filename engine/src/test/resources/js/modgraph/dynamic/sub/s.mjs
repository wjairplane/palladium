export const where = 'sub';
export const viaParent = (await import('../m.mjs')).v;
export function lazy() { return import('./t.mjs'); }
