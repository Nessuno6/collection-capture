package com.nessuno6.collectioncapture

import com.nessuno6.collectioncapture.updater.GitHubUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionCaptureUnitTest {
    @Test
    fun semverCheckWorks() {
        assertTrue(GitHubUpdater.isNewerVersion("v1.0.1", "1.0.0"))
        assertFalse(GitHubUpdater.isNewerVersion("1.0.0", "1.0.0"))
    }

    @Test
    fun browserUrlNormalizationWorks() {
        assertEquals(
            "https://reddit.com/r/LocalLLaMA/comments/abc",
            ActiveUrlExtractor.normalizeBrowserUrl("reddit.com/r/LocalLLaMA/comments/abc"),
        )
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            ActiveUrlExtractor.normalizeBrowserUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
        )
        assertEquals("", ActiveUrlExtractor.normalizeBrowserUrl("Search or type URL"))
        assertEquals("", ActiveUrlExtractor.normalizeBrowserUrl("chrome://newtab"))
    }

    @Test
    fun directUrlExtractionWorks() {
        assertEquals(
            "https://youtu.be/abc123XYZ",
            ActiveUrlExtractor.extractDirectUrl("Watch this https://youtu.be/abc123XYZ."),
        )
        assertTrue(ActiveUrlExtractor.isAddressBarId("url_bar"))
        assertTrue(ActiveUrlExtractor.isAddressBarId("location_bar_edit_text"))
    }
}
