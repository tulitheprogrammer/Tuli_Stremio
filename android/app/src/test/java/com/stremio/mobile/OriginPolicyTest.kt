package com.stremio.mobile

import com.stremio.mobile.webview.OriginPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginPolicyTest {

    @Test
    fun appShellNavigationStaysInWebView() {
        assertTrue(OriginPolicy.isAllowedNavigation("http://127.0.0.1:11471/abcdef0123456789/index.html"))
        assertTrue(OriginPolicy.isAllowedNavigation("http://127.0.0.1:11471/abcdef0123456789/index.html#/board"))
        assertTrue(OriginPolicy.isAllowedNavigation("http://127.0.0.1:11999/abcdef0123456789/index.html", "http://127.0.0.1:11999"))
        assertFalse(OriginPolicy.isAllowedNavigation("http://127.0.0.1:11471.evil.example/"))
        assertFalse(OriginPolicy.isAllowedNavigation("http://127.0.0.1:11470/settings"))
        assertFalse(OriginPolicy.isAllowedNavigation("https://example.com/"))
        assertFalse(OriginPolicy.isAllowedNavigation("javascript:alert(1)"))
        assertFalse(OriginPolicy.isAllowedNavigation("file:///etc/passwd"))
        assertFalse(OriginPolicy.isAllowedNavigation("intent://scan/#Intent;scheme=zxing;end"))
        assertFalse(OriginPolicy.isAllowedNavigation(null))
    }

    @Test
    fun originParsingNormalisesDefaultPorts() {
        assertEquals("https://example.com", OriginPolicy.originOf("https://example.com/a?b=c"))
        assertEquals("https://example.com:8443", OriginPolicy.originOf("https://example.com:8443/a"))
        assertEquals("http://127.0.0.1:11470", OriginPolicy.originOf("http://127.0.0.1:11470/settings"))
        assertNull(OriginPolicy.originOf("not a url"))
        assertNull(OriginPolicy.originOf(""))
    }

    @Test
    fun loopbackAllowlistIsExact() {
        assertTrue(OriginPolicy.isLoopbackServer("http://127.0.0.1:11470/"))
        assertTrue(OriginPolicy.isLoopbackServer("http://127.0.0.1:11470/abc/0"))
        assertFalse(OriginPolicy.isLoopbackServer("http://127.0.0.1:11471/"))
        assertFalse(OriginPolicy.isLoopbackServer("http://127.0.0.1/"))
        assertFalse(OriginPolicy.isLoopbackServer("http://localhost:11470/"))
        assertFalse(OriginPolicy.isLoopbackServer("https://127.0.0.1:11470/"))
        assertFalse(OriginPolicy.isLoopbackServer("http://127.0.0.1:11470.evil.com/"))
        assertFalse(OriginPolicy.isLoopbackServer("http://127.0.0.2:11470/"))
    }

    @Test
    fun nativePlaybackLoopbackAndDirectHttps() {
        assertTrue(OriginPolicy.isAllowedNativePlaybackUrl("http://127.0.0.1:11470/deadbeef/0"))
        assertTrue(OriginPolicy.isAllowedNativePlaybackUrl("http://127.0.0.1:11470/hlsv2/master.m3u8?id=1"))
        // Direct https streams resolved by debrid addons (Comet/TorBox) are allowed.
        assertTrue(OriginPolicy.isAllowedNativePlaybackUrl("https://comet.feels.legal/eyJ.../playback/abc/0/1"))
        assertTrue(OriginPolicy.isAllowedNativePlaybackUrl("https://nexus-286.weur.tb-cdn.st/dld/x?token=y"))
        // Cleartext, local-network and non-web schemes are rejected.
        assertFalse(OriginPolicy.isAllowedNativePlaybackUrl("http://example.com/"))
        assertFalse(OriginPolicy.isAllowedNativePlaybackUrl("http://192.168.1.10/video.mp4"))
        assertFalse(OriginPolicy.isAllowedNativePlaybackUrl("file:///sdcard/x.mp4"))
        assertFalse(OriginPolicy.isAllowedNativePlaybackUrl(null))
    }

    @Test
    fun subresourcePolicyAllowsAppShellLoopbackAndHttps() {
        assertTrue(OriginPolicy.isAllowedSubresource("http://127.0.0.1:11471/abcdef0123456789/5306/scripts/main.js"))
        assertTrue(OriginPolicy.isAllowedSubresource("http://127.0.0.1:11471/abcdef0123456789/5306/binaries/stremio_core_web_bg.wasm"))
        assertTrue(OriginPolicy.isAllowedSubresource("http://127.0.0.1:11470/settings"))
        assertTrue(OriginPolicy.isAllowedSubresource("https://api.strem.io/api/login"))
        assertTrue(OriginPolicy.isAllowedSubresource("https://images.metahub.space/poster/medium/tt123.jpg"))
        assertFalse(OriginPolicy.isAllowedSubresource("http://api.strem.io/insecure"))
        assertFalse(OriginPolicy.isAllowedSubresource("http://www.gstatic.com/cv/js/sender/v1/cast_sender.js"))
        assertFalse(OriginPolicy.isAllowedSubresource("http://127.0.0.1:11472/x"))
        assertFalse(OriginPolicy.isAllowedSubresource("file:///data/data/x"))
        assertFalse(OriginPolicy.isAllowedSubresource("content://com.example/x"))
        assertFalse(OriginPolicy.isAllowedSubresource("javascript:void(0)"))
    }

    @Test
    fun externalLinksOpenInBrowser() {
        assertTrue(OriginPolicy.shouldOpenExternally("https://www.stremio.com/"))
        assertTrue(OriginPolicy.shouldOpenExternally("http://example.com/"))
        assertFalse(OriginPolicy.shouldOpenExternally("http://127.0.0.1:11471/abcdef0123456789/index.html"))
        assertFalse(OriginPolicy.shouldOpenExternally("http://127.0.0.1:11470/settings"))
        assertFalse(OriginPolicy.shouldOpenExternally("magnet:?xt=urn:btih:deadbeef"))
        assertFalse(OriginPolicy.shouldOpenExternally("javascript:alert(1)"))
    }
}
