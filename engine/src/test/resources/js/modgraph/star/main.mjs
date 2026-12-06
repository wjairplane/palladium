import * as both from './both.mjs';
import * as same from './same.mjs';
console.log(Object.keys(both).join(), both.y, both.z, both.x, 'shared' in both, both.default);
console.log(Object.keys(same).join(), same.x, same.shared);
for (const spec of ['./amb1.mjs', './amb2.mjs', './amb3.mjs', './amb4.mjs']) {
  try { await import(spec); console.log(spec, 'ok'); } catch (e) { console.log(spec, e.name, e.message); }
}
