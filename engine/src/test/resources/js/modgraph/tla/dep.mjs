import { slow } from './slow.mjs';
import { sync } from './sync.mjs';
import { fast } from './fast.mjs';
console.log('dep runs', slow, sync, fast);
export const dep = 1;
