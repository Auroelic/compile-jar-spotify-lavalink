package com.spotifyscraper.lavalink

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Thrown for any recoverable failure while resolving a Spotify resource
 * (network error, HTTP error, missing/garbled __NEXT_DATA__, private/removed resource).
 */
class SpotifyResolutionException(message: String) : Exception(message)

data class SpotifyTrackData(
    val id: String,
    val title: String,
    val artist: String,
    val durationMs: Long
)

data class SpotifyResolved(
    val type: String,
    val id: String,
    val title: String,
    val author: String,
    val imageUrl: String?,
    val tracks: List<SpotifyTrackData>
)

/**
 * Fetches Spotify's server-rendered embed page (open.spotify.com/embed/{type}/{id})
 * and extracts the __NEXT_DATA__ JSON blob already present in the raw HTML -
 * no headless browser, no Spotify client credentials needed.
 *
 * Limitation: this only works for resources you already have an id/URL for
 * (track, album, playlist). It cannot do free-text Spotify search - that requires
 * Spotify's real Web/Partner API, which the embed page does not expose.
 */
class SpotifyEmbedClient(private val timeoutMs: Long) {

    private val mapper = ObjectMapper()

    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(timeoutMs))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    private val nextDataRegex =
        Regex("""<script[^>]+id="__NEXT_DATA__"[^>]*>([\s\S]*?)</script>""")

    fun resolve(type: String, id: String): SpotifyResolved {
        val url = "https://open.spotify.com/embed/$type/${URLEncoder.encode(id, "UTF-8")}"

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
            throw SpotifyResolutionException("Network error fetching Spotify embed page: ${e.message}")
        }

        if (response.statusCode() == 404) {
            throw SpotifyResolutionException("Resource not found on Spotify: $type/$id")
        }
        if (response.statusCode() !in 200..299) {
            throw SpotifyResolutionException("Spotify returned HTTP ${response.statusCode()} for $type/$id")
        }

        val html = response.body()
        val match = nextDataRegex.find(html)
            ?: throw SpotifyResolutionException(
                "__NEXT_DATA__ not found in embed page (Spotify may have changed the page " +
                    "structure, or served an interstitial/consent page)"
            )

        val root: JsonNode = try {
            mapper.readTree(match.groupValues[1])
        } catch (e: Exception) {
            throw SpotifyResolutionException("Failed to parse __NEXT_DATA__ JSON: ${e.message}")
        }

        val entity = root.at("/props/pageProps/state/data/entity")
        if (entity.isMissingNode || entity.isNull) {
            throw SpotifyResolutionException(
                "Entity not found in page data (resource may be private, region-locked, or removed)"
            )
        }

        val title = entity.get("name")?.asText()
            ?: entity.get("title")?.asText()
            ?: "Unknown title"

        val author = entity.get("subtitle")?.asText()
            ?: entity.path("artists").let { arr ->
                if (arr.isArray && arr.size() > 0) arr[0].path("name").asText(null) else null
            }
            ?: "Unknown artist"

        val imageUrl = extractBestImageUrl(entity.path("coverArt"))

        val trackListNode = entity.path("trackList")
        val tracks = if (trackListNode.isArray) {
            trackListNode.mapNotNull { item ->
                val uri = item.get("uri")?.asText() ?: return@mapNotNull null
                SpotifyTrackData(
                    id = uri.substringAfterLast(':'),
                    title = item.get("title")?.asText() ?: "Unknown title",
                    artist = item.get("subtitle")?.asText() ?: "Unknown artist",
                    durationMs = item.get("duration")?.asLong() ?: 0L
                )
            }
        } else {
            emptyList()
        }

        if (tracks.isEmpty()) {
            throw SpotifyResolutionException("No playable tracks found for $type/$id")
        }

        return SpotifyResolved(type = type, id = id, title = title, author = author, imageUrl = imageUrl, tracks = tracks)
    }

    /**
     * Spotify's embed page exposes cover art as a "sources" array of
     * {url, width, height} at different resolutions (e.g. under coverArt,
     * or album.coverArt for track-level entities). Picks the highest-resolution
     * one available; returns null if the node has no usable sources.
     */
    private fun extractBestImageUrl(coverArtNode: JsonNode): String? {
        val sources = coverArtNode.path("sources")
        if (!sources.isArray || sources.size() == 0) return null

        return sources
            .filter { it.has("url") }
            .maxByOrNull { it.path("width").asInt(0) }
            ?.get("url")
            ?.asText()
    }
}
