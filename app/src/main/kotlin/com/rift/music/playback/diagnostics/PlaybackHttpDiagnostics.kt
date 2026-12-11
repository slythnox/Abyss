/**
 * Napster (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.rift.music.playback.diagnostics

import android.os.Build
import androidx.media3.common.MediaLibraryInfo
import com.music.innertube.models.YouTubeClient
import com.rift.music.BuildConfig
import java.net.URI

/**
 * Origin of a resolved playback stream URL.
 */
enum class StreamOrigin {
    DOWNLOAD_CACHE,
    PLAYER_CACHE,
    L1_MEMORY,
    L2_ROOM,
    FRESH_RESOLUTION,
    EXTERNAL_PROVIDER,
}

/**
 * Privacy-safe metadata extracted from a stream URL without retaining signatures,
 * PO tokens, or raw client IP addresses.
 */
data class SafeStreamMeta(
    val host: String,
    val clientParam: String?,
    val expireEpochSec: Long?,
    val ipFamily: String,
)

/**
 * In-memory L1 cache entry retaining the resolved stream URL, expiry, and exact client identity.
 */
data class CachedStreamUrl(
    val url: String,
    val expiresAtMs: Long,
    val clientName: String? = null,
    val userAgent: String? = null,
)

/**
 * Privacy-safe HTTP diagnostic helpers and client User-Agent consistency resolver
 * for Media3 ExoPlayer and DownloadUtil requests.
 */
object PlaybackHttpDiagnostics {

    private val SAFE_DIAGNOSTIC_HEADERS = setOf(
        "content-type",
        "content-length",
        "content-range",
        "accept-ranges",
        "server",
        "via",
        "x-cache",
        "x-cache-hits",
        "alt-svc",
        "retry-after",
        "date",
        "cache-control",
        "x-guploader-uploadid",
    )

    private val CLIENT_USER_AGENT_MAP: Map<String, String> by lazy {
        mapOf(
            YouTubeClient.ANDROID_VR_1_43_32.clientName to YouTubeClient.ANDROID_VR_1_43_32.userAgent,
            YouTubeClient.IOS.clientName to YouTubeClient.IOS.userAgent,
            YouTubeClient.VISIONOS.clientName to YouTubeClient.VISIONOS.userAgent,
            YouTubeClient.WEB_REMIX.clientName to YouTubeClient.WEB_REMIX.userAgent,
            YouTubeClient.TVHTML5_SIMPLY_EMBEDDED_PLAYER.clientName to YouTubeClient.TVHTML5_SIMPLY_EMBEDDED_PLAYER.userAgent,
            YouTubeClient.TVHTML5.clientName to YouTubeClient.TVHTML5.userAgent,
            YouTubeClient.ANDROID_CREATOR.clientName to YouTubeClient.ANDROID_CREATOR.userAgent,
            YouTubeClient.MOBILE.clientName to YouTubeClient.MOBILE.userAgent,
            YouTubeClient.WEB.clientName to YouTubeClient.WEB.userAgent,
            YouTubeClient.WEB_CREATOR.clientName to YouTubeClient.WEB_CREATOR.userAgent,
        )
    }

    /**
     * Returns true when [mediaId] points to a user-owned local audio file or MediaStore URI
     * that must be played directly without online provider resolution or stream caching.
     */
    fun isLocalMediaId(mediaId: String?): Boolean {
        if (mediaId.isNullOrBlank()) return false
        return mediaId.startsWith("content://") ||
            mediaId.startsWith("file://") ||
            mediaId.startsWith("/storage/")
    }

    /**
     * Resolves the HTTP User-Agent that matches the InnerTube client which generated [streamUrl].
     * Prevents OkHttp's default "okhttp/..." User-Agent from causing HTTP 403 mismatches
     * against googlevideo.com CDN nodes when YTPlayerUtils.validateStatus() used the client UA.
     *
     * Returns null for non-YouTube external provider streams (e.g. JioSaavn, Tidal, Spine, Add-ons)
     * when no [explicitUserAgent] was supplied, so external requests do not inherit YouTube headers.
     */
    fun resolveUserAgentForStream(
        streamUrl: String,
        explicitUserAgent: String? = null,
    ): String? {
        if (!explicitUserAgent.isNullOrBlank()) {
            return explicitUserAgent
        }
        val host = try {
            URI(streamUrl).host?.lowercase().orEmpty()
        } catch (_: Exception) {
            ""
        }
        val isYouTubeHost = host == "googlevideo.com" ||
            host.endsWith(".googlevideo.com") ||
            host == "youtube.com" ||
            host.endsWith(".youtube.com")
        if (!isYouTubeHost) {
            return null
        }
        val clientParam = extractQueryParam(streamUrl, "c")
        if (!clientParam.isNullOrBlank()) {
            CLIENT_USER_AGENT_MAP[clientParam]?.let { return it }
        }
        return YouTubeClient.USER_AGENT_WEB
    }

    /**
     * Merges [resolvedUserAgent] into [existingHeaders] while preserving all non-User-Agent headers.
     * Replaces any existing User-Agent header case-insensitively.
     * When [resolvedUserAgent] is null, returns [existingHeaders] unchanged.
     */
    fun mergeUserAgentHeader(
        existingHeaders: Map<String, String>,
        resolvedUserAgent: String?,
    ): Map<String, String> {
        if (resolvedUserAgent == null) return existingHeaders
        val merged = linkedMapOf<String, String>()
        for ((key, value) in existingHeaders) {
            if (!key.equals("User-Agent", ignoreCase = true)) {
                merged[key] = value
            }
        }
        merged["User-Agent"] = resolvedUserAgent
        return merged
    }

    /**
     * Extracts non-sensitive diagnostic metadata from a stream URL.
     */
    fun extractSafeStreamMeta(url: String): SafeStreamMeta {
        val host = try {
            URI(url).host ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }
        val clientParam = extractQueryParam(url, "c")
        val expireEpochSec = extractQueryParam(url, "expire")?.toLongOrNull()
        val ipParam = extractQueryParam(url, "ip")
        val ipFamily = when {
            ipParam.isNullOrBlank() -> "unknown"
            ipParam.contains(":") -> "IPv6"
            ipParam.contains(".") -> "IPv4"
            else -> "unknown"
        }
        return SafeStreamMeta(
            host = host,
            clientParam = clientParam,
            expireEpochSec = expireEpochSec,
            ipFamily = ipFamily,
        )
    }

    /**
     * Filters HTTP response headers to an allowlist of safe diagnostic fields.
     */
    fun filterDiagnosticHeaders(headers: Map<String, List<String>>?): Map<String, String> {
        if (headers.isNullOrEmpty()) return emptyMap()
        val result = linkedMapOf<String, String>()
        for ((key, values) in headers) {
            val lower = key.lowercase()
            if (lower in SAFE_DIAGNOSTIC_HEADERS && values.isNotEmpty()) {
                result[key] = values.joinToString("; ")
            }
        }
        return result
    }

    /**
     * Sanitises an HTTP error response body by stripping URLs, tokens, and query parameters,
     * collapsing whitespace, and truncating to [maxLength].
     */
    fun sanitizeErrorBody(bytes: ByteArray?, maxLength: Int = 256): String? {
        if (bytes == null || bytes.isEmpty()) return null
        val raw = bytes.decodeToString()
            .replace(Regex("https?://\\S+"), "[URL_REDACTED]")
            .replace(Regex("(?i)(pot|sig|signature|lsig|key|cookie|auth|token)=[^&\\s\"']+"), "$1=[REDACTED]")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (raw.isEmpty()) return null
        return if (raw.length > maxLength) raw.take(maxLength) + "..." else raw
    }

    /**
     * Returns a privacy-safe summary of the runtime device, OS, app, and Media3 versions.
     */
    fun buildEnvironmentSummary(): String {
        val manufacturer = runCatching { Build.MANUFACTURER }.getOrNull().orEmpty().ifBlank { "unknown" }
        val model = runCatching { Build.MODEL }.getOrNull().orEmpty().ifBlank { "unknown" }
        val release = runCatching { Build.VERSION.RELEASE }.getOrNull().orEmpty().ifBlank { "unknown" }
        val sdk = runCatching { Build.VERSION.SDK_INT }.getOrDefault(0)
        val appVer = "${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})"
        val media3Ver = runCatching { MediaLibraryInfo.VERSION }.getOrNull().orEmpty().ifBlank { "unknown" }
        return "device=$manufacturer $model, android=$release (SDK $sdk), app=$appVer, media3=$media3Ver"
    }

    private fun extractQueryParam(url: String, name: String): String? {
        return try {
            Regex("""[?&]${Regex.escape(name)}=([^&#]+)""").find(url)?.groupValues?.get(1)
        } catch (_: Exception) {
            null
        }
    }

    const val DEFAULT_L1_SAFETY_MARGIN_MS = 60_000L

    /**
     * Computes a conservative L1 cache expiry timestamp using the URL's ground-truth
     * `expire=` parameter when present, falling back to `nowMs + expiresInSeconds * 1000L`.
     */
    fun computeConservativeExpiryMs(
        streamUrl: String,
        expiresInSeconds: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Long {
        val urlExpiryMs = extractQueryParam(streamUrl, "expire")?.toLongOrNull()?.let { it * 1000L }
        val durationExpiryMs = nowMs + (expiresInSeconds.coerceAtLeast(0) * 1000L)
        return if (urlExpiryMs != null) minOf(urlExpiryMs, durationExpiryMs) else durationExpiryMs
    }

    /**
     * Returns true only when [expiresAtMs] is still beyond [safetyMarginMs] in the future.
     */
    fun isUrlUsable(
        expiresAtMs: Long,
        safetyMarginMs: Long = DEFAULT_L1_SAFETY_MARGIN_MS,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = expiresAtMs > (nowMs + safetyMarginMs)
}
