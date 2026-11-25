(function (g) {
  'use strict';
  const S = g.__wscope;
  delete g.__wscope;
  const def = (o, props) => { for (const k of Object.keys(props)) Object.defineProperty(o, k, { value: props[k], writable: true, configurable: true, enumerable: false }); };
  const getters = (proto, names, from) => { for (const k of names) Object.defineProperty(proto, k, { get() { return from(k); }, enumerable: true, configurable: true }); };

  // ---- the scope's names
  class WorkerGlobalScope {}
  class DedicatedWorkerGlobalScope extends WorkerGlobalScope {}
  for (const C of [WorkerGlobalScope, DedicatedWorkerGlobalScope]) Object.defineProperty(C, Symbol.hasInstance, { value: (o) => o === g });
  Object.defineProperty(DedicatedWorkerGlobalScope.prototype, Symbol.toStringTag, { value: 'DedicatedWorkerGlobalScope', configurable: true });

  // ---- location: the worker script's URL
  const U = new URL(S.url);
  class WorkerLocation { toString() { return U.href; } }
  getters(WorkerLocation.prototype, ['href', 'protocol', 'host', 'hostname', 'port', 'pathname', 'search', 'hash'], (k) => U[k]);
  getters(WorkerLocation.prototype, ['origin'], () => S.origin);
  Object.defineProperty(WorkerLocation.prototype, Symbol.toStringTag, { value: 'WorkerLocation', configurable: true });
  const location = new WorkerLocation();

  // ---- navigator: what the window's navigator says
  class WorkerNavigator {}
  const nav = S.nav;
  getters(WorkerNavigator.prototype, Object.keys(nav).filter((k) => k !== 'userAgentData'), (k) => nav[k]);
  if (nav.userAgentData) {
    const d = nav.userAgentData;
    class NavigatorUAData {
      get brands() { return d.brands; } get mobile() { return d.mobile; } get platform() { return d.platform; }
      toJSON() { return { brands: d.brands.slice(), mobile: d.mobile, platform: d.platform }; }
      getHighEntropyValues(hints) { return Promise.resolve(this.toJSON()); }
    }
    const uad = new NavigatorUAData();
    Object.defineProperty(WorkerNavigator.prototype, 'userAgentData', { get() { return uad; }, enumerable: true, configurable: true });
  }
  Object.defineProperty(WorkerNavigator.prototype, Symbol.toStringTag, { value: 'WorkerNavigator', configurable: true });
  const navigator = new WorkerNavigator();

  def(g, { WorkerGlobalScope, DedicatedWorkerGlobalScope, WorkerLocation, WorkerNavigator, location, navigator, self: g, name: S.name, origin: S.origin, isSecureContext: !!S.secure,
    postMessage: S.post, close: S.close, importScripts: S.importScripts });
  for (const k of ['onmessage', 'onmessageerror', 'onerror', 'onunhandledrejection', 'onrejectionhandled', 'onlanguagechange', 'onoffline', 'ononline'])
    Object.defineProperty(g, k, { value: null, writable: true, configurable: true, enumerable: true });
  const c = g.console;
  for (const k of ['table', 'trace', 'group', 'groupCollapsed', 'groupEnd', 'time', 'timeEnd', 'timeLog', 'assert', 'dir', 'dirxml', 'count', 'countReset', 'clear'])
    if (typeof c[k] !== 'function') Object.defineProperty(c, k, { value: function () {}, writable: true, configurable: true, enumerable: true });
})(globalThis);
