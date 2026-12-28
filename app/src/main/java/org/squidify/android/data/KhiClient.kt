package org.squidify.android.data

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.squidify.android.util.AppLog
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * KHInsider client. The original archive is the primary source; the former
 * khinsider.squid.wtf JSON API remains a compatibility fallback.
 */
class KhiClient(
    private val http: OkHttpClient,
    val baseUrl: String = DEFAULT_BASE,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val albumCache = ConcurrentHashMap<String, KhiAlbum>()
    private data class CachedResolve(val value: KhiResolve, val fetchedAt: Long)
    private val resolveCache = ConcurrentHashMap<String, CachedResolve>()

    private fun enc(value: String): String =
        java.net.URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun normalizeArchiveUrl(value: String): String {
        val uri = URI(value)
        val path = uri.rawPath?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Invalid KHInsider URL: missing path")
        val query = uri.rawQuery?.let { "?$it" } ?: ""
        return KhiHtmlParser.ORIGINAL_BASE + path + query
    }

    private suspend fun getHtml(url: String, referer: String = KhiHtmlParser.ORIGINAL_BASE): String =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", BROWSER_USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Referer", referer)
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("Original KHInsider returned HTTP " + response.code)
                }
                response.body?.string()
                    ?: throw IllegalStateException("Original KHInsider returned an empty page")
            }
        }

    private suspend fun getJson(path: String, query: String): String =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(baseUrl.trimEnd('/') + path + "?" + query)
                .header("Accept", "application/json")
                .header("User-Agent", BROWSER_USER_AGENT)
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("KHI-DL " + path + " returned HTTP " + response.code)
                }
                response.body?.string()
                    ?: throw IllegalStateException("KHI-DL returned an empty response")
            }
        }

    private fun combineFailures(operation: String, original: Throwable, fallback: Throwable): Nothing {
        AppLog.e("KHI", operation + ": original archive failed: " + original.message, original)
        AppLog.e("KHI", operation + ": companion API fallback failed: " + fallback.message, fallback)
        throw IllegalStateException(
            operation + " failed. Original archive: " + (original.message ?: original.javaClass.simpleName) +
                ". Companion API: " + (fallback.message ?: fallback.javaClass.simpleName),
            original,
        )
    }

    suspend fun searchAlbums(query: String, page: Int = 1): KhiSearch {
        require(query.isNotBlank()) { "Search query is empty" }
        val safePage = page.coerceAtLeast(1)
        val albums = searchOriginalType(query, safePage, "album")
        val songResults = try {
            searchOriginalType(query, safePage, "song")
        } catch (error: Exception) {
            AppLog.w("KHI", "Song-name search failed: " + error.message)
            KhiSearch(trackError = error.message ?: "Song search failed")
        }
        return albums.copy(
            tracks = songResults.tracks,
            totalTrackMatches = songResults.totalMatches ?: songResults.totalTrackMatches,
            trackError = songResults.trackError,
        )
    }

    private suspend fun searchOriginalType(query: String, page: Int, type: String): KhiSearch {
        val url = KhiHtmlParser.ORIGINAL_BASE + "/search?search=" + enc(query) +
            "&page=" + page + "&type=" + enc(type)
        return try {
            KhiHtmlParser.parseSearch(getHtml(url), url, type)
        } catch (originalError: Exception) {
            AppLog.w("KHI", "Original " + type + " search failed; trying companion API: " + originalError.message)
            try {
                val body = getJson(
                    "/api/search",
                    "q=" + enc(query) + "&page=" + page + "&type=" + enc(type),
                )
                json.decodeFromString(KhiSearch.serializer(), body)
            } catch (fallbackError: Exception) {
                combineFailures("KHInsider " + type + " search", originalError, fallbackError)
            }
        }
    }

    suspend fun album(url: String): KhiAlbum {
        val archiveUrl = normalizeArchiveUrl(url)
        albumCache[archiveUrl]?.let { return it }
        val album = try {
            KhiHtmlParser.parseAlbum(getHtml(archiveUrl), archiveUrl)
        } catch (originalError: Exception) {
            AppLog.w("KHI", "Original archive album page failed; trying companion API: " + originalError.message)
            try {
                val body = getJson("/api/album", "url=" + enc(url))
                json.decodeFromString(KhiAlbum.serializer(), body)
            } catch (fallbackError: Exception) {
                combineFailures("KHInsider album", originalError, fallbackError)
            }
        }
        albumCache[archiveUrl] = album
        return album
    }

    suspend fun resolve(trackUrl: String): KhiResolve {
        val archiveUrl = normalizeArchiveUrl(trackUrl)
        val directExtension = runCatching { URI(archiveUrl).path.substringAfterLast('.', "").lowercase() }.getOrNull()
        if (directExtension == "mp3" || directExtension == "flac") {
            return KhiResolve(
                mp3 = archiveUrl.takeIf { directExtension == "mp3" },
                flac = archiveUrl.takeIf { directExtension == "flac" },
                directUrl = archiveUrl,
                type = directExtension,
            )
        }

        val now = System.currentTimeMillis()
        resolveCache[archiveUrl]?.let { cached ->
            if (now - cached.fetchedAt < RESOLVE_CACHE_TTL_MS) return cached.value
            resolveCache.remove(archiveUrl, cached)
        }

        val resolved = try {
            KhiHtmlParser.parseTrack(getHtml(archiveUrl), archiveUrl)
        } catch (originalError: Exception) {
            AppLog.w("KHI", "Original archive track page failed; trying companion API: " + originalError.message)
            try {
                val body = getJson("/api/resolve", "url=" + enc(trackUrl))
                json.decodeFromString(KhiResolve.serializer(), body)
            } catch (fallbackError: Exception) {
                combineFailures("KHInsider track resolve", originalError, fallbackError)
            }
        }

        val playable = listOfNotNull(resolved.urlFor("mp3"), resolved.urlFor("flac"), resolved.directUrl)
            .firstOrNull { candidate ->
                val scheme = runCatching { URI(candidate).scheme?.lowercase() }.getOrNull()
                scheme == "http" || scheme == "https"
            }
        if (playable == null) {
            throw IllegalStateException("KHInsider did not return a valid HTTP MP3 or FLAC URL.")
        }
        resolveCache[archiveUrl] = CachedResolve(resolved, now)
        return resolved
    }

    /** Return original image URLs; unwrap links created by the retired image proxy. */
    fun imageUrl(coverUrl: String?): String? {
        if (coverUrl.isNullOrBlank()) return null
        if (coverUrl.startsWith(baseUrl.trimEnd('/') + "/api/image")) {
            val wrapped = Uri.parse(coverUrl).getQueryParameter("url")
            if (!wrapped.isNullOrBlank()) return wrapped
        }
        return try {
            URL(URL(KhiHtmlParser.ORIGINAL_BASE + "/"), coverUrl).toString()
        } catch (_: Exception) {
            coverUrl
        }
    }

    fun clearCaches() {
        albumCache.clear()
        resolveCache.clear()
    }

    companion object {
        const val DEFAULT_BASE = "https://khinsider.squid.wtf"
        private const val RESOLVE_CACHE_TTL_MS = 3 * 60 * 1000L
        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}
