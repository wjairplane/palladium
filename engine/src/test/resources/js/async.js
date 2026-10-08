var order = [];
setup();
function setup() {
  order.push('sync1');
  Promise.resolve().then(() => order.push('micro1'));
  (async () => { order.push('async-start'); await null; order.push('async-after-await'); })();
  queueMicrotask(() => order.push('qm'));
  new Promise(r => { order.push('executor'); r(); }).then(() => order.push('micro2'));
  order.push('sync2');
}
async function main() {
  await null; await null;
  eq(order, ['sync1','async-start','executor','sync2','micro1','async-after-await','qm','micro2'], 'microtask order');
  // promise combinators
  eq(await Promise.all([1, Promise.resolve(2), new Promise(r => r(3))]), [1,2,3], 'all');
  eq(await Promise.allSettled([Promise.reject(1), 2]), [{status:'rejected',reason:1},{status:'fulfilled',value:2}], 'allSettled');
  eq(await Promise.race([new Promise(() => {}), Promise.resolve('r')]), 'r', 'race');
  eq(await Promise.any([Promise.reject(1), Promise.resolve('a')]), 'a', 'any');
  try { await Promise.any([Promise.reject(1)]); } catch (e) { eq([e instanceof AggregateError, e.errors], [true, [1]], 'any rejected'); }
  try { await Promise.all([Promise.reject(new Error('x'))]); } catch (e) { eq(e.message, 'x', 'all reject'); }
  eq(await Promise.resolve(1).finally(() => 2), 1, 'finally passthrough');
  eq(await Promise.reject(1).catch(x => x + 1), 2, 'catch');
  var wr = Promise.withResolvers(); wr.resolve(5); eq(await wr.promise, 5, 'withResolvers');
  // thenables
  eq(await { then(res) { res('thenable'); } }, 'thenable', 'thenable await');
  eq(await new Promise(r => r(Promise.resolve('nested'))), 'nested', 'resolve with promise');
  // async functions
  async function thrower() { throw new TypeError('t'); }
  try { await thrower(); } catch (e) { eq(e instanceof TypeError, true, 'async throw'); }
  eq(await (async () => { try { return await Promise.reject('rj'); } catch (e) { return 'caught ' + e; } })(), 'caught rj', 'try/await');
  eq(await (async () => { try { return 1; } finally { order.push('fin'); } })(), 1, 'async finally');
  var seq = []; for (var i = 0; i < 3; i++) { await null; seq.push(i); } eq(seq, [0,1,2], 'await in loop');
  var arrow = async x => x * 2; eq(await arrow(4), 8, 'async arrow');
  class K { async m() { return this.v; } v = 7; static async s() { return 's'; } } eq([await new K().m(), await K.s()], [7, 's'], 'async methods');
  eq(await Promise.all([1,2,3].map(async x => { await null; return x * x; })), [1,4,9], 'async map');
  // async generators
  async function* ag() { yield 1; var x = yield Promise.resolve(2); yield x; }
  var out = []; var it = ag(); out.push((await it.next()).value, (await it.next()).value, (await it.next('sent')).value, (await it.next()).done); eq(out, [1,2,'sent',true], 'async generator');
  var collected = []; for await (var v of ag()) collected.push(v); eq(collected, [1,2,undefined], 'for await');
  var collected2 = []; for await (var v of [Promise.resolve('a'), 'b']) collected2.push(v); eq(collected2, ['a','b'], 'for await sync iterable');
  async function* cleanup() { try { yield 1; yield 2; } finally { order.push('agfin'); } }
  for await (var v of cleanup()) break; eq(order.includes('agfin'), true, 'async gen finally on break');
  async function* delegating() { yield* [10, 20]; yield* ag(); }
  var dd = []; for await (var v of delegating()) dd.push(v); eq(dd, [10,20,1,2,undefined], 'async yield*');
  // unhandled/ordering of then
  var log = []; var p = Promise.resolve(); p.then(() => log.push(1)); p.then(() => log.push(2)); await p; await null; eq(log, [1,2], 'then order');
  // thenable job extra ticks
  var tick = []; Promise.resolve().then(() => tick.push('a')).then(() => tick.push('b')); Promise.resolve().then(() => tick.push('c')).then(() => tick.push('d')); await null; await null; await null; eq(tick, ['a','c','b','d'], 'interleave');
  // Array.fromAsync + misc
  eq(await Array.fromAsync([Promise.resolve(1), 2]), [1, 2], 'fromAsync');
  // Symbol.asyncIterator custom
  var custom = { [Symbol.asyncIterator]() { var n = 0; return { next: async () => n < 2 ? {value: n++, done: false} : {done: true} }; } };
  var cc = []; for await (var v of custom) cc.push(v); eq(cc, [0, 1], 'custom async iterable');
  // generators + typed arrays + proxies
  var ta = new Float64Array([3, 1, 2]); ta.sort(); eq(Array.from(ta), [1,2,3], 'typed sort'); eq(new Uint8Array(new ArrayBuffer(8), 2, 4).byteOffset, 2, 'ta offset');
  var dv = new DataView(new ArrayBuffer(8)); dv.setUint16(0, 0x1234); eq([dv.getUint8(0), dv.getUint16(0, true)], [0x12, 0x3412], 'DataView endianness'); dv.setFloat32(4, 1.5); eq(dv.getFloat32(4), 1.5, 'DataView float');
  eq(new Int16Array([40000])[0], -25536, 'Int16 wrap'); eq(new Uint8ClampedArray([300, -5, 1.5])[0], 255, 'clamped'); eq(new BigInt64Array([2n ** 63n])[0], -(2n ** 63n), 'bigint64 wrap'); eq(Array.from(new Uint8Array([1,2,3]).subarray(1)), [2,3], 'subarray');
  eq(new Uint8Array([1,2,3]).map(x => x * 100)[2], 44, 'ta map wrap'); eq(Uint8Array.from('123').join(), '1,2,3', 'ta from'); eq(Object.prototype.toString.call(new Uint8Array(1)), '[object Uint8Array]', 'ta tag');
  var rp = Proxy.revocable({}, {}); rp.revoke(); try { rp.proxy.x; eq(1, 0, 'revoked'); } catch (e) { eq(e instanceof TypeError, true, 'revoked proxy throws'); }
  var obs = []; var tp = new Proxy(function f(a) { return a; }, { apply(t, th, args) { obs.push('apply'); return t(...args) + 1; }, construct(t, args) { obs.push('construct'); return {made: true}; } });
  eq([tp(1), new tp().made, obs], [2, true, ['apply','construct']], 'proxy function traps');
  eq(Reflect.construct(function() { this.a = new.target === Array; }, [], Array).a, true, 'Reflect.construct newTarget');
  // Map/Set iteration under mutation
  var m = new Map([[1,'a'],[2,'b']]); var seen = []; for (var [k] of m) { seen.push(k); if (k === 1) { m.delete(2); m.set(3, 'c'); } } eq(seen, [1,3], 'map mutation during iteration');
  var s = new Set([1]); var sc = 0; for (var x of s) { if (sc++ < 3) s.add(x + 1); } eq([...s], [1,2,3,4], 'set grows during iteration');
  eq(new Set([1,2,3]).union(new Set([3,4])).size, 4, 'set union'); eq(Map.groupBy([1,2,3], x => x % 2).get(1), [1,3], 'Map.groupBy');
  eq([...[1,2,3,4].values().filter(x => x % 2 === 0).map(x => x * 10)], [20, 40], 'iterator helpers'); eq(Iterator.from({next() { return {done: true}; }}).toArray(), [], 'Iterator.from');
  eq(new WeakRef({}).deref() !== undefined, true, 'WeakRef');
  eq(new Intl.NumberFormat('en', {notation: 'compact'}).format(1234), '1.2K', 'compact'); eq(new Intl.NumberFormat('en-US', {style: 'percent'}).format(0.256), '26%', 'percent'); eq((1234.5678).toLocaleString('en-US', {maximumFractionDigits: 1}), '1,234.6', 'maxfrac'); eq((5).toLocaleString('en-US', {minimumIntegerDigits: 2}), '05', 'minInt');
  eq(new Intl.DateTimeFormat('en-US', {timeZone: 'UTC', year: 'numeric', month: 'long', day: 'numeric', weekday: 'long'}).format(new Date(0)), 'Thursday, January 1, 1970', 'long date'); eq(new Date(0).toLocaleTimeString('en-US', {timeZone: 'UTC'}), '12:00:00 AM', 'time'); eq(new Date(0).toLocaleString('en-US', {timeZone: 'UTC'}), '1/1/1970, 12:00:00 AM', 'datetime');
  eq(['b', 'a', 'C'].sort(new Intl.Collator('en').compare), ['a', 'b', 'C'], 'collator'); eq(['a10', 'a2'].sort(new Intl.Collator('en', {numeric: true}).compare), ['a2', 'a10'], 'collator numeric');
}
main().then(done, e => { print('FAIL main: ' + e + ' ' + (e && e.stack)); done(); });
