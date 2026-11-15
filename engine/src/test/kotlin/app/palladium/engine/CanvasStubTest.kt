package app.palladium.engine

import kotlin.test.*

/** `getContext('2d')` answers with a context that draws nothing, so scripts that probe or scribble on a scratch canvas keep running. */
class CanvasStubTest {
    @Test fun aCanvasHasA2dContextThatAcceptsTheUsualCalls() {
        val out = PageRun.lines("""
            var c = document.createElement('canvas'); c.width = 1; c.height = 1;
            var x = c.getContext('2d');
            x.fillStyle = 'rgba(0,0,0,0)'; x.fillRect(0, 0, 1, 1);
            x.save(); x.translate(3, 4); x.scale(2, 2); x.beginPath(); x.arc(1, 1, 5, 0, 7); x.fill(); x.stroke(); x.restore();
            var g = x.createLinearGradient(0, 0, 1, 1); g.addColorStop(0, 'red');
            x.font = '20px serif';
            print(typeof x.fillText + ' ' + (x.canvas === c) + ' ' + (c.getContext('2d') === x) + ' ' + x.fillStyle);
            print(x.measureText('abcd').width);
            var d = x.getImageData(0, 0, 2, 3); print(d.width + 'x' + d.height + ' ' + d.data.length);
            print(c.toDataURL());
            print(x instanceof CanvasRenderingContext2D);
        """)
        assertEquals(listOf("function true true rgba(0,0,0,0)", "40", "2x3 24", "data:,", "true"), out)
    }

    @Test fun otherContextTypesAreNotSupported() {
        assertEquals(listOf("null null"), PageRun.lines("""
            var c = document.createElement('canvas');
            print(c.getContext('webgl') + ' ' + c.getContext('webgl2'));
        """))
    }

    @Test fun onlyCanvasesHaveCanvasMethods() {
        assertEquals(listOf("undefined undefined function function undefined"), PageRun.lines("""
            var d = document.createElement('div'), c = document.createElement('canvas');
            print(typeof d.getContext + ' ' + typeof d.toDataURL + ' ' + typeof c.getContext + ' ' + typeof c.toDataURL + ' ' + typeof OffscreenCanvas);
        """))
    }

    @Test fun toBlobCallsBackWithoutAnImage() {
        assertEquals(listOf("null"), PageRun.lines("""
            document.createElement('canvas').toBlob(function (b) { print(b); });
        """))
    }
}
