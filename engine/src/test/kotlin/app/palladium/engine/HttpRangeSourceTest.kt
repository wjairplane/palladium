package app.palladium.engine

import app.palladium.engine.media.HttpRangeSource
import app.palladium.engine.net.HttpClient
import app.palladium.engine.net.Response
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

class HttpRangeSourceTest {
    private val url = "https://example.test/video"
    private val mib = 1024 * 1024
    private val file = ByteArray(2 * mib + 321) { (it xor (it shr 18)).toByte() }

    private fun verifyBytes(source: HttpRangeSource, file: ByteArray = this.file) {
        val out = ByteArray(file.size)
        var p = 0
        while (p < out.size) {
            val n = source.read(p.toLong(), out, p, out.size - p)
            assertTrue(n > 0)
            p += n
        }
        assertContentEquals(file, out)
        assertContentEquals(longArrayOf(0, file.size.toLong()), source.cached().single())
        assertEquals(-1, source.read(p.toLong(), out, 0, 1))
    }

    @Test fun extractionAndTailCanStartBeforeTheRestOfTheFirstMiB() {
        val http = HttpClient()
        val ranges = CopyOnWriteArrayList<String>()
        val tail = CountDownLatch(1)
        http.replay = { req ->
            val range = req.headers.getValue("Range")
            ranges.add(range)
            val start = range.substringAfter('=').substringBefore('-').toInt()
            val end = minOf(range.substringAfter('-').toInt(), file.lastIndex)
            if (start == 2 * mib) tail.countDown()
            Response(req.url, 206, mapOf("Content-Range" to listOf("bytes $start-$end/${file.size}")), file.copyOfRange(start, end + 1))
        }
        val source = HttpRangeSource.open(http, url, null)
        try {
            assertTrue(tail.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("bytes=0-262143", "bytes=2097152-3145727"), ranges.toList())
            source.prefetch(0, mib.toLong())
            verifyBytes(source)
            assertEquals(listOf("bytes=262144-1048575", "bytes=1048576-2097151"), ranges.drop(2))
        } finally { source.close() }
    }

    @Test fun endIndexIsAvailableWithoutFetchingTheWholeLastBlock() {
        val data = ByteArray(3 * mib) { (it xor (it shr 18)).toByte() }
        val http = HttpClient()
        val ranges = CopyOnWriteArrayList<String>()
        val tailStart = data.size - 128 * 1024
        http.replay = { req ->
            val range = req.headers.getValue("Range")
            ranges.add(range)
            val start = range.substringAfter('=').substringBefore('-').toInt()
            val end = range.substringAfter('-').toInt()
            Response(req.url, 206, mapOf("Content-Range" to listOf("bytes $start-$end/${data.size}")), data.copyOfRange(start, end + 1))
        }
        val source = HttpRangeSource.open(http, url, null)
        try {
            val out = ByteArray(1)
            assertEquals(1, source.read(data.lastIndex.toLong(), out, 0, 1))
            assertEquals(data.last(), out[0])
            assertEquals(listOf("bytes=0-262143", "bytes=$tailStart-${data.lastIndex}"), ranges.toList())
            verifyBytes(source, data)
            assertEquals(data.size.toLong(), source.bytesFetched)
            assertEquals("bytes=${2 * mib}-${tailStart - 1}", ranges.last())
        } finally { source.close() }
    }

    @Test fun playbackPipelinesTheSecondMiBWhileTheFirstIsPending() {
        val http = HttpClient()
        val pending = CountDownLatch(2)
        val resume = CountDownLatch(1)
        val ranges = CopyOnWriteArrayList<String>()
        http.replay = { req ->
            val range = req.headers.getValue("Range")
            ranges.add(range)
            val start = range.substringAfter('=').substringBefore('-').toInt()
            val end = minOf(range.substringAfter('-').toInt(), file.lastIndex)
            if (start == mib / 4 || start == mib) {
                pending.countDown()
                resume.await(10, TimeUnit.SECONDS)
            }
            Response(req.url, 206, mapOf("Content-Range" to listOf("bytes $start-$end/${file.size}")), file.copyOfRange(start, end + 1))
        }
        val source = HttpRangeSource.open(http, url, null)
        try {
            source.prefetch(0, file.size.toLong())
            assertTrue(pending.await(5, TimeUnit.SECONDS))
            resume.countDown()
            verifyBytes(source)
            assertEquals(4, ranges.size)
            assertEquals(file.size.toLong(), source.bytesFetched)
        } finally { resume.countDown(); source.close() }
    }

    @Test fun playbackKeepsTwoRangesInFlightAfterStartupAndTailReads() {
        val size = 8 * mib
        val tail = size - 128 * 1024
        val http = HttpClient()
        val firstRanges = CountDownLatch(2)
        val resumeFirst = CountDownLatch(1)
        val laterRanges = CountDownLatch(2)
        val resume = CountDownLatch(1)
        val starts = CopyOnWriteArrayList<Int>()
        http.replay = { req ->
            val range = req.headers.getValue("Range")
            val start = range.substringAfter('=').substringBefore('-').toInt()
            val end = minOf(range.substringAfter('-').toInt(), size - 1)
            starts.add(start)
            if (start == mib / 4 || start == mib) {
                firstRanges.countDown()
                resumeFirst.await(10, TimeUnit.SECONDS)
            }
            if (start == 2 * mib || start == 3 * mib) {
                laterRanges.countDown()
                resume.await(10, TimeUnit.SECONDS)
            }
            Response(req.url, 206, mapOf("Content-Range" to listOf("bytes $start-$end/$size")), ByteArray(end - start + 1) { (start / mib).toByte() })
        }
        val source = HttpRangeSource.open(http, url, null)
        try {
            val out = ByteArray(1)
            source.prefetch(0, size.toLong())
            assertTrue(firstRanges.await(5, TimeUnit.SECONDS))
            assertEquals(1, source.read(tail.toLong(), out, 0, 1))
            assertEquals(7, out[0].toInt())
            resumeFirst.countDown()
            assertTrue(laterRanges.await(5, TimeUnit.SECONDS))
            assertEquals(setOf(0, mib / 4, mib, 2 * mib, 3 * mib, tail), starts.toSet())
            resume.countDown()
            assertEquals(1, source.read((3 * mib).toLong(), out, 0, 1))
            assertEquals(3, out[0].toInt())
            assertEquals(1, starts.count { it == 3 * mib })
        } finally { resumeFirst.countDown(); resume.countDown(); source.close() }
    }

    @Test fun playbackAdvancesReadAheadWhenConsumptionReachesTheWindowEnd() {
        val size = 32 * mib
        val http = HttpClient()
        val outsideWindow = CountDownLatch(1)
        val starts = CopyOnWriteArrayList<Int>()
        http.replay = { req ->
            val range = req.headers.getValue("Range")
            val start = range.substringAfter('=').substringBefore('-').toInt()
            val end = minOf(range.substringAfter('-').toInt(), size - 1)
            starts.add(start)
            if (start == 6 * mib) outsideWindow.countDown()
            Response(req.url, 206, mapOf("Content-Range" to listOf("bytes $start-$end/$size")), ByteArray(end - start + 1))
        }
        val source = HttpRangeSource.open(http, url, null)
        try {
            val out = ByteArray(1)
            source.prefetch(0, 6L * mib)
            assertEquals(1, source.read((4 * mib).toLong(), out, 0, 1))
            assertTrue(outsideWindow.await(5, TimeUnit.SECONDS))
            assertEquals(1, starts.count { it == 4 * mib })
        } finally { source.close() }
    }

    @Test fun wholeFileFallbackRetainsBothSidesOfSplit() {
        val http = HttpClient()
        http.replay = { req -> Response(req.url, 200, emptyMap(), file) }
        val source = HttpRangeSource.open(http, url, null)
        try {
            verifyBytes(source)
            assertEquals(1, source.requests)
        } finally { source.close() }
    }
}
