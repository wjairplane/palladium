// Streams Standard: ReadableStream (default and bytes), its readers and controllers, WritableStream, TransformStream, the two queuing
// strategies, TextEncoderStream and TextDecoderStream. A compact implementation of the standard's algorithms with the public shape Chrome has
// (constructor lengths, enumerable prototype members, Symbol.toStringTag, "Illegal invocation" on a wrong receiver, "[native code]" source).
// Not implemented: BYOB requests in full (a BYOB reader copies from the queue), transfer through postMessage, CompressionStream.
(function (g) {
  'use strict';
  const def = (o, k, v) => Object.defineProperty(o, k, { value: v, writable: true, configurable: true, enumerable: false });
  const SECRET = {};
  const illegal = () => new TypeError('Illegal invocation');
  const ctorGuard = (k, name) => { if (k !== SECRET) throw new TypeError('Illegal constructor'); };
  const isObj = (v) => (typeof v === 'object' && v !== null) || typeof v === 'function';
  const deferred = () => { const d = {}; d.promise = new Promise((res, rej) => { d.resolve = res; d.reject = rej; }); return d; };
  const handled = (p) => { p.then(undefined, () => {}); return p; };
  const rejected = (e) => handled(Promise.reject(e));
  const callMethod = (obj, name, args) => { const f = obj[name]; if (f === undefined || f === null) return undefined; if (typeof f !== 'function') throw new TypeError(`${name} is not a function`); return f.apply(obj, args); };
  const hwmOf = (strategy, dflt) => {
    if (strategy === undefined || strategy === null) return dflt;
    let h = strategy.highWaterMark; if (h === undefined) return dflt;
    h = Number(h); if (Number.isNaN(h) || h < 0) throw new RangeError('Failed to construct stream: Invalid highWaterMark.'); return h;
  };
  const sizeFnOf = (strategy) => { const f = strategy === undefined || strategy === null ? undefined : strategy.size; if (f !== undefined && typeof f !== 'function') throw new TypeError("Failed to construct stream: size must be a function"); return f; };
  const AsyncIteratorPrototype = Object.getPrototypeOf(Object.getPrototypeOf(async function* () {}.prototype));
  const idl = (C, extra) => {
    for (const k of Reflect.ownKeys(C.prototype)) { if (k === 'constructor') continue; const d = Object.getOwnPropertyDescriptor(C.prototype, k); d.enumerable = true; Object.defineProperty(C.prototype, k, d); }
    for (const k of Object.getOwnPropertyNames(C)) { if (k === 'length' || k === 'name' || k === 'prototype') continue; const d = Object.getOwnPropertyDescriptor(C, k); d.enumerable = true; Object.defineProperty(C, k, d); }
    Object.defineProperty(C.prototype, Symbol.toStringTag, { value: C.name, configurable: true });
    def(g, C.name, C);
  };

  // ------------------------------------------------------------------ queuing strategies
  class CountQueuingStrategy {
    constructor(init) { if (arguments.length === 0 || !isObj(init)) throw new TypeError("Failed to construct 'CountQueuingStrategy': The provided value is not of type 'QueuingStrategyInit'."); S_HWM.set(this, Number(init.highWaterMark)); }
    get highWaterMark() { if (!S_HWM.has(this)) throw illegal(); return S_HWM.get(this); }
    get size() { return COUNT_SIZE; }
  }
  class ByteLengthQueuingStrategy {
    constructor(init) { if (arguments.length === 0 || !isObj(init)) throw new TypeError("Failed to construct 'ByteLengthQueuingStrategy': The provided value is not of type 'QueuingStrategyInit'."); S_HWM.set(this, Number(init.highWaterMark)); }
    get highWaterMark() { if (!S_HWM.has(this)) throw illegal(); return S_HWM.get(this); }
    get size() { return BYTE_SIZE; }
  }
  const S_HWM = new WeakMap();
  const COUNT_SIZE = { size() { return 1; } }.size, BYTE_SIZE = { size(chunk) { return chunk.byteLength; } }.size;

  // ------------------------------------------------------------------ ReadableStream
  const RS = new WeakMap(), RCTL = new WeakMap(), RREADER = new WeakMap();
  const rsOf = (o) => { const s = RS.get(o); if (!s) throw illegal(); return s; };

  const rShouldPull = (st) => {
    if (st.state !== 'readable' || st.closeReq || !st.started) return false;
    if (st.reader && st.reader.reqs.length > 0) return true;
    return rDesired(st) > 0;
  };
  const rDesired = (st) => st.state === 'errored' ? null : st.state === 'closed' ? 0 : st.hwm - st.qsize;
  const rPull = (st) => {
    if (!rShouldPull(st)) return;
    if (st.pulling) { st.pullAgain = true; return; }
    st.pulling = true;
    let p;
    try { p = Promise.resolve(callMethod(st.src, 'pull', [st.ctl])); } catch (e) { st.pulling = false; rError(st, e); return; }
    p.then(() => { st.pulling = false; if (st.pullAgain) { st.pullAgain = false; rPull(st); } }, (e) => rError(st, e));
  };
  const rClose = (st) => {
    if (st.state !== 'readable') return;
    st.state = 'closed';
    const r = st.reader;
    if (r) { r.closed.resolve(undefined); for (const q of r.reqs) q.resolve({ value: undefined, done: true }); r.reqs.length = 0; }
  };
  const rError = (st, e) => {
    if (st.state !== 'readable') return;
    st.state = 'errored'; st.err = e; st.queue.length = 0; st.qsize = 0;
    const r = st.reader;
    if (r) { r.closed.reject(e); for (const q of r.reqs) q.reject(e); r.reqs.length = 0; }
  };
  const rEnqueue = (st, chunk) => {
    if (st.closeReq || st.state !== 'readable') throw new TypeError("Failed to execute 'enqueue' on 'ReadableStreamDefaultController': Cannot enqueue a chunk into a closed readable stream");
    if (st.reader && st.reader.reqs.length > 0) st.reader.reqs.shift().resolve({ value: chunk, done: false });
    else {
      let size = 1;
      if (st.bytes) size = chunk.byteLength;
      else if (st.sizeFn) { try { size = Number(st.sizeFn.call(undefined, chunk)); if (!(size >= 0) || size === Infinity) throw new RangeError('The return value of a queuing strategy\'s size function must be a finite, non-NaN, non-negative number'); } catch (e) { rError(st, e); throw e; } }
      st.queue.push({ chunk, size }); st.qsize += size;
    }
    rPull(st);
  };
  const rRead = (st, req) => {
    if (st.state === 'closed') req.resolve({ value: undefined, done: true });
    else if (st.state === 'errored') req.reject(st.err);
    else if (st.queue.length > 0) {
      const { chunk, size } = st.queue.shift(); st.qsize -= size;
      if (st.closeReq && st.queue.length === 0) rClose(st); else rPull(st);
      req.resolve({ value: chunk, done: false });
    } else { st.reader.reqs.push(req); rPull(st); }
  };
  const rCancel = (st, reason) => {
    if (st.state === 'closed') return Promise.resolve(undefined);
    if (st.state === 'errored') return rejected(st.err);
    rClose(st); st.queue.length = 0; st.qsize = 0;
    try { return Promise.resolve(callMethod(st.src, 'cancel', [reason])).then(() => undefined); } catch (e) { return rejected(e); }
  };

  class ReadableStreamDefaultController {
    constructor(k, st) { ctorGuard(k); RCTL.set(this, st); }
    get desiredSize() { return rDesired(ctlOf(this)); }
    close() { const st = ctlOf(this); if (st.closeReq || st.state !== 'readable') throw new TypeError("Failed to execute 'close' on 'ReadableStreamDefaultController': Cannot close a readable stream that has already been requested to be closed"); st.closeReq = true; if (st.queue.length === 0) rClose(st); }
    enqueue(chunk) { rEnqueue(ctlOf(this), chunk); }
    error(e) { rError(ctlOf(this), e); }
  }
  const ctlOf = (c) => { const s = RCTL.get(c); if (!s) throw illegal(); return s; };
  class ReadableByteStreamController {
    constructor(k, st) { ctorGuard(k); RCTL.set(this, st); }
    get byobRequest() { ctlOf(this); return null; }
    get desiredSize() { return rDesired(ctlOf(this)); }
    close() { const st = ctlOf(this); if (st.closeReq || st.state !== 'readable') throw new TypeError("Failed to execute 'close' on 'ReadableByteStreamController': Cannot close a readable stream that has already been requested to be closed"); st.closeReq = true; if (st.queue.length === 0) rClose(st); }
    enqueue(chunk) { if (!ArrayBuffer.isView(chunk)) throw new TypeError("Failed to execute 'enqueue' on 'ReadableByteStreamController': parameter 1 is not of type 'ArrayBufferView'."); if (chunk.byteLength === 0) throw new TypeError("Failed to execute 'enqueue' on 'ReadableByteStreamController': chunk is empty"); rEnqueue(ctlOf(this), chunk); }
    error(e) { rError(ctlOf(this), e); }
  }

  const newReader = (reader, stream, kind) => {
    const st = rsOf(stream);
    if (st.reader) throw new TypeError(`Failed to construct '${kind}': ReadableStreamDefaultReader constructor can only accept readable streams that are not yet locked to a reader`);
    const closed = deferred(); handled(closed.promise);
    const r = { stream, st, reqs: [], closed };
    st.reader = r; RREADER.set(reader, r);
    if (st.state === 'closed') closed.resolve(undefined); else if (st.state === 'errored') closed.reject(st.err);
  };
  const readerOf = (o) => { const r = RREADER.get(o); if (!r) throw illegal(); return r; };
  const readerRelease = (r, o) => {
    if (!r.stream) return;
    const st = r.st;
    const e = new TypeError('Releasing reader');
    for (const q of r.reqs) q.reject(e); r.reqs.length = 0;
    if (st.state === 'readable') r.closed.reject(e); else { const d = deferred(); d.reject(e); handled(d.promise); r.closed = d; }
    st.reader = null; r.stream = null;
  };
  class ReadableStreamDefaultReader {
    constructor(stream) { if (!RS.has(stream)) throw new TypeError("Failed to construct 'ReadableStreamDefaultReader': parameter 1 is not of type 'ReadableStream'."); newReader(this, stream, 'ReadableStreamDefaultReader'); }
    get closed() { try { return readerOf(this).closed.promise; } catch (e) { return rejected(e); } }
    cancel(reason) { let r; try { r = readerOf(this); } catch (e) { return rejected(e); } if (!r.stream) return rejected(new TypeError('This readable stream reader has been released and cannot be used to cancel its previous owner stream')); return rCancel(r.st, reason); }
    read() {
      let r; try { r = readerOf(this); } catch (e) { return rejected(e); }
      if (!r.stream) return rejected(new TypeError('This readable stream reader has been released and cannot be used to read from its previous owner stream'));
      const d = deferred(); rRead(r.st, d); return d.promise;
    }
    releaseLock() { readerRelease(readerOf(this), this); }
  }
  class ReadableStreamBYOBReader {
    constructor(stream) { if (!RS.has(stream)) throw new TypeError("Failed to construct 'ReadableStreamBYOBReader': parameter 1 is not of type 'ReadableStream'."); if (!RS.get(stream).bytes) throw new TypeError("Failed to construct 'ReadableStreamBYOBReader': Cannot construct a ReadableStreamBYOBReader for a stream not constructed with 'type' set to 'bytes'"); newReader(this, stream, 'ReadableStreamBYOBReader'); }
    get closed() { try { return readerOf(this).closed.promise; } catch (e) { return rejected(e); } }
    cancel(reason) { let r; try { r = readerOf(this); } catch (e) { return rejected(e); } if (!r.stream) return rejected(new TypeError('This readable stream reader has been released and cannot be used to cancel its previous owner stream')); return rCancel(r.st, reason); }
    read(view) {
      let r; try { r = readerOf(this); } catch (e) { return rejected(e); }
      if (!ArrayBuffer.isView(view)) return rejected(new TypeError("Failed to execute 'read' on 'ReadableStreamBYOBReader': parameter 1 is not of type 'ArrayBufferView'."));
      if (view.byteLength === 0) return rejected(new TypeError("Failed to execute 'read' on 'ReadableStreamBYOBReader': The view has a length of 0"));
      if (!r.stream) return rejected(new TypeError('This readable stream reader has been released and cannot be used to read from its previous owner stream'));
      const d = deferred();
      rRead(r.st, { resolve(res) {
        if (res.done) return d.resolve({ value: new view.constructor(view.buffer, view.byteOffset, 0), done: true });
        const src = res.value, n = Math.min(src.byteLength, view.byteLength);
        new Uint8Array(view.buffer, view.byteOffset, n).set(new Uint8Array(src.buffer, src.byteOffset, n));
        if (n < src.byteLength) { r.st.queue.unshift({ chunk: new Uint8Array(src.buffer, src.byteOffset + n, src.byteLength - n), size: src.byteLength - n }); r.st.qsize += src.byteLength - n; }
        d.resolve({ value: new view.constructor(view.buffer, view.byteOffset, n / (view.BYTES_PER_ELEMENT || 1)), done: false });
      }, reject: d.reject });
      return d.promise;
    }
    releaseLock() { readerRelease(readerOf(this), this); }
  }

  class ReadableStream {
    constructor(underlyingSource = undefined, strategy = undefined) {
      const src = underlyingSource === undefined || underlyingSource === null ? {} : underlyingSource;
      if (!isObj(src)) throw new TypeError("Failed to construct 'ReadableStream': The provided value is not of type 'UnderlyingSource'.");
      const type = src.type;
      const st = { state: 'readable', queue: [], qsize: 0, err: undefined, reader: null, started: false, closeReq: false, pulling: false, pullAgain: false, src, bytes: false, hwm: 1, sizeFn: undefined, ctl: null };
      if (type !== undefined && String(type) === 'bytes') { st.bytes = true; st.hwm = hwmOf(strategy, 0); }
      else if (type !== undefined) throw new RangeError("Failed to construct 'ReadableStream': Invalid type is specified");
      else { st.hwm = hwmOf(strategy, 1); st.sizeFn = sizeFnOf(strategy); }
      RS.set(this, st);
      st.ctl = st.bytes ? new ReadableByteStreamController(SECRET, st) : new ReadableStreamDefaultController(SECRET, st);
      let r;
      try { r = callMethod(src, 'start', [st.ctl]); } catch (e) { RS.delete(this); throw e; }
      Promise.resolve(r).then(() => { st.started = true; rPull(st); }, (e) => rError(st, e));
    }
    get locked() { return rsOf(this).reader !== null; }
    cancel(reason) { let st; try { st = rsOf(this); } catch (e) { return rejected(e); } if (st.reader) return rejected(new TypeError("Failed to execute 'cancel' on 'ReadableStream': Cannot cancel a stream that already has a reader")); return rCancel(st, reason); }
    getReader(options = undefined) {
      const st = rsOf(this);
      const mode = options === undefined || options === null ? undefined : options.mode;
      if (mode === undefined) return new ReadableStreamDefaultReader(this);
      if (String(mode) !== 'byob') throw new TypeError("Failed to execute 'getReader' on 'ReadableStream': The provided value '" + mode + "' is not a valid enum value of type ReadableStreamReaderMode.");
      return new ReadableStreamBYOBReader(this);
    }
    pipeThrough(transform, options = {}) {
      rsOf(this);
      if (!isObj(transform) || !('readable' in transform) || !('writable' in transform)) throw new TypeError("Failed to execute 'pipeThrough' on 'ReadableStream': parameter 1 is not of type 'ReadableWritablePair'.");
      const { readable, writable } = transform;
      if (!RS.has(readable)) throw new TypeError("Failed to execute 'pipeThrough' on 'ReadableStream': Failed to read the 'readable' property from 'ReadableWritablePair': Failed to convert value to 'ReadableStream'.");
      if (!WS.has(writable)) throw new TypeError("Failed to execute 'pipeThrough' on 'ReadableStream': Failed to read the 'writable' property from 'ReadableWritablePair': Failed to convert value to 'WritableStream'.");
      if (this.locked) throw new TypeError("Failed to execute 'pipeThrough' on 'ReadableStream': Invalid state: ReadableStream is locked");
      if (writable.locked) throw new TypeError("Failed to execute 'pipeThrough' on 'ReadableStream': Invalid state: WritableStream is locked");
      handled(pipe(this, writable, options || {}));
      return readable;
    }
    pipeTo(destination, options = {}) {
      try { rsOf(this); } catch (e) { return rejected(e); }
      if (!WS.has(destination)) return rejected(new TypeError("Failed to execute 'pipeTo' on 'ReadableStream': parameter 1 is not of type 'WritableStream'."));
      if (this.locked) return rejected(new TypeError("Failed to execute 'pipeTo' on 'ReadableStream': Cannot pipe a locked stream"));
      if (destination.locked) return rejected(new TypeError("Failed to execute 'pipeTo' on 'ReadableStream': Cannot pipe to a locked stream"));
      return pipe(this, destination, options || {});
    }
    tee() {
      const st = rsOf(this);
      if (st.reader) throw new TypeError("Failed to execute 'tee' on 'ReadableStream': Cannot tee a stream that already has a reader");
      const reader = new ReadableStreamDefaultReader(this);
      let reading = false, again = false, c1 = false, c2 = false, r1, r2, b1, b2;
      const cancelP = deferred();
      const pull = () => {
        if (reading) { again = true; return Promise.resolve(); }
        reading = true;
        reader.read().then((res) => {
          again = false;
          if (res.done) { reading = false; if (!c1) b1.close(); if (!c2) b2.close(); if (!c1 || !c2) cancelP.resolve(undefined); return; }
          reading = false;
          if (!c1) b1.enqueue(res.value); if (!c2) b2.enqueue(res.value);
        }, (e) => { reading = false; b1.error(e); b2.error(e); cancelP.resolve(undefined); });
        return Promise.resolve();
      };
      const cancelBranch = (n) => (reason) => {
        if (n === 1) { c1 = true; r1 = reason; } else { c2 = true; r2 = reason; }
        if (c1 && c2) { const p = reader.cancel([r1, r2]); p.then(cancelP.resolve, cancelP.reject); }
        return cancelP.promise;
      };
      const s1 = new ReadableStream({ start(c) { b1 = c; }, pull, cancel: cancelBranch(1) });
      const s2 = new ReadableStream({ start(c) { b2 = c; }, pull, cancel: cancelBranch(2) });
      reader.closed.then(undefined, (e) => { b1.error(e); b2.error(e); cancelP.resolve(undefined); });
      return [s1, s2];
    }
    values(options = undefined) {
      const st = rsOf(this);
      const reader = this.getReader();
      const prevent = !!(options && options.preventCancel);
      const it = Object.create(AsyncIteratorPrototype);
      def(it, 'next', function next() { return reader.read().then((x) => { if (x.done) reader.releaseLock(); return x; }, (e) => { reader.releaseLock(); throw e; }); });
      def(it, 'return', function (v) { if (prevent) { reader.releaseLock(); return Promise.resolve({ value: v, done: true }); } const p = reader.cancel(v); reader.releaseLock(); return p.then(() => ({ value: v, done: true })); });
      return it;
    }
    static from(asyncIterable) {
      if (asyncIterable === undefined || asyncIterable === null) throw new TypeError("Failed to execute 'from' on 'ReadableStream': The provided value is not iterable.");
      let it, isAsync = true;
      const am = asyncIterable[Symbol.asyncIterator];
      if (am !== undefined && am !== null) it = am.call(asyncIterable);
      else { const sm = asyncIterable[Symbol.iterator]; if (typeof sm !== 'function') throw new TypeError("Failed to execute 'from' on 'ReadableStream': The provided value is not iterable."); it = sm.call(asyncIterable); isAsync = false; }
      return new ReadableStream({
        pull(c) { return Promise.resolve(it.next()).then((r) => { if (!isObj(r)) throw new TypeError('The iterator result is not an object'); if (r.done) c.close(); else return Promise.resolve(r.value).then((v) => c.enqueue(v)); }); },
        cancel(reason) { const f = it.return; if (typeof f !== 'function') return undefined; return Promise.resolve(f.call(it, reason)).then((r) => { if (!isObj(r)) throw new TypeError('The iterator result is not an object'); }); },
      }, { highWaterMark: 0 });
    }
  }
  def(ReadableStream.prototype, Symbol.asyncIterator, ReadableStream.prototype.values);

  const pipe = (src, dest, options) => {
    const { preventClose, preventAbort, preventCancel, signal } = options;
    if (signal !== undefined && !(g.AbortSignal && signal instanceof g.AbortSignal)) return rejected(new TypeError("Failed to execute 'pipeTo' on 'ReadableStream': member signal is not of type AbortSignal."));
    const reader = new ReadableStreamDefaultReader(src), writer = new WritableStreamDefaultWriter(dest);
    const done = deferred();
    let finished = false;
    const finish = (err, hasErr) => {
      if (finished) return; finished = true;
      if (signal) signal.removeEventListener('abort', onAbort);
      reader.releaseLock(); writer.releaseLock();
      if (hasErr) done.reject(err); else done.resolve(undefined);
    };
    const shutdown = (action, err, hasErr) => { if (finished) return; Promise.resolve().then(action).then(() => finish(err, hasErr), (e) => finish(e, true)); };
    const onAbort = () => {
      const e = signal.reason !== undefined ? signal.reason : new DOMException('Aborted', 'AbortError');
      const acts = [];
      if (!preventAbort) acts.push(() => wsOf(dest).state === 'writable' ? wAbort(wsOf(dest), e) : undefined);
      if (!preventCancel) acts.push(() => RS.get(src).state === 'readable' ? rCancel(RS.get(src), e) : undefined);
      shutdown(() => Promise.all(acts.map((f) => f())), e, true);
    };
    if (signal) { if (signal.aborted) { onAbort(); return done.promise; } signal.addEventListener('abort', onAbort); }
    const rst = RS.get(src), wst = WS.get(dest);
    const loop = () => {
      if (finished) return;
      writer.ready.then(() => {
        if (finished) return;
        const d = deferred();
        rRead(rst, d);
        return d.promise.then((res) => {
          if (finished) return;
          if (res.done) return 'done';
          const w = writer.write(res.value); handled(w);
          return 'more';
        });
      }).then((r) => { if (r === 'more') loop(); else if (r === 'done') { shutdown(() => preventClose ? undefined : closeUnlessClosed(), undefined, false); } }, (e) => {
        if (finished) return;
        // the source errored, or the destination did
        if (rst.state === 'errored') shutdown(() => preventAbort ? undefined : (wst.state === 'writable' ? wAbort(wst, rst.err) : undefined), rst.err, true);
        else shutdown(() => preventCancel ? undefined : rCancel(rst, e), e, true);
      });
    };
    const closeUnlessClosed = () => (wst.state === 'writable' ? writer.close() : undefined);
    // the source errors or closes while we wait; the destination errors
    writer.closed.then(() => {}, (e) => { shutdown(() => preventCancel ? undefined : rCancel(rst, e), e, true); });
    loop();
    return done.promise;
  };

  idl(ReadableStreamDefaultController); idl(ReadableByteStreamController);
  idl(ReadableStreamDefaultReader); idl(ReadableStreamBYOBReader); idl(ReadableStream);
  idl(CountQueuingStrategy); idl(ByteLengthQueuingStrategy);

  // ------------------------------------------------------------------ WritableStream
  const WS = new WeakMap(), WCTL = new WeakMap(), WWRITER = new WeakMap();
  const wsOf = (o) => { const s = WS.get(o); if (!s) throw illegal(); return s; };
  const wDesired = (st) => st.state === 'errored' || st.state === 'erroring' ? (st.state === 'errored' ? null : null) : st.state === 'closed' ? 0 : st.hwm - st.qsize;
  const wUpdateBackpressure = (st) => {
    const bp = st.state === 'writable' && st.hwm - st.qsize <= 0;
    if (st.writer && bp !== st.backpressure) { if (bp) st.writer.ready = deferred(); else st.writer.ready.resolve(undefined); }
    st.backpressure = bp;
  };
  const wRejectAll = (st, e) => {
    for (const q of st.queue) if (q.reject) q.reject(e);
    st.queue.length = 0; st.qsize = 0;
  };
  const wFinishError = (st) => {
    st.state = 'errored';
    wRejectAll(st, st.err);
    if (st.writer) { st.writer.closed.reject(st.err); handled(st.writer.closed.promise); if (st.writer.ready) { st.writer.ready.reject(st.err); handled(st.writer.ready.promise); } }
  };
  const wStartErroring = (st, e) => {
    if (st.state !== 'writable') return;
    st.state = 'erroring'; st.err = e;
    if (st.ac) st.ac.abort(e);
    if (st.writer && st.writer.ready) { st.writer.ready.reject(e); handled(st.writer.ready.promise); }
    if (!st.inFlight && st.started) wFinishErroring(st);
  };
  const wFinishErroring = (st) => {
    st.state = 'errored';
    // writes still queued are rejected; then the sink hears of the abort
    wRejectAll(st, st.err);
    if (st.writer) { st.writer.closed.reject(st.err); handled(st.writer.closed.promise); }
    if (st.abortReq) {
      const ar = st.abortReq; st.abortReq = null;
      if (ar.wasAlreadyErroring) { ar.d.reject(st.err); return; }
      let p; try { p = Promise.resolve(callMethod(st.sink, 'abort', [ar.reason])); } catch (e) { p = Promise.reject(e); }
      p.then(() => ar.d.resolve(undefined), (e) => ar.d.reject(e));
    }
  };
  const wDealWithError = (st, e) => { if (st.state === 'writable') wStartErroring(st, e); else if (st.state === 'erroring') { /* wait */ } };
  const wProcess = (st) => {
    if (!st.started || st.inFlight) { return; }
    if (st.state === 'erroring') { wFinishErroring(st); return; }
    if (st.queue.length === 0) return;
    const item = st.queue[0];
    st.inFlight = true;
    if (item.close) {
      st.queue.shift();
      let p; try { p = Promise.resolve(callMethod(st.sink, 'close', [])); } catch (e) { p = Promise.reject(e); }
      p.then(() => {
        st.inFlight = false;
        if (st.state === 'erroring') { st.err = undefined; }
        st.state = 'closed';
        if (st.writer) st.writer.closed.resolve(undefined);
        item.resolve(undefined);
      }, (e) => { st.inFlight = false; item.reject(e); if (st.state === 'writable') { st.err = e; wFinishError(st); } else { wFinishErroring(st); } });
    } else {
      let p; try { p = Promise.resolve(callMethod(st.sink, 'write', [item.chunk, st.ctl])); } catch (e) { p = Promise.reject(e); }
      p.then(() => {
        st.inFlight = false;
        st.queue.shift(); st.qsize -= item.size; item.resolve(undefined);
        if (st.state === 'writable') wUpdateBackpressure(st);
        wProcess(st);
      }, (e) => {
        st.inFlight = false; st.queue.shift(); st.qsize -= item.size; item.reject(e);
        if (st.state === 'writable') wStartErroring(st, e); else if (st.state === 'erroring') { /* keep the first error */ }
        wProcess(st);
      });
    }
  };

  class WritableStreamDefaultController {
    constructor(k, st) { ctorGuard(k); WCTL.set(this, st); }
    get signal() { return wctlOf(this).ac.signal; }
    error(e) { const st = wctlOf(this); if (st.state === 'writable') wStartErroring(st, e); }
  }
  const wctlOf = (c) => { const s = WCTL.get(c); if (!s) throw illegal(); return s; };
  class WritableStream {
    constructor(underlyingSink = undefined, strategy = undefined) {
      const sink = underlyingSink === undefined || underlyingSink === null ? {} : underlyingSink;
      if (!isObj(sink)) throw new TypeError("Failed to construct 'WritableStream': The provided value is not of type 'UnderlyingSink'.");
      if (sink.type !== undefined) throw new RangeError("Failed to construct 'WritableStream': Invalid type is specified");
      const st = { state: 'writable', err: undefined, writer: null, queue: [], qsize: 0, inFlight: false, started: false, backpressure: false, hwm: hwmOf(strategy, 1), sizeFn: sizeFnOf(strategy), sink, ctl: null, ac: g.AbortController ? new g.AbortController() : { signal: undefined, abort() {} }, abortReq: null };
      WS.set(this, st);
      st.ctl = new WritableStreamDefaultController(SECRET, st);
      st.backpressure = st.hwm - 0 <= 0;
      let r;
      try { r = callMethod(sink, 'start', [st.ctl]); } catch (e) { WS.delete(this); throw e; }
      Promise.resolve(r).then(() => { st.started = true; wProcess(st); }, (e) => { st.started = true; if (st.state === 'writable') wStartErroring(st, e); wProcess(st); });
    }
    get locked() { return wsOf(this).writer !== null; }
    abort(reason) { let st; try { st = wsOf(this); } catch (e) { return rejected(e); } if (st.writer) return rejected(new TypeError("Failed to execute 'abort' on 'WritableStream': Cannot abort a stream that already has a writer")); return wAbort(st, reason); }
    close() {
      let st; try { st = wsOf(this); } catch (e) { return rejected(e); }
      if (st.writer) return rejected(new TypeError("Failed to execute 'close' on 'WritableStream': Cannot close a stream that already has a writer"));
      return wClose(st);
    }
    getWriter() { wsOf(this); return new WritableStreamDefaultWriter(this); }
  }
  const wAbort = (st, reason) => {
    if (st.state === 'closed' || st.state === 'errored') return Promise.resolve(undefined);
    if (st.ac) st.ac.abort(reason);
    if (st.abortReq) return st.abortReq.d.promise;
    const d = deferred(); const was = st.state === 'erroring';
    st.abortReq = { d, reason, wasAlreadyErroring: was };
    if (!was) wStartErroring(st, reason);
    return d.promise;
  };
  const wClose = (st) => {
    if (st.state === 'closed' || st.state === 'errored') return rejected(new TypeError('Failed to execute \'close\' on \'WritableStream\': Cannot close a ' + st.state + ' writable stream'));
    if (st.closeReq) return rejected(new TypeError("Failed to execute 'close' on 'WritableStream': Cannot close a writable stream that has already been requested to be closed"));
    if (st.state === 'erroring') return rejected(st.err);
    const d = deferred(); st.closeReq = true;
    st.queue.push({ close: true, resolve: d.resolve, reject: d.reject });
    if (st.writer && st.backpressure && st.state === 'writable') st.writer.ready.resolve(undefined);
    wProcess(st);
    return d.promise;
  };
  const wsStateOf = (w) => { const r = WWRITER.get(w); if (!r) throw illegal(); return r; };
  class WritableStreamDefaultWriter {
    constructor(stream) {
      if (!WS.has(stream)) throw new TypeError("Failed to construct 'WritableStreamDefaultWriter': parameter 1 is not of type 'WritableStream'.");
      const st = WS.get(stream);
      if (st.writer) throw new TypeError("Failed to construct 'WritableStreamDefaultWriter': This stream has already been locked for exclusive writing by another writer");
      const w = { stream, st, closed: deferred(), ready: deferred() };
      handled(w.closed.promise); handled(w.ready.promise);
      WWRITER.set(this, w); st.writer = w;
      if (st.state === 'writable') { if (st.closeReq || !st.backpressure) w.ready.resolve(undefined); }
      else if (st.state === 'erroring') { w.ready.reject(st.err); }
      else if (st.state === 'closed') { w.ready.resolve(undefined); w.closed.resolve(undefined); }
      else { w.ready.reject(st.err); w.closed.reject(st.err); }
      // the public promises are properties on the writer record; getters below
    }
    get closed() { try { return wsStateOf(this).closed.promise; } catch (e) { return rejected(e); } }
    get desiredSize() { const w = wsStateOf(this); if (!w.stream) throw new TypeError('The writer has been released and cannot be used to get desiredSize'); return wDesired(w.st); }
    get ready() { try { return wsStateOf(this).ready.promise; } catch (e) { return rejected(e); } }
    abort(reason) { let w; try { w = wsStateOf(this); } catch (e) { return rejected(e); } if (!w.stream) return rejected(new TypeError('Failed to execute \'abort\' on \'WritableStreamDefaultWriter\': This writable stream writer has been released and cannot be used to abort its previous owner stream')); return wAbort(w.st, reason); }
    close() { let w; try { w = wsStateOf(this); } catch (e) { return rejected(e); } if (!w.stream) return rejected(new TypeError('Failed to execute \'close\' on \'WritableStreamDefaultWriter\': This writable stream writer has been released and cannot be used to close its previous owner stream')); return wClose(w.st); }
    releaseLock() {
      const w = wsStateOf(this); if (!w.stream) return;
      const st = w.st, e = new TypeError('Writer was released and can no longer be used to monitor the stream\'s closedness');
      if (st.state === 'writable' || st.state === 'erroring') { w.ready.reject(e); handled(w.ready.promise); } else { w.ready = deferred(); w.ready.reject(e); handled(w.ready.promise); }
      if (st.state === 'closed' || st.state === 'errored') { w.closed = deferred(); } w.closed.reject(e); handled(w.closed.promise);
      st.writer = null; w.stream = null;
    }
    write(chunk = undefined) {
      let w; try { w = wsStateOf(this); } catch (e) { return rejected(e); }
      if (!w.stream) return rejected(new TypeError('Failed to execute \'write\' on \'WritableStreamDefaultWriter\': This writable stream writer has been released and cannot be used to write to its previous owner stream'));
      const st = w.st;
      let size = 1;
      if (st.sizeFn) { try { size = Number(st.sizeFn.call(undefined, chunk)); } catch (e) { wDealWithError(st, e); return rejected(e); } }
      if (st.state === 'errored' || st.state === 'erroring') return rejected(st.err);
      if (st.closeReq || st.state === 'closed') return rejected(new TypeError('Failed to write to a stream that is closing or closed'));
      const d = deferred();
      st.queue.push({ chunk, size, resolve: d.resolve, reject: d.reject }); st.qsize += size;
      wUpdateBackpressure(st);
      wProcess(st);
      return d.promise;
    }
  }
  idl(WritableStreamDefaultController); idl(WritableStreamDefaultWriter); idl(WritableStream);

  // ------------------------------------------------------------------ TransformStream
  const TS = new WeakMap(), TCTL = new WeakMap();
  const tctlOf = (c) => { const s = TCTL.get(c); if (!s) throw illegal(); return s; };
  class TransformStreamDefaultController {
    constructor(k, t) { ctorGuard(k); TCTL.set(this, t); }
    get desiredSize() { const t = tctlOf(this); return rDesired(RS.get(t.readable)); }
    enqueue(chunk) { tEnqueue(tctlOf(this), chunk); }
    error(e) { tError(tctlOf(this), e); }
    terminate() { tTerminate(tctlOf(this)); }
  }
  const tSetBackpressure = (t, bp) => { if (t.bpChange) t.bpChange.resolve(undefined); t.bpChange = deferred(); t.backpressure = bp; };
  const tErrorWritable = (t, e) => { const ws = WS.get(t.writable); if (ws.state === 'writable') wStartErroring(ws, e); tUnblock(t); };
  const tUnblock = (t) => { if (t.backpressure) tSetBackpressure(t, false); };
  const tError = (t, e) => { rError(RS.get(t.readable), e); tErrorWritable(t, e); };
  const tEnqueue = (t, chunk) => {
    const rs = RS.get(t.readable);
    if (rs.closeReq || rs.state !== 'readable') throw new TypeError("Failed to execute 'enqueue' on 'TransformStreamDefaultController': Unable to enqueue");
    try { rEnqueue(rs, chunk); } catch (e) { tErrorWritable(t, e); throw rs.err; }
    const bp = rDesired(rs) <= 0;
    if (bp !== t.backpressure) tSetBackpressure(t, true);
  };
  const tTerminate = (t) => {
    const rs = RS.get(t.readable);
    if (!rs.closeReq && rs.state === 'readable') { rs.closeReq = true; if (rs.queue.length === 0) rClose(rs); }
    tErrorWritable(t, new TypeError('TransformStream terminated'));
  };
  class TransformStream {
    constructor(transformer = undefined, writableStrategy = undefined, readableStrategy = undefined) {
      const tr = transformer === undefined || transformer === null ? {} : transformer;
      if (!isObj(tr)) throw new TypeError("Failed to construct 'TransformStream': The provided value is not of type 'Transformer'.");
      if (tr.readableType !== undefined) throw new RangeError("Failed to construct 'TransformStream': Invalid readableType specified");
      if (tr.writableType !== undefined) throw new RangeError("Failed to construct 'TransformStream': Invalid writableType specified");
      const whwm = hwmOf(writableStrategy, 1), rhwm = hwmOf(readableStrategy, 0);
      const wsize = sizeFnOf(writableStrategy), rsize = sizeFnOf(readableStrategy);
      const t = { readable: null, writable: null, backpressure: true, bpChange: deferred(), tr, ctl: null };
      const startP = deferred();
      const performTransform = (chunk) => {
        let p;
        try { p = tr.transform === undefined ? (tEnqueue(t, chunk), Promise.resolve()) : Promise.resolve(tr.transform.call(tr, chunk, t.ctl)); } catch (e) { p = Promise.reject(e); }
        return p.then(undefined, (e) => { tError(t, e); throw e; });
      };
      t.writable = new WritableStream({
        start() { return startP.promise; },
        write(chunk) {
          if (t.backpressure) return t.bpChange.promise.then(() => {
            const ws = WS.get(t.writable);
            if (ws.state === 'erroring') throw ws.err;
            return performTransform(chunk);
          });
          return performTransform(chunk);
        },
        abort(reason) { rError(RS.get(t.readable), reason); },
        close() {
          let p; try { p = Promise.resolve(callMethod(tr, 'flush', [t.ctl])); } catch (e) { p = Promise.reject(e); }
          return p.then(() => { const rs = RS.get(t.readable); if (rs.state === 'errored') throw rs.err; if (!rs.closeReq && rs.state === 'readable') { rs.closeReq = true; if (rs.queue.length === 0) rClose(rs); } }, (e) => { tError(t, e); throw RS.get(t.readable).err; });
        },
      }, { highWaterMark: whwm, size: wsize });
      t.readable = new ReadableStream({
        start() { return startP.promise; },
        pull() { tSetBackpressure(t, false); return t.bpChange.promise; },
        cancel(reason) { tErrorWritable(t, reason); },
      }, { highWaterMark: rhwm, size: rsize });
      t.backpressure = true; t.bpChange = deferred(); tSetBackpressure(t, true);
      t.ctl = new TransformStreamDefaultController(SECRET, t);
      TS.set(this, t);
      let r;
      try { r = callMethod(tr, 'start', [t.ctl]); } catch (e) { throw e; }
      Promise.resolve(r).then(() => startP.resolve(undefined), (e) => startP.reject(e));
    }
    get readable() { const t = TS.get(this); if (!t) throw illegal(); return t.readable; }
    get writable() { const t = TS.get(this); if (!t) throw illegal(); return t.writable; }
  }
  idl(TransformStreamDefaultController); idl(TransformStream);

  // ------------------------------------------------------------------ TextEncoderStream, TextDecoderStream
  const TES = new WeakMap(), TDS = new WeakMap();
  class TextEncoderStream {
    constructor() {
      const enc = new g.TextEncoder(); let lead = null;
      const ts = new TransformStream({
        transform(chunk, c) {
          let s = String(chunk);
          if (lead !== null) { s = lead + s; lead = null; }
          if (s.length > 0) { const last = s.charCodeAt(s.length - 1); if (last >= 0xD800 && last <= 0xDBFF) { lead = s[s.length - 1]; s = s.slice(0, -1); } }
          if (s.length > 0) c.enqueue(enc.encode(s));
        },
        flush(c) { if (lead !== null) c.enqueue(enc.encode('�')); },
      });
      TES.set(this, ts);
    }
    get encoding() { if (!TES.has(this)) throw illegal(); return 'utf-8'; }
    get readable() { const t = TES.get(this); if (!t) throw illegal(); return t.readable; }
    get writable() { const t = TES.get(this); if (!t) throw illegal(); return t.writable; }
  }
  class TextDecoderStream {
    constructor(label = 'utf-8', options = {}) {
      const dec = new g.TextDecoder(label, options); let pending = new Uint8Array(0);
      const enc = dec.encoding;
      const ts = new TransformStream({
        transform(chunk, c) {
          let b = chunk instanceof ArrayBuffer ? new Uint8Array(chunk) : ArrayBuffer.isView(chunk) ? new Uint8Array(chunk.buffer, chunk.byteOffset, chunk.byteLength) : (() => { throw new TypeError('The provided value is not of type \'(ArrayBuffer or ArrayBufferView)\''); })();
          if (pending.length) { const m = new Uint8Array(pending.length + b.length); m.set(pending); m.set(b, pending.length); b = m; pending = new Uint8Array(0); }
          // hold back an incomplete UTF-8 sequence at the end until the next chunk
          let i = b.length - 1, back = 0;
          while (i >= 0 && back < 3 && (b[i] & 0xC0) === 0x80) { i--; back++; }
          if (i >= 0) { const lead = b[i], need = lead >= 0xF0 ? 4 : lead >= 0xE0 ? 3 : lead >= 0xC0 ? 2 : 1; if (need > back + 1) { pending = b.slice(i); b = b.slice(0, i); } }
          const s = dec.decode(b); if (s.length) c.enqueue(s);
        },
        flush(c) { if (pending.length) { const s = dec.decode(pending); pending = new Uint8Array(0); if (s.length) c.enqueue(s); } },
      });
      TDS.set(this, { ts, enc, fatal: !!(options && options.fatal), ignoreBOM: !!(options && options.ignoreBOM) });
    }
    get encoding() { const t = TDS.get(this); if (!t) throw illegal(); return t.enc; }
    get fatal() { const t = TDS.get(this); if (!t) throw illegal(); return t.fatal; }
    get ignoreBOM() { const t = TDS.get(this); if (!t) throw illegal(); return t.ignoreBOM; }
    get readable() { const t = TDS.get(this); if (!t) throw illegal(); return t.ts.readable; }
    get writable() { const t = TDS.get(this); if (!t) throw illegal(); return t.ts.writable; }
  }
  idl(TextEncoderStream); idl(TextDecoderStream);

  // a Response/Request body: a stream of one chunk (the bytes are all here already)
  def(g, '__bodyStream', function (bytes, onRead) {
    let sent = false;
    return new ReadableStream({ type: 'bytes', pull(c) { if (!sent) { sent = true; onRead(); if (bytes.length) c.enqueue(bytes.slice()); } c.close(); } });
  });
  // the TextDecoder of the net prelude lacks `fatal`/`ignoreBOM`: keep what it was given for the stream versions above
  g.__streamsDone = true;
})(globalThis);
