// ns per iteration of small constructs (warm); find the ones that cost far more than their op count says
(function () {
  var N = 300000, out = {}, s = ''; for (var i = 0; i < 2000; i++) s += String.fromCharCode(33 + i % 90);
  function t(name, f) { f(1000); f(1000); var t0 = Date.now(), best = 1e9; for (var r = 0; r < 5; r++) { t0 = Date.now(); f(N); best = Math.min(best, Date.now() - t0) } out[name] = Math.round(best * 1e6 / N) }
  t('empty loop', function (n) { for (var i = 0; i < n; i++); });
  t('i & 255', function (n) { var x = 0; for (var i = 0; i < n; i++) x = i & 255 });
  t('i >> 3 | 1', function (n) { var x = 0; for (var i = 0; i < n; i++) x = i >> 3 | 1 });
  t('x ^ i (big)', function (n) { var x = 12345; for (var i = 0; i < n; i++) x = x ^ (i * 40503) });
  t('i % 7', function (n) { var x = 0; for (var i = 0; i < n; i++) x = i % 7 });
  t('i + 0.5', function (n) { var x = 0; for (var i = 0; i < n; i++) x = i * 0.5 + 1.5 });
  t('s.charCodeAt(i&1023)', function (n) { var x = 0; for (var i = 0; i < n; i++) x = s.charCodeAt(i & 1023) });
  t("s['charCodeAt'](i&1023)", function (n) { var x = 0, C = ['charCodeAt']; for (var i = 0; i < n; i++) x = s[C[0]](i & 1023) });
  t('s.charAt', function (n) { var x = 0; for (var i = 0; i < n; i++) x = s.charAt(i & 1023) });
  t('s[i&1023]', function (n) { var x = 0; for (var i = 0; i < n; i++) x = s[i & 1023] });
  t('String.fromCharCode', function (n) { var x = 0; for (var i = 0; i < n; i++) x = String.fromCharCode(i & 127) });
  t('a[i]=i (append)', function (n) { var a = []; for (var i = 0; i < n; i++) a[i] = i });
  t('a.push(i)', function (n) { var a = []; for (var i = 0; i < n; i++) a.push(i) });
  t("a['push'](i)", function (n) { var a = [], P = ['push']; for (var i = 0; i < n; i++) a[P[0]](i) });
  t('a[j++]=i', function (n) { var a = [], j = 0; for (var i = 0; i < n; i++) a[j++] = i });
  t('read a[i&1023]', function (n) { var a = []; for (var i = 0; i < 1024; i++) a[i] = i; var x = 0; for (var i = 0; i < n; i++) x = a[i & 1023] });
  t('call f()', function (n) { function f() { return 1 } var x = 0; for (var i = 0; i < n; i++) x = f() });
  t('call f(a,b)', function (n) { function f(a, b) { return a } var x = 0; for (var i = 0; i < n; i++) x = f(i, 2) });
  t('closure upvalue ++', function (n) { var c = 0; function f() { return ++c } for (var i = 0; i < n; i++) f() });
  t('closure upvalue 3 deep', function (n) { var c = 1; function f() { return function () { return function () { return c } } } var g = f()(); var x = 0; for (var i = 0; i < n; i++) x = g() });
  t('obj dict 1-char key', function (n) { var B = {}; var al = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789'; for (var i = 0; i < al.length; i++) B[al.charAt(i)] = i; var x = 0; for (var i = 0; i < n; i++) x = B[al[i % 36]] });
  t('[1,255,4] literal + C[0]', function (n) { var x = 0; for (var i = 0; i < n; i++) { var C = [1, 255, 4]; x = C[0] + C[2] } });
  t('{a:1} literal', function (n) { var x; for (var i = 0; i < n; i++) x = { a: i, b: 2 } });
  t('str += ch', function (n) { var x = ''; for (var i = 0; i < n; i++) x += 'a' });
  t('typeof/cmp', function (n) { var x = 0; for (var i = 0; i < n; i++) x = typeof i == 'number' ? 1 : 2 });
  t('ternary chain', function (n) { var x = 0; for (var i = 0; i < n; i++) x = i < 10 ? 1 : i < 100 ? 2 : i < 1000 ? 3 : 4 });
  t('try/catch no throw', function (n) { var x = 0; for (var i = 0; i < n; i++) { try { x = i } catch (e) { x = 0 } } });
  t('switch 4', function (n) { var x = 0; for (var i = 0; i < n; i++) { switch (i & 3) { case 0: x = 1; break; case 1: x = 2; break; case 2: x = 3; break; default: x = 4 } } });
  t('arguments[0]', function (n) { function f() { return arguments[0] } var x = 0; for (var i = 0; i < n; i++) x = f(i) });
  t('Math.floor', function (n) { var x = 0; for (var i = 0; i < n; i++) x = Math.floor(i / 3) });
  t('new Uint8Array r/w', function (n) { var u = new Uint8Array(1024); for (var i = 0; i < n; i++) u[i & 1023] = u[(i + 1) & 1023] + 1 });
  t('arr.length loop', function (n) { var a = [1, 2, 3, 4, 5, 6, 7, 8]; var x = 0; for (var i = 0; i < n; i++) x = a.length });
  t('x = f.call(o)', function (n) { function f() { return 1 } var o = {}; var x = 0; for (var i = 0; i < n; i++) x = f.call(o) });
  var lines = []; for (var k in out) lines.push(k + ': ' + out[k]); console.log(lines.join('\n'));
})()
