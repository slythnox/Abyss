package com.rift.music.playback.diagnostics

import com.music.innertube.models.YouTubeClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackHttpDiagnosticsTest {

    @Test
    fun `resolveUserAgentForStream prefers explicit client user agent`() {
        val url = "https://rr3---sn-example.googlevideo.com/videoplayback?c=IOS&expire=1765000000"
        val customUa = YouTubeClient.ANDROID_VR_1_61_48.userAgent
        assertEquals(customUa, PlaybackHttpDiagnostics.resolveUserAgentForStream(url, customUa))
    }

    @Test
    fun `resolveUserAgentForStream infers matching client user agent from c parameter`() {
        val vrUrl = "https://rr1---sn-example.googlevideo.com/videoplayback?c=ANDROID_VR&expire=1765000000"
        assertEquals(
            YouTubeClient.ANDROID_VR_1_43_32.userAgent,
            PlaybackHttpDiagnostics.resolveUserAgentForStream(vrUrl),
        )

        val iosUrl = "https://rr1---sn-example.googlevideo.com/videoplayback?c=IOS&expire=1765000000"
        assertEquals(
            YouTubeClient.IOS.userAgent,
            PlaybackHttpDiagnostics.resolveUserAgentForStream(iosUrl),
        )

        val visionOsUrl = "https://rr1---sn-example.googlevideo.com/videoplayback?c=VISIONOS&expire=1765000000"
        assertEquals(
            YouTubeClient.VISIONOS.userAgent,
            PlaybackHttpDiagnostics.resolveUserAgentForStream(visionOsUrl),
        )

        val webRemixUrl = "https://rr1---sn-example.googlevideo.com/videoplayback?c=WEB_REMIX&expire=1765000000"
        assertEquals(
            YouTubeClient.WEB_REMIX.userAgent,
            PlaybackHttpDiagnostics.resolveUserAgentForStream(webRemixUrl),
        )
    }

    @Test
    fun `resolveUserAgentForStream returns null for external provider and web UA for YouTube fallback`() {
        val externalUrl = "https://cdn.example.com/audio/track.flac"
        assertNull(
            "External provider URLs must not inherit YouTube User-Agent",
            PlaybackHttpDiagnostics.resolveUserAgentForStream(externalUrl),
        )

        val externalProxyWithCParam = "https://proxy.example.com/videoplayback?c=IOS&expire=1765000000"
        assertNull(
            "Non-YouTube proxy URLs must not inherit YouTube User-Agent even if c= param is present",
            PlaybackHttpDiagnostics.resolveUserAgentForStream(externalProxyWithCParam),
        )

        val ytUrlWithoutClient = "https://rr1---sn-example.googlevideo.com/videoplayback?expire=1765000000"
        val ytUa = PlaybackHttpDiagnostics.resolveUserAgentForStream(ytUrlWithoutClient)
        assertNotNull(ytUa)
        assertFalse("User-Agent must never be OkHttp default", ytUa!!.startsWith("okhttp", ignoreCase = true))
        assertEquals(YouTubeClient.USER_AGENT_WEB, ytUa)
    }

    @Test
    fun `extractSafeStreamMeta extracts host client expiry and ipFamily without leaking secrets`() {
        val url = "https://rr5---sn-h5576n7d.googlevideo.com/videoplayback?expire=1765123456&ip=2001:db8::1&c=ANDROID_VR&pot=SECRET_PO_TOKEN&sig=SECRET_SIG"
        val meta = PlaybackHttpDiagnostics.extractSafeStreamMeta(url)

        assertEquals("rr5---sn-h5576n7d.googlevideo.com", meta.host)
        assertEquals("ANDROID_VR", meta.clientParam)
        assertEquals(1765123456L, meta.expireEpochSec)
        assertEquals("IPv6", meta.ipFamily)
    }

    @Test
    fun `extractSafeStreamMeta detects IPv4 family`() {
        val url = "https://rr2---sn-example.googlevideo.com/videoplayback?ip=192.0.2.1&c=IOS"
        val meta = PlaybackHttpDiagnostics.extractSafeStreamMeta(url)
        assertEquals("IPv4", meta.ipFamily)
    }

    @Test
    fun `filterDiagnosticHeaders keeps safe headers and drops sensitive auth headers`() {
        val raw = mapOf(
            "Content-Type" to listOf("audio/webm"),
            "Server" to listOf("gvs 1.0"),
            "X-Cache" to listOf("MISS"),
            "Set-Cookie" to listOf("SID=secret_cookie"),
            "Authorization" to listOf("Bearer secret_token"),
            "Cookie" to listOf("SAPISID=secret"),
        )
        val filtered = PlaybackHttpDiagnostics.filterDiagnosticHeaders(raw)
        assertEquals("audio/webm", filtered["Content-Type"])
        assertEquals("gvs 1.0", filtered["Server"])
        assertEquals("MISS", filtered["X-Cache"])
        assertFalse(filtered.containsKey("Set-Cookie"))
        assertFalse(filtered.containsKey("Authorization"))
        assertFalse(filtered.containsKey("Cookie"))
    }

    @Test
    fun `sanitizeErrorBody redacts URLs tokens and truncates long responses`() {
        val raw = "Access denied for https://rr1.googlevideo.com/videoplayback?pot=abc123&sig=xyz789&key=k1 ".repeat(10)
        val sanitized = PlaybackHttpDiagnostics.sanitizeErrorBody(raw.encodeToByteArray(), maxLength = 80)

        assertNotNull(sanitized)
        assertFalse(sanitized!!.contains("rr1.googlevideo.com"))
        assertFalse(sanitized.contains("abc123"))
        assertFalse(sanitized.contains("xyz789"))
        assertTrue(sanitized.contains("[URL_REDACTED]"))
        assertTrue(sanitized.endsWith("..."))
    }

    @Test
    fun `sanitizeErrorBody returns null for empty input`() {
        assertNull(PlaybackHttpDiagnostics.sanitizeErrorBody(null))
        assertNull(PlaybackHttpDiagnostics.sanitizeErrorBody(ByteArray(0)))
        assertNull(PlaybackHttpDiagnostics.sanitizeErrorBody("   \n  ".encodeToByteArray()))
    }

    @Test
    fun `mergeUserAgentHeader preserves existing headers when inserting User-Agent`() {
        val existing = mapOf(
            "Referer" to "https://music.example.com/",
            "Origin" to "https://music.example.com",
            "X-Custom" to "value",
        )
        val merged = PlaybackHttpDiagnostics.mergeUserAgentHeader(existing, YouTubeClient.IOS.userAgent)

        assertEquals("https://music.example.com/", merged["Referer"])
        assertEquals("https://music.example.com", merged["Origin"])
        assertEquals("value", merged["X-Custom"])
        assertEquals(YouTubeClient.IOS.userAgent, merged["User-Agent"])
        assertEquals(4, merged.size)
    }

    @Test
    fun `mergeUserAgentHeader replaces existing User-Agent case-insensitively`() {
        val existing = mapOf(
            "user-agent" to "OldAgent/1.0",
            "Authorization" to "Bearer token123",
        )
        val merged = PlaybackHttpDiagnostics.mergeUserAgentHeader(existing, YouTubeClient.ANDROID_VR_1_61_48.userAgent)

        assertFalse(merged.containsKey("user-agent"))
        assertEquals(YouTubeClient.ANDROID_VR_1_61_48.userAgent, merged["User-Agent"])
        assertEquals("Bearer token123", merged["Authorization"])
        assertEquals(2, merged.size)
    }

    @Test
    fun `mergeUserAgentHeader leaves external provider headers unchanged when User-Agent is null`() {
        val externalUrl = "https://cdn.jiosaavn.com/audio/track.mp4"
        val resolvedUa = PlaybackHttpDiagnostics.resolveUserAgentForStream(externalUrl)
        assertNull(resolvedUa)

        val externalHeaders = mapOf(
            "Referer" to "https://www.jiosaavn.com/",
            "User-Agent" to "CustomAddonAgent/2.0",
        )
        val merged = PlaybackHttpDiagnostics.mergeUserAgentHeader(externalHeaders, resolvedUa)

        assertEquals(externalHeaders, merged)
        assertEquals("https://www.jiosaavn.com/", merged["Referer"])
        assertEquals("CustomAddonAgent/2.0", merged["User-Agent"])
    }

    @Test
    fun `isLocalMediaId isolates local MediaStore and file URIs from online providers`() {
        assertTrue(PlaybackHttpDiagnostics.isLocalMediaId("content://media/external/audio/media/42"))
        assertTrue(PlaybackHttpDiagnostics.isLocalMediaId("file:///storage/emulated/0/Music/track.flac"))
        assertTrue(PlaybackHttpDiagnostics.isLocalMediaId("/storage/emulated/0/Music/track.mp3"))

        assertFalse(PlaybackHttpDiagnostics.isLocalMediaId("dQw4w9WgXcQ"))
        assertFalse(PlaybackHttpDiagnostics.isLocalMediaId("spotify:3n3Ppam7vgaVa1iaRUc9Lp"))
        assertFalse(PlaybackHttpDiagnostics.isLocalMediaId(null))
        assertFalse(PlaybackHttpDiagnostics.isLocalMediaId("  "))
    }

    @Test
    fun `computeConservativeExpiryMs and isUrlUsable enforce URL expire and safety margin`() {
        val nowMs = 1_700_000_000_000L
        val shortUrl = "https://rr1---sn-example.googlevideo.com/videoplayback?expire=1700000120"
        val expiryMs = PlaybackHttpDiagnostics.computeConservativeExpiryMs(shortUrl, expiresInSeconds = 21600, nowMs = nowMs)
        assertEquals(1_700_000_120_000L, expiryMs)

        assertTrue(PlaybackHttpDiagnostics.isUrlUsable(expiryMs, safetyMarginMs = 60_000L, nowMs = nowMs))
        assertFalse(PlaybackHttpDiagnostics.isUrlUsable(expiryMs, safetyMarginMs = 60_000L, nowMs = nowMs + 60_000L))
    }
}
