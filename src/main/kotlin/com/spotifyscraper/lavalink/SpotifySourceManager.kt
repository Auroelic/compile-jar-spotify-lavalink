package com.spotifyscraper.lavalink

import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.source.AudioSourceManager
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException
import com.sedmelluq.discord.lavaplayer.tools.Units
import com.sedmelluq.discord.lavaplayer.track.AudioItem
import com.sedmelluq.discord.lavaplayer.track.AudioReference
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import com.sedmelluq.discord.lavaplayer.track.BasicAudioPlaylist
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Service
import java.io.DataInput
import java.io.DataOutput

/**
 * Registering this as a Spring @Service is enough for Lavalink to pick it up as
 * an AudioSourceManager (see https://lavalink.dev/api/plugins). Meant to run
 * alongside LavaSrc: this only handles Spotify track/album/playlist URLs and
 * URIs, resolved by scraping Spotify's public embed pages (see
 * SpotifyApiClient) - no client id/secret needed. For albums/playlists every
 * track gets its OWN title/artist/cover from its own track embed page.
 * Does NOT do free-text search - leave LavaSrc (or another source) handling
 * everything else.
 *
 * Config (application.yml):
 *   plugins:
 *     spotifyscraper:
 *       fetch-timeout-ms: 10000
 *       # Tried in order when a track is played; first match wins.
 *       providers: "dzsearch:%QUERY%,ytmsearch:%QUERY%,ytsearch:%QUERY%"
 *       duration-tolerance-ms: 10000  # non-last providers must match Spotify's duration within this
 *       enrich-tracks: true        # per-track cover/artist for albums & playlists
 *       enrich-concurrency: 8      # parallel track-page fetches
 */
@Service
class SpotifySourceManager(
    @Value("\${plugins.spotifyscraper.fetch-timeout-ms:10000}") fetchTimeoutMs: Long,
    @Value("\${plugins.spotifyscraper.providers:dzsearch:%QUERY%,ytmsearch:%QUERY%,ytsearch:%QUERY%}") providersRaw: String,
    @Value("\${plugins.spotifyscraper.duration-tolerance-ms:10000}") private val durationToleranceMs: Long,
    @Value("\${plugins.spotifyscraper.enrich-tracks:true}") enrichTracks: Boolean,
    @Value("\${plugins.spotifyscraper.enrich-concurrency:8}") enrichConcurrency: Int,
    @Lazy private val playerManager: AudioPlayerManager
) : AudioSourceManager {

    companion object {
        private val log = LoggerFactory.getLogger(SpotifySourceManager::class.java)

        private val URL_REGEX =
            Regex("""^https?://open\.spotify\.com/(?:intl-\w+/)?(track|album|playlist)/([a-zA-Z0-9]+)""")
        private val URI_REGEX =
            Regex("""^spotify:(track|album|playlist):([a-zA-Z0-9]+)$""")
    }

    private val providers: List<String> = providersRaw.split(',')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .ifEmpty { listOf("ytsearch:%QUERY%") }

    private val client = SpotifyApiClient(fetchTimeoutMs, enrichConcurrency, enrichTracks)

    override fun getSourceName() = "spotifyscraper"

    override fun loadItem(manager: AudioPlayerManager, reference: AudioReference): AudioItem? {
        val identifier = reference.identifier ?: return null
        val match = URL_REGEX.find(identifier) ?: URI_REGEX.find(identifier) ?: return null
        val type = match.groupValues[1]
        val id = match.groupValues[2]

        return try {
            val resolved = client.resolve(type, id)
            if (type == "track") {
                buildTrack(resolved.tracks.first(), resolved.imageUrl)
            } else {
                BasicAudioPlaylist(resolved.title, resolved.tracks.map { buildTrack(it, resolved.imageUrl) }, null, false)
            }
        } catch (e: SpotifyResolutionException) {
            log.warn("Failed to resolve Spotify {} {}: {}", type, id, e.message)
            throw FriendlyException(e.message, FriendlyException.Severity.COMMON, e)
        }
    }

    // fallbackArtworkUrl is the album/playlist's own cover, used ONLY when that
    // specific track's own cover could not be fetched.
    private fun buildTrack(t: SpotifyTrackData, fallbackArtworkUrl: String?): SpotifyMirroringAudioTrack {
        val info = AudioTrackInfo(
            t.title,
            t.artist,
            if (t.durationMs > 0) t.durationMs else Units.DURATION_MS_UNKNOWN,
            t.id,
            false,
            "https://open.spotify.com/track/${t.id}",
            t.imageUrl ?: fallbackArtworkUrl,
            null
        )
        return SpotifyMirroringAudioTrack(info, t.artistUrl, providers, durationToleranceMs, playerManager, this)
    }

    override fun isTrackEncodable(track: AudioTrack) = true

    override fun encodeTrack(track: AudioTrack, output: DataOutput) {
        // artistUrl has no slot in the standard AudioTrackInfo encoding, so it needs
        // its own field here - otherwise it's lost the moment a track round-trips
        // through an encoded track string (e.g. queued via the REST API).
        val artistUrl = (track as? SpotifyMirroringAudioTrack)?.artistUrl
        output.writeUTF(artistUrl ?: "")
    }

    override fun decodeTrack(trackInfo: AudioTrackInfo, input: DataInput): AudioTrack {
        val artistUrl = input.readUTF().ifEmpty { null }
        return SpotifyMirroringAudioTrack(trackInfo, artistUrl, providers, durationToleranceMs, playerManager, this)
    }

    override fun shutdown() {
        client.shutdown()
    }
}
