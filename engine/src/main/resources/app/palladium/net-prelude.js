(function (g) {
  'use strict';
  const N = g.__net;
  delete g.__net;
  const baseURL = () => (g.document ? g.document.URL : N.base());   // a worker has no document: its creator's URL
  const def = (o, props) => { for (const k of Object.keys(props)) Object.defineProperty(o, k, { value: props[k], writable: true, configurable: true, enumerable: false }); };

  // ---------------------------------------------------------------- errors
  class DOMException extends Error {
    constructor(message = '', name = 'Error') { super(message); Object.defineProperty(this, 'name', { value: name, configurable: true, writable: true }); }
  }
  // ---------------------------------------------------------------- text encoding
  class TextEncoder { get encoding() { return 'utf-8'; } encode(s = '') { return N.encode(String(s)); } }
  class TextDecoder {
    constructor(label = 'utf-8') { this.label = String(label).toLowerCase(); }
    get encoding() { return 'utf-8'; }
    decode(b) {
      if (b === undefined) return '';
      if (b instanceof ArrayBuffer) b = new Uint8Array(b);
      else if (ArrayBuffer.isView(b)) b = new Uint8Array(b.buffer, b.byteOffset, b.byteLength);
      return N.decode(b);
    }
  }
  // ---------------------------------------------------------------- Blob
  const BYTES = new WeakMap();
  const concat = (list) => { let n = 0; for (const a of list) n += a.length; const out = new Uint8Array(n); let o = 0; for (const a of list) { out.set(a, o); o += a.length; } return out; };
  const partBytes = (p) => {
    if (p instanceof Blob) return BYTES.get(p);
    if (typeof p === 'string') return N.encode(p);
    if (p instanceof ArrayBuffer) return new Uint8Array(p.slice(0));
    if (ArrayBuffer.isView(p)) return new Uint8Array(p.buffer.slice(p.byteOffset, p.byteOffset + p.byteLength));
    return N.encode(String(p));
  };
  class Blob {
    constructor(parts = [], opts = {}) { BYTES.set(this, concat(Array.from(parts, partBytes))); this.type = opts && opts.type ? String(opts.type).toLowerCase() : ''; }
    get size() { return BYTES.get(this).length; }
    text() { return Promise.resolve(N.decode(BYTES.get(this))); }
    arrayBuffer() { return Promise.resolve(BYTES.get(this).buffer.slice(0)); }
    slice(s = 0, e = this.size, t = '') { const b = new Blob([], { type: t }); BYTES.set(b, BYTES.get(this).slice(s, e)); return b; }
  }
  if (g.URL) def(g.URL, {
    createObjectURL(b) { if (!(b instanceof Blob)) throw new TypeError("Failed to execute 'createObjectURL' on 'URL': Overload resolution failed."); return N.blobUrl(BYTES.get(b), b.type); },
    revokeObjectURL(u) { N.blobRevoke(String(u)); },
  });
  class File extends Blob {
    constructor(parts, name, opts = {}) { super(parts, opts); this.name = String(name); this.lastModified = opts.lastModified === undefined ? Date.now() : opts.lastModified; }
  }
  // ---------------------------------------------------------------- Headers
  class Headers {
    #m = new Map();
    constructor(init) {
      if (init instanceof Headers) init.forEach((v, k) => this.append(k, v));
      else if (Array.isArray(init)) for (const p of init) this.append(p[0], p[1]);
      else if (init && typeof init === 'object') for (const k of Object.keys(init)) this.append(k, init[k]);
    }
    append(k, v) { k = String(k).toLowerCase(); v = String(v).trim(); const c = this.#m.get(k); this.#m.set(k, c === undefined ? v : c + ', ' + v); }
    set(k, v) { this.#m.set(String(k).toLowerCase(), String(v).trim()); }
    get(k) { const v = this.#m.get(String(k).toLowerCase()); return v === undefined ? null : v; }
    has(k) { return this.#m.has(String(k).toLowerCase()); }
    delete(k) { this.#m.delete(String(k).toLowerCase()); }
    forEach(cb, t) { for (const k of [...this.#m.keys()].sort()) cb.call(t, this.#m.get(k), k, this); }
    *entries() { for (const k of [...this.#m.keys()].sort()) yield [k, this.#m.get(k)]; }
    *keys() { for (const [k] of this.entries()) yield k; }
    *values() { for (const [, v] of this.entries()) yield v; }
    [Symbol.iterator]() { return this.entries(); }
    _pairs() { return [...this.#m.entries()]; }
  }
  // ---------------------------------------------------------------- FormData
  class FormData {
    #e = [];
    constructor(form) { if (form !== undefined) for (const [k, v] of N.formEntries(form)) this.#e.push([k, v]); }
    append(k, v, fn) { this.#e.push([String(k), v instanceof Blob ? v : String(v), fn]); }
    set(k, v, fn) { k = String(k); const i = this.#e.findIndex((e) => e[0] === k); if (i < 0) this.append(k, v, fn); else { this.#e[i] = [k, v instanceof Blob ? v : String(v), fn]; this.#e = this.#e.filter((e, j) => j <= i || e[0] !== k); } }
    get(k) { const e = this.#e.find((x) => x[0] === String(k)); return e ? e[1] : null; }
    getAll(k) { return this.#e.filter((x) => x[0] === String(k)).map((x) => x[1]); }
    has(k) { return this.#e.some((x) => x[0] === String(k)); }
    delete(k) { this.#e = this.#e.filter((x) => x[0] !== String(k)); }
    forEach(cb, t) { for (const [k, v] of this.#e) cb.call(t, v, k, this); }
    *entries() { for (const [k, v] of this.#e) yield [k, v]; }
    *keys() { for (const [k] of this.#e) yield k; }
    *values() { for (const [, v] of this.#e) yield v; }
    [Symbol.iterator]() { return this.entries(); }
    _list() { return this.#e; }
  }
  let boundaryN = 0;
  const multipart = (fd) => {
    const b = '----PalladiumFormBoundary' + Date.now().toString(36) + (++boundaryN);
    const parts = [];
    for (const [k, v, fn] of fd._list()) {
      const esc = (s) => String(s).replace(/"/g, '%22').replace(/\r?\n/g, '%0D%0A');
      if (v instanceof Blob) parts.push('--' + b + '\r\nContent-Disposition: form-data; name="' + esc(k) + '"; filename="' + esc(fn || v.name || 'blob') + '"\r\nContent-Type: ' + (v.type || 'application/octet-stream') + '\r\n\r\n', v, '\r\n');
      else parts.push('--' + b + '\r\nContent-Disposition: form-data; name="' + esc(k) + '"\r\n\r\n' + v + '\r\n');
    }
    parts.push('--' + b + '--\r\n');
    return { bytes: concat(parts.map(partBytes)), type: 'multipart/form-data; boundary=' + b };
  };
  // ---------------------------------------------------------------- body helpers
  const extractBody = (body) => {
    if (body === null || body === undefined) return null;
    if (typeof body === 'string') return { bytes: N.encode(body), type: 'text/plain;charset=UTF-8' };
    if (body instanceof URLSearchParams) return { bytes: N.encode(body.toString()), type: 'application/x-www-form-urlencoded;charset=UTF-8' };
    if (body instanceof FormData) return multipart(body);
    if (body instanceof Blob) return { bytes: BYTES.get(body), type: body.type || null };
    if (body instanceof ArrayBuffer) return { bytes: new Uint8Array(body.slice(0)), type: null };
    if (ArrayBuffer.isView(body)) return { bytes: partBytes(body), type: null };
    return { bytes: N.encode(String(body)), type: 'text/plain;charset=UTF-8' };
  };
  const BODY = new WeakMap();
  const consume = (o) => {
    const b = BODY.get(o);
    if (b.used) return Promise.reject(new TypeError('Body has already been consumed.'));
    b.used = true;
    const bytes = b.bytes;
    // a consumed response never needs its bytes again (clone() refuses, nothing else reads them): don't keep a large body alive for as long as the response object is
    if (o instanceof Response) b.bytes = null;
    return Promise.resolve(bytes || new Uint8Array(0));
  };
  const mkStream = g.__bodyStream; delete g.__bodyStream;
  // Response.body / Request.body: a ReadableStream of the bytes (one chunk); reading it uses the body up
  const bodyStream = (o) => {
    const b = BODY.get(o);
    if (b.stream) return b.stream;
    if (!b.bytes) return null;
    const bytes = b.bytes;
    b.stream = mkStream(bytes, () => { b.used = true; if (o instanceof Response) b.bytes = null; });
    return b.stream;
  };
  const bodyMethods = {
    text() { return consume(this).then((b) => N.decode(b)); },
    json() { return consume(this).then((b) => JSON.parse(N.decode(b))); },
    arrayBuffer() { return consume(this).then((b) => b.buffer.slice(b.byteOffset, b.byteOffset + b.byteLength)); },
    blob() { return consume(this).then((b) => new Blob([b], { type: this.headers.get('content-type') || '' })); },
    formData() { return Promise.reject(new TypeError('formData() is not supported')); },
  };
  // ---------------------------------------------------------------- abort
  class AbortSignal extends EventTarget {
    constructor() { super(); this.aborted = false; this.reason = undefined; this.onabort = null; }
    throwIfAborted() { if (this.aborted) throw this.reason; }
    static abort(reason) { const s = new AbortSignal(); s.aborted = true; s.reason = reason === undefined ? new DOMException('signal is aborted without reason', 'AbortError') : reason; return s; }
    static timeout(ms) { const s = new AbortSignal(); setTimeout(() => { if (!s.aborted) { s.aborted = true; s.reason = new DOMException('signal timed out', 'TimeoutError'); s.dispatchEvent(new Event('abort')); } }, ms); return s; }
  }
  class AbortController {
    constructor() { this.signal = new AbortSignal(); }
    abort(reason) {
      const s = this.signal; if (s.aborted) return;
      s.aborted = true; s.reason = reason === undefined ? new DOMException('signal is aborted without reason', 'AbortError') : reason;
      s.dispatchEvent(new Event('abort'));
    }
  }
  // ---------------------------------------------------------------- Request / Response
  class Response {
    constructor(body = null, init = {}) {
      const eb = extractBody(body);
      BODY.set(this, { bytes: eb ? eb.bytes : null, used: false });
      init = init || {};
      this.status = init.status === undefined ? 200 : init.status;
      this.statusText = init.statusText === undefined ? '' : String(init.statusText);
      this.headers = new Headers(init.headers);
      if (eb && eb.type && !this.headers.has('content-type')) this.headers.set('content-type', eb.type);
      this.url = ''; this.redirected = false; this.type = 'default';
    }
    get ok() { return this.status >= 200 && this.status < 300; }
    get bodyUsed() { return BODY.get(this).used; }
    get body() { return bodyStream(this); }
    clone() { const b = BODY.get(this); if (b.used) throw new TypeError('Body has already been consumed.'); const r = new Response(null, { status: this.status, statusText: this.statusText, headers: this.headers }); BODY.get(r).bytes = b.bytes; /* shared: a response's bytes are never changed or handed out (arrayBuffer() and blob() copy) */ r.url = this.url; r.type = this.type; r.redirected = this.redirected; return r; }
    static error() { const r = new Response(null, { status: 0 }); r.type = 'error'; return r; }
    static json(data, init = {}) { const r = new Response(JSON.stringify(data), init); if (!r.headers.has('content-type')) r.headers.set('content-type', 'application/json'); return r; }
  }
  class Request {
    constructor(input, init = {}) {
      init = init || {};
      const src = input instanceof Request ? input : null;
      this.url = new URL(String(src ? src.url : input), baseURL()).href;
      this.method = String(init.method || (src && src.method) || 'GET').toUpperCase();
      this.headers = new Headers(init.headers !== undefined ? init.headers : src && src.headers);
      this.credentials = init.credentials || (src && src.credentials) || 'same-origin';
      this.mode = init.mode || (src && src.mode) || 'cors';
      this.cache = init.cache || 'default'; this.redirect = init.redirect || 'follow';
      this.referrer = init.referrer === undefined ? 'about:client' : init.referrer;
      this.signal = init.signal || (src && src.signal) || new AbortSignal();
      const eb = init.body !== undefined ? extractBody(init.body) : (src ? { bytes: BODY.get(src).bytes, type: null } : null);
      if (eb && (this.method === 'GET' || this.method === 'HEAD')) throw new TypeError('Request with GET/HEAD method cannot have body.');
      BODY.set(this, { bytes: eb ? eb.bytes : null, used: false });
      if (eb && eb.type && !this.headers.has('content-type')) this.headers.set('content-type', eb.type);
    }
    get bodyUsed() { return BODY.get(this).used; }
    get body() { return bodyStream(this); }
    clone() { return new Request(this); }
  }
  for (const C of [Request, Response]) for (const k of Object.keys(bodyMethods)) Object.defineProperty(C.prototype, k, { value: bodyMethods[k], writable: true, configurable: true, enumerable: false });

  const fetchImpl = function fetch(input, init) {
    return new Promise((resolve, reject) => {
      let req;
      try { req = new Request(input, init); } catch (e) { reject(e); return; }
      if (req.signal && req.signal.aborted) { reject(req.signal.reason); return; }
      const done = (err, r) => {
        if (err !== null) { reject(new TypeError(err)); return; }
        if (req.signal && req.signal.aborted) { reject(req.signal.reason); return; }
        const res = r.opaque ? new Response(null, { status: 0 }) : new Response(null, { status: r.status, statusText: r.statusText, headers: r.headers });
        if (!r.opaque) BODY.get(res).bytes = r.body;   // the bytes are new (made by the native fetch for this response only): no copy
        res.url = r.url; res.redirected = !r.opaque && r.url !== req.url; res.type = r.opaque ? 'opaque' : r.cors ? 'cors' : 'basic';
        resolve(res);
      };
      try { N.fetchAsync(req.method, req.url, req.headers._pairs(), BODY.get(req).bytes, req.credentials, done, req.mode); }
      catch (e) { reject(new TypeError(e && e.message ? e.message : 'Failed to fetch')); }
    });
  };
  // ---------------------------------------------------------------- XMLHttpRequest
  class ProgressEvent extends Event { constructor(type, init = {}) { super(type, init); this.loaded = init.loaded || 0; this.total = init.total || 0; this.lengthComputable = !!init.lengthComputable; } }
  class XMLHttpRequest extends EventTarget {
    constructor() {
      super();
      this.readyState = 0; this.status = 0; this.statusText = ''; this.responseType = ''; this.response = null; this.responseText = ''; this.responseURL = '';
      this.timeout = 0; this.withCredentials = false; this.upload = new EventTarget();
      this.onreadystatechange = null; this.onload = null; this.onerror = null; this.onloadend = null; this.onabort = null; this.ontimeout = null; this.onprogress = null; this.onloadstart = null;
      this._h = new Headers(); this._rh = new Headers(); this._aborted = false;
    }
    open(method, url, async = true) {
      this._method = String(method).toUpperCase(); this._url = new URL(String(url), baseURL()).href; this._async = async !== false;
      this._h = new Headers(); this._aborted = false; this._setState(1);
    }
    setRequestHeader(k, v) { if (this.readyState !== 1) throw new DOMException('The object\'s state must be OPENED.', 'InvalidStateError'); this._h.append(k, v); }
    overrideMimeType() {}
    _setState(n) { this.readyState = n; this.dispatchEvent(new Event('readystatechange')); }
    _fire(type) { this.dispatchEvent(new ProgressEvent(type, { loaded: this.loaded || 0, total: this.loaded || 0 })); }
    send(body = null) {
      if (this.readyState !== 1) throw new DOMException('The object\'s state must be OPENED.', 'InvalidStateError');
      const fail = () => { this._setState(4); this._fire('error'); this._fire('loadend'); };
      // a blob: URL names its data when send() is called (revoking it right after is fine), not when the deferred run gets its turn
      const pre = this._async && /^blob:/i.test(this._url) ? N.blobRead(this._url) : null;
      const run = () => {
        if (this._aborted) return;
        let eb;
        try {
          eb = this._method === 'GET' || this._method === 'HEAD' ? null : extractBody(body);
          if (eb && eb.type && !this._h.has('content-type')) this._h.set('content-type', eb.type);
          this._fire('loadstart');
        } catch (e) { fail(); return; }
        const args = [this._method, this._url, this._h._pairs(), eb ? eb.bytes : null, this.withCredentials ? 'include' : 'same-origin'];
        if (pre) { received(pre); return; }
        if (!this._async) { let r; try { r = N.fetch(...args); } catch (e) { fail(); return; } received(r); return; }
        try { N.fetchAsync(...args, (err, r) => { if (this._aborted) return; if (err !== null) fail(); else received(r); }); } catch (e) { fail(); }
      };
      const received = (r) => {
        this.status = r.status; this.statusText = r.statusText; this.responseURL = r.url; this._rh = new Headers(r.headers);
        this._setState(2); this._setState(3);
        const bytes = r.body; this.loaded = bytes.length;
        const ct = this._rh.get('content-type') || '';
        switch (this.responseType) {
          case 'arraybuffer': this.response = bytes.buffer.slice(0); break;
          case 'blob': this.response = new Blob([bytes], { type: ct }); break;
          case 'json': { let t = N.decode(bytes); try { this.response = JSON.parse(t); } catch (e) { this.response = null; } break; }
          default: this.response = this.responseText = N.decode(bytes);
        }
        this._setState(4); this._fire('progress'); this._fire('load'); this._fire('loadend');
      };
      if (this._async) setTimeout(run, 0); else run();
    }
    abort() { this._aborted = true; if (this.readyState > 1 && this.readyState < 4) { this.readyState = 4; this.dispatchEvent(new Event('readystatechange')); this._fire('abort'); this._fire('loadend'); } this.readyState = 0; }
    getResponseHeader(k) { return this._rh.get(k); }
    getAllResponseHeaders() { let s = ''; this._rh.forEach((v, k) => { s += k + ': ' + v + '\r\n'; }); return s; }
  }
  Object.assign(XMLHttpRequest, { UNSENT: 0, OPENED: 1, HEADERS_RECEIVED: 2, LOADING: 3, DONE: 4 });

  // img.decode(): resolves once the image is decoded, rejects with EncodingError if it is broken (sites wait on it before showing an image)
  if (g.Element) def(g.Element.prototype, {
    decode() {
      const img = this;
      return new Promise((resolve, reject) => {
        const done = () => (img.complete && img.naturalWidth > 0) ? resolve() : reject(new DOMException('The source image cannot be decoded.', 'EncodingError'));
        if (!(img instanceof g.HTMLImageElement) || img.complete) { done(); return; }
        const on = () => { img.removeEventListener('load', on); img.removeEventListener('error', on); done(); };
        img.addEventListener('load', on); img.addEventListener('error', on);
      });
    },
  });

  // ---------------------------------------------------------------- <video>, <audio>, new Audio(): the surface, without playback
  // Like a browser that can decode nothing: canPlayType() says "", play() rejects with NotSupportedError, the element never leaves
  // readyState 0 and `error` is MEDIA_ERR_SRC_NOT_SUPPORTED once it has a source. No events fire. Detection code (autoplay checks
  // in ad libraries, players choosing a fallback) gets the answers such a browser gives. The elements share one prototype here, so
  // each member answers only for video/audio and reads as undefined on other elements.
  if (g.Element && g.HTMLMediaElement) {
    const EP = g.Element.prototype, MEDIA = g.HTMLMediaElement;
    const isMedia = (o) => o instanceof MEDIA;
    const states = new WeakMap();
    const st = (el) => { let s = states.get(el); if (!s) states.set(el, s = { time: 0, volume: 1, muted: el.hasAttribute('muted'), rate: 1, defRate: 1, srcObject: null }); return s; };
    const hasSource = (el) => { if (el.getAttribute('src')) return true; for (const c of el.children) if (c.localName === 'source' && c.getAttribute('src')) return true; return false; };
    // a member the DOM bindings already give other elements (`currentSrc` of an img) stays theirs there
    const prop = (name, get, set) => { const prev = Object.getOwnPropertyDescriptor(EP, name); return Object.defineProperty(EP, name, {
      get() { return isMedia(this) ? get(this, st(this)) : prev && prev.get ? prev.get.call(this) : undefined; },
      set(v) { if (isMedia(this) && set) set(this, st(this), v); else if (prev && prev.set) prev.set.call(this, v); else Object.defineProperty(this, name, { value: v, writable: true, configurable: true, enumerable: true }); },
      configurable: true, enumerable: false }); };
    const method = (name, fn) => Object.defineProperty(EP, name, {
      get() { return isMedia(this) ? fn : undefined; },
      set(v) { Object.defineProperty(this, name, { value: v, writable: true, configurable: true, enumerable: true }); },
      configurable: true, enumerable: false });
    class MediaError { constructor(code, message) { this.code = code; this.message = message; } }
    Object.assign(MediaError, { MEDIA_ERR_ABORTED: 1, MEDIA_ERR_NETWORK: 2, MEDIA_ERR_DECODE: 3, MEDIA_ERR_SRC_NOT_SUPPORTED: 4 });
    const noRanges = () => ({ length: 0, start() { throw new DOMException('The index provided is greater than or equal to the maximum bound.', 'IndexSizeError'); }, end() { throw new DOMException('The index provided is greater than or equal to the maximum bound.', 'IndexSizeError'); } });
    const flag = (name, attr = name.toLowerCase()) => prop(name, (el) => el.hasAttribute(attr), (el, s, v) => { if (v) el.setAttribute(attr, ''); else el.removeAttribute(attr); });
    const str = (name, attr = name.toLowerCase()) => prop(name, (el) => el.getAttribute(attr) || '', (el, s, v) => el.setAttribute(attr, String(v)));
    flag('autoplay'); flag('loop'); flag('controls'); flag('defaultMuted', 'muted'); flag('disableRemotePlayback');
    str('preload');
    prop('poster', (el) => el.localName === 'video' ? (el.getAttribute('poster') || '') : undefined, (el, s, v) => el.setAttribute('poster', String(v)));
    prop('paused', () => true); prop('ended', () => false); prop('seeking', () => false);
    prop('readyState', () => 0); prop('networkState', (el) => hasSource(el) ? 3 : 0);
    prop('duration', () => NaN); prop('currentSrc', () => '');
    prop('videoWidth', (el) => el.localName === 'video' ? 0 : undefined); prop('videoHeight', (el) => el.localName === 'video' ? 0 : undefined);
    prop('error', (el) => hasSource(el) ? new MediaError(4, 'MEDIA_ELEMENT_ERROR: Format error') : null);
    prop('currentTime', (el, s) => s.time, (el, s, v) => { v = Number(v); if (!Number.isFinite(v)) throw new TypeError("Failed to set the 'currentTime' property on 'HTMLMediaElement': The provided double value is non-finite."); s.time = v; });
    prop('volume', (el, s) => s.volume, (el, s, v) => { v = Number(v); if (!(v >= 0 && v <= 1)) throw new DOMException("Failed to set the 'volume' property on 'HTMLMediaElement': The volume provided (" + v + ') is outside the range [0, 1].', 'IndexSizeError'); s.volume = v; });
    prop('muted', (el, s) => s.muted, (el, s, v) => { s.muted = !!v; });
    prop('playbackRate', (el, s) => s.rate, (el, s, v) => { s.rate = Number(v); });
    prop('defaultPlaybackRate', (el, s) => s.defRate, (el, s, v) => { s.defRate = Number(v); });
    prop('preservesPitch', () => true, () => {});
    prop('srcObject', (el, s) => s.srcObject, (el, s, v) => { s.srcObject = v; });
    prop('mediaKeys', () => null);
    prop('buffered', noRanges); prop('seekable', noRanges); prop('played', noRanges);
    prop('textTracks', () => ({ length: 0, addEventListener() {}, removeEventListener() {}, [Symbol.iterator]: function* () {} }));
    method('canPlayType', function canPlayType() { return ''; });
    method('play', function play() { return Promise.reject(new DOMException(hasSource(this) ? 'Failed to load because no supported source was found.' : 'The element has no supported sources.', 'NotSupportedError')); });
    method('pause', function pause() {});
    method('load', function load() { const s = st(this); s.time = 0; });
    method('fastSeek', function fastSeek(t) { st(this).time = Number(t); });
    method('addTextTrack', function addTextTrack() { return { mode: 'disabled', cues: null, addCue() {}, removeCue() {} }; });
    Object.assign(MEDIA, { NETWORK_EMPTY: 0, NETWORK_IDLE: 1, NETWORK_LOADING: 2, NETWORK_NO_SOURCE: 3, HAVE_NOTHING: 0, HAVE_METADATA: 1, HAVE_CURRENT_DATA: 2, HAVE_FUTURE_DATA: 3, HAVE_ENOUGH_DATA: 4 });
    function Audio(src) { const a = g.document.createElement('audio'); a.setAttribute('preload', 'auto'); if (src !== undefined) a.setAttribute('src', String(src)); return a; }
    Audio.prototype = g.HTMLAudioElement ? g.HTMLAudioElement.prototype : EP;
    def(g, { MediaError, Audio });
  }

  // navigator.mediaCapabilities for a browser that decodes nothing (media-prelude.js replaces it where the platform has decoders): nothing is supported
  if (g.navigator && !('mediaCapabilities' in g.navigator)) {
    const none = (config) => Promise.resolve({ supported: false, smooth: false, powerEfficient: false, keySystemAccess: null, configuration: config });
    const caps = { decodingInfo: none, encodingInfo: none };
    Object.defineProperty(g.navigator, 'mediaCapabilities', { get: function mediaCapabilities() { return caps; }, configurable: true, enumerable: true });
  }

  // PerformanceObserver.supportedEntryTypes: Chrome's list (the observer itself only accepts calls). Google's results page reads
  // `PerformanceObserver.supportedEntryTypes.includes("event")` and threw "Cannot read properties of undefined (reading 'includes')" without it.
  if (g.PerformanceObserver && !('supportedEntryTypes' in g.PerformanceObserver)) {
    const types = Object.freeze(['back-forward-cache-restoration', 'element', 'event', 'first-input', 'largest-contentful-paint', 'layout-shift', 'long-animation-frame', 'longtask', 'mark', 'measure', 'navigation', 'paint', 'resource', 'soft-navigation', 'taskattribution', 'visibility-state']);
    Object.defineProperty(g.PerformanceObserver, 'supportedEntryTypes', { get: function supportedEntryTypes() { return types; }, configurable: true, enumerable: true });
  }

  // ---------------------------------------------------------------- crypto.subtle.digest (SHA-1/256/384/512; no keys or ciphers)
  // NYT's Apollo persisted queries hash the query with it; without it every GraphQL request failed before it was sent.
  if (g.crypto && !g.crypto.subtle) {
    const toBytes = (d) => {
      if (d instanceof ArrayBuffer) return new Uint8Array(d);
      if (ArrayBuffer.isView(d)) return new Uint8Array(d.buffer, d.byteOffset, d.byteLength);
      throw new TypeError("Failed to execute 'digest' on 'SubtleCrypto': parameter 2 is not of type '(ArrayBuffer or ArrayBufferView)'.");
    };
    const subtle = {
      digest(alg, data) {
        try {
          const name = String(alg && typeof alg === 'object' ? alg.name : alg).toUpperCase();
          if (name !== 'SHA-1' && name !== 'SHA-256' && name !== 'SHA-384' && name !== 'SHA-512') throw new DOMException('Unrecognized algorithm name', 'NotSupportedError');
          const out = N.digest(name, toBytes(data));
          return Promise.resolve(out.buffer.slice(out.byteOffset, out.byteOffset + out.byteLength));
        } catch (e) { return Promise.reject(e); }
      },
    };
    Object.defineProperty(g.crypto, 'subtle', { value: subtle, configurable: true, enumerable: true });
  }

  // ---------------------------------------------------------------- MessageChannel / MessagePort / MessageEvent
  // Same-realm only (no workers or frames): a message posted on one port is delivered to the other as a macrotask, in order.
  // Schedulers (React's, Google's reCAPTCHA) use it as a "run soon" primitive.
  if (!g.MessageEvent) {
    class MessageEvent extends Event {
      constructor(type, init = {}) { super(type, init); def(this, { data: init.data === undefined ? null : init.data, origin: init.origin || '', lastEventId: init.lastEventId || '', source: init.source || null, ports: init.ports || [] }); }
    }
    def(g, { MessageEvent });
  }
  class MessagePort extends EventTarget {
    #other = null; #queue = []; #started = false; #closed = false; #onmessage = null; #fwd = null;
    constructor(key) { super(); if (key !== PORT_KEY) throw new TypeError('Illegal constructor'); }
    get onmessage() { return this.#onmessage; }
    set onmessage(f) { this.#onmessage = typeof f === 'function' ? f : null; if (this.#onmessage) this.start(); }
    postMessage(data) {
      const o = this.#other; if (!o || this.#closed) return;
      let v = data; try { if (typeof g.structuredClone === 'function') v = g.structuredClone(data); } catch (e) { throw e; }
      o._deliver(v);
    }
    _deliver(v) { if (this.#fwd) { this.#fwd(v); return; } this.#queue.push(v); if (this.#started) this.#flush(); }
    // a port sent to another window (a frame): this one forwards what reaches it, and relays what the new port sends to its own peer
    _forward(f) { this.#fwd = f; }
    _peerDeliver(v) { const o = this.#other; if (o) o._deliver(v); }
    _link(p) { this.#other = p; }
    // dispatchEvent also runs the onmessage handler
    #flush() { setTimeout(() => { const q = this.#queue; this.#queue = []; for (const v of q) { if (this.#closed) break; const ev = new g.MessageEvent('message', { data: v }); this.dispatchEvent(ev); } }, 0); }
    start() { if (this.#started) return; this.#started = true; if (this.#queue.length) this.#flush(); }
    close() { this.#closed = true; this.#queue = []; }
  }
  const PORT_KEY = {};
  class MessageChannel {
    constructor() {
      const a = new MessagePort(PORT_KEY), b = new MessagePort(PORT_KEY);
      a._link(b); b._link(a);
      def(this, { port1: a, port2: b });
    }
  }

  def(g, { MessagePort, MessageChannel });
  def(g, { DOMException, TextEncoder, TextDecoder, Blob, File, Headers, FormData, AbortSignal, AbortController, Request, Response, ProgressEvent, XMLHttpRequest, fetch: fetchImpl });
})(globalThis);
