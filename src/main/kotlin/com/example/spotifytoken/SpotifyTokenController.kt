package com.example.spotifytoken

import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Exposes the token at GET /spotify-token so LavaSrc's
 *   plugins.lavasrc.spotify.customTokenEndpoint
 * can point at this Lavalink instance instead of a separate Node service.
 */
@RestController
class SpotifyTokenController(private val tokenService: SpotifyTokenService) {

    private val log = LoggerFactory.getLogger(SpotifyTokenController::class.java)

    @GetMapping("/spotify-token")
    fun getToken(): ResponseEntity<SpotifyToken> {
        return try {
            ResponseEntity.ok(tokenService.getToken())
        } catch (e: Exception) {
            log.error("Failed to retrieve Spotify token", e)
            ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build()
        }
    }

    @GetMapping("/spotify-token/health")
    fun health(): Map<String, Any> {
        return mapOf(
            "status" to "ok",
            "service" to "spotify-token-plugin"
        )
    }
}
