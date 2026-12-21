package com.spotifyscraper.lavalink

import java.text.Normalizer
import kotlin.math.abs

/**
 * Picks the best search result to mirror a Spotify track with, so that we play
 * the real recording (with the actual singer) instead of a karaoke /
 * instrumental / cover / sped-up / etc. upload that merely has a similar
 * title and duration.
 *
 * Pure logic, no Lavaplayer types, so it's easy to test.
 */
object MirrorMatcher {

    data class Candidate(val title: String, val author: String, val lengthMs: Long)

    /**
     * Words that mark an upload as NOT the original vocal recording. A result
     * containing any of these is rejected - unless the Spotify title itself
     * contains the same word (e.g. the Spotify track really is a "Live" or
     * "Acoustic" or "Remix" version).
     */
    private val BAD_MARKERS = listOf(
        "karaoke", "instrumental", "inst.", "off vocal", "offvocal", "minus one", "minusone",
        "backing track", "no vocals", "without vocals", "vocals only", "acapella", "a cappella",
        "cover", "covered by", "tribute", "in the style of", "made famous by", "originally performed",
        "piano version", "piano cover", "guitar cover", "drum cover", "bass cover", "music box",
        "lullaby", "8d", "8d audio", "16d", "nightcore", "sped up", "speed up", "slowed", "reverb",
        "bass boosted", "remix", "mashup", "live", "concert", "acoustic", "tutorial", "lesson",
        "how to play", "chords", "reaction", "parody", "fan made", "fanmade", "ai cover", "loop",
        "1 hour", "10 hours", "extended", "edit audio", "midi", "synthesia", "ringtone",
        "versi koplo", "koplo", "dangdut version", "lirik dan chord", "performance", "talk show",
        "live session", "showcase", "medley", "originally", "originally by", "8 bit", "8bit",
        "emulation", "melody", "lower key", "higher key", "sing along", "singalong"
    )

    fun pick(
        candidates: List<Candidate>,
        spotifyTitle: String,
        spotifyArtist: String,
        spotifyLengthMs: Long,
        durationToleranceMs: Long,
        strict: Boolean
    ): Int? {
        if (candidates.isEmpty()) return null

        val knownLength = spotifyLengthMs > 0 && spotifyLengthMs != Long.MAX_VALUE
        val normSpotifyTitle = normalize(spotifyTitle)
        val allowedMarkers = BAD_MARKERS.filter { containsWord(normSpotifyTitle, normalize(it)) }.toSet()
        val artists = spotifyArtist.split(",", "&", " feat. ", " ft. ", " x ")
            .map { normalize(it) }
            .filter { it.length >= 2 }
        val artistWords = artists.flatMap { it.split(' ') }.filter { it.length >= 4 }.toSet()
        val spotifyHasFeat = FEAT_REGEX.containsMatchIn(normSpotifyTitle) || artists.size > 1

        val scored = candidates.mapIndexedNotNull { index, c ->
            val text = normalize("${c.title} ${c.author}")
            if (BAD_MARKERS.any { it !in allowedMarkers && containsWord(text, normalize(it)) }) {
                return@mapIndexedNotNull null
            }

            val diff = if (knownLength) abs(c.lengthMs - spotifyLengthMs) else 0L
            if (knownLength && diff > durationToleranceMs) {
                if (strict) return@mapIndexedNotNull null
                // Final provider: still allow a looser match (different radio edit etc.)
                if (diff > maxOf(durationToleranceMs * 3, 30_000L)) return@mapIndexedNotNull null
            }

            val normTitle = normalize(c.title)
            val normAuthor = normalize(c.author)
            val authorIsArtist = artists.any { normAuthor.contains(it) } ||
                artistWords.any { containsWord(normAuthor, it) }
            val titleHasArtist = artists.any { normTitle.contains(it) } ||
                artistWords.any { containsWord(normTitle, it) }

            // Non-final providers (Deezer, YouTube Music) list the real performer in
            // the author field, so require it to be the Spotify artist - this is what
            // rejects plain-titled piano/instrumental/cover uploads ("SirTeclas",
            // "FKJ", "Postmodern Jukebox", ...).
            if (strict && !authorIsArtist) return@mapIndexedNotNull null

            var score = 0.0
            if (!authorIsArtist && !titleHasArtist) score -= 3.0

            // Uploaded by the artist themselves / official auto-generated channels.
            if (artists.any { normAuthor.contains(it) }) score += 4.0
            if (normAuthor.endsWith(" topic") || normAuthor.contains("vevo")) score += 3.0
            if (normAuthor.contains("official")) score += 1.0

            // Title / artist present in the result.
            if (normTitle.contains(normSpotifyTitle) || normSpotifyTitle.contains(normTitle)) score += 3.0
            else if (wordOverlap(normSpotifyTitle, normTitle) >= 0.6) score += 1.5
            if (artists.any { normTitle.contains(it) || normAuthor.contains(it) }) score += 2.0
            else if (artistWords.any { containsWord(normTitle, it) || containsWord(normAuthor, it) }) score += 1.0
            if (containsWord(normTitle, "official")) score += 1.5
            else if (containsWord(normTitle, "audio")) score += 0.5

            // Someone else credited ("... | X ft. Y") while Spotify has no featured
            // artist -> most likely a cover/performance by another singer.
            if (!spotifyHasFeat && FEAT_REGEX.containsMatchIn(normTitle)) score -= 3.0

            // Duration closeness (0..3).
            if (knownLength) score += 3.0 * (1.0 - (diff.toDouble() / durationToleranceMs).coerceAtMost(1.0))

            // Slight preference for the search engine's own ranking.
            score -= index * 0.15

            index to score
        }

        val best = scored.maxByOrNull { it.second } ?: return null
        // In strict mode (not the last provider) require at least some evidence
        // that this is the right song, not just a similar duration.
        if (strict && best.second < 4.0) return null
        return best.first
    }

    private val FEAT_REGEX = Regex("(^|\\s)(feat|feat\\.|ft|ft\\.|featuring)(\\s|$)")

    private fun normalize(s: String): String {
        val noAccents = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        return noAccents.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}.]+"), " ")
            .trim()
    }

    private fun containsWord(text: String, phrase: String): Boolean {
        if (phrase.isBlank()) return false
        return Regex("(^|\\s)" + Regex.escape(phrase) + "($|\\s)").containsMatchIn(text)
    }

    private fun wordOverlap(a: String, b: String): Double {
        val wa = a.split(' ').filter { it.isNotBlank() }.toSet()
        if (wa.isEmpty()) return 0.0
        val wb = b.split(' ').filter { it.isNotBlank() }.toSet()
        return wa.count { it in wb }.toDouble() / wa.size
    }
}
