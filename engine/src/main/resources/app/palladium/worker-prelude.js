(function (g) {
  'use strict';
  const W = g.__worker;
  delete g.__worker;
  const def = (o, props) => { for (const k of Object.keys(props)) Object.defineProperty(o, k, { value: props[k], writable: true, configurable: true, enumerable: false }); };

  // Dedicated Web Workers. The worker itself (its own realm, timers and messages) is native; this is the object the page holds.
  class Worker extends EventTarget {
    #id = 0; #onmessage = null; #onerror = null; #onmessageerror = null;
    constructor(url, options) {
      if (arguments.length === 0) throw new TypeError("Failed to construct 'Worker': 1 argument required, but only 0 present.");
      super();
      const o = options == null ? {} : Object(options);
      const type = o.type === undefined ? 'classic' : String(o.type);
      if (type !== 'classic' && type !== 'module') throw new TypeError("Failed to construct 'Worker': The provided value '" + type + "' is not a valid enum value of type WorkerType.");
      const base = (g.document && g.document.baseURI) || g.location.href;
      let abs;
      try { abs = new URL(String(url), base).href; }
      catch (e) { throw new DOMException("Failed to construct 'Worker': Script at '" + String(url) + "' cannot be parsed.", 'SyntaxError'); }
      this.#id = W.create(abs, o.name === undefined ? '' : String(o.name), type === 'module', (kind, data, ports, message, filename, lineno, colno) => {
        let ev;
        if (kind === 'message') ev = new MessageEvent('message', { data, ports: ports || [], origin: '' });
        else if (kind === 'messageerror') ev = new MessageEvent('messageerror', { data, ports: ports || [], origin: '' });
        else if (message) ev = new ErrorEvent('error', { message, filename, lineno, colno, error: null, cancelable: true });
        else ev = new Event('error');
        this.dispatchEvent(ev);
      });
    }
    postMessage(message, transfer) {
      if (arguments.length === 0) throw new TypeError("Failed to execute 'postMessage' on 'Worker': 1 argument required, but only 0 present.");
      W.post(this.#id, message, transfer);
    }
    terminate() { W.terminate(this.#id); }
    get onmessage() { return this.#onmessage; }
    set onmessage(f) { this.#onmessage = typeof f === 'function' ? f : null; }
    get onerror() { return this.#onerror; }
    set onerror(f) { this.#onerror = typeof f === 'function' ? f : null; }
    get onmessageerror() { return this.#onmessageerror; }
    set onmessageerror(f) { this.#onmessageerror = typeof f === 'function' ? f : null; }
  }
  Object.defineProperty(Worker.prototype, Symbol.toStringTag, { value: 'Worker', configurable: true });
  def(g, { Worker });
})(globalThis);
