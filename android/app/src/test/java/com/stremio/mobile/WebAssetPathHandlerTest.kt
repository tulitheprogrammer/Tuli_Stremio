package com.stremio.mobile

import com.stremio.mobile.webview.WebAssetPathHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WebAssetPathHandlerTest {

    @Test
    fun rootAndEmptyBecomeIndexHtml() {
        assertEquals("index.html", WebAssetPathHandler.sanitize(""))
        assertEquals("index.html", WebAssetPathHandler.sanitize(null))
        assertEquals("index.html", WebAssetPathHandler.sanitize("/"))
    }

    @Test
    fun plainPathsPassThrough() {
        assertEquals("index.html", WebAssetPathHandler.sanitize("index.html"))
        assertEquals("5306/scripts/main.js", WebAssetPathHandler.sanitize("/5306/scripts/main.js"))
        assertEquals("tuli/config.js", WebAssetPathHandler.sanitize("/tuli/config.js"))
    }

    @Test
    fun traversalAndEncodedSeparatorsAreRejected() {
        assertNull(WebAssetPathHandler.sanitize("../secret"))
        assertNull(WebAssetPathHandler.sanitize("tuli/../../secret"))
        assertNull(WebAssetPathHandler.sanitize("/tuli/%2e%2e/config.js"))
        assertNull(WebAssetPathHandler.sanitize("/tuli/%2e%2e%2fconfig.js"))
        assertNull(WebAssetPathHandler.sanitize("a//b"))
        assertNull(WebAssetPathHandler.sanitize("a\\b"))
        assertNull(WebAssetPathHandler.sanitize("a/./b"))
        assertNull(WebAssetPathHandler.sanitize("a%00b"))
    }

    @Test
    fun mimeTypesCoverTheBundle() {
        assertEquals("text/html", WebAssetPathHandler.mimeTypeFor("index.html"))
        assertEquals("application/javascript", WebAssetPathHandler.mimeTypeFor("main.js"))
        assertEquals("application/wasm", WebAssetPathHandler.mimeTypeFor("stremio_core_web_bg.wasm"))
        assertEquals("text/css", WebAssetPathHandler.mimeTypeFor("main.css"))
        assertEquals("application/json", WebAssetPathHandler.mimeTypeFor("manifest.json"))
        assertEquals("image/svg+xml", WebAssetPathHandler.mimeTypeFor("background_1.svg"))
        assertEquals("font/ttf", WebAssetPathHandler.mimeTypeFor("PlusJakartaSans.ttf"))
        assertEquals("application/octet-stream", WebAssetPathHandler.mimeTypeFor("blob.bin"))
    }
}
