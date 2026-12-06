// WHATWG URL and URLSearchParams against Node 22 (url.expected). Regenerate with:
//   node -e "global.print=console.log; eval(require('fs').readFileSync('url.js','utf8'))" > url.expected
function parts(u) {
  return [u.href, u.protocol, u.username, u.password, u.host, u.hostname, u.port, u.pathname, u.search, u.hash, u.origin].map(function (x) { return JSON.stringify(x); }).join(' ');
}
function P(input, base) {
  var out;
  try { out = parts(base === undefined ? new URL(input) : new URL(input, base)); } catch (e) { out = 'threw ' + e.name; }
  var can = base === undefined ? URL.canParse(input) : URL.canParse(input, base);
  print(JSON.stringify(input) + (base === undefined ? '' : ' @ ' + JSON.stringify(base)) + ' => ' + out + ' canParse=' + can);
}
var absolute = [
  'https://example.com', 'https://example.com/', 'HTTPS://EXAMPLE.COM:443/a/b?x=1#h', 'http://example.com:80/', 'http://example.com:8080/p',
  'https://user:pa ss@example.com/', 'https://user@example.com/', 'https://:pw@example.com/', 'https://u:p@h:1/', 'https://a@b@c.com/',
  'sveltekit-internal://', 'sveltekit-internal://x/y', 'sveltekit-internal:/x', 'foo://', 'foo://host', 'foo://host/', 'foo://HOST:80/Path', 'foo:/a/b', 'foo:a/b', 'foo:',
  'blob:https://example.com/uuid-1234', 'blob:null/abc', 'blob:ftp://x.com/a', 'blob:', 'data:text/plain,hello world', 'data:text/html;base64,SGk=', 'data:,', 'data:text/plain,a#b',
  'about:blank', 'about:blank#x', 'about:srcdoc', 'javascript:alert(1)', 'javascript:alert(1)//a b', 'mailto:a@b.com?subject=x y', 'tel:+1-555', 'urn:isbn:0451450523',
  'file:///etc/passwd', 'file:///C:/dir/f.txt', 'file://host/share/x', 'file://localhost/x', 'file:///C|/x', 'file:', 'file:///', 'file:///a/../b',
  'ws://example.com:80/', 'wss://example.com:443/s', 'ws://example.com:81/', 'ftp://example.com:21/f', 'ftp://example.com:22/f',
  'https://example.com/a/./b/../c', 'https://example.com/a/b/..', 'https://example.com/a//b', 'https://example.com/%2e%2E/x', 'https://example.com/a b/c d', 'https://example.com/ü/\u00e9',
  'https://example.com/a?b c#d e', 'https://example.com/?q="x"<y>', "https://example.com/?it's", "foo://example.com/?it's", 'https://example.com/#a`b"c<d>', 'https://example.com/{a}|^`',
  'https://example.com\\a\\b', 'https:\\\\example.com\\a', 'https:example.com', 'https:/example.com', 'https:///example.com', 'http://',
  'http://[::1]/', 'http://[::1]:8080/', 'http://[2001:db8::ff00:42:8329]/', 'http://[2001:0db8:0000:0000:0000:ff00:0042:8329]/', 'http://[::ffff:1.2.3.4]/', 'http://[1:0:0:2:0:0:0:3]/', 'http://[1::2::3]/', 'http://[::1', 'http://[12345::]/',
  'http://192.168.0.1/', 'http://0x7f.1/', 'http://0300.0250.0.1/', 'http://2130706433/', 'http://1.2.3/', 'http://1.2.3.4.5/', 'http://256.1.1.1/', 'http://1.2.3.256/', 'http://0x/', 'http://1.2.3.4./', 'http://a.1/', 'http://a.0x1/',
  'http://EXAMPLE.com./', 'http://exa mple.com/', 'http://exa%41mple.com/', 'http://a_b.com/', 'http://a<b/', 'http://a|b/', 'http://%zz/', 'http://ex%2Fample/',
  'http://\u00fcnicode.example/', 'http://xn--nicode-2ya.example/', 'http://\u4f8b\u3048.jp/', 'http://\uFF21.com/', 'http://a\u3002b/',
  'foo://exa mple/', 'foo://EXAMPLE.com/', 'foo://a%41b/', 'foo://[::1]/', 'foo://a<b/', 'foo://\u00fc/',
  'https://example.com:99999/', 'https://example.com:65535/', 'https://example.com:65536/', 'https://example.com:0/', 'https://example.com:00080/', 'https://example.com:/', 'https://example.com:a/',
  '  https://example.com/  ', '\thttps://exa\nmple.com/\r', 'https://example.com/\u0000', 'ht\ttps://x/', '1http://x', 'http', '://x', '', ' ', '#x', '?x', '/x', 'x',
  'a+b-c.d://x', 'a b://x', '+a://x', 'a1://x', 'http://x/?', 'http://x/#', 'http://x/?#', 'foo:?#', 'foo:#x', 'foo:?q',
  'http://x/a%2fb', 'http://x/%7Efoo', 'http://x/%zz', 'http://x/%', 'http://x/%4', 'http://x/?%zz=%', 'http://x/a;b=c', 'http://x/a@b', 'http://x/a:b',
  'non-special://a:b@host:8080/p?q#h', 'non-special://@host/', 'non-special://:@host/', 'non-special://host:/', 'web+demo:/.//not-a-host/', 'web+demo:/path/..//x',
  'https://example.com/\ud800', 'https://example.com/?\ud83d\ude00', 'https://example.com/#\ud83d\ude00'
];
absolute.forEach(function (s) { P(s); });
var rel = [
  ['b', 'https://example.com/a/c'], ['/b', 'https://example.com/a/c'], ['//other.org/b', 'https://example.com/a/c'], ['?q', 'https://example.com/a/c?old#h'], ['#f', 'https://example.com/a/c?old#h'], ['', 'https://example.com/a/c?old#h'],
  ['../b', 'https://example.com/a/c/d'], ['../../../b', 'https://example.com/a/c/d'], ['./b', 'https://example.com/a/c/'], ['b/./c/../d', 'https://example.com/a/'], ['.', 'https://example.com/a/b'], ['..', 'https://example.com/a/b/c'],
  ['http:b', 'https://example.com/a/c'], ['https:b', 'https://example.com/a/c'], ['https:/b', 'https://example.com/a/c'], ['https://x.com', 'https://example.com/a'], ['\\\\x.com\\p', 'https://example.com/a'], ['\\p', 'https://example.com/a'],
  ['b', 'foo://host/a/c'], ['/b', 'foo://host/a/c'], ['//h2/b', 'foo://host/a/c'], ['b', 'foo:/a/c'], ['b', 'foo:a/c'], ['b', 'foo:'], ['#x', 'foo:a'], ['#x', 'data:text/plain,hi'], ['x', 'data:text/plain,hi'], ['?q', 'mailto:a@b'],
  ['b', 'sveltekit-internal://'], ['/b', 'sveltekit-internal://x'], ['b', 'about:blank'], ['#h', 'about:blank'], ['x', 'blob:https://example.com/id'], ['x', 'javascript:1'],
  ['b', 'file:///a/c'], ['/b', 'file:///a/c'], ['//h/b', 'file:///a/c'], ['C:/x', 'file:///a/c'], ['/C:/x', 'file:///a/c'], ['x', 'file:///C:/a/b'], ['/x', 'file:///C:/a/b'], ['..', 'file:///C:/'], ['?q', 'file:///a'], ['b', 'file://host/a/c'],
  ['b', 'http://[::1]:81/a'], ['b', 'https://u:p@h:9/a?q#f'], ['b', 'https://example.com'], ['b', 'bad base'], ['http://x/', 'bad base'], ['b', 'https://example.com/a b/c'],
  ['//[::1]/', 'https://example.com/'], ['ws://x/', 'http://base/'], ['//x', 'ws://base/p']
];
rel.forEach(function (c) { P(c[0], c[1]); });
// setters
function S(input, prop, value) {
  var u, out;
  try { u = new URL(input); u[prop] = value; out = parts(u); } catch (e) { out = 'threw ' + e.name; }
  print('set ' + prop + '=' + JSON.stringify(value) + ' on ' + JSON.stringify(input) + ' => ' + out);
}
[
  ['https://example.com/a?b#c', 'protocol', 'http'], ['https://example.com/', 'protocol', 'ftp:'], ['https://example.com/', 'protocol', 'foo'], ['foo://x/', 'protocol', 'https'], ['https://example.com/', 'protocol', '1x'], ['http://x:80/', 'protocol', 'https'], ['http://x:443/', 'protocol', 'https'],
  ['file:///x', 'protocol', 'http'], ['http://x/', 'protocol', 'file'], ['http://u@x/', 'protocol', 'file'],
  ['https://example.com/', 'username', 'us er@'], ['https://example.com/', 'password', 'p:w/d'], ['file:///x', 'username', 'u'], ['foo://x/', 'username', 'u'], ['foo:/x', 'username', 'u'], ['https://u:p@example.com/', 'username', ''], ['https://u:p@example.com/', 'password', ''],
  ['https://example.com/a', 'host', 'other.org:8080'], ['https://example.com/a', 'host', 'other.org'], ['https://example.com:81/a', 'host', 'other.org'], ['https://example.com/a', 'host', ''], ['https://example.com/a', 'host', 'bad host'], ['https://example.com/a', 'host', 'x.com/y'], ['https://example.com/a', 'host', '[::1]:9'], ['foo://x/a', 'host', 'y'], ['foo://x/a', 'host', ''], ['foo:/a', 'host', 'y'], ['mailto:a@b', 'host', 'y'],
  ['https://example.com/a', 'hostname', 'other.org:8080'], ['https://example.com/a', 'hostname', 'other.org'], ['https://example.com/a', 'hostname', ''], ['file:///x', 'hostname', 'h'], ['file://h/x', 'hostname', ''],
  ['https://example.com/a', 'port', '8080'], ['https://example.com/a', 'port', '443'], ['https://example.com:81/a', 'port', ''], ['https://example.com/a', 'port', 'abc'], ['https://example.com/a', 'port', '80abc'], ['https://example.com/a', 'port', '99999'], ['https://example.com/a', 'port', '0'], ['file:///x', 'port', '8'], ['foo://x/', 'port', '8'], ['https://example.com/a', 'port', ' 8'],
  ['https://example.com/a/b?c#d', 'pathname', '/x/y z'], ['https://example.com/a/b?c#d', 'pathname', 'x'], ['https://example.com/a/b?c#d', 'pathname', ''], ['https://example.com/a', 'pathname', '/a/../b/./c?d#e'], ['https://example.com/a', 'pathname', '\\x\\y'], ['foo://x/a', 'pathname', 'p'], ['foo://x/a', 'pathname', ''], ['foo:/a', 'pathname', '//x'], ['mailto:a@b', 'pathname', 'z'], ['data:x', 'pathname', '/y'], ['file:///C:/a', 'pathname', '/D|/b'],
  ['https://example.com/a?b#c', 'search', 'x=1&y=2'], ['https://example.com/a?b#c', 'search', '?x y'], ['https://example.com/a?b#c', 'search', ''], ['https://example.com/a?b#c', 'search', '?'], ['https://example.com/a', 'search', "it's"], ['foo://x/a', 'search', "it's"], ['data:text/plain,hi  ', 'search', 'q'], ['https://example.com/a?b#c', 'search', '#x'],
  ['https://example.com/a?b#c', 'hash', 'x y'], ['https://example.com/a?b#c', 'hash', '#frag'], ['https://example.com/a?b#c', 'hash', ''], ['https://example.com/a?b#c', 'hash', '#'], ['https://example.com/a', 'hash', '`<>"'], ['data:text/plain,hi ', 'hash', ''], ['foo:bar ', 'hash', 'x'],
  ['https://example.com/a', 'href', 'http://other/b?c'], ['https://example.com/a', 'href', 'bad'], ['https://example.com/a', 'href', 'sveltekit-internal://z']
].forEach(function (c) { S(c[0], c[1], c[2]); });
// searchParams linkage
(function () {
  var u = new URL('https://example.com/p?a=1&b=2#h');
  print(u.searchParams.get('a') + ' ' + u.searchParams.toString() + ' ' + u.searchParams.size);
  u.searchParams.append('c', 'x y&z'); print(u.href);
  u.searchParams.delete('a'); print(u.href);
  u.search = '?q=%41+b'; print(u.searchParams.get('q') + ' ' + u.href);
  u.searchParams.set('q', ''); print(u.href);
  u.searchParams.delete('q'); print(JSON.stringify(u.search) + ' ' + u.href);
  u.href = 'https://other/?z=9'; print(u.searchParams.get('z') + ' ' + (u.searchParams === u.searchParams));
  var d = new URL('data:text/plain,hi '); d.searchParams.append('a', '1'); d.searchParams.delete('a'); print(JSON.stringify(d.href));
})();
// URLSearchParams
function Q(name, fn) { var r; try { r = fn(); } catch (e) { r = 'threw ' + e.name; } print(name + ': ' + (typeof r === 'string' ? JSON.stringify(r) : JSON.stringify(r))); }
Q('empty', function () { return new URLSearchParams().toString(); });
Q('string', function () { return new URLSearchParams('?a=1&b=2&a=3').getAll('a'); });
Q('no equals', function () { var p = new URLSearchParams('a&b=&=c&&d=1=2'); return [p.toString(), [...p]]; });
Q('plus and percent', function () { var p = new URLSearchParams('a=b+c%20d&e=%zz&f=%e4%bd%a0&g=%ff'); return [p.get('a'), p.get('e'), p.get('f'), p.get('g')]; });
Q('record', function () { return new URLSearchParams({ a: '1', b: 2, c: null, d: undefined }).toString(); });
Q('pairs', function () { return new URLSearchParams([['a', '1'], ['b', '2']]).toString(); });
Q('bad pair', function () { return new URLSearchParams([['a']]).toString(); });
Q('map', function () { return new URLSearchParams(new Map([['x', 'y']])).toString(); });
Q('from params', function () { return new URLSearchParams(new URLSearchParams('a=1&b=2')).toString(); });
Q('encode', function () { var p = new URLSearchParams(); p.append('a b', "c&d=e/f?g'h(i)*~!-._"); p.append('\u00fc\ud83d\ude00', '\ud800'); return p.toString(); });
Q('has/delete value', function () { var p = new URLSearchParams('a=1&a=2&b=3'); var r = [p.has('a', '2'), p.has('a', '9'), p.has('c')]; p.delete('a', '1'); r.push(p.toString()); p.delete('a'); r.push(p.toString()); return r; });
Q('set', function () { var p = new URLSearchParams('a=1&b=2&a=3'); p.set('a', '9'); p.set('z', '0'); return p.toString(); });
Q('sort', function () { var p = new URLSearchParams('b=1&a=2&B=3&a=1&\u00e9=0&z=9'); p.sort(); return p.toString(); });
Q('forEach', function () { var r = []; new URLSearchParams('a=1&b=2').forEach(function (v, k, o) { r.push(k + v + (o instanceof URLSearchParams)); }); return r; });
Q('iterators', function () { var p = new URLSearchParams('a=1&b=2'); return [[...p.keys()], [...p.values()], [...p.entries()], [...p]]; });
Q('size', function () { return new URLSearchParams('a=1&a=2').size; });
Q('toStringTag', function () { return [Object.prototype.toString.call(new URLSearchParams()), Object.prototype.toString.call(new URL('http://x'))]; });
Q('missing args', function () { new URLSearchParams().get(); });
Q('url missing', function () { new URL(); });
Q('url no new', function () { URL('http://x'); });
Q('URL.parse', function () { return [URL.parse('http://x/a') && URL.parse('http://x/a').href, URL.parse('nope'), URL.parse('b', 'http://x/a/').href]; });
Q('toJSON', function () { return JSON.stringify({ u: new URL('http://x/a?b') }); });
Q('string coercion', function () { return [String(new URL('http://x/a')), '' + new URL('http://x/a'), new URL(new URL('http://x/a')).href, new URL({ toString: function () { return 'http://y/'; } }).href]; });
Q('base as URL', function () { return new URL('b', new URL('http://x/a/c')).href; });
