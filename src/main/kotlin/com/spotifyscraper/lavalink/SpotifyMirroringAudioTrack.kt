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
import org.slf4j.LoggerFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Spotify's own audio is DRM-protected and can never be streamed directly (same
 * constraint LavaSrc has). This track carries Spotify's metadata (title/artist/
 * duration/artwork) and only resolves an actually playable track lazily, at
 * process() time, by trying each search provider in [providers] in order
 * (default: Deezer first, then YouTube) and delegating playback to the first
 * provider that returns a match.
 *
 * Results are scored by [MirrorMatcher]: karaoke / instrumental / cover /
 * nightcore / sped-up / etc. uploads are rejected, and official uploads by the
 * actual artist (artist channel, "- Topic", VEVO) with matching title and
 * duration are preferred. For every provider except the last one, the match
 * must be confident, otherwise the next provider is tried.
 */
class SpotifyMirroringAudioTrack(
    trackInfo: AudioTrackInfo,
    // Lavaplayer's AudioTrackInfo has no slot for this, so it's carried here instead
    // and surfaced separately via SpotifyPluginInfoModifier (pluginInfo.artistUrl).
    val artistUrl: String?,
    private val providers: List<String>,
    private val durationToleranceMs: Long,
    private val playerManager: AudioPlayerManager,
    private val sourceManager: AudioSourceManager
) : DelegatedAudioTrack(trackInfo) {

    companion object {
        private val log = LoggerFactory.getLogger(SpotifyMirroringAudioTrack::class.java)
        private const val PROVIDER_TIMEOUT_SEC = 15L
    }

    // Captured explicitly rather than relying on the inherited getter, so this
    // doesn't depend on exactly what that getter is named across Lavaplayer versions.
    private val meta = trackInfo

    override fun process(executor: LocalAudioTrackExecutor) {
        // Search with the primary artist only: "Lady Gaga, Bruno Mars - X" makes
        // Deezer return only covers/karaoke, "Lady Gaga - X" returns the original.
        val primaryArtist = meta.author.split(",", "&").first().trim().ifEmpty { meta.author }
        val searchText = "$primaryArtist - ${meta.title}"
        val errors = mutableListOf<String>()

        for ((index, template) in providers.withIndex()) {
            val isLast = index == providers.lastIndex
            val query = template
                .replace("%QUERY%", searchText)
                .replace("%TITLE%", meta.title)
                .replace("%ARTISTS%", meta.author)
                .replace("%ARTIST%", primaryArtist)

            val candidates = try {
                search(query)
            } catch (e: Exception) {
                errors += "$query -> ${e.message}"
                log.debug("Mirror provider failed: {} ({})", query, e.message)
                continue
            }

            val picked = pick(candidates, strict = !isLast)
            if (picked == null) {
                errors += "$query -> no matching result"
                continue
            }

            log.debug("Mirrored '{}' via '{}' -> {}", searchText, query, picked.info.uri)
            try {
                processDelegate(picked as InternalAudioTrack, executor)
                return
            } catch (e: Exception) {
                // The search matched but the source then refused to stream (e.g. Deezer
                // "License token has no sufficient rights", expired arl, region lock).
                // If nothing has been played yet, fall through to the next provider
                // instead of failing the whole track.
                val nothingPlayedYet = executor.position < 1000
                if (isLast || !nothingPlayedYet || isInterruption(e)) throw e
                errors += "$query -> playback failed: ${e.message}"
                log.warn(
                    "Playback via '{}' failed before audio started ({}); trying next provider",
                    query, rootMessage(e)
                )
            }
        }

        throw FriendlyException(
            "Failed to find a playable source for \"${meta.title}\" (${errors.joinToString("; ")})",
            FriendlyException.Severity.COMMON,
            null
        )
    }

    private fun isInterruption(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.any { it is InterruptedException }

    private fun rootMessage(e: Throwable): String? =
        generateSequence(e) { it.cause }.last().message ?: e.message

    /** Delegates to [MirrorMatcher], which rejects karaoke/instrumental/cover/etc. uploads. */
    private fun pick(candidates: List<AudioTrack>, strict: Boolean): AudioTrack? {
        val idx = MirrorMatcher.pick(
            candidates.map { MirrorMatcher.Candidate(it.info.title ?: "", it.info.author ?: "", it.info.length) },
            spotifyTitle = meta.title,
            spotifyArtist = meta.author,
            spotifyLengthMs = meta.length,
            durationToleranceMs = durationToleranceMs,
            strict = strict
        ) ?: return null
        return candidates[idx]
    }

    private fun search(query: String): List<AudioTrack> {
        val future = CompletableFuture<List<AudioTrack>>()

        playerManager.loadItem(query, object : AudioLoadResultHandler {
            override fun trackLoaded(track: AudioTrack) {
                future.complete(listOf(track))
            }

            override fun playlistLoaded(playlist: AudioPlaylist) {
                future.complete(playlist.tracks.take(10))
            }

            override fun noMatches() {
                future.complete(emptyList())
            }

            override fun loadFailed(exception: FriendlyException) {
                future.completeExceptionally(exception)
            }
        })

        return future.get(PROVIDER_TIMEOUT_SEC, TimeUnit.SECONDS)
    }

    override fun makeShallowClone(): AudioTrack =
        SpotifyMirroringAudioTrack(meta, artistUrl, providers, durationToleranceMs, playerManager, sourceManager)

    override fun getSourceManager(): AudioSourceManager = sourceManager
}
