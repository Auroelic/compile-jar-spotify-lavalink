package com.spotifyscraper.lavalink

import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Fetches and caches an anonymous Spotify Web API access token.
 *
 * Same trick used by the reference Node.js token-endpoint service (and by
 * LavaSrc's customTokenEndpoint sidecars in general): Spotify's own embed page
 * (open.spotify.com/embed/track/{id}) ships a short-lived anonymous access
 * token inside its __NEXT_DATA__ blob, at
 * props.pageProps.state.settings.session.accessToken. Any public, valid track
 * id works as the "anchor" here - it's just a vehicle to load the page and
 * mint a token, unrelated to whichever track/album/playlist gets resolved
 * afterwards.
 *
 * The token is cached in memory and refreshed a bit (CACHE_MARGIN_MS) before
 * it actually expires, so most resolve() calls don't pay the page-fetch cost.
 */
class SpotifyTokenProvider(private val timeoutMs: Long) {

    companion object {
        // Any long-lived, always-public track works here - doesn't affect the token itself.
        private const val ANCHOR_TRACK_ID = "11dFghVXANMlKmJXsNCbNl" // Rick Astley - Never Gonna Give You Up
        private const val CACHE_MARGIN_MS = 5 * 60 * 1000L
    }

    private val mapper = ObjectMapper()
    private val lock = ReentrantLock()

    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(timeoutMs))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    private val nextDataRegex =
        Regex("""<script[^>]+id="__NEXT_DATA__"[^>]*>([\s\S]*?)</script>""")

    @Volatile private var cachedToken: String? = null
    @Volatile private var cacheExpiryMs: Long = 0

    fun getToken(): String {
        val cached = cachedToken
        if (cached != null && System.currentTimeMillis() < cacheExpiryMs) {
            return cached
        }

        lock.withLock {
            // Another thread may have refreshed it while we waited for the lock.
            val recheck = cachedToken
            if (recheck != null && System.currentTimeMillis() < cacheExpiryMs) {
                return recheck
            }
            return fetchFreshToken()
        }
    }

    private fun fetchFreshToken(): String {
        val url = "https://open.spotify.com/embed/track/$ANCHOR_TRACK_ID"

        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofMillis(timeoutMs))
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
            )
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .GET()
            .build()

        val response: HttpResponse<String> = try {
            httpClient.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (e: Exception) {
            throw SpotifyResolutionException("Network error fetching Spotify embed page for token: ${e.message}")
        }

        if (response.statusCode() !in 200..299) {
            throw SpotifyResolutionException("Spotify returned HTTP ${response.statusCode()} while fetching token")
        }

        val html = response.body()
        val match = nextDataRegex.find(html)
            ?: throw SpotifyResolutionException(
                "__NEXT_DATA__ not found in embed page while fetching token (Spotify may have " +
                    "changed the page structure)"
            )

        val root = try {
            mapper.readTree(match.groupValues[1])
        } catch (e: Exception) {
            throw SpotifyResolutionException("Failed to parse __NEXT_DATA__ JSON for token: ${e.message}")
        }

        val session = root.at("/props/pageProps/state/settings/session")
        val accessToken = session.get("accessToken")?.asText()
        if (session.isMissingNode || accessToken.isNullOrBlank()) {
            throw SpotifyResolutionException(
                "Access token not found in embed page data (Spotify may have changed the page structure)"
            )
        }
        val expiresAtMs = session.get("accessTokenExpirationTimestampMs")?.asLong() ?: 0L

        cachedToken = accessToken
        cacheExpiryMs = if (expiresAtMs > 0) {
            (expiresAtMs - CACHE_MARGIN_MS).coerceAtLeast(System.currentTimeMillis())
        } else {
            // Spotify didn't give us an expiry for some reason - be conservative
            // and treat the token as short-lived rather than caching it forever.
            System.currentTimeMillis() + 60_000L
        }

        return accessToken
    }
}
