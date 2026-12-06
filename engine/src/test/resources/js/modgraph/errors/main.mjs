let first;
for (const spec of ['./user1.mjs', './user2.mjs', './boom.mjs', './user1.mjs']) {
  try { await import(spec); console.log(spec, 'ok'); } catch (e) { first ??= e; console.log(spec, e === first, e.message); }
}
for (const spec of ['./missing.mjs', './missing.mjs', './syntax.mjs', './nonexistent.mjs', './bare.mjs', 'bare2', './throws42.mjs', './throws42.mjs']) {
  try { await import(spec); console.log(spec, 'ok'); } catch (e) { console.log(spec, typeof e === 'object' ? (/nonexistent|bare/.test(spec) ? 'failed ' + (e instanceof Error) : e.name) : 'thrown ' + e); }
}
console.log((await import('./ok.mjs')).fine);
