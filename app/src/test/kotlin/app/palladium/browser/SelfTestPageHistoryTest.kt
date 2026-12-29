package app.palladium.browser

import app.palladium.engine.layout.FixedMeasurer
import app.palladium.engine.layout.ImageInfo
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.Page
import app.palladium.engine.page.Platform
import org.junit.Assert.assertEquals
import org.junit.Test

class SelfTestPageHistoryTest {
    private val platform = object : Platform {
        override val measurer = FixedMeasurer
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
    }

    @Test fun reportsEarlierPageAndDocumentSeparatelyFromSamePage() {
        val history = SelfTestPageHistory()
        val http = HttpClient()
        val first = Page(platform, http)
        val second = Page(platform, http)
        try {
            assertEquals("earlier steps with uncleared weak refs (page none | document none | realm none); earlier steps with the same page none", history.record(1, first))
            assertEquals("earlier steps with uncleared weak refs (page none | document none | realm none); earlier steps with the same page 1", history.record(2, first))
            assertEquals("earlier steps with uncleared weak refs (page 1, 2 | document 1, 2 | realm none); earlier steps with the same page none", history.record(3, second))
        } finally {
            first.shutdown()
            second.shutdown()
        }
    }
}
