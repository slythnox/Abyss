package com.rift.music.playback

import com.rift.music.utils.YTPlayerUtils
import com.music.innertube.models.YouTubeClient.Companion.ANDROID_VR_1_61_48
import com.music.innertube.models.YouTubeClient.Companion.IOS
import com.music.innertube.models.YouTubeClient.Companion.VISIONOS
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Phase 17 tests: Streaming reliability and pipeline optimizations.
 */
class StreamingReliabilityTest {

    @Before
    fun setUp() {
        YTPlayerUtils.clearAllClientPlaybackFailures()
    }

    @After
    fun tearDown() {
        YTPlayerUtils.clearAllClientPlaybackFailures()
    }

    @Test
    fun `YTPlayerUtils shared httpClient is properly configured`() {
        val client = YTPlayerUtils.httpClient
        assertNotNull("httpClient should not be null", client)
        assertEquals("Connect timeout should be 15s", 15000L, client.connectTimeoutMillis.toLong())
        assertEquals("Read timeout should be 15s", 15000L, client.readTimeoutMillis.toLong())
        assertNotNull("Dns should be configured", client.dns)
        assertNotNull("Proxy selector should be configured", client.proxySelector)
    }

    @Test
    fun `allStreamClients includes main client and fallbacks in priority order`() {
        val clients = YTPlayerUtils.allStreamClients
        assertTrue("allStreamClients should have at least 10 clients", clients.size >= 10)
        // First fallback after MAIN_CLIENT should be VISIONOS, then IOS
        assertEquals("First fallback client should be VISIONOS", VISIONOS, clients[1])
        assertEquals("Second fallback client should be IOS", IOS, clients[2])
        assertEquals("Third fallback client should be ANDROID_VR_1_61_48", ANDROID_VR_1_61_48, clients[3])
    }

    @Test
    fun `distinctUntilChangedBy prevents redundant emissions for identical media ids`() = runBlocking {
        data class TestMetadata(val id: String?, val title: String)

        val flow = MutableStateFlow<TestMetadata?>(TestMetadata("id_1", "Title A"))
        val emittedIds = mutableListOf<String?>()

        val job = flow
            .distinctUntilChangedBy { it?.id }
            .onEach { emittedIds.add(it?.id) }
            .launchIn(this)

        delay(20)

        // Emitting metadata with the same ID but updated title (e.g. progress or tag change)
        flow.value = TestMetadata("id_1", "Title A (Remastered)")
        delay(20)
        flow.value = TestMetadata("id_1", "Title A (Live)")
        delay(20)
        // Emitting a new track ID
        flow.value = TestMetadata("id_2", "Title B")
        delay(20)
        // Emitting same new ID
        flow.value = TestMetadata("id_2", "Title B")
        delay(20)

        job.cancel()

        // Only id_1 (first time) and id_2 (first time) should be emitted
        assertEquals(listOf("id_1", "id_2"), emittedIds)
    }

    @Test
    fun `client failure tracker records, expires, and clears per-video failures`() {
        val videoId = "test_vid_failure_tracker"
        YTPlayerUtils.clearClientPlaybackFailures(videoId)

        val t0 = 1_700_000_000_000L
        assertFalse(YTPlayerUtils.isClientFailedForVideo(videoId, "IOS", nowMs = t0))

        YTPlayerUtils.recordClientPlaybackFailure(videoId, "IOS", nowMs = t0)
        assertTrue(YTPlayerUtils.isClientFailedForVideo(videoId, "IOS", nowMs = t0 + 1000L))
        assertFalse(YTPlayerUtils.isClientFailedForVideo(videoId, "ANDROID_VR", nowMs = t0 + 1000L))

        // Expires after 10 minutes
        assertFalse(YTPlayerUtils.isClientFailedForVideo(videoId, "IOS", nowMs = t0 + 10 * 60 * 1000L + 1L))

        YTPlayerUtils.recordClientPlaybackFailure(videoId, "VISIONOS", nowMs = t0)
        YTPlayerUtils.clearClientPlaybackFailures(videoId)
        assertFalse(YTPlayerUtils.isClientFailedForVideo(videoId, "VISIONOS", nowMs = t0 + 1000L))
    }

    @Test
    fun `validateStatus sends exact client UA and Range, rejects 403 and text error pages`() {
        var capturedUa: String? = null
        var capturedRange: String? = null
        var capturedCookie: String? = null

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/ok") { ex ->
            capturedUa = ex.requestHeaders.getFirst("User-Agent")
            capturedRange = ex.requestHeaders.getFirst("Range")
            capturedCookie = ex.requestHeaders.getFirst("Cookie")
            ex.responseHeaders.add("Content-Type", "audio/webm")
            ex.sendResponseHeaders(206, 2)
            ex.responseBody.write(byteArrayOf(0x01, 0x02))
            ex.close()
        }
        server.createContext("/forbidden") { ex ->
            ex.sendResponseHeaders(403, -1)
            ex.close()
        }
        server.createContext("/html200") { ex ->
            val body = "<html>error</html>".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.write(body)
            ex.close()
        }
        server.start()

        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .build()
            val base = "http://127.0.0.1:${server.address.port}"

            assertTrue(YTPlayerUtils.validateStatus("$base/ok", IOS, client))
            assertEquals(IOS.userAgent, capturedUa)
            assertEquals("bytes=0-1", capturedRange)
            assertNull(capturedCookie)

            assertFalse(YTPlayerUtils.validateStatus("$base/forbidden", IOS, client))
            assertFalse(YTPlayerUtils.validateStatus("$base/html200", IOS, client))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `failed-client map strictly enforces 200-video capacity and evicts oldest entries first`() {
        val t0 = 1_700_000_000_000L
        val totalInserted = YTPlayerUtils.MAX_TRACKED_FAILED_VIDEOS + 20

        for (i in 0 until totalInserted) {
            YTPlayerUtils.recordClientPlaybackFailure(
                videoId = "vid_%03d".format(i),
                clientName = "IOS",
                nowMs = t0 + i * 100L,
            )
        }

        assertEquals(YTPlayerUtils.MAX_TRACKED_FAILED_VIDEOS, YTPlayerUtils.trackedFailedVideoCount())

        val checkTime = t0 + totalInserted * 100L + 1000L
        for (i in 0 until 20) {
            assertFalse(
                "Oldest entry vid_%03d should have been evicted".format(i),
                YTPlayerUtils.isClientFailedForVideo("vid_%03d".format(i), "IOS", nowMs = checkTime),
            )
        }
        for (i in 20 until totalInserted) {
            assertTrue(
                "Recent entry vid_%03d should remain tracked".format(i),
                YTPlayerUtils.isClientFailedForVideo("vid_%03d".format(i), "IOS", nowMs = checkTime),
            )
        }
    }

    @Test
    fun `failed-client map prunes expired entries before inserting new entries`() {
        val t0 = 1_700_000_000_000L
        for (i in 0 until YTPlayerUtils.MAX_TRACKED_FAILED_VIDEOS) {
            YTPlayerUtils.recordClientPlaybackFailure(
                videoId = "expired_%03d".format(i),
                clientName = "IOS",
                nowMs = t0 + i,
            )
        }
        assertEquals(YTPlayerUtils.MAX_TRACKED_FAILED_VIDEOS, YTPlayerUtils.trackedFailedVideoCount())

        val afterTtl = t0 + 10 * 60 * 1000L + 5000L
        YTPlayerUtils.recordClientPlaybackFailure("fresh_video", "IOS", nowMs = afterTtl)

        assertEquals(1, YTPlayerUtils.trackedFailedVideoCount())
        assertTrue(YTPlayerUtils.isClientFailedForVideo("fresh_video", "IOS", nowMs = afterTtl + 1000L))
        assertFalse(YTPlayerUtils.isClientFailedForVideo("expired_000", "IOS", nowMs = afterTtl + 1000L))
    }

    @Test
    fun `updating existing failed-client entry preserves capacity and refreshes timestamp`() {
        val t0 = 1_700_000_000_000L
        for (i in 0 until YTPlayerUtils.MAX_TRACKED_FAILED_VIDEOS) {
            YTPlayerUtils.recordClientPlaybackFailure(
                videoId = "vid_%03d".format(i),
                clientName = "IOS",
                nowMs = t0 + i * 10L,
            )
        }

        // Refresh vid_000 with a newer timestamp; vid_001 is now the oldest.
        val refreshTime = t0 + 50_000L
        YTPlayerUtils.recordClientPlaybackFailure("vid_000", "VISIONOS", nowMs = refreshTime)
        assertEquals(YTPlayerUtils.MAX_TRACKED_FAILED_VIDEOS, YTPlayerUtils.trackedFailedVideoCount())

        // Insert one more active video -> should evict vid_001, not vid_000.
        YTPlayerUtils.recordClientPlaybackFailure("vid_new", "IOS", nowMs = refreshTime + 10L)
        assertEquals(YTPlayerUtils.MAX_TRACKED_FAILED_VIDEOS, YTPlayerUtils.trackedFailedVideoCount())

        val checkTime = refreshTime + 100L
        assertFalse("vid_001 should be evicted as oldest", YTPlayerUtils.isClientFailedForVideo("vid_001", "IOS", nowMs = checkTime))
        assertTrue("Updated vid_000 should remain tracked", YTPlayerUtils.isClientFailedForVideo("vid_000", "VISIONOS", nowMs = checkTime))
        assertTrue("vid_new should be tracked", YTPlayerUtils.isClientFailedForVideo("vid_new", "IOS", nowMs = checkTime))
    }

    @Test
    fun `failed client remains excluded within 10-minute TTL without affecting other tracks`() {
        val t0 = 1_700_000_000_000L
        YTPlayerUtils.recordClientPlaybackFailure("track_a", "IOS", nowMs = t0)

        // Still excluded 9 minutes later (e.g. mid-playback seek/retry after initial STATE_READY)
        assertTrue(YTPlayerUtils.isClientFailedForVideo("track_a", "IOS", nowMs = t0 + 9 * 60 * 1000L))
        // Does not bleed into another track
        assertFalse(YTPlayerUtils.isClientFailedForVideo("track_b", "IOS", nowMs = t0 + 1000L))
        // Expires after 10 minutes
        assertFalse(YTPlayerUtils.isClientFailedForVideo("track_a", "IOS", nowMs = t0 + 10 * 60 * 1000L + 1L))
    }

    @Test
    fun `concurrent failed-client updates and bypass set operations are thread-safe`() {
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val latch = CountDownLatch(threads)
        val error = AtomicReference<Throwable?>(null)
        val bypassSet: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val t0 = 1_700_000_000_000L

        for (t in 0 until threads) {
            pool.submit {
                try {
                    for (i in 0 until 60) {
                        val vid = "concurrent_%d_%d".format(t, i)
                        YTPlayerUtils.recordClientPlaybackFailure(vid, "IOS", nowMs = t0 + i)
                        YTPlayerUtils.isClientFailedForVideo(vid, "IOS", nowMs = t0 + i + 1)
                        YTPlayerUtils.trackedFailedVideoCount()

                        bypassSet.add(vid)
                        bypassSet.contains(vid)
                        if (i % 2 == 0) {
                            bypassSet.remove(vid)
                        }
                    }
                } catch (throwable: Throwable) {
                    error.compareAndSet(null, throwable)
                } finally {
                    latch.countDown()
                }
            }
        }

        assertTrue("Concurrent tasks timed out", latch.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertNull("Unexpected concurrency error: ${error.get()}", error.get())
        assertTrue(
            "Tracked video count exceeded capacity: ${YTPlayerUtils.trackedFailedVideoCount()}",
            YTPlayerUtils.trackedFailedVideoCount() <= YTPlayerUtils.MAX_TRACKED_FAILED_VIDEOS,
        )
    }

    @Test
    fun `ensurePlaybackClientAvailable throws AllClientsFailedException when all clients are in cooldown`() {
        val t0 = 1_700_000_000_000L
        val videoId = "all_clients_failed_vid"

        for (client in YTPlayerUtils.allStreamClients) {
            YTPlayerUtils.recordClientPlaybackFailure(videoId, client.clientName, nowMs = t0)
        }

        try {
            YTPlayerUtils.ensurePlaybackClientAvailable(videoId, nowMs = t0 + 1000L)
            fail("Expected AllClientsFailedException when all clients are in failure cooldown")
        } catch (e: YTPlayerUtils.AllClientsFailedException) {
            assertEquals(videoId, e.videoId)
            assertEquals(YTPlayerUtils.allStreamClients.size, e.failedClientCount)
            assertTrue(e.message?.contains("All playback clients recently failed for this track") == true)
        }

        // Another track should not be blocked
        YTPlayerUtils.ensurePlaybackClientAvailable("another_vid", nowMs = t0 + 1000L)

        // After TTL expires, the track becomes eligible again
        YTPlayerUtils.ensurePlaybackClientAvailable(videoId, nowMs = t0 + 10 * 60 * 1000L + 1L)
    }
}
