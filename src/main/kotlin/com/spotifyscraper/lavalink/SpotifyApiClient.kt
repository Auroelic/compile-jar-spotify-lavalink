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
 * (network error, HTTP error, missing/expired token, private/removed resource).
 */
class SpotifyResolutionException(message: String) : Exception(message)

data class SpotifyTrackData(
    val id: String,
    val title: String,
    val artist: String,
    val artistUrl: String?,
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
 * Resolves Spotify track/album/playlist URLs using two different strategies
 * depending on resource type:
 *
 * - TRACK: goes through the real Spotify Web API (v1/tracks/{id}), authenticated
 *   with a short-lived anonymous access token minted from Spotify's embed page
 *   (see [SpotifyTokenProvider]). A standalone track's embed page stopped
 *   reliably exposing a populated trackList in __NEXT_DATA__, which is what
 *   broke the old scraper ("No playable tracks found" for every track), so
 *   tracks need the documented, stable Web API instead.
 *
 * - ALBUM / PLAYLIST: scraped directly from the embed page's __NEXT_DATA__
 *   blob (props.pageProps.state.data.entity.trackList) - these embed pages
 *   are themselves a rendered track list and keep working fine, so there's no
 *   need to spend extra Web API calls (and extra 429 risk) on them.
 */
class SpotifyApiClient(private val timeoutMs: Long) {

    private val mapper = ObjectMapper()
    private val tokenProvider = SpotifyTokenProvider(timeoutMs)

    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(timeoutMs))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    private val nextDataRegex =
        Regex("""<script[^>]+id="__NEXT_DATA__"[^>]*>([\s\S]*?)</script>""")

    fun resolve(type: String, id: String): SpotifyResolved {
        return when (type) {
            "track" -> resolveTrackViaApi(id)
            "album", "playlist" -> resolveViaEmbedScraping(type, id)
            else -> throw SpotifyResolutionException("Unsupported Spotify resource type: $type")
        }
    }

    // ===================================================================
    // TRACK: real Web API, authenticated with a fresh anonymous token
    // ===================================================================

    private fun resolveTrackViaApi(id: String): SpotifyResolved {
        val track = apiGet("https://api.spotify.com/v1/tracks/$id")
        val trackData = parseApiTrackNode(track)
            ?: throw SpotifyResolutionException("No playable tracks found for track/$id")
        val imageUrl = extractBestImageUrlFromApi(track.path("album").path("images"))
        return SpotifyResolved(
            type = "track",
            id = id,
            title = trackData.title,
            author = trackData.artist,
            imageUrl = imageUrl,
            tracks = listOf(trackData)
        )
    }

    private fun parseApiTrackNode(node: JsonNode): SpotifyTrackData? {
        if (node.isMissingNode || node.isNull) return null
        val id = node.get("id")?.asText() ?: return null
        val title = node.path("name").asText("Unknown title")
        val artistsNode = node.path("artists")
        val artist = firstArtistName(artistsNode) ?: "Unknown artist"
        val artistUrl = if (artistsNode.isArray && artistsNode.size() > 0) {
            artistsNode[0].path("external_urls").path("spotify").asText(null)
        } else null
        val durationMs = node.path("duration_ms").asLong(0L)
        return SpotifyTrackData(id = id, title = title, artist = artist, artistUrl = artistUrl, durationMs = durationMs)
    }

    private fun firstArtistName(artistsNode: JsonNode): String? {
        if (!artistsNode.isArray || artistsNode.size() == 0) return null
        val joined = artistsNode.joinToString(", ") { it.path("name").asText("") }
        return joined.ifBlank { null }
    }

    private fun extractBestImageUrlFromApi(imagesNode: JsonNode): String? {
        if (!imagesNode.isArray || imagesNode.size() == 0) return null
        return imagesNode
            .filter { it.has("url") }
            .maxByOrNull { it.path("width").asInt(0) }
            ?.path("url")
            ?.asText(null)
    }

    private fun apiGet(url: String): JsonNode {
        val token = tokenProvider.getToken()

        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofMillis(timeoutMs))
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .GET()
            .build()

        val response: HttpResponse<String> = try {
            httpClient.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (e: Exception) {
            throw SpotifyResolutionException("Network error calling Spotify API: ${e.message}")
        }

        if (response.statusCode() == 404) {
            throw SpotifyResolutionException("Resource not found on Spotify: $url")
        }
        if (response.statusCode() == 401) {
            throw SpotifyResolutionException("Spotify API rejected the anonymous token (401) for $url")
        }
        if (response.statusCode() == 429) {
            throw SpotifyResolutionException("Spotify API rate-limited us (429) for $url")
        }
        if (response.statusCode() !in 200..299) {
            throw SpotifyResolutionException("Spotify API returned HTTP ${response.statusCode()} for $url")
        }

        return try {
            mapper.readTree(response.body())
        } catch (e: Exception) {
            throw SpotifyResolutionException("Failed to parse Spotify API response: ${e.message}")
        }
    }

    // ===================================================================
    // ALBUM / PLAYLIST: scrape the embed page's __NEXT_DATA__ directly
    // ===================================================================

    private fun resolveViaEmbedScraping(type: String, id: String): SpotifyResolved {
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

        val imageUrl = extractBestImageUrlFromEmbed(entity.path("coverArt"))

        val trackListNode = entity.path("trackList")
        val tracks = if (trackListNode.isArray) {
            trackListNode.mapNotNull { item ->
                val uri = item.get("uri")?.asText() ?: return@mapNotNull null
                SpotifyTrackData(
                    id = uri.substringAfterLast(':'),
                    title = item.get("title")?.asText() ?: "Unknown title",
                    artist = item.get("subtitle")?.asText() ?: "Unknown artist",
                    artistUrl = extractArtistUrlFromEmbed(item),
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
     * {url, width, height} at different resolutions under coverArt.
     * Picks the highest-resolution one available; returns null if the node
     * has no usable sources.
     */
    private fun extractBestImageUrlFromEmbed(coverArtNode: JsonNode): String? {
        val sources = coverArtNode.path("sources")
        if (!sources.isArray || sources.size() == 0) return null

        return sources
            .filter { it.has("url") }
            .maxByOrNull { it.path("width").asInt(0) }
            ?.get("url")
            ?.asText()
    }

    /**
     * Extracts the artist's Spotify URL from a track-list item node. The
     * embed page's __NEXT_DATA__ shape isn't fully stable/documented, so
     * this tries several layers before giving up:
     *   1. artists[0].uri                   -> "spotify:artist:ID" (most common)
     *   2. artists[0].id                    -> raw ID, no scheme
     *   3. artists[0].external_urls.spotify -> already a full URL
     *   4. artist.uri / artist.id           -> singular "artist" object instead of array
     * Returns null (never throws) if none of these are present, so a missing
     * artist URL degrades gracefully instead of failing the whole resolution.
     */
    private fun extractArtistUrlFromEmbed(node: JsonNode): String? {
        val artistsArr = node.path("artists")
        if (artistsArr.isArray && artistsArr.size() > 0) {
            val first = artistsArr[0]
            spotifyArtistUriToUrl(first.get("uri")?.asText())?.let { return it }
            first.get("id")?.asText()?.takeIf { it.isNotBlank() }?.let {
                return "https://open.spotify.com/artist/$it"
            }
            first.path("external_urls").get("spotify")?.asText()?.takeIf { it.isNotBlank() }?.let {
                return it
            }
        }

        val artistNode = node.path("artist")
        if (!artistNode.isMissingNode && !artistNode.isNull) {
            spotifyArtistUriToUrl(artistNode.get("uri")?.asText())?.let { return it }
            artistNode.get("id")?.asText()?.takeIf { it.isNotBlank() }?.let {
                return "https://open.spotify.com/artist/$it"
            }
        }

        return null
    }

    private fun spotifyArtistUriToUrl(uri: String?): String? {
        if (uri == null) return null
        val match = Regex("""^spotify:artist:([a-zA-Z0-9]+)$""").find(uri) ?: return null
        return "https://open.spotify.com/artist/${match.groupValues[1]}"
    }
}
