package com.spotifyscraper.lavalink

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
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
 * Resolves Spotify track/album/playlist URLs using the *real* Spotify Web API,
 * authenticated with a short-lived anonymous access token minted from
 * Spotify's own embed page (see [SpotifyTokenProvider]) - the same trick a
 * LavaSrc customTokenEndpoint sidecar provides, done in-process here instead.
 *
 * This replaces the previous approach of scraping track data straight out of
 * the embed page's __NEXT_DATA__ blob (props.pageProps.state.data.entity...),
 * which is undocumented, frontend-only JSON that Spotify can and does change
 * without notice (this is what previously broke with "No playable tracks
 * found" errors). The Web API's response shape below is documented and
 * stable: https://developer.spotify.com/documentation/web-api
 *
 * Playlists are capped at PLAYLIST_TRACK_LIMIT tracks per resolve (a single
 * page) - larger playlists aren't fully expanded yet.
 */
class SpotifyApiClient(private val timeoutMs: Long) {

    companion object {
        private const val PLAYLIST_TRACK_LIMIT = 100
    }

    private val mapper = ObjectMapper()
    private val tokenProvider = SpotifyTokenProvider(timeoutMs)

    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(timeoutMs))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    fun resolve(type: String, id: String): SpotifyResolved {
        return when (type) {
            "track" -> resolveTrack(id)
            "album" -> resolveAlbum(id)
            "playlist" -> resolvePlaylist(id)
            else -> throw SpotifyResolutionException("Unsupported Spotify resource type: $type")
        }
    }

    private fun resolveTrack(id: String): SpotifyResolved {
        val track = apiGet("https://api.spotify.com/v1/tracks/$id")
        val trackData = parseTrackNode(track)
            ?: throw SpotifyResolutionException("No playable tracks found for track/$id")
        val imageUrl = extractBestImageUrl(track.path("album").path("images"))
        return SpotifyResolved(
            type = "track",
            id = id,
            title = trackData.title,
            author = trackData.artist,
            imageUrl = imageUrl,
            tracks = listOf(trackData)
        )
    }

    private fun resolveAlbum(id: String): SpotifyResolved {
        val album = apiGet("https://api.spotify.com/v1/albums/$id")
        val title = album.path("name").asText("Unknown album")
        val author = firstArtistName(album.path("artists")) ?: "Unknown artist"
        val imageUrl = extractBestImageUrl(album.path("images"))

        val items = album.path("tracks").path("items")
        val tracks = if (items.isArray) items.mapNotNull { parseTrackNode(it) } else emptyList()

        if (tracks.isEmpty()) {
            throw SpotifyResolutionException("No playable tracks found for album/$id")
        }

        return SpotifyResolved(
            type = "album",
            id = id,
            title = title,
            author = author,
            imageUrl = imageUrl,
            tracks = tracks
        )
    }

    private fun resolvePlaylist(id: String): SpotifyResolved {
        val meta = apiGet("https://api.spotify.com/v1/playlists/$id?fields=name,owner.display_name,images")
        val title = meta.path("name").asText("Unknown playlist")
        val author = meta.path("owner").path("display_name").asText("Unknown")
        val imageUrl = extractBestImageUrl(meta.path("images"))

        val tracksResponse = apiGet("https://api.spotify.com/v1/playlists/$id/tracks?limit=$PLAYLIST_TRACK_LIMIT")
        val items = tracksResponse.path("items")
        val tracks = if (items.isArray) {
            items.mapNotNull { item ->
                val trackNode = item.path("track")
                if (trackNode.isMissingNode || trackNode.isNull) null else parseTrackNode(trackNode)
            }
        } else emptyList()

        if (tracks.isEmpty()) {
            throw SpotifyResolutionException("No playable tracks found for playlist/$id")
        }

        return SpotifyResolved(
            type = "playlist",
            id = id,
            title = title,
            author = author,
            imageUrl = imageUrl,
            tracks = tracks
        )
    }

    private fun parseTrackNode(node: JsonNode): SpotifyTrackData? {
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

    private fun extractBestImageUrl(imagesNode: JsonNode): String? {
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
        if (response.statusCode() !in 200..299) {
            throw SpotifyResolutionException("Spotify API returned HTTP ${response.statusCode()} for $url")
        }

        return try {
            mapper.readTree(response.body())
        } catch (e: Exception) {
            throw SpotifyResolutionException("Failed to parse Spotify API response: ${e.message}")
        }
    }
}
