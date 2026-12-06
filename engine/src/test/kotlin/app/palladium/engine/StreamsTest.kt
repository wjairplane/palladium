package app.palladium.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Streams Standard: shape (what pages and fingerprinting scripts see) and behaviour of ReadableStream, WritableStream, TransformStream and the text streams. */
class StreamsTest {
    @Test fun shapeMatchesChrome() {
        val o = PageRun.lines("""
            var names = ['ReadableStream','ReadableStreamDefaultReader','ReadableStreamBYOBReader','ReadableStreamDefaultController','ReadableByteStreamController','WritableStream','WritableStreamDefaultWriter','WritableStreamDefaultController','TransformStream','TransformStreamDefaultController','CountQueuingStrategy','ByteLengthQueuingStrategy','TextEncoderStream','TextDecoderStream'];
            print(names.map(function (n) { return typeof window[n]; }).join(' '));
            print([ReadableStream.length, WritableStream.length, TransformStream.length, CountQueuingStrategy.length, ReadableStream.name].join(' '));
            print(Object.prototype.toString.call(new ReadableStream()) + ' ' + Object.prototype.toString.call(new TransformStream()));
            print(Function.prototype.toString.call(ReadableStream) + ' | ' + Function.prototype.toString.call(ReadableStream.prototype.getReader));
            print(Object.keys(ReadableStream.prototype).join(','));
            print(Object.getOwnPropertyDescriptor(ReadableStream.prototype, 'locked').enumerable + ' ' + typeof Object.getOwnPropertyDescriptor(ReadableStream.prototype, 'locked').get);
            try { ReadableStream.prototype.getReader.call({}) } catch (e) { print(e.name + ': ' + e.message) }
            try { new ReadableStreamDefaultController() } catch (e) { print(e.name + ': ' + e.message) }
            print(typeof ReadableStream.prototype[Symbol.asyncIterator] + ' ' + (ReadableStream.prototype.values === ReadableStream.prototype[Symbol.asyncIterator]));
        """, "", hops = 600)
        assertEquals("function function function function function function function function function function function function function function", o[0])
        assertEquals("0 0 0 1 ReadableStream", o[1])
        assertEquals("[object ReadableStream] [object TransformStream]", o[2])
        assertEquals("function ReadableStream() { [native code] } | function getReader() { [native code] }", o[3])
        assertEquals("locked,cancel,getReader,pipeThrough,pipeTo,tee,values", o[4])
        assertEquals("true function", o[5])
        assertEquals("TypeError: Illegal invocation", o[6])
        assertEquals("TypeError: Illegal constructor", o[7])
        assertEquals("function true", o[8])
    }

    @Test fun readableStreamQueueAndReader() {
        val o = PageRun.lines("""
            var log = [];
            var rs = new ReadableStream({ start: function (c) { c.enqueue('a'); c.enqueue('b'); c.close(); } });
            print(rs.locked); var r = rs.getReader(); print(rs.locked);
            try { rs.getReader() } catch (e) { print(e.name) }
            r.read().then(function (x) { print(JSON.stringify(x)); return r.read(); }).then(function (x) { print(JSON.stringify(x)); return r.read(); }).then(function (x) { print(JSON.stringify(x)); return r.closed; }).then(function (v) { print('closed ' + v); r.releaseLock(); print(rs.locked); });
        """, "", hops = 600)
        assertEquals(listOf("false", "true", "TypeError", """{"value":"a","done":false}""", """{"value":"b","done":false}""", """{"done":true}""", "closed undefined", "false"), o)
    }

    @Test fun pullBackpressureCancelAndErrors() {
        val o = PageRun.lines("""
            var pulls = 0, cancelled = null;
            var rs = new ReadableStream({ pull: function (c) { pulls++; c.enqueue(pulls); }, cancel: function (r) { cancelled = r; } }, { highWaterMark: 2 });
            var r = rs.getReader();
            r.read().then(function (x) { print('v' + x.value); return r.cancel('why'); }).then(function () { print('cancelled ' + cancelled); return r.read(); }).then(function (x) { print(JSON.stringify(x)); });
            var bad = new ReadableStream({ start: function (c) { c.error(new Error('boom')); } });
            bad.getReader().read().then(function () { print('no'); }, function (e) { print('rejected ' + e.message); });
            var c2 = new ReadableStream({ start: function (c) { try { c.enqueue(1); c.close(); c.enqueue(2); } catch (e) { print(e.name); } } });
            print(new CountQueuingStrategy({ highWaterMark: 3 }).highWaterMark + ' ' + new ByteLengthQueuingStrategy({ highWaterMark: 4 }).size(new Uint8Array(5)));
            var sized = new ReadableStream({ start: function (c) { print('desired ' + c.desiredSize); c.enqueue('xx'); print('desired ' + c.desiredSize); } }, { highWaterMark: 5, size: function (ch) { return ch.length; } });
        """, "", hops = 600)
        assertTrue(o.contains("TypeError"), o.toString())
        assertTrue(o.contains("3 5"), o.toString())
        assertTrue(o.contains("desired 5") && o.contains("desired 3"), o.toString())
        assertTrue(o.contains("v1"), o.toString())
        assertTrue(o.contains("cancelled why"), o.toString())
        assertTrue(o.contains("""{"done":true}"""), o.toString())
        assertTrue(o.contains("rejected boom"), o.toString())
    }

    @Test fun teePipeAndIteration() {
        val o = PageRun.lines("""
            var src = function () { return new ReadableStream({ start: function (c) { c.enqueue(1); c.enqueue(2); c.close(); } }); };
            var pair = src().tee();
            Promise.all([pair[0].getReader().read(), pair[1].getReader().read()]).then(function (xs) { print('tee ' + xs.map(function (x) { return x.value; }).join(',')); });
            var got = []; var ws = new WritableStream({ write: function (ch) { got.push(ch); }, close: function () { got.push('closed'); } });
            src().pipeTo(ws).then(function () { print('piped ' + got.join(',')); });
            (async function () { var out = []; for await (var v of src()) out.push(v); print('iter ' + out.join(',')); var from = []; for await (var w of ReadableStream.from([7, 8])) from.push(w); print('from ' + from.join(',')); })();
            src().pipeThrough(new TransformStream({ transform: function (ch, c) { c.enqueue(ch * 10); } })).getReader().read().then(function (x) { print('through ' + x.value); });
        """, "", hops = 600)
        for (want in listOf("tee 1,1", "piped 1,2,closed", "iter 1,2", "from 7,8", "through 10")) assertTrue(o.contains(want), "$want in $o")
    }

    @Test fun writableAndTransformStreams() {
        val o = PageRun.lines("""
            var order = [];
            var ws = new WritableStream({ write: function (ch) { order.push('w' + ch); }, close: function () { order.push('close'); } }, { highWaterMark: 1 });
            var w = ws.getWriter(); print(ws.locked + ' ' + w.desiredSize);
            w.write('a'); w.write('b'); w.close().then(function () { print(order.join(',')); return w.closed; }).then(function () { print('closed'); });
            try { ws.getWriter() } catch (e) { print(e.name) }
            var ts = new TransformStream({ transform: function (ch, c) { c.enqueue(ch.toUpperCase()); }, flush: function (c) { c.enqueue('END'); } });
            var tw = ts.writable.getWriter(), tr = ts.readable.getReader();
            tw.write('x'); tw.close();
            var res = []; (function pump() { return tr.read().then(function (x) { if (x.done) { print('ts ' + res.join(',')); return; } res.push(x.value); return pump(); }); })();
            var aborted = null; var ws2 = new WritableStream({ abort: function (r) { aborted = r; } });
            ws2.abort('stop').then(function () { print('abort ' + aborted); });
            var failing = new WritableStream({ write: function () { throw new Error('nope'); } }); var fw = failing.getWriter();
            fw.write(1).then(function () { print('no'); }, function (e) { print('write rejected ' + e.message); });
        """, "", hops = 600)
        for (want in listOf("false 1".replace("false", "true"), "TypeError", "w a,w b".replace("w a,w b", "wa,wb,close"), "closed", "ts X,END", "abort stop", "write rejected nope")) assertTrue(o.contains(want), "$want in $o")
    }

    @Test fun textStreamsAndResponseBody() {
        val o = PageRun.lines("""
            var enc = new TextEncoderStream(); print(enc.encoding + ' ' + (enc.readable instanceof ReadableStream) + ' ' + (enc.writable instanceof WritableStream));
            var w = enc.writable.getWriter(); w.write('hé'); w.close();
            enc.readable.getReader().read().then(function (x) { print('enc ' + Array.from(x.value).join(',')); });
            var dec = new TextDecoderStream(); var dw = dec.writable.getWriter(); var bytes = new TextEncoder().encode('héllo');
            dw.write(bytes.slice(0, 2)); dw.write(bytes.slice(2)); dw.close();
            var parts = []; (function pump(r) { return r.read().then(function (x) { if (x.done) { print('dec ' + parts.join('|')); return; } parts.push(x.value); return pump(r); }); })(dec.readable.getReader());
            var resp = new Response('hello'); print(typeof resp.body + ' ' + (resp.body instanceof ReadableStream) + ' ' + (new Response(null).body));
            resp.body.getReader().read().then(function (x) { print('body ' + x.value.length + ' ' + resp.bodyUsed); });
        """, "", hops = 600)
        assertEquals("utf-8 true true", o[0])
        for (want in listOf("enc 104,195,169", "dec h|éllo", "object true null", "body 5 true")) assertTrue(o.contains(want), "$want in $o")
    }
}
