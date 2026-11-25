// Range and Selection, minimally: boundary points, selectNode(Contents), collapse, cloneRange, toString, insertNode, simple deleteContents/extractContents/cloneContents
// (within one container) and createContextualFragment (Google builds its suggestion rows with it). There are no rendered rectangles and no user selection:
// getSelection() always has no range unless a script adds one.
(function (g) {
  'use strict';
  const doc = g.document;
  if (!doc || g.Range) return;
  const def = (o, props) => { for (const k of Object.keys(props)) Object.defineProperty(o, k, { value: props[k], writable: true, configurable: true, enumerable: false }); };
  const isChar = (n) => n.nodeType === 3 || n.nodeType === 8 || n.nodeType === 4;
  const lenOf = (n) => isChar(n) ? n.data.length : n.childNodes.length;
  const indexOf = (n) => { let i = 0; for (let c = n.previousSibling; c; c = c.previousSibling) i++; return i; };
  const err = (m, name) => new g.DOMException(m, name);
  const ancestors = (n) => { const a = []; for (let x = n; x; x = x.parentNode) a.push(x); return a; };
  const rootOf = (n) => { let x = n; while (x.parentNode) x = x.parentNode; return x; };
  // position of (n1, o1) relative to (n2, o2): -1 before, 0 equal, 1 after
  function compare(n1, o1, n2, o2) {
    if (n1 === n2) return o1 === o2 ? 0 : o1 < o2 ? -1 : 1;
    const a1 = ancestors(n1).reverse(), a2 = ancestors(n2).reverse();   // root first
    if (a1[0] !== a2[0]) return 0;
    let k = 0; while (k < a1.length && k < a2.length && a1[k] === a2[k]) k++;
    if (k === a1.length) { const c = a2[k]; return indexOf(c) < o1 ? 1 : -1; }   // n2 inside n1
    if (k === a2.length) { const c = a1[k]; return indexOf(c) < o2 ? -1 : 1; }   // n1 inside n2
    return indexOf(a1[k]) < indexOf(a2[k]) ? -1 : 1;
  }
  class Range {
    #sc = doc; #so = 0; #ec = doc; #eo = 0;
    static get START_TO_START() { return 0; } static get START_TO_END() { return 1; } static get END_TO_END() { return 2; } static get END_TO_START() { return 3; }
    get startContainer() { return this.#sc; } get startOffset() { return this.#so; }
    get endContainer() { return this.#ec; } get endOffset() { return this.#eo; }
    get collapsed() { return this.#sc === this.#ec && this.#so === this.#eo; }
    get commonAncestorContainer() {
      const a = ancestors(this.#sc); for (let x = this.#ec; x; x = x.parentNode) if (a.includes(x)) return x; return doc;
    }
    #check(n, o) {
      if (!n || typeof n.nodeType !== 'number') throw new TypeError("Failed to execute 'setStart' on 'Range': parameter 1 is not of type 'Node'.");
      if (n.nodeType === 10) throw err('The node provided is a doctype.', 'InvalidNodeTypeError');
      if (o > lenOf(n) || o < 0) throw err('The offset ' + o + ' is larger than the node\'s length (' + lenOf(n) + ').', 'IndexSizeError');
    }
    setStart(n, o) { o = o >>> 0; this.#check(n, o); this.#sc = n; this.#so = o; if (rootOf(n) !== rootOf(this.#ec) || compare(n, o, this.#ec, this.#eo) > 0) { this.#ec = n; this.#eo = o; } }
    setEnd(n, o) { o = o >>> 0; this.#check(n, o); this.#ec = n; this.#eo = o; if (rootOf(n) !== rootOf(this.#sc) || compare(n, o, this.#sc, this.#so) < 0) { this.#sc = n; this.#so = o; } }
    setStartBefore(n) { this.setStart(n.parentNode, indexOf(n)); } setStartAfter(n) { this.setStart(n.parentNode, indexOf(n) + 1); }
    setEndBefore(n) { this.setEnd(n.parentNode, indexOf(n)); } setEndAfter(n) { this.setEnd(n.parentNode, indexOf(n) + 1); }
    selectNode(n) { const p = n.parentNode; if (!p) throw err('The given Node has no parent.', 'InvalidNodeTypeError'); const i = indexOf(n); this.#sc = this.#ec = p; this.#so = i; this.#eo = i + 1; }
    selectNodeContents(n) { if (n.nodeType === 10) throw err('The node provided is a doctype.', 'InvalidNodeTypeError'); this.#sc = this.#ec = n; this.#so = 0; this.#eo = lenOf(n); }
    collapse(toStart) { if (toStart) { this.#ec = this.#sc; this.#eo = this.#so; } else { this.#sc = this.#ec; this.#so = this.#eo; } }
    cloneRange() { const r = new Range(); r.setStart(this.#sc, this.#so); r.setEnd(this.#ec, this.#eo); return r; }
    detach() {}
    compareBoundaryPoints(how, other) {
      const [a, ao, b, bo] = how === 0 ? [this.#sc, this.#so, other.startContainer, other.startOffset] : how === 1 ? [this.#ec, this.#eo, other.startContainer, other.startOffset]
        : how === 2 ? [this.#ec, this.#eo, other.endContainer, other.endOffset] : [this.#sc, this.#so, other.endContainer, other.endOffset];
      return compare(a, ao, b, bo);
    }
    comparePoint(n, o) { if (compare(n, o, this.#sc, this.#so) < 0) return -1; if (compare(n, o, this.#ec, this.#eo) > 0) return 1; return 0; }
    isPointInRange(n, o) { return rootOf(n) === rootOf(this.#sc) && this.comparePoint(n, o) === 0; }
    intersectsNode(n) { const p = n.parentNode; if (!p) return true; const i = indexOf(n); return compare(p, i, this.#ec, this.#eo) < 0 && compare(p, i + 1, this.#sc, this.#so) > 0; }
    createContextualFragment(html) { const t = doc.createElement('template'); t.innerHTML = String(html); return t.content; }
    toString() {
      if (this.#sc === this.#ec && isChar(this.#sc)) return this.#sc.data.substring(this.#so, this.#eo);
      let out = '';
      const walk = (n) => {
        if (n.nodeType === 3) {
          const from = n === this.#sc ? this.#so : 0, to = n === this.#ec ? this.#eo : n.data.length;
          if (to > from) out += n.data.substring(from, to);
        }
        for (let c = n.firstChild; c; c = c.nextSibling) {
          if (this.#inside(c)) walk(c);
        }
      };
      walk(this.commonAncestorContainer);
      return out;
    }
    #inside(n) {   // does the node (or part of it) lie between the boundary points
      const p = n.parentNode, i = indexOf(n);
      return compare(p, i, this.#ec, this.#eo) < 0 && compare(p, i + 1, this.#sc, this.#so) > 0 || n === this.#sc || n === this.#ec || n.contains(this.#sc) || n.contains(this.#ec);
    }
    insertNode(n) {
      const sc = this.#sc;
      if (sc.nodeType === 3) { const tail = doc.createTextNode(sc.data.slice(this.#so)); sc.data = sc.data.slice(0, this.#so); sc.parentNode.insertBefore(tail, sc.nextSibling); sc.parentNode.insertBefore(n, tail); }
      else sc.insertBefore(n, sc.childNodes[this.#so] || null);
    }
    #same() { if (this.#sc !== this.#ec) throw err('Ranges across different containers are not supported.', 'NotSupportedError'); }
    deleteContents() {
      if (this.collapsed) return;
      if (this.#sc === this.#ec) {
        if (isChar(this.#sc)) this.#sc.deleteData ? this.#sc.deleteData(this.#so, this.#eo - this.#so) : (this.#sc.data = this.#sc.data.slice(0, this.#so) + this.#sc.data.slice(this.#eo));
        else { const kids = Array.from(this.#sc.childNodes).slice(this.#so, this.#eo); kids.forEach((k) => k.remove()); }
        this.#eo = this.#so;
      } else this.#same();
    }
    extractContents() {
      const f = doc.createDocumentFragment(); if (this.collapsed) return f;
      this.#same();
      if (isChar(this.#sc)) { f.append(this.#sc.data.substring(this.#so, this.#eo)); this.deleteContents(); }
      else { Array.from(this.#sc.childNodes).slice(this.#so, this.#eo).forEach((k) => f.appendChild(k)); this.#eo = this.#so; }
      return f;
    }
    cloneContents() {
      const f = doc.createDocumentFragment(); if (this.collapsed) return f;
      this.#same();
      if (isChar(this.#sc)) f.append(this.#sc.data.substring(this.#so, this.#eo));
      else Array.from(this.#sc.childNodes).slice(this.#so, this.#eo).forEach((k) => f.appendChild(k.cloneNode(true)));
      return f;
    }
    surroundContents(p) { const f = this.extractContents(); this.insertNode(p); p.appendChild(f); this.selectNode(p); }
    getBoundingClientRect() { return g.DOMRect ? new g.DOMRect(0, 0, 0, 0) : { x: 0, y: 0, width: 0, height: 0, top: 0, left: 0, right: 0, bottom: 0 }; }
    getClientRects() { return []; }
  }
  class Selection {
    #r = null;
    get rangeCount() { return this.#r ? 1 : 0; }
    get isCollapsed() { return !this.#r || this.#r.collapsed; }
    get type() { return !this.#r ? 'None' : this.#r.collapsed ? 'Caret' : 'Range'; }
    get anchorNode() { return this.#r ? this.#r.startContainer : null; } get anchorOffset() { return this.#r ? this.#r.startOffset : 0; }
    get focusNode() { return this.#r ? this.#r.endContainer : null; } get focusOffset() { return this.#r ? this.#r.endOffset : 0; }
    getRangeAt(i) { if (!this.#r || i !== 0) throw err('Index or size is negative or greater than the allowed amount', 'IndexSizeError'); return this.#r; }
    addRange(r) { if (!this.#r) this.#r = r; }
    removeRange(r) { if (this.#r === r) this.#r = null; }
    removeAllRanges() { this.#r = null; } empty() { this.#r = null; }
    collapse(n, o = 0) { if (n === null) { this.#r = null; return; } const r = new Range(); r.setStart(n, o); r.collapse(true); this.#r = r; }
    setPosition(n, o) { this.collapse(n, o); }
    selectAllChildren(n) { const r = new Range(); r.selectNodeContents(n); this.#r = r; }
    containsNode() { return false; }
    toString() { return this.#r ? this.#r.toString() : ''; }
  }
  const sel = new Selection();
  def(g, { Range, Selection, AbstractRange: Range });
  const dp = Object.getPrototypeOf(doc);
  def(dp, { createRange() { return new Range(); }, getSelection() { return sel; } });
  def(g, { getSelection() { return sel; } });
})(globalThis);
