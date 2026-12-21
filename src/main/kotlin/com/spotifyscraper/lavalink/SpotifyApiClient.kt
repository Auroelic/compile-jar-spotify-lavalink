package com.spotifyscraper.lavalink

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Thrown for any recoverable failure while resolving a Spotify resource
 * (network error, HTTP error, private/removed resource).
 */
class SpotifyResolutionException(message: String) : Exception(message)

data class SpotifyTrackData(
    val id: String,
    val title: String,
    val artist: String,
    val artistUrl: String?,
    val imageUrl: String?,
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
 * Resolves Spotify track/album/playlist URLs purely by scraping Spotify's
 * public embed pages (open.spotify.com/embed/{type}/{id} -> __NEXT_DATA__).
 * api.spotify.com/v1 is NOT used at all: with an anonymous embed token it
 * answers 429 practically every time, which is exactly why every track in a
 * playlist used to end up with the playlist's cover instead of its own.
 *
 * - TRACK: the embed entity IS the track. Title, artists (with artist uri ->
 *   artistUrl), duration and cover art (visualIdentity.image) all come from it.
 *
 * - ALBUM / PLAYLIST: the container's trackList gives order/title/artist/
 *   duration, but no per-track cover or artist uri. Each track is then
 *   enriched from its OWN track embed page (same data as the TRACK case), in
 *   parallel with a bounded thread pool. Results are cached per track id so
 *   re-loading the same playlist is cheap. If a single track's enrichment
 *   fails, only that track falls back to the container's cover.
 */
class SpotifyApiClient(
    private val timeoutMs: Long,
    enrichConcurrency: Int = 8,
    private val enrichEnabled: Boolean = true
) {

    companion object {
        private val log = LoggerFactory.getLogger(SpotifyApiClient::class.java)
        private const val CACHE_MAX_ENTRIES = 5000
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    }

    private val mapper = ObjectMapper()

    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(timeoutMs))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    private val nextDataRegex =
        Regex("""<script[^>]+id="__NEXT_DATA__"[^>]*>([\s\S]*?)</script>""")

    private val enrichPool: ExecutorService = run {
        val counter = AtomicInteger()
        Executors.newFixedThreadPool(enrichConcurrency.coerceIn(1, 32)) { r ->
            Thread(r, "spotifyscraper-enrich-${counter.incrementAndGet()}").apply { isDaemon = true }
        }
    }

    // Small LRU cache: track id -> fully enriched track data.
    private val trackCache = object : LinkedHashMap<String, SpotifyTrackData>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SpotifyTrackData>?) =
            size > CACHE_MAX_ENTRIES
    }

    fun resolve(type: String, id: String): SpotifyResolved {
        return when (type) {
            "track" -> resolveTrack(id)
            "album", "playlist" -> resolveCollection(type, id)
            else -> throw SpotifyResolutionException("Unsupported Spotify resource type: $type")
        }
    }

    fun shutdown() {
        enrichPool.shutdownNow()
    }

    // ===================================================================
    // TRACK
    // ===================================================================

    private fun resolveTrack(id: String): SpotifyResolved {
        val track = fetchTrack(id)
        return SpotifyResolved(
            type = "track",
            id = id,
            title = track.title,
            author = track.artist,
            imageUrl = track.imageUrl,
            tracks = listOf(track)
        )
    }

    /** Fetches one track's own embed page (cached). */
    private fun fetchTrack(id: String): SpotifyTrackData {
        synchronized(trackCache) { trackCache[id] }?.let { return it }
        val entity = fetchEmbedEntity("track", id)
        val track = parseEmbedTrackEntity(entity, id)
        synchronized(trackCache) { trackCache[id] = track }
        return track
    }

    private fun parseEmbedTrackEntity(entity: JsonNode, fallbackId: String): SpotifyTrackData {
        val title = entity.get("name")?.asText()
            ?: entity.get("title")?.asText()
            ?: "Unknown title"
        val artistsNode = entity.path("artists")
        val artist = if (artistsNode.isArray && artistsNode.size() > 0) {
            artistsNode.joinToString(", ") { it.path("name").asText("") }.ifBlank { null }
        } else null
        val artistUrl = if (artistsNode.isArray && artistsNode.size() > 0) {
            spotifyUriToUrl(artistsNode[0].path("uri").asText(null))
        } else null
        val durationMs = entity.get("duration")?.asLong()
            ?: entity.get("duration_ms")?.asLong()
            ?: 0L
        return SpotifyTrackData(
            id = fallbackId,
            title = title,
            artist = artist ?: entity.get("subtitle")?.asText() ?: "Unknown artist",
            artistUrl = artistUrl,
            imageUrl = extractBestImageUrl(entity),
            durationMs = durationMs
        )
    }

    // ===================================================================
    // ALBUM / PLAYLIST
    // ===================================================================

    private fun resolveCollection(type: String, id: String): SpotifyResolved {
        val entity = fetchEmbedEntity(type, id)

        val title = entity.get("name")?.asText()
            ?: entity.get("title")?.asText()
            ?: "Unknown title"
        val author = entity.get("subtitle")?.asText() ?: "Unknown artist"
        val collectionImageUrl = extractBestImageUrl(entity)

        val trackListNode = entity.path("trackList")
        val scraped: List<SpotifyTrackData> = if (trackListNode.isArray) {
            trackListNode.mapNotNull { item ->
                val uri = item.get("uri")?.asText() ?: return@mapNotNull null
                if (!uri.startsWith("spotify:track:")) return@mapNotNull null // skip episodes etc.
                SpotifyTrackData(
                    id = uri.substringAfterLast(':'),
                    title = item.get("title")?.asText() ?: "Unknown title",
                    artist = item.get("subtitle")?.asText() ?: "Unknown artist",
                    artistUrl = null,
                    imageUrl = null,
                    durationMs = item.get("duration")?.asLong() ?: 0L
                )
            }
        } else emptyList()

        if (scraped.isEmpty()) {
            throw SpotifyResolutionException("No playable tracks found for $type/$id")
        }

        val tracks = if (enrichEnabled) enrichTracks(scraped) else scraped

        return SpotifyResolved(
            type = type,
            id = id,
            title = title,
            author = author,
            imageUrl = collectionImageUrl,
            tracks = tracks
        )
    }

    /**
     * Replaces each scraped track with the data from its own track embed page
     * (own cover art, artist URL, full artist list). Runs in parallel; any
     * track whose fetch fails or times out keeps its scraped data unchanged.
     */
    private fun enrichTracks(tracks: List<SpotifyTrackData>): List<SpotifyTrackData> {
        val tasks = tracks.map { original ->
            Callable {
                try {
                    val fetched = fetchTrack(original.id)
                    // Keep the container's title/duration if the track page lacks them.
                    fetched.copy(
                        title = fetched.title.takeUnless { it == "Unknown title" } ?: original.title,
                        artist = fetched.artist.takeUnless { it == "Unknown artist" } ?: original.artist,
                        durationMs = if (fetched.durationMs > 0) fetched.durationMs else original.durationMs
                    )
                } catch (e: Exception) {
                    log.debug("Per-track enrichment failed for {}: {}", original.id, e.message)
                    original
                }
            }
        }

        // Overall budget so a huge playlist can't hang the load request forever.
        val budgetMs = (timeoutMs * 3).coerceAtLeast(5000L)
        val futures = enrichPool.invokeAll(tasks, budgetMs, TimeUnit.MILLISECONDS)

        var failed = 0
        val result = tracks.indices.map { i ->
            val f = futures[i]
            val value = if (f.isCancelled) null else runCatching { f.get() }.getOrNull()
            val track = value ?: tracks[i]
            if (track.imageUrl == null) failed++
            track
        }
        if (failed > 0) {
            log.warn("Per-track metadata unavailable for {}/{} tracks; using collection cover for those", failed, tracks.size)
        }
        return result
    }

    // ===================================================================
    // Shared helpers
    // ===================================================================

    private fun fetchEmbedEntity(type: String, id: String): JsonNode {
        val url = "https://open.spotify.com/embed/$type/${URLEncoder.encode(id, "UTF-8")}"

        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofMillis(timeoutMs))
            .header("User-Agent", USER_AGENT)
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

        val match = nextDataRegex.find(response.body())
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
        return entity
    }

    /**
     * Cover art lives in different places depending on the entity:
     * - visualIdentity.image: [{url, maxWidth, maxHeight}] (tracks, albums, current layout)
     * - coverArt.sources:     [{url, width, height}]       (playlists, older layout)
     * Picks the largest image available.
     */
    private fun extractBestImageUrl(entity: JsonNode): String? {
        val visual = entity.path("visualIdentity").path("image")
        if (visual.isArray && visual.size() > 0) {
            visual.filter { it.hasNonNull("url") }
                .maxByOrNull { it.path("maxWidth").asInt(0) }
                ?.get("url")?.asText()
                ?.let { return it }
        }
        val sources = entity.path("coverArt").path("sources")
        if (sources.isArray && sources.size() > 0) {
            return sources.filter { it.hasNonNull("url") }
                .maxByOrNull { it.path("width").asInt(0) }
                ?.get("url")?.asText()
        }
        return null
    }

    private fun spotifyUriToUrl(uri: String?): String? {
        if (uri.isNullOrBlank()) return null
        val parts = uri.split(':')
        if (parts.size != 3 || parts[0] != "spotify") return null
        return "https://open.spotify.com/${parts[1]}/${parts[2]}"
    }
}
