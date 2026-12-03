// shared by the test pages: show a result in the page and report it to the server's log
function R(name, ok, detail) {
  var line = (ok ? 'PASS ' : 'FAIL ') + name + (detail !== undefined ? ' ' + detail : '');
  var d = document.getElementById('results');
  if (d) { var p = document.createElement('div'); p.textContent = line; p.className = ok ? 'ok' : 'bad'; d.appendChild(p); }
  try { fetch('/log?m=' + encodeURIComponent(document.title + ': ' + line)).catch(function () {}); } catch (e) {}
}
