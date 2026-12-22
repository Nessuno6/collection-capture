package com.nessuno6.collectioncapture

import com.nessuno6.collectioncapture.updater.GitHubUpdater
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionCaptureUnitTest {
    @Test
    fun semverCheckWorks() {
        assertTrue(GitHubUpdater.isNewerVersion("v1.0.1", "1.0.0"))
        assertFalse(GitHubUpdater.isNewerVersion("1.0.0", "1.0.0"))
    }
}
