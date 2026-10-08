var __fails = 0, __count = 0;
function eq(actual, expected, name) {
  __count++;
  var a = typeof actual === 'string' ? actual : stringify(actual), e = typeof expected === 'string' ? expected : stringify(expected);
  if (a !== e) { __fails++; print("FAIL " + name + ": got " + a + " expected " + e); }
}
function stringify(v) {
  if (v === undefined) return "undefined";
  if (typeof v === 'number' && v !== v) return "NaN";
  if (typeof v === 'bigint') return v + "n";
  if (typeof v === 'symbol') return v.toString();
  if (typeof v === 'function') return "function";
  try { return JSON.stringify(v); } catch (e) { return String(v); }
}
function throws(fn, ctor, name) {
  __count++;
  try { fn(); } catch (e) { if (ctor && !(e instanceof ctor)) { __fails++; print("FAIL " + name + ": wrong error " + e); } return; }
  __fails++; print("FAIL " + name + ": did not throw");
}
function done() { print("DONE " + __count + " checks, " + __fails + " failures"); }
