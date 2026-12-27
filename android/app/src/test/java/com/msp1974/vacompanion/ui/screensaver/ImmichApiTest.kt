package com.msp1974.vacompanion.ui.screensaver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImmichApiTest {
    @Test
    fun randomPhotosAreTheIds() {
        val ids = ImmichApi.parseRandom("""[{"id":"a","type":"IMAGE","x":1},{"id":"b","type":"VIDEO"},{"id":"c"}]""")
        assertEquals(listOf("a", "c"), ids) // a video is skipped, an untyped asset is a photo
    }

    @Test
    fun albumIsFoundByNameIgnoringCase() {
        val albums = """[{"id":"1","albumName":"Holiday"},{"id":"2","albumName":"Family "}]"""
        assertEquals("2", ImmichApi.findAlbumId(albums, " family"))
        assertNull(ImmichApi.findAlbumId(albums, "nothing"))
    }

    @Test
    fun albumPhotosAreItsImages() {
        val album = """{"id":"2","assets":[{"id":"p1","type":"IMAGE"},{"id":"v1","type":"VIDEO"},{"id":"p2","type":"IMAGE"}]}"""
        assertEquals(listOf("p1", "p2"), ImmichApi.parseAlbumPhotos(album))
        assertTrue(ImmichApi.parseAlbumPhotos("""{"id":"2"}""").isEmpty())
    }
}
