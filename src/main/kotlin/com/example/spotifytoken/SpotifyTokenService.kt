package com.example.spotifytoken

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import okhttp3.OkHttpClient
import okhttp3.Request
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Kotlin port of the Node/Playwright token fetcher.
 *
 * Design change from the original: instead of launching a headless Chromium
 * browser to render open.spotify.com/embed/track/... and scrape __NEXT_DATA__,
 * this calls Spotify's underlying token endpoint directly. It returns the same
 * JSON shape (clientId, accessToken, accessTokenExpirationTimestampMs,
 * isAnonymous) without needing a browser dependency inside the JVM plugin,
 * which keeps the plugin jar small and avoids bundling/launching Chromium
 * from inside Lavalink.
 *
 * Caching behaviour matches the original: cache the token, refresh
 * CACHE_MARGIN_MS before it actually expires, and fall back to serving a
 * stale token rather than failing outright if a refresh attempt errors out.
 */
@Service
class SpotifyTokenService {

    private val log = LoggerFactory.getLogger(SpotifyTokenService::class.java)
    private val mapper = ObjectMapper().registerKotlinModule()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    // Guards refreshes so concurrent requests don't all hit Spotify at once;
    // this replaces the JS isFetching/fetchQueue pair with a plain lock, which
    // is simpler on the JVM since callers just block on a monitor instead of
    // needing an explicit promise queue.
    private val refreshLock = ReentrantLock()

    @Volatile
    private var cachedToken: SpotifyToken? = null

    @Volatile
    private var cacheExpiry: Long = 0

    companion object {
        private const val TOKEN_URL =
            "https://open.spotify.com/get_access_token?reason=transport&productType=embed"
        private const val CACHE_MARGIN_MS = 5 * 60 * 1000L // refresh 5 min before expiry
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    }

    fun getToken(): SpotifyToken {
        cachedToken?.let { if (System.currentTimeMillis() < cacheExpiry) return it }

        refreshLock.withLock {
            // re-check now that we hold the lock, in case another thread
            // already refreshed while we were waiting for it
            cachedToken?.let { if (System.currentTimeMillis() < cacheExpiry) return it }

            return try {
                val token = fetchFromSpotify()
                cachedToken = token
                cacheExpiry = System.currentTimeMillis() + maxOf(
                    token.accessTokenExpirationTimestampMs - System.currentTimeMillis() - CACHE_MARGIN_MS,
                    0
                )
                log.info("Fetched new Spotify token, expires at {}", token.accessTokenExpirationTimestampMs)
                token
            } catch (e: Exception) {
                log.error("Failed to fetch Spotify token: {}", e.message)
                val stale = cachedToken
                if (stale != null) {
                    log.warn("Returning stale cached token instead of failing the request")
                    stale
                } else {
                    throw e
                }
            }
        }
    }

    private fun fetchFromSpotify(): SpotifyToken {
        val request = Request.Builder()
            .url(TOKEN_URL)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("Spotify token endpoint returned HTTP ${response.code}")
            }
            val body = response.body?.string()
                ?: throw IllegalStateException("Empty response body from Spotify token endpoint")
            return mapper.readValue(body, SpotifyToken::class.java)
        }
    }
}
