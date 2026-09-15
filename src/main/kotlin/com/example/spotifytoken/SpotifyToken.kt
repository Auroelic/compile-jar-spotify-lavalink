package com.example.spotifytoken

import com.fasterxml.jackson.annotation.JsonIgnoreProperties

/**
 * Shape of the token payload. This matches what LavaSrc's customTokenEndpoint
 * expects: clientId, accessToken, accessTokenExpirationTimestampMs, isAnonymous.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class SpotifyToken(
    val clientId: String = "unknown",
    val accessToken: String = "",
    val accessTokenExpirationTimestampMs: Long = 0,
    val isAnonymous: Boolean = true
)
