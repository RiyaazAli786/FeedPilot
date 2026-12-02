package com.feedpilot.client.common

import org.junit.Assert.assertEquals
import org.junit.Test

class GalleryImageSaverTest {

    @Test
    fun `resolveMimeAndExtension detects png, webp, and defaults to jpeg`() {
        assertEquals("image/png" to "png", GalleryImageSaver.resolveMimeAndExtension("image/png", "https://cdn.example/pic"))
        assertEquals("image/webp" to "webp", GalleryImageSaver.resolveMimeAndExtension("", "https://cdn.example/pic.webp?size=1"))
        assertEquals("image/jpeg" to "jpg", GalleryImageSaver.resolveMimeAndExtension("image/jpeg", "https://cdn.example/pic.jpg"))
        assertEquals("image/jpeg" to "jpg", GalleryImageSaver.resolveMimeAndExtension("", "https://cdn.example/pic"))
    }
}
