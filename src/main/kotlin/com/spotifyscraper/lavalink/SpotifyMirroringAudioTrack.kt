package com.spotifyscraper.lavalink

import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.source.AudioSourceManager
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import com.sedmelluq.discord.lavaplayer.track.DelegatedAudioTrack
import com.sedmelluq.discord.lavaplayer.track.InternalAudioTrack
import com.sedmelluq.discord.lavaplayer.track.playback.LocalAudioTrackExecutor
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Spotify's own audio is DRM-protected and can never be streamed directly (same
 * constraint LavaSrc has). This track carries Spotify's metadata (title/artist/
 * duration) but only resolves an actually playable track lazily, at process()
 * time, by searching [provider] (e.g. "ytsearch:%QUERY%") through the same
 * AudioPlayerManager and delegating playback to whatever it finds first.
 */
class SpotifyMirroringAudioTrack(
    trackInfo: AudioTrackInfo,
    // Lavaplayer's AudioTrackInfo has no slot for this, so it's carried here instead
    // and surfaced separately via SpotifyPluginInfoModifier (pluginInfo.artistUrl).
    val artistUrl: String?,
    private val provider: String,
    private val playerManager: AudioPlayerManager,
    private val sourceManager: AudioSourceManager
) : DelegatedAudioTrack(trackInfo) {

    // Captured explicitly rather than relying on the inherited getter, so this
    // doesn't depend on exactly what that getter is named across Lavaplayer versions.
    private val meta = trackInfo

    override fun process(executor: LocalAudioTrackExecutor) {
        val query = provider.replace("%QUERY%", "${meta.author} - ${meta.title}")
        val future = CompletableFuture<AudioTrack>()

        playerManager.loadItem(query, object : AudioLoadResultHandler {
            override fun trackLoaded(track: AudioTrack) {
                future.complete(track)
            }

            override fun playlistLoaded(playlist: AudioPlaylist) {
                val first = playlist.tracks.firstOrNull()
                if (first != null) {
                    future.complete(first)
                } else {
                    future.completeExceptionally(
                        FriendlyException("No mirror results for \"$query\"", FriendlyException.Severity.COMMON, null)
                    )
                }
            }

            override fun noMatches() {
                future.completeExceptionally(
                    FriendlyException("No mirror results for \"$query\"", FriendlyException.Severity.COMMON, null)
                )
            }

            override fun loadFailed(exception: FriendlyException) {
                future.completeExceptionally(exception)
            }
        })

        val delegate = try {
            future.get(20, TimeUnit.SECONDS)
        } catch (e: Exception) {
            throw FriendlyException(
                "Failed to resolve playable source for \"${meta.title}\": ${e.message}",
                FriendlyException.Severity.COMMON,
                e
            )
        }

        processDelegate(delegate as InternalAudioTrack, executor)
    }

    override fun makeShallowClone(): AudioTrack =
        SpotifyMirroringAudioTrack(meta, artistUrl, provider, playerManager, sourceManager)

    override fun getSourceManager(): AudioSourceManager = sourceManager
}
