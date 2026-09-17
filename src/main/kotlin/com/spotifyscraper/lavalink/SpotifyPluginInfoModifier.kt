package com.spotifyscraper.lavalink

import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import dev.arbjerg.lavalink.api.AudioPluginInfoModifier
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.springframework.stereotype.Service

/**
 * Surfaces the artist URL that SpotifyEmbedClient/SpotifyMirroringAudioTrack
 * resolve into each track's `pluginInfo` JSON on the REST API - using the same
 * field name LavaSrc uses ("artistUrl"), so any client/bot already reading
 * pluginInfo.artistUrl from LavaSrc tracks picks this up for tracks resolved
 * by this plugin too, with no client-side changes needed.
 *
 * Lavaplayer's AudioTrackInfo has no built-in slot for an artist URL - that's
 * why it's carried as a plain field on SpotifyMirroringAudioTrack instead, and
 * this modifier is the one place it actually gets exposed to API consumers.
 */
@Service
class SpotifyPluginInfoModifier : AudioPluginInfoModifier {

    override fun modifyAudioTrackPluginInfo(track: AudioTrack): JsonObject? {
        val spotifyTrack = track as? SpotifyMirroringAudioTrack ?: return null
        val artistUrl = spotifyTrack.artistUrl ?: return null

        return buildJsonObject {
            put("artistUrl", artistUrl)
        }
    }

    override fun modifyAudioPlaylistPluginInfo(playlist: AudioPlaylist): JsonObject? {
        // Playlist-level artist URL isn't well-defined here (a playlist mixes
        // multiple artists); leave it to per-track pluginInfo instead.
        return null
    }
}
