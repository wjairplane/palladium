package app.palladium.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The WebRTC interface objects: constructors, prototype chains, descriptions and the (empty) ICE gathering of a browser with no network. */
class WebRtcShapeTest {
    @Test fun interfacesExistWithChromesShape() {
        val o = PageRun.lines("""
            var n = ['RTCPeerConnection','RTCSessionDescription','RTCIceCandidate','RTCDataChannel','RTCPeerConnectionIceEvent','RTCDataChannelEvent','RTCCertificate','RTCRtpSender','RTCRtpReceiver','RTCRtpTransceiver','RTCDtlsTransport','RTCIceTransport','RTCSctpTransport','RTCStatsReport'];
            print(n.map(function (k) { return typeof window[k]; }).join(' '));
            print((RTCPeerConnection.prototype instanceof EventTarget) + ' ' + (RTCDataChannel.prototype instanceof EventTarget) + ' ' + (RTCPeerConnectionIceEvent.prototype instanceof Event) + ' ' + (webkitRTCPeerConnection === RTCPeerConnection));
            print(Function.prototype.toString.call(RTCPeerConnection) + ' ' + Function.prototype.toString.call(RTCPeerConnection.prototype.createDataChannel) + ' ' + Object.prototype.toString.call(new RTCPeerConnection()));
            print(RTCPeerConnection.prototype.createOffer.length + ' ' + RTCPeerConnection.prototype.createDataChannel.length + ' ' + RTCPeerConnection.length);
            try { new RTCDataChannel() } catch (e) { print(e.name + ': ' + e.message) }
            try { new RTCPeerConnection({ iceServers: [{ urls: 'bogus' }] }) } catch (e) { print(e.name) }
            print(JSON.stringify(RTCRtpSender.getCapabilities('audio').codecs[0]) + ' ' + RTCRtpSender.getCapabilities('x'));
        """, "", hops = 100)
        assertEquals("function function function function function function function function function function function function function function", o[0])
        assertEquals("true true true true", o[1])
        assertEquals("function RTCPeerConnection() { [native code] } function createDataChannel() { [native code] } [object RTCPeerConnection]", o[2])
        assertEquals("0 1 0", o[3])
        assertEquals("TypeError: Illegal constructor", o[4])
        assertEquals("SyntaxError", o[5])
        assertTrue(o[6].startsWith("""{"mimeType":"audio/opus","clockRate":48000,"channels":2""") && o[6].endsWith(" null"), o[6])
    }

    @Test fun offerGatheringAndStates() {
        val o = PageRun.lines("""
            var pc = new RTCPeerConnection({ iceServers: [{ urls: 'stun:stun.example.test:3478' }] });
            print([pc.signalingState, pc.iceGatheringState, pc.iceConnectionState, pc.connectionState, String(pc.localDescription), pc.getConfiguration().iceServers.length].join(' '));
            var dc = pc.createDataChannel('x', { ordered: false }); print([dc.label, dc.ordered, dc.readyState, dc.binaryType, dc.bufferedAmount, String(dc.id)].join(' '));
            var events = [];
            pc.onicecandidate = function (e) { events.push('cand ' + e.candidate + ' ' + (e instanceof RTCPeerConnectionIceEvent)); };
            pc.addEventListener('icegatheringstatechange', function () { events.push('gather ' + pc.iceGatheringState); });
            pc.createOffer().then(function (offer) {
                print(offer.type + ' ' + /^v=0/.test(offer.sdp) + ' ' + /m=application 9 UDP\/DTLS\/SCTP webrtc-datachannel/.test(offer.sdp) + ' ' + /a=fingerprint:sha-256 /.test(offer.sdp) + ' ' + (offer instanceof RTCSessionDescription));
                return pc.setLocalDescription(offer);
            }).then(function () {
                print(pc.signalingState + ' ' + pc.localDescription.type + ' ' + (pc.localDescription instanceof RTCSessionDescription));
                setTimeout(function () { print(events.join(' | ')); print(pc.iceGatheringState); pc.close(); print(pc.signalingState + ' ' + pc.connectionState); document.documentElement.setAttribute('data-out', __o.join('\n')); }, 20);
            });
            try { dc.send('x') } catch (e) { print(e.name) }
        """, "", hops = 100)
        assertEquals("stable new new new null 1", o[0])
        assertEquals("x false connecting blob 0 null", o[1])
        assertEquals("InvalidStateError", o[2])
        assertEquals("offer true true true false", o[3])   // createOffer gives a plain RTCSessionDescriptionInit, as Chrome does
        assertEquals("have-local-offer offer true", o[4])
        assertEquals("gather gathering | cand null true | gather complete", o[5])
        assertEquals("complete", o[6])
        assertEquals("closed closed", o[7])
    }

    @Test fun sessionDescriptionAndCandidateObjects() {
        val o = PageRun.lines("""
            var d = new RTCSessionDescription({ type: 'offer', sdp: 'v=0' }); print(d.type + ' ' + d.sdp + ' ' + JSON.stringify(d));
            try { new RTCSessionDescription({ type: 'nope' }) } catch (e) { print(e.name) }
            var c = new RTCIceCandidate({ candidate: 'candidate:1 1 udp 1 1.2.3.4 5 typ host', sdpMid: '0', sdpMLineIndex: 0 }); print(c.candidate.length > 0 && c.sdpMid + c.sdpMLineIndex);
            var pc = new RTCPeerConnection(); pc.addIceCandidate(c).catch(function (e) { print(e.name); });
            pc.setRemoteDescription({ type: 'offer', sdp: 'garbage' }).catch(function (e) { print(e.name); });
        """, "", hops = 100)
        assertEquals("offer v=0 {\"type\":\"offer\",\"sdp\":\"v=0\"}", o[0])
        assertEquals("TypeError", o[1])
        assertEquals("00", o[2])
        assertTrue(o.contains("InvalidStateError") && o.contains("InvalidAccessError"), o.toString())
    }
}
