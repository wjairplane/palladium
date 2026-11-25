// Standard interface objects and small APIs that pages feature-test (Google's SearchGuard/BotGuard reads them): requestIdleCallback, Navigator/Screen/History/Permissions
// interface objects, window.orientation (Chrome Android) and Trusted Types (trustedTypes, TrustedHTML/Script/ScriptURL; eval accepts a TrustedScript).
// Navigator, Screen and History are interface objects for the existing instances (instanceof works; the instances keep their own properties).
(function (g) {
  'use strict';
  const def = (o, k, v) => Object.defineProperty(o, k, { value: v, writable: true, configurable: true, enumerable: false });
  if (!g.requestIdleCallback) {
    let nextId = 1; const ids = new Map();
    def(g, 'requestIdleCallback', function requestIdleCallback(cb, opts) {
      if (typeof cb !== 'function') throw new TypeError("Failed to execute 'requestIdleCallback' on 'Window': The callback provided as parameter 1 is not a function.");
      const id = nextId++, start = Date.now(), timeout = opts && opts.timeout > 0 ? opts.timeout : 0;
      ids.set(id, setTimeout(() => { ids.delete(id); const t0 = Date.now(); cb({ didTimeout: false, timeRemaining() { return Math.max(0, 50 - (Date.now() - t0)); } }); }, 1));
      return id;
    });
    def(g, 'cancelIdleCallback', function cancelIdleCallback(id) { const t = ids.get(id); if (t !== undefined) { clearTimeout(t); ids.delete(id); } });
  }
  function iface(name, prop) {
    if (g[name]) return;
    const C = function () { throw new TypeError("Illegal constructor"); };
    Object.defineProperty(C, 'name', { value: name, configurable: true });
    Object.defineProperty(C, Symbol.hasInstance, { value: (v) => v !== null && v !== undefined && v === g[prop], configurable: true });
    def(g, name, C);
  }
  if (!g[Symbol.toStringTag]) Object.defineProperty(g, Symbol.toStringTag, { value: 'Window', configurable: true });
  iface('Window', 'self');
  iface('Navigator', 'navigator'); iface('Screen', 'screen'); iface('History', 'history');
  if (!g.Permissions) { const P = function () { throw new TypeError("Illegal constructor"); }; Object.defineProperty(P, 'name', { value: 'Permissions' }); def(g, 'Permissions', P); }
  if (!('orientation' in g)) Object.defineProperty(g, 'orientation', { get() { return g.innerWidth > g.innerHeight ? 90 : 0; }, set() {}, configurable: true, enumerable: true });

  if (!g.trustedTypes) {
    const mk = (name) => {
      const C = { [name]: class { constructor(k, s) { if (k !== SECRET) throw new TypeError('Illegal constructor'); Object.defineProperty(this, '_s', { value: s }); } toString() { return this._s; } toJSON() { return this._s; } } }[name];
      return C;
    };
    const SECRET = {};
    const TH = mk('TrustedHTML'), TS = mk('TrustedScript'), TU = mk('TrustedScriptURL');
    for (const C of [TH, TS, TU]) def(g, C.name, C);
    const kinds = { createHTML: TH, createScript: TS, createScriptURL: TU };
    const policies = new Map(); let def_ = null;
    class TrustedTypePolicy { constructor(k, name, rules) { if (k !== SECRET) throw new TypeError('Illegal constructor'); Object.defineProperty(this, 'name', { value: name, enumerable: true }); Object.defineProperty(this, '_r', { value: rules }); for (const m of Object.keys(kinds)) def(this, m, (s, ...args) => { const f = rules && rules[m]; if (typeof f !== 'function') throw new TypeError(`Policy ${name}'s TrustedTypePolicyOptions did not specify a '${m}' member.`); return new kinds[m](SECRET, String(f.call(rules, String(s), ...args))); }); } }
    class TrustedTypePolicyFactory {
      createPolicy(name, rules) { name = String(name); // no CSP trusted-types directive here, so duplicate names are allowed (BotGuard creates its 'ks' policy repeatedly)
      const p = new TrustedTypePolicy(SECRET, name, rules || {}); policies.set(name, p); if (name === 'default') def_ = p; return p; }
      isHTML(v) { return v instanceof TH; } isScript(v) { return v instanceof TS; } isScriptURL(v) { return v instanceof TU; }
      getAttributeType() { return null; } getPropertyType() { return null; }
      get emptyHTML() { return new TH(SECRET, ''); } get emptyScript() { return new TS(SECRET, ''); } get defaultPolicy() { return def_; }
    }
    Object.defineProperty(TrustedTypePolicyFactory.prototype, Symbol.toStringTag, { value: 'TrustedTypePolicyFactory', configurable: true });
    def(g, 'TrustedTypePolicyFactory', TrustedTypePolicyFactory); def(g, 'TrustedTypePolicy', TrustedTypePolicy);
    Object.defineProperty(g, 'trustedTypes', { value: new TrustedTypePolicyFactory(), configurable: true, enumerable: true, writable: true });
  }
})(globalThis);
