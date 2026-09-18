package com.spotifyscraper.lavalink

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Mints a fresh, one-time-use anonymous Spotify Web API access token for
 * every single call - it is never cached or reused.
 *
 * Same trick used by the reference Node.js token-endpoint service (and by
 * LavaSrc's customTokenEndpoint sidecars in general): Spotify's own embed
 * page (open.spotify.com/embed/{type}/{id}) ships a short-lived anonymous
 * access token inside its __NEXT_DATA__ blob, at
 * props.pageProps.state.settings.session.accessToken. Any public, valid
 * resource id works as the "anchor" here - it's just a vehicle to load the
 * page and mint a token, unrelated to whichever track/album/playlist gets
 * resolved with it afterwards.
 *
 * Reusing one token across many api.spotify.com calls is what triggered
 * HTTP 429s in practice, so this deliberately does NOT cache: getToken()
 * always performs a fresh embed-page fetch. To stay resilient if one anchor
 * resource gets region-locked or taken down, it tries a short fallback list
 * of anchors in order and returns the first one that yields a token.
 */
class SpotifyTokenProvider(private val timeoutMs: Long) {

    companion object {
        // Any public, valid resources work as anchors - their content is irrelevant,
        // they're only a vehicle to load an embed page and mint a token. Kept as a
        // list (not just one) so a region-locked/removed anchor doesn't take the
        // whole plugin down with it.
        private val ANCHOR_RESOURCES = listOf(
            "track" to "11dFghVXANMlKmJXsNCbNl",     // Rick Astley - Never Gonna Give You Up
            "playlist" to "37i9dQZF1DXcBWIGoYBM5M",  // Today's Top Hits (official Spotify playlist)
            "album" to "4LH4d3cOWNNsVw41Gqt2kv"      // Random Access Memories
        )
    }

    private val mapper = ObjectMapper()

    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(timeoutMs))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    private val nextDataRegex =
        Regex("""<script[^>]+id="__NEXT_DATA__"[^>]*>([\s\S]*?)</script>""")

    /**
     * Always fetches a brand new token - no caching, no reuse. Tries each
     * anchor resource in order until one succeeds.
     */
    fun getToken(): String {
        var lastError: Exception? = null

        for ((type, id) in ANCHOR_RESOURCES) {
            try {
                return fetchTokenFromAnchor(type, id)
            } catch (e: Exception) {
                lastError = e
                // fall through to the next anchor resource
            }
        }

        throw SpotifyResolutionException(
            "Failed to obtain an anonymous Spotify token from any anchor resource: ${lastError?.message}"
        )
    }

    private fun fetchTokenFromAnchor(type: String, id: String): String {
        val url = "https://open.spotify.com/embed/$type/$id"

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
            throw SpotifyResolutionException("Network error fetching $url for token: ${e.message}")
        }

        if (response.statusCode() !in 200..299) {
            throw SpotifyResolutionException("Spotify returned HTTP ${response.statusCode()} while fetching token from $url")
        }

        val html = response.body()
        val match = nextDataRegex.find(html)
            ?: throw SpotifyResolutionException(
                "__NEXT_DATA__ not found in embed page $url (Spotify may have changed the page structure)"
            )

        val root: JsonNode = try {
            mapper.readTree(match.groupValues[1])
        } catch (e: Exception) {
            throw SpotifyResolutionException("Failed to parse __NEXT_DATA__ JSON from $url: ${e.message}")
        }

        val session = root.at("/props/pageProps/state/settings/session")
        val accessToken = session.get("accessToken")?.asText()
        if (session.isMissingNode || accessToken.isNullOrBlank()) {
            throw SpotifyResolutionException(
                "Access token not found in embed page data from $url (Spotify may have changed the page structure)"
            )
        }

        return accessToken
    }
}
