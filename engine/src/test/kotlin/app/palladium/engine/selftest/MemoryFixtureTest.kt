package app.palladium.engine.selftest

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.Platform
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

class MemoryFixtureTest {
    @Test fun localLoadRunsAllFourPassesWithoutNetworkOrSharedFixture() {
        val platform = object : Platform {
            override val measurer = object : TextMeasurer {
                override fun width(text: String, font: FontSpec) = text.length * 8.0
                override fun ascent(font: FontSpec) = 12.0
                override fun descent(font: FontSpec) = 4.0
            }
            override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        }
        val client = HttpClient()
        val finished = CountDownLatch(1)
        val tab = Tab(platform, client, object : TabListener {
            override fun onLoadFinished(tab: Tab) = finished.countDown()
        })
        try {
            tab.javascriptEnabled = true
            tab.deviceWidth = 411.0
            tab.deviceHeight = 785.0
            assertFailsWith<IllegalArgumentException> { tab.load("https://example.org/", localHtml = MemoryFixture::html) }
            tab.load(MemoryFixture.URL, localHtml = MemoryFixture::html)
            assertTrue(finished.await(30, TimeUnit.SECONDS))
            assertEquals(MemoryFixture.URL, tab.url)
            assertEquals("Memory v1: 600 articles, 4 passes", tab.title)
            assertEquals(tab.title, tab.page.doc.getElementById("status")?.textContent)
            assertEquals(600, tab.page.doc.getElementsByTagName("article").count())
            assertEquals(0, client.networkRequests.get())
            assertNull(client.replay)
        } finally { tab.close() }
    }
}
