var n = 0;
onmessage = function (e) {
  if (e.data === 'ping') postMessage('pong ' + (++n));
  else if (e.data === 'compute') { var s = 0; for (var i = 0; i < 300000; i++) s += i % 7; postMessage('sum ' + s); }
  else if (e.data === 'fetch') fetch('/index.html').then(function (r) { return r.text(); }).then(function (t) { postMessage('fetched ' + t.length); }, function (x) { postMessage('fetch failed ' + x); });
};
postMessage('ready');
