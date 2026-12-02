// WebRTC interface objects pages probe (Cloudflare's challenge, fingerprinting scripts, video-call feature checks): RTCPeerConnection, RTCSessionDescription,
// RTCIceCandidate, RTCDataChannel, RTCPeerConnectionIceEvent, RTCDataChannelEvent, RTCCertificate, RTCRtpSender/Receiver/Transceiver, RTCSctpTransport,
// RTCDtlsTransport, RTCIceTransport, RTCStatsReport. There is NO media or network stack behind them: a peer connection creates offers and answers
// (descriptions with a data-channel section and a DTLS fingerprint), keeps its signalling state, and finishes ICE gathering at once with no candidates, as
// a browser on a machine with no usable network interface does. A connection never reaches "connected"; data channels stay "connecting".
(function (g) {
  'use strict';
  if (g.RTCPeerConnection || !g.EventTarget) return;
  const def = (o, k, v) => Object.defineProperty(o, k, { value: v, writable: true, configurable: true, enumerable: false });
  const SECRET = {};
  const illegalCtor = (k) => { if (k !== SECRET) throw new TypeError('Illegal constructor'); };
  const idl = (C) => {
    for (const k of Reflect.ownKeys(C.prototype)) { if (k === 'constructor') continue; const d = Object.getOwnPropertyDescriptor(C.prototype, k); d.enumerable = true; Object.defineProperty(C.prototype, k, d); }
    for (const k of Object.getOwnPropertyNames(C)) { if (k === 'length' || k === 'name' || k === 'prototype') continue; const d = Object.getOwnPropertyDescriptor(C, k); d.enumerable = true; Object.defineProperty(C, k, d); }
    Object.defineProperty(C.prototype, Symbol.toStringTag, { value: C.name, configurable: true });
    def(g, C.name, C);
  };
  const P = new WeakMap();
  const st = (o) => { const s = P.get(o); if (!s) throw new TypeError('Illegal invocation'); return s; };
  const dom = (m, n) => new g.DOMException(m, n);
  const hex = (n) => { const a = new Uint8Array(n); g.crypto.getRandomValues(a); return Array.from(a, (b) => b.toString(16).padStart(2, '0')).join(''); };
  const ALLOWED_TYPES = ['offer', 'answer', 'pranswer', 'rollback'];

  class RTCSessionDescription {
    constructor(init) {
      if (arguments.length === 0 || init === null || typeof init !== 'object') throw new TypeError("Failed to construct 'RTCSessionDescription': The provided value is not of type 'RTCSessionDescriptionInit'.");
      if (init.type === undefined && init.sdp === undefined) throw new TypeError("Failed to construct 'RTCSessionDescription': required member type is undefined.");
      if (!ALLOWED_TYPES.includes(init.type)) throw new TypeError("Failed to construct 'RTCSessionDescription': The provided value '" + init.type + "' is not a valid enum value of type RTCSdpType.");
      P.set(this, { type: init.type, sdp: init.sdp === undefined ? '' : String(init.sdp) });
    }
    get type() { return st(this).type; }
    get sdp() { return st(this).sdp; }
    toJSON() { const s = st(this); return { type: s.type, sdp: s.sdp }; }
  }
  class RTCIceCandidate {
    constructor(init = {}) {
      if (init === null || typeof init !== 'object') throw new TypeError("Failed to construct 'RTCIceCandidate': The provided value is not of type 'RTCIceCandidateInit'.");
      if (init.candidate === undefined && init.sdpMid === undefined && init.sdpMLineIndex === undefined) throw new TypeError("Failed to construct 'RTCIceCandidate': sdpMid and sdpMLineIndex are both null.");
      P.set(this, { candidate: init.candidate === undefined ? '' : String(init.candidate), sdpMid: init.sdpMid === undefined ? null : init.sdpMid, sdpMLineIndex: init.sdpMLineIndex === undefined ? null : init.sdpMLineIndex, usernameFragment: init.usernameFragment === undefined ? null : init.usernameFragment });
    }
    get candidate() { return st(this).candidate; }
    get sdpMid() { return st(this).sdpMid; }
    get sdpMLineIndex() { return st(this).sdpMLineIndex; }
    get foundation() { return null; } get component() { return null; } get priority() { return null; } get address() { return null; } get protocol() { return null; }
    get port() { return null; } get type() { return null; } get tcpType() { return null; } get relatedAddress() { return null; } get relatedPort() { return null; }
    get usernameFragment() { return st(this).usernameFragment; }
    toJSON() { const s = st(this); return { candidate: s.candidate, sdpMid: s.sdpMid, sdpMLineIndex: s.sdpMLineIndex, usernameFragment: s.usernameFragment }; }
  }
  class RTCPeerConnectionIceEvent extends g.Event {
    constructor(type, init = {}) { super(type, init); P.set(this, { candidate: init && init.candidate !== undefined ? init.candidate : null }); }
    get candidate() { return st(this).candidate; }
    get url() { st(this); return null; }
  }
  class RTCDataChannelEvent extends g.Event {
    constructor(type, init) {
      if (arguments.length < 2 || init === null || typeof init !== 'object' || !('channel' in init)) throw new TypeError("Failed to construct 'RTCDataChannelEvent': required member channel is undefined.");
      super(type, init); P.set(this, { channel: init.channel });
    }
    get channel() { return st(this).channel; }
  }
  class RTCDataChannel extends g.EventTarget {
    constructor(k, label, opts) {
      illegalCtor(k); super();
      P.set(this, { label, opts, state: 'connecting' });
      this.onopen = null; this.onmessage = null; this.onclose = null; this.onerror = null; this.onclosing = null; this.onbufferedamountlow = null;
      this.binaryType = 'blob'; this.bufferedAmountLowThreshold = 0;
    }
    get label() { return st(this).label; }
    get ordered() { return st(this).opts.ordered !== false; }
    get maxPacketLifeTime() { return st(this).opts.maxPacketLifeTime === undefined ? null : st(this).opts.maxPacketLifeTime; }
    get maxRetransmits() { return st(this).opts.maxRetransmits === undefined ? null : st(this).opts.maxRetransmits; }
    get protocol() { return st(this).opts.protocol === undefined ? '' : String(st(this).opts.protocol); }
    get negotiated() { return !!st(this).opts.negotiated; }
    get id() { return st(this).opts.id === undefined ? null : st(this).opts.id; }
    get priority() { return 'low'; }
    get readyState() { return st(this).state; }
    get bufferedAmount() { st(this); return 0; }
    send(data) { const s = st(this); if (s.state !== 'open') throw dom("Failed to execute 'send' on 'RTCDataChannel': RTCDataChannel.readyState is not 'open'", 'InvalidStateError'); }
    close() { const s = st(this); if (s.state === 'closed') return; s.state = 'closed'; Promise.resolve().then(() => { const e = new g.Event('close'); if (typeof this.onclose === 'function') this.onclose(e); this.dispatchEvent(e); }); }
  }
  for (const n of ['onopen', 'onmessage', 'onclose', 'onerror', 'onclosing', 'onbufferedamountlow']) { const k = '__' + n; Object.defineProperty(RTCDataChannel.prototype, n, { get() { return this[k] === undefined ? null : this[k]; }, set(v) { Object.defineProperty(this, k, { value: v, writable: true, configurable: true, enumerable: false }); }, configurable: true, enumerable: true }); }

  class RTCCertificate {
    constructor(k, expires) { illegalCtor(k); P.set(this, { expires }); }
    get expires() { return st(this).expires; }
    getFingerprints() { st(this); return [{ algorithm: 'sha-256', value: st(this).fp || (st(this).fp = hex(32).replace(/(..)(?!$)/g, '$1:').toUpperCase()) }]; }
  }
  class RTCRtpSender { constructor(k) { illegalCtor(k); } static getCapabilities(kind) { return caps(kind); } get track() { return null; } get transport() { return null; } getParameters() { return { codecs: [], headerExtensions: [], rtcp: {}, encodings: [] }; } setParameters() { return Promise.reject(dom('No sender', 'InvalidStateError')); } getStats() { return Promise.resolve(new RTCStatsReport(SECRET)); } replaceTrack() { return Promise.resolve(); } }
  class RTCRtpReceiver { constructor(k) { illegalCtor(k); } static getCapabilities(kind) { return caps(kind); } get track() { return null; } get transport() { return null; } getParameters() { return { codecs: [], headerExtensions: [], rtcp: {} }; } getContributingSources() { return []; } getSynchronizationSources() { return []; } getStats() { return Promise.resolve(new RTCStatsReport(SECRET)); } }
  class RTCRtpTransceiver { constructor(k) { illegalCtor(k); } get mid() { return null; } get sender() { return null; } get receiver() { return null; } get direction() { return 'sendrecv'; } get currentDirection() { return null; } stop() {} setCodecPreferences() {} }
  class RTCDtlsTransport extends g.EventTarget { constructor(k) { illegalCtor(k); super(); } get iceTransport() { return null; } get state() { return 'new'; } getRemoteCertificates() { return []; } }
  class RTCIceTransport extends g.EventTarget { constructor(k) { illegalCtor(k); super(); } get role() { return 'unknown'; } get component() { return 'rtp'; } get state() { return 'new'; } get gatheringState() { return 'new'; } getLocalCandidates() { return []; } getRemoteCandidates() { return []; } getSelectedCandidatePair() { return null; } getLocalParameters() { return null; } getRemoteParameters() { return null; } }
  class RTCSctpTransport extends g.EventTarget { constructor(k) { illegalCtor(k); super(); } get transport() { return null; } get state() { return 'connecting'; } get maxMessageSize() { return 262144; } get maxChannels() { return null; } }
  class RTCStatsReport { constructor(k) { illegalCtor(k); P.set(this, new Map()); } get size() { return st(this).size; } forEach(cb, thisArg) { st(this).forEach((v, k) => cb.call(thisArg, v, k, this)); } get(k) { return st(this).get(k); } has(k) { return st(this).has(k); } entries() { return st(this).entries(); } keys() { return st(this).keys(); } values() { return st(this).values(); } [Symbol.iterator]() { return st(this).entries(); } }
  const CODECS = { audio: [['audio/opus', 48000, 2, 'minptime=10;useinbandfec=1'], ['audio/G722', 8000, 1], ['audio/PCMU', 8000, 1], ['audio/PCMA', 8000, 1]], video: [['video/VP8', 90000], ['video/VP9', 90000, undefined, 'profile-id=0'], ['video/H264', 90000, undefined, 'level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42001f']] };
  const caps = (kind) => {
    if (kind !== 'audio' && kind !== 'video') return null;
    return { codecs: CODECS[kind].map(([mimeType, clockRate, channels, sdpFmtpLine]) => { const c = { mimeType, clockRate }; if (channels) c.channels = channels; if (sdpFmtpLine) c.sdpFmtpLine = sdpFmtpLine; return c; }), headerExtensions: [] };
  };

  const describe = (pc, type) => {
    const s = P.get(pc);
    const fp = s.cert ? s.cert.getFingerprints()[0].value : (s.fp || (s.fp = hex(32).replace(/(..)(?!$)/g, '$1:').toUpperCase()));
    const lines = ['v=0', 'o=- ' + String(Math.floor(Math.random() * 9e18)) + ' 2 IN IP4 127.0.0.1', 's=-', 't=0 0', 'a=extmap-allow-mixed', 'a=msid-semantic: WMS'];
    if (s.channels > 0) {
      lines.splice(4, 0, 'a=group:BUNDLE 0');
      lines.push('m=application 9 UDP/DTLS/SCTP webrtc-datachannel', 'c=IN IP4 0.0.0.0', 'a=ice-ufrag:' + (s.ufrag || (s.ufrag = hex(2))), 'a=ice-pwd:' + (s.pwd || (s.pwd = hex(12))), 'a=ice-options:trickle', 'a=fingerprint:sha-256 ' + fp, 'a=setup:' + (type === 'offer' ? 'actpass' : 'active'), 'a=mid:0', 'a=sctp-port:5000', 'a=max-message-size:262144');
    }
    return { type, sdp: lines.join('\r\n') + '\r\n' };
  };

  const fire = (pc, ev, handler) => { pc.dispatchEvent(ev); };   // dispatchEvent runs the on<type> handler too

  class RTCPeerConnection extends g.EventTarget {
    constructor(configuration = undefined) {
      super();
      if (configuration !== undefined && configuration !== null && typeof configuration !== 'object') throw new TypeError("Failed to construct 'RTCPeerConnection': The provided value is not of type 'RTCConfiguration'.");
      const cfg = configuration || {};
      let servers = [];
      if (cfg.iceServers !== undefined) {
        for (const sv of cfg.iceServers) {
          if (sv === null || typeof sv !== 'object' || sv.urls === undefined) throw new TypeError("Failed to construct 'RTCPeerConnection': Failed to read the 'iceServers' property from 'RTCConfiguration': Failed to read the 'urls' property from 'RTCIceServer': Required property is missing.");
          const urls = Array.isArray(sv.urls) ? sv.urls : [sv.urls];
          for (const u of urls) if (!/^(stun|stuns|turn|turns):/i.test(String(u))) throw dom("Failed to construct 'RTCPeerConnection': '" + u + "' is not a valid URL.", 'SyntaxError');
          servers.push({ urls: sv.urls, username: sv.username, credential: sv.credential });
        }
      }
      P.set(this, { cfg: Object.assign({ bundlePolicy: 'balanced', iceCandidatePoolSize: 0, iceTransportPolicy: 'all', rtcpMuxPolicy: 'require', iceServers: servers }, cfg, { iceServers: servers }), closed: false, signaling: 'stable', ice: 'new', gathering: 'new', conn: 'new', local: null, remote: null, channels: 0, ufrag: null, pwd: null, fp: null });
      this.onicecandidate = null;
    }
    get canTrickleIceCandidates() { st(this); return null; }
    get connectionState() { return st(this).closed ? 'closed' : st(this).conn; }
    get iceConnectionState() { return st(this).closed ? 'closed' : st(this).ice; }
    get iceGatheringState() { return st(this).gathering; }
    get signalingState() { return st(this).closed ? 'closed' : st(this).signaling; }
    get currentLocalDescription() { return null; } get currentRemoteDescription() { return null; } get pendingLocalDescription() { return null; } get pendingRemoteDescription() { return null; }
    get localDescription() { const s = st(this); return s.local ? new RTCSessionDescription(s.local) : null; }
    get remoteDescription() { const s = st(this); return s.remote ? new RTCSessionDescription(s.remote) : null; }
    get sctp() { st(this); return null; }
    static generateCertificate(alg) { return Promise.resolve(new RTCCertificate(SECRET, Date.now() + 2592000000)); }
    getConfiguration() { return Object.assign({}, st(this).cfg); }
    setConfiguration(c) { const s = st(this); if (s.closed) throw dom("Failed to execute 'setConfiguration' on 'RTCPeerConnection': The RTCPeerConnection's signalingState is 'closed'.", 'InvalidStateError'); Object.assign(s.cfg, c || {}); }
    createDataChannel(label, options = {}) {
      const s = st(this);
      if (arguments.length === 0) throw new TypeError("Failed to execute 'createDataChannel' on 'RTCPeerConnection': 1 argument required, but only 0 present.");
      if (s.closed) throw dom("Failed to execute 'createDataChannel' on 'RTCPeerConnection': The RTCPeerConnection's signalingState is 'closed'.", 'InvalidStateError');
      options = options || {};
      if (options.maxPacketLifeTime !== undefined && options.maxRetransmits !== undefined) throw new TypeError("Failed to execute 'createDataChannel' on 'RTCPeerConnection': Both maxPacketLifeTime and maxRetransmits cannot be set");
      s.channels++;
      return new RTCDataChannel(SECRET, String(label), options);
    }
    createOffer(options = undefined) { const s = st(this); if (s.closed) return Promise.reject(dom("Failed to execute 'createOffer' on 'RTCPeerConnection': The RTCPeerConnection's signalingState is 'closed'.", 'InvalidStateError')); return Promise.resolve(describe(this, 'offer')); }
    createAnswer(options = undefined) { const s = st(this); if (s.closed) return Promise.reject(dom("Failed to execute 'createAnswer' on 'RTCPeerConnection': The RTCPeerConnection's signalingState is 'closed'.", 'InvalidStateError')); if (s.signaling !== 'have-remote-offer' && s.signaling !== 'have-local-pranswer') return Promise.reject(dom("Failed to execute 'createAnswer' on 'RTCPeerConnection': PeerConnection cannot create an answer in a state other than have-remote-offer or have-local-pranswer.", 'InvalidStateError')); return Promise.resolve(describe(this, 'answer')); }
    setLocalDescription(desc = undefined) {
      const s = st(this);
      if (s.closed) return Promise.reject(dom("Failed to execute 'setLocalDescription' on 'RTCPeerConnection': The RTCPeerConnection's signalingState is 'closed'.", 'InvalidStateError'));
      const d = desc === undefined ? describe(this, s.signaling === 'have-remote-offer' ? 'answer' : 'offer') : desc;
      if (d === null || typeof d !== 'object') return Promise.reject(new TypeError("Failed to execute 'setLocalDescription' on 'RTCPeerConnection': The provided value is not of type 'RTCSessionDescriptionInit'."));
      s.local = { type: d.type, sdp: d.sdp === undefined ? '' : String(d.sdp) };
      s.signaling = d.type === 'offer' ? 'have-local-offer' : 'stable';
      if (d.type === 'answer') s.signaling = 'stable';
      Promise.resolve().then(() => { if (s.closed) return; fire(this, new g.Event('signalingstatechange'), 'onsignalingstatechange'); });
      if (s.gathering === 'new') {
        s.gathering = 'gathering';
        setTimeout(() => {
          if (s.closed) return;
          fire(this, new g.Event('icegatheringstatechange'), 'onicegatheringstatechange');
          s.gathering = 'complete';
          // no interface to gather from: the end-of-candidates event comes at once
          fire(this, new RTCPeerConnectionIceEvent('icecandidate', { candidate: null }), 'onicecandidate');
          fire(this, new g.Event('icegatheringstatechange'), 'onicegatheringstatechange');
        }, 0);
      }
      return Promise.resolve();
    }
    setRemoteDescription(desc) {
      const s = st(this);
      if (s.closed) return Promise.reject(dom("Failed to execute 'setRemoteDescription' on 'RTCPeerConnection': The RTCPeerConnection's signalingState is 'closed'.", 'InvalidStateError'));
      if (desc === null || typeof desc !== 'object' || !ALLOWED_TYPES.includes(desc.type)) return Promise.reject(new TypeError("Failed to execute 'setRemoteDescription' on 'RTCPeerConnection': The provided value is not of type 'RTCSessionDescriptionInit'."));
      if (desc.type !== 'rollback' && (typeof desc.sdp !== 'string' || !/^v=0/.test(desc.sdp))) return Promise.reject(dom("Failed to execute 'setRemoteDescription' on 'RTCPeerConnection': Failed to parse SessionDescription. " + String(desc.sdp).split('\n')[0] + " Invalid SDP line.", 'InvalidAccessError'));
      s.remote = { type: desc.type, sdp: desc.sdp || '' };
      s.signaling = desc.type === 'offer' ? 'have-remote-offer' : 'stable';
      Promise.resolve().then(() => { if (!s.closed) fire(this, new g.Event('signalingstatechange'), 'onsignalingstatechange'); });
      return Promise.resolve();
    }
    addIceCandidate(c = undefined) { const s = st(this); if (s.closed) return Promise.reject(dom("Failed to execute 'addIceCandidate' on 'RTCPeerConnection': The RTCPeerConnection's signalingState is 'closed'.", 'InvalidStateError')); if (!s.remote) return Promise.reject(dom("Failed to execute 'addIceCandidate' on 'RTCPeerConnection': The remote description was null", 'InvalidStateError')); return Promise.resolve(); }
    addTrack() { throw dom("Failed to execute 'addTrack' on 'RTCPeerConnection': media tracks are not supported by this browser.", 'NotSupportedError'); }
    addTransceiver() { throw dom("Failed to execute 'addTransceiver' on 'RTCPeerConnection': media is not supported by this browser.", 'NotSupportedError'); }
    removeTrack() { st(this); }
    getSenders() { st(this); return []; } getReceivers() { st(this); return []; } getTransceivers() { st(this); return []; }
    getStats() { st(this); return Promise.resolve(new RTCStatsReport(SECRET)); }
    restartIce() { st(this); }
    close() { const s = st(this); if (s.closed) return; s.closed = true; s.signaling = 'closed'; }
  }
  for (const n of ['onicecandidate', 'onicecandidateerror', 'onsignalingstatechange', 'oniceconnectionstatechange', 'onicegatheringstatechange', 'onconnectionstatechange', 'onnegotiationneeded', 'ondatachannel', 'ontrack']) {
    const k = '__' + n;
    Object.defineProperty(RTCPeerConnection.prototype, n, { get() { return this[k] === undefined ? null : this[k]; }, set(v) { Object.defineProperty(this, k, { value: v, writable: true, configurable: true, enumerable: false }); }, configurable: true, enumerable: true });
  }
  for (const C of [RTCSessionDescription, RTCIceCandidate, RTCPeerConnectionIceEvent, RTCDataChannelEvent, RTCDataChannel, RTCCertificate, RTCRtpSender, RTCRtpReceiver, RTCRtpTransceiver, RTCDtlsTransport, RTCIceTransport, RTCSctpTransport, RTCStatsReport, RTCPeerConnection]) idl(C);
  // Chrome also exposes the prefixed name
  def(g, 'webkitRTCPeerConnection', RTCPeerConnection);
})(globalThis);
