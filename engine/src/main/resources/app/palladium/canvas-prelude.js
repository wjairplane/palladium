// Canvas 2D that draws nothing: `getContext('2d')` answers with an object that has the API's methods (no-ops) and state properties, so
// code that feature-detects with a scratch canvas or draws into one it never shows (lottie-react's ImagePreloader does `getContext('2d').fillRect`
// while its module loads, and without it NYT's home route never imports) keeps going. A canvas that is shown stays blank, as before.
// `getContext('webgl')` and the others answer null: "not supported" (OffscreenCanvas stays undefined, so code that picks it checks first).
(function (g) {
  'use strict';
  const def = (o, props) => { for (const k of Object.keys(props)) Object.defineProperty(o, k, { value: props[k], writable: true, configurable: true, enumerable: false }); };
  const noop = function () {};
  const gradient = () => ({ addColorStop: noop });
  class ImageData {
    constructor(a, b, c) {
      if (a && typeof a === 'object' && a.length !== undefined) { this.data = a; this.width = b; this.height = c === undefined ? a.length / 4 / b : c; }
      else { this.width = a; this.height = b; this.data = new Uint8ClampedArray(a * b * 4); }
    }
  }
  class Path2D { constructor() {} }
  for (const m of ['addPath', 'closePath', 'moveTo', 'lineTo', 'bezierCurveTo', 'quadraticCurveTo', 'arc', 'arcTo', 'ellipse', 'rect', 'roundRect']) Path2D.prototype[m] = noop;
  class CanvasGradient { addColorStop() {} }
  class CanvasPattern { setTransform() {} }
  class TextMetrics { constructor(w) { this.width = w; this.actualBoundingBoxLeft = 0; this.actualBoundingBoxRight = w; this.actualBoundingBoxAscent = 0; this.actualBoundingBoxDescent = 0; } }
  class CanvasRenderingContext2D {
    constructor(canvas) {
      def(this, { canvas });
      this.fillStyle = '#000000'; this.strokeStyle = '#000000'; this.lineWidth = 1; this.lineCap = 'butt'; this.lineJoin = 'miter'; this.miterLimit = 10;
      this.lineDashOffset = 0; this.font = '10px sans-serif'; this.textAlign = 'start'; this.textBaseline = 'alphabetic'; this.direction = 'ltr';
      this.globalAlpha = 1; this.globalCompositeOperation = 'source-over'; this.imageSmoothingEnabled = true; this.imageSmoothingQuality = 'low';
      this.shadowBlur = 0; this.shadowColor = 'rgba(0, 0, 0, 0)'; this.shadowOffsetX = 0; this.shadowOffsetY = 0; this.filter = 'none';
    }
    createLinearGradient() { return new CanvasGradient(); }
    createRadialGradient() { return new CanvasGradient(); }
    createConicGradient() { return new CanvasGradient(); }
    createPattern() { return new CanvasPattern(); }
    createImageData(w, h) { return typeof w === 'object' ? new ImageData(w.width, w.height) : new ImageData(w, h); }
    getImageData(x, y, w, h) { return new ImageData(Math.max(0, w | 0), Math.max(0, h | 0)); }
    measureText(t) { const px = parseFloat(this.font) || 10; return new TextMetrics(String(t).length * px * 0.5); }
    getLineDash() { return []; }
    getTransform() { return { a: 1, b: 0, c: 0, d: 1, e: 0, f: 0, is2D: true, isIdentity: true }; }
    isPointInPath() { return false; }
    isPointInStroke() { return false; }
    getContextAttributes() { return { alpha: true, desynchronized: false, colorSpace: 'srgb', willReadFrequently: false }; }
  }
  for (const m of ['save', 'restore', 'scale', 'rotate', 'translate', 'transform', 'setTransform', 'resetTransform', 'beginPath', 'closePath', 'moveTo',
    'lineTo', 'bezierCurveTo', 'quadraticCurveTo', 'arc', 'arcTo', 'ellipse', 'rect', 'roundRect', 'fill', 'stroke', 'clip', 'fillRect', 'strokeRect',
    'clearRect', 'fillText', 'strokeText', 'drawImage', 'putImageData', 'setLineDash', 'drawFocusIfNeeded', 'reset']) CanvasRenderingContext2D.prototype[m] = noop;

  const contexts = new WeakMap();
  function getContext(type) {
    if (String(type) !== '2d') return null;
    let c = contexts.get(this);
    if (!c) { c = new CanvasRenderingContext2D(this); contexts.set(this, c); }
    return c;
  }
  const isCanvas = (el) => { try { return !!el && el.localName === 'canvas'; } catch (e) { return false; } };   // the prototype itself (a polyfill reads HTMLElement.prototype.getContext) is no element: localName throws there
  // All elements share one prototype here, so these exist only for a <canvas> (the getter answers undefined for any other element).
  const only = (name, fn) => ({ configurable: true, enumerable: false, get() { return isCanvas(this) ? fn : undefined; }, set(v) { Object.defineProperty(this, name, { value: v, writable: true, configurable: true }); } });
  const proto = g.HTMLElement && g.HTMLElement.prototype;
  if (proto) {
    Object.defineProperty(proto, 'getContext', only('getContext', getContext));
    Object.defineProperty(proto, 'toDataURL', only('toDataURL', function () { return 'data:,'; }));
    Object.defineProperty(proto, 'toBlob', only('toBlob', function (cb) { Promise.resolve().then(() => cb(null)); }));
  }
  def(g, { ImageData, Path2D, CanvasGradient, CanvasPattern, TextMetrics, CanvasRenderingContext2D });
})(globalThis);
