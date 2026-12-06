// Audio and video for pages: the members of HTMLMediaElement over the engine's media player, TimeRanges, MediaError, and Media Source Extensions
// (MediaSource, SourceBuffer, SourceBufferList, URL.createObjectURL(mediaSource)). Installed only where the platform can play media (see MediaApis.kt);
// it replaces the "decodes nothing" stub of net-prelude.js. Elements share one prototype here, so each member answers only for <video>/<audio>.
// Encrypted media (EME) is not supported: navigator.requestMediaKeySystemAccess rejects.
(function (g) {
  'use strict';
  const N = g.__media;
  delete g.__media;
  const def = (o, props) => { for (const k of Object.keys(props)) Object.defineProperty(o, k, { value: props[k], writable: true, configurable: true, enumerable: false }); };
  const EP = g.Element && g.Element.prototype, MEDIA = g.HTMLMediaElement;
  if (!EP || !MEDIA || !g.EventTarget) return;
  const isMedia = (o) => { try { return o instanceof MEDIA; } catch (e) { return false; } };
  const DOMEx = g.DOMException;

  // ---------------------------------------------------------------- TimeRanges, MediaError
  const TR_KEY = {};
  class TimeRanges {
    #r;
    constructor(k, flat) { if (k !== TR_KEY) throw new TypeError('Illegal constructor'); this.#r = flat; }
    get length() { return this.#r.length >> 1; }
    start(i) { if (!(i >= 0 && i < this.length)) throw new DOMEx("Failed to execute 'start' on 'TimeRanges': The index provided (" + i + ') is greater than or equal to the maximum bound (' + this.length + ').', 'IndexSizeError'); return this.#r[i * 2]; }
    end(i) { if (!(i >= 0 && i < this.length)) throw new DOMEx("Failed to execute 'end' on 'TimeRanges': The index provided (" + i + ') is greater than or equal to the maximum bound (' + this.length + ').', 'IndexSizeError'); return this.#r[i * 2 + 1]; }
  }
  Object.defineProperty(TimeRanges.prototype, Symbol.toStringTag, { value: 'TimeRanges', configurable: true });
  const ranges = (flat) => new TimeRanges(TR_KEY, flat);

  const ME_KEY = {};
  class MediaError {
    #c; #m;
    constructor(k, code, message) { if (k !== ME_KEY) throw new TypeError('Illegal constructor'); this.#c = code; this.#m = message; }
    get code() { return this.#c; }
    get message() { return this.#m; }
  }
  Object.assign(MediaError, { MEDIA_ERR_ABORTED: 1, MEDIA_ERR_NETWORK: 2, MEDIA_ERR_DECODE: 3, MEDIA_ERR_SRC_NOT_SUPPORTED: 4 });
  for (const k of Object.keys(MediaError)) Object.defineProperty(MediaError.prototype, k, { value: MediaError[k], enumerable: true });
  Object.defineProperty(MediaError.prototype, Symbol.toStringTag, { value: 'MediaError', configurable: true });
  const errors = new WeakMap();   // element -> [code, message, the MediaError object]

  // ---------------------------------------------------------------- the element's members
  const prop = (name, get, set) => {
    const prev = Object.getOwnPropertyDescriptor(EP, name);
    Object.defineProperty(EP, name, {
      get() { return isMedia(this) ? get(this) : prev && prev.get ? prev.get.call(this) : undefined; },
      set(v) { if (isMedia(this) && set) set(this, v); else if (prev && prev.set) prev.set.call(this, v); else Object.defineProperty(this, name, { value: v, writable: true, configurable: true, enumerable: true }); },
      configurable: true, enumerable: false });
  };
  const method = (name, fn) => Object.defineProperty(EP, name, {
    get() { return isMedia(this) ? fn : undefined; },
    set(v) { Object.defineProperty(this, name, { value: v, writable: true, configurable: true, enumerable: true }); },
    configurable: true, enumerable: false });
  const get = (name) => (el) => N.get(el, name);
  for (const k of ['networkState', 'readyState', 'paused', 'seeking', 'ended', 'duration', 'currentSrc']) prop(k, get(k));
  prop('videoWidth', (el) => el.localName === 'video' ? N.get(el, 'videoWidth') : undefined);
  prop('videoHeight', (el) => el.localName === 'video' ? N.get(el, 'videoHeight') : undefined);
  prop('currentTime', get('currentTime'), (el, v) => {
    v = Number(v);
    if (!Number.isFinite(v)) throw new TypeError("Failed to set the 'currentTime' property on 'HTMLMediaElement': The provided double value is non-finite.");
    N.set(el, 'currentTime', v);
  });
  prop('volume', get('volume'), (el, v) => {
    v = Number(v);
    if (!(v >= 0 && v <= 1)) throw new DOMEx("Failed to set the 'volume' property on 'HTMLMediaElement': The volume provided (" + v + ') is outside the range [0, 1].', 'IndexSizeError');
    N.set(el, 'volume', v);
  });
  prop('muted', get('muted'), (el, v) => N.set(el, 'muted', !!v));
  prop('playbackRate', get('playbackRate'), (el, v) => {
    v = Number(v);
    if (!Number.isFinite(v)) throw new TypeError("Failed to set the 'playbackRate' property on 'HTMLMediaElement': The provided double value is non-finite.");
    N.set(el, 'playbackRate', v);
  });
  prop('defaultPlaybackRate', get('defaultPlaybackRate'), (el, v) => N.set(el, 'defaultPlaybackRate', Number(v)));
  prop('error', (el) => {
    const e = N.get(el, 'error');
    if (!e) return null;
    let c = errors.get(el);
    if (!c || c[0] !== e[0] || c[1] !== e[1]) errors.set(el, c = [e[0], e[1], new MediaError(ME_KEY, e[0], e[1])]);
    return c[2];
  });
  prop('buffered', (el) => ranges(N.ranges(el, 'buffered')));
  prop('seekable', (el) => ranges(N.ranges(el, 'seekable')));
  prop('played', (el) => ranges(N.ranges(el, 'played')));
  const flag = (name, attr = name.toLowerCase()) => prop(name, (el) => el.hasAttribute(attr), (el, v) => { if (v) el.setAttribute(attr, ''); else el.removeAttribute(attr); });
  flag('playsInline', 'playsinline'); flag('disablePictureInPicture');
  prop('preservesPitch', () => true, () => {});
  prop('mediaKeys', () => null);
  method('canPlayType', function canPlayType(type) { const r = N.canPlayType(String(type)); N.log('canPlayType(' + String(type) + ') = ' + JSON.stringify(r)); return r; });
  method('load', function load() { N.load(this); });
  method('pause', function pause() { N.pause(this); });
  method('play', function play() {
    const el = this;
    return new Promise((resolve, reject) => N.play(el, resolve, (name, msg) => reject(new DOMEx(msg, name))));
  });
  method('fastSeek', function fastSeek(t) { this.currentTime = t; });
  method('setMediaKeys', function setMediaKeys(k) { return k === null ? Promise.resolve() : Promise.reject(new DOMEx('Encrypted media is not supported.', 'NotSupportedError')); });
  method('getVideoPlaybackQuality', function getVideoPlaybackQuality() {
    const q = N.get(this, 'quality');
    return { creationTime: g.performance ? g.performance.now() : 0, totalVideoFrames: q[0], droppedVideoFrames: q[1], corruptedVideoFrames: 0, totalFrameDelay: 0 };
  });
  // requestVideoFrameCallback: called about every 33 ms while playing (there is no per-frame signal from the player)
  let rvfcId = 0; const rvfc = new Map();
  method('requestVideoFrameCallback', function requestVideoFrameCallback(cb) {
    const el = this, id = ++rvfcId;
    const t = setTimeout(() => { rvfc.delete(id); const now = g.performance ? g.performance.now() : 0; cb(now, { presentationTime: now, expectedDisplayTime: now, width: el.videoWidth, height: el.videoHeight, mediaTime: el.currentTime, presentedFrames: 0, processingDuration: 0 }); }, 33);
    rvfc.set(id, t); return id;
  });
  method('cancelVideoFrameCallback', function cancelVideoFrameCallback(id) { const t = rvfc.get(id); if (t !== undefined) { clearTimeout(t); rvfc.delete(id); } });
  def(g, { TimeRanges, MediaError });

  // ---------------------------------------------------------------- Media Source Extensions
  const sources = new Map();      // id -> MediaSource
  const buffers = new Map();      // id -> SourceBuffer
  const ids = new WeakMap();      // MediaSource / SourceBuffer -> id
  const fire = (target, type) => {
    const ev = new g.Event(type);
    target.dispatchEvent(ev);
  };
  const KEY = {};

  class SourceBufferList extends g.EventTarget {
    #items = [];
    constructor(k) { if (k !== KEY) throw new TypeError('Illegal constructor'); super(); this.onaddsourcebuffer = null; this.onremovesourcebuffer = null; }
    get length() { return this.#items.length; }
    item(i) { return this.#items[i]; }
    _add(sb) { this.#items.push(sb); this[this.#items.length - 1] = sb; fire(this, 'addsourcebuffer'); }
    _remove(sb) {
      const i = this.#items.indexOf(sb); if (i < 0) return;
      this.#items.splice(i, 1);
      for (let k = i; k <= this.#items.length; k++) { if (k < this.#items.length) this[k] = this.#items[k]; else delete this[k]; }
      fire(this, 'removesourcebuffer');
    }
    [Symbol.iterator]() { return this.#items[Symbol.iterator](); }
    _items() { return this.#items; }
  }
  Object.defineProperty(SourceBufferList.prototype, Symbol.toStringTag, { value: 'SourceBufferList', configurable: true });

  const bytesOf = (d) => {
    if (d instanceof ArrayBuffer) return new Uint8Array(d);
    if (ArrayBuffer.isView(d)) return new Uint8Array(d.buffer, d.byteOffset, d.byteLength);
    throw new TypeError("Failed to execute 'appendBuffer' on 'SourceBuffer': The provided value is not of type '(ArrayBuffer or ArrayBufferView)'.");
  };

  class SourceBuffer extends g.EventTarget {
    #ms; #updating = false; #removed = false; #offset = 0; #ws = 0; #we = Infinity; #job = 0; #mode = 'segments'; #type;
    constructor(k, ms, id, type) {
      if (k !== KEY) throw new TypeError('Illegal constructor');
      super(); this.#ms = ms; this.#type = type; ids.set(this, id);
      this.onupdatestart = null; this.onupdate = null; this.onupdateend = null; this.onerror = null; this.onabort = null;
    }
    get updating() { return this.#updating; }
    get buffered() { this.#alive('buffered'); return ranges(N.mseBuffered(ids.get(this))); }
    get mode() { return this.#mode; }
    set mode(v) { this.#alive('mode'); if (this.#updating) throw new DOMEx("Failed to set the 'mode' property on 'SourceBuffer': This SourceBuffer is still processing an 'appendBuffer' or 'remove' operation.", 'InvalidStateError'); this.#mode = String(v); }
    get timestampOffset() { return this.#offset; }
    set timestampOffset(v) {
      this.#alive('timestampOffset');
      if (this.#updating) throw new DOMEx("Failed to set the 'timestampOffset' property on 'SourceBuffer': This SourceBuffer is still processing an 'appendBuffer' or 'remove' operation.", 'InvalidStateError');
      v = Number(v); if (!Number.isFinite(v)) throw new TypeError("Failed to set the 'timestampOffset' property on 'SourceBuffer': The provided double value is non-finite.");
      this.#offset = v; N.mseSetOffset(ids.get(this), v);
    }
    get appendWindowStart() { return this.#ws; }
    set appendWindowStart(v) { this.#alive('appendWindowStart'); v = Number(v); if (!(v >= 0) || v >= this.#we) throw new TypeError("Failed to set the 'appendWindowStart' property on 'SourceBuffer': The value provided is out of range."); this.#ws = v; N.mseSetWindow(ids.get(this), this.#ws, this.#we); }
    get appendWindowEnd() { return this.#we; }
    set appendWindowEnd(v) { this.#alive('appendWindowEnd'); v = Number(v); if (isNaN(v) || v <= this.#ws) throw new TypeError("Failed to set the 'appendWindowEnd' property on 'SourceBuffer': The value provided is out of range."); this.#we = v; N.mseSetWindow(ids.get(this), this.#ws, this.#we); }
    get audioTracks() { return []; }
    get videoTracks() { return []; }
    get textTracks() { return []; }
    #alive(what) { if (this.#removed) throw new DOMEx("Failed to " + (what === 'buffered' ? "read the 'buffered' property from" : "set the '" + what + "' property on") + " 'SourceBuffer': This SourceBuffer has been removed from the parent media source.", 'InvalidStateError'); }
    #start() {
      this.#updating = true;
      Promise.resolve().then(() => { if (this.#updating) fire(this, 'updatestart'); });
    }
    appendBuffer(data) {
      if (this.#removed) throw new DOMEx("Failed to execute 'appendBuffer' on 'SourceBuffer': This SourceBuffer has been removed from the parent media source.", 'InvalidStateError');
      if (this.#updating) throw new DOMEx("Failed to execute 'appendBuffer' on 'SourceBuffer': This SourceBuffer is still processing an 'appendBuffer' or 'remove' operation.", 'InvalidStateError');
      const u8 = bytesOf(data);
      const st = N.mseState(ids.get(this.#ms));
      if (st === 'closed') throw new DOMEx("Failed to execute 'appendBuffer' on 'SourceBuffer': The MediaSource's readyState is not 'open' or 'ended'.", 'InvalidStateError');
      if (st === 'ended') { N.mseSetState(ids.get(this.#ms), 'open'); fire(this.#ms, 'sourceopen'); }
      const r = N.mseAppend(ids.get(this), u8);
      if (typeof r === 'string') throw new DOMEx("Failed to execute 'appendBuffer' on 'SourceBuffer': The SourceBuffer is full, and cannot free space to append additional buffers.", r);
      this.#job = r; this.#start();
    }
    remove(start, end) {
      if (this.#removed) throw new DOMEx("Failed to execute 'remove' on 'SourceBuffer': This SourceBuffer has been removed from the parent media source.", 'InvalidStateError');
      if (this.#updating) throw new DOMEx("Failed to execute 'remove' on 'SourceBuffer': This SourceBuffer is still processing an 'appendBuffer' or 'remove' operation.", 'InvalidStateError');
      start = Number(start); end = Number(end);
      const dur = N.mseGetDuration(ids.get(this.#ms));
      if (isNaN(start) || start < 0 || (!isNaN(dur) && start > dur && dur !== Infinity)) throw new TypeError("Failed to execute 'remove' on 'SourceBuffer': The start provided (" + start + ") is outside the range.");
      if (isNaN(end) || end <= start) throw new TypeError("Failed to execute 'remove' on 'SourceBuffer': The end provided (" + end + ") is less than or equal to the start (" + start + ').');
      if (N.mseState(ids.get(this.#ms)) === 'ended') { N.mseSetState(ids.get(this.#ms), 'open'); fire(this.#ms, 'sourceopen'); }
      this.#job = N.mseRemove(ids.get(this), start, end); this.#start();
    }
    abort() {
      if (this.#removed) throw new DOMEx("Failed to execute 'abort' on 'SourceBuffer': This SourceBuffer has been removed from the parent media source.", 'InvalidStateError');
      if (N.mseState(ids.get(this.#ms)) !== 'open') throw new DOMEx("Failed to execute 'abort' on 'SourceBuffer': The parent media source's readyState is not 'open'.", 'InvalidStateError');
      if (this.#updating) { this.#updating = false; this.#job = 0; fire(this, 'abort'); fire(this, 'updateend'); }
      N.mseAbort(ids.get(this));
      this.#ws = 0; this.#we = Infinity; N.mseSetWindow(ids.get(this), 0, Infinity);
    }
    changeType(type) { if (!N.isTypeSupported(String(type))) throw new DOMEx("Failed to execute 'changeType' on 'SourceBuffer': The type provided ('" + type + "') is not supported.", 'NotSupportedError'); this.#type = String(type); }
    _done(job, err) {
      if (!this.#updating || job !== this.#job) return;
      this.#updating = false;
      if (err) { fire(this, 'error'); fire(this, 'updateend'); this.#ms._error('decode'); return; }
      fire(this, 'update'); fire(this, 'updateend');
    }
    _removed() { this.#removed = true; this.#updating = false; }
  }
  Object.defineProperty(SourceBuffer.prototype, Symbol.toStringTag, { value: 'SourceBuffer', configurable: true });

  class MediaSource extends g.EventTarget {
    #list; #active;
    constructor() {
      super();
      const id = N.mseCreate(); ids.set(this, id); sources.set(id, this);
      this.#list = new SourceBufferList(KEY); this.#active = new SourceBufferList(KEY);
      this.onsourceopen = null; this.onsourceended = null; this.onsourceclose = null;
    }
    get readyState() { return N.mseState(ids.get(this)); }
    get duration() { return N.mseGetDuration(ids.get(this)); }
    set duration(v) {
      v = Number(v);
      if (isNaN(v) || v < 0) throw new TypeError("Failed to set the 'duration' property on 'MediaSource': The value provided (" + v + ') is outside the range.');
      if (this.readyState !== 'open') throw new DOMEx("Failed to set the 'duration' property on 'MediaSource': The MediaSource's readyState is not 'open'.", 'InvalidStateError');
      for (const b of this.#list._items()) if (b.updating) throw new DOMEx("Failed to set the 'duration' property on 'MediaSource': One or more SourceBuffers are updating.", 'InvalidStateError');
      N.mseSetDuration(ids.get(this), v);
    }
    get sourceBuffers() { return this.#list; }
    get activeSourceBuffers() { return this.#active; }
    get handle() { return undefined; }
    addSourceBuffer(type) {
      type = String(type);
      if (type === '') throw new TypeError("Failed to execute 'addSourceBuffer' on 'MediaSource': The type provided is empty.");
      if (!N.isTypeSupported(type)) throw new DOMEx("Failed to execute 'addSourceBuffer' on 'MediaSource': The type provided ('" + type + "') is unsupported.", 'NotSupportedError');
      if (this.readyState !== 'open') throw new DOMEx("Failed to execute 'addSourceBuffer' on 'MediaSource': The MediaSource's readyState is not 'open'.", 'InvalidStateError');
      let sid;
      try { sid = N.mseAddBuffer(ids.get(this), type); } catch (e) { throw new DOMEx("Failed to execute 'addSourceBuffer' on 'MediaSource': This MediaSource has reached the limit of SourceBuffer objects.", 'QuotaExceededError'); }
      const sb = new SourceBuffer(KEY, this, sid, type);
      buffers.set(sid, sb);
      this.#list._add(sb); this.#active._add(sb);
      return sb;
    }
    removeSourceBuffer(sb) {
      const id = ids.get(sb);
      if (!(sb instanceof SourceBuffer) || !this.#list._items().includes(sb)) throw new DOMEx("Failed to execute 'removeSourceBuffer' on 'MediaSource': The SourceBuffer provided is not contained in this MediaSource.", 'NotFoundError');
      if (sb.updating) { try { sb.abort(); } catch (e) {} }
      sb._removed(); N.mseRemoveBuffer(id); buffers.delete(id);
      this.#list._remove(sb); this.#active._remove(sb);
    }
    endOfStream(error) {
      if (this.readyState !== 'open') throw new DOMEx("Failed to execute 'endOfStream' on 'MediaSource': The MediaSource's readyState is not 'open'.", 'InvalidStateError');
      for (const b of this.#list._items()) if (b.updating) throw new DOMEx("Failed to execute 'endOfStream' on 'MediaSource': One or more SourceBuffers are updating.", 'InvalidStateError');
      if (error !== 'network' && error !== 'decode') {
        // the standard's end-of-stream algorithm: the duration becomes the highest end time buffered. Done here only for an unknown duration
        // (a fragmented file without a total duration gave +Infinity, which stayed "live" on the controls and never ended; found on the emulator)
        let hi = 0;
        for (const b of this.#list._items()) { try { const r = b.buffered; if (r.length) hi = Math.max(hi, r.end(r.length - 1)); } catch (e) {} }
        if (hi > 0 && !Number.isFinite(this.duration)) N.mseSetDuration(ids.get(this), hi);
      }
      N.mseSetState(ids.get(this), 'ended');
      Promise.resolve().then(() => fire(this, 'sourceended'));
      if (error === 'network' || error === 'decode') this._error(error);
    }
    setLiveSeekableRange() {}
    clearLiveSeekableRange() {}
    _error(kind) { if (this.readyState === 'open') { N.mseSetState(ids.get(this), 'ended'); Promise.resolve().then(() => fire(this, 'sourceended')); } }
    _open() { fire(this, 'sourceopen'); }
    static isTypeSupported(type) { const r = N.isTypeSupported(String(type)); N.log('MediaSource.isTypeSupported(' + String(type) + ') = ' + r); return r; }
    static get canConstructInDedicatedWorker() { return false; }
  }
  Object.defineProperty(MediaSource.prototype, Symbol.toStringTag, { value: 'MediaSource', configurable: true });

  // events from the engine: the element attached the source (sourceopen), an append or remove finished
  N.mseSink((kind, id, detail) => {
    if (kind === 'sourceopen') { const ms = sources.get(id); if (ms) ms._open(); return; }
    if (kind === 'append' || kind === 'remove') {
      const sb = buffers.get(id); if (!sb) return;
      const bar = String(detail).indexOf('|');
      sb._done(Number(String(detail).slice(0, bar)), String(detail).slice(bar + 1));
    }
  });

  // URL.createObjectURL(mediaSource): a blob: URL the elements know as that MediaSource
  if (g.URL && g.Blob) {
    const create = g.URL.createObjectURL, revoke = g.URL.revokeObjectURL;
    Object.defineProperty(g.URL, 'createObjectURL', { value: function createObjectURL(o) {
      if (o instanceof MediaSource) { const u = create.call(g.URL, new g.Blob([], { type: 'application/x-palladium-mediasource' })); N.mseRegisterUrl(u, ids.get(o)); return u; }
      return create.apply(g.URL, arguments);
    }, writable: true, configurable: true, enumerable: false });
    Object.defineProperty(g.URL, 'revokeObjectURL', { value: function revokeObjectURL(u) { N.mseRevokeUrl(String(u)); return revoke.apply(g.URL, arguments); }, writable: true, configurable: true, enumerable: false });
  }
  def(g, { MediaSource, SourceBuffer, SourceBufferList });

  // ---------------------------------------------------------------- encrypted media: refused cleanly
  if (g.navigator) {
    Object.defineProperty(g.navigator, 'requestMediaKeySystemAccess', { value: function requestMediaKeySystemAccess(keySystem) {
      N.log('requestMediaKeySystemAccess(' + keySystem + ') rejected');
      return Promise.reject(new DOMEx('Unsupported keySystem or supportedConfigurations.', 'NotSupportedError'));
    }, writable: true, configurable: true, enumerable: true });
  }
})(globalThis);
