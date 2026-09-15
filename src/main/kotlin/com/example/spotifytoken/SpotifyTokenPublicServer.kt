package com.example.spotifytoken

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.sun.net.httpserver.HttpServer
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.ContextClosedEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets

/**
 * Serves GET /spotify-token on its OWN plain HTTP listener — completely
 * separate from Lavalink's embedded Undertow server.
 *
 * WHY THIS EXISTS:
 * Lavalink's `RequestAuthorizationFilter` is a servlet Filter that guards
 * every route on the main server port (including plugin @RestControllers
 * like [SpotifyTokenController]) with the configured server password. That
 * filter runs *before* Spring MVC dispatch, so it rejects unauthenticated
 * requests before they ever reach a controller or a plugin RestInterceptor
 * (RestInterceptor only runs *after* routing, so it can't rescue a request
 * the filter already 401'd).
 *
 * LavaSrc's `customTokenEndpoint` HTTP client does not send an Authorization
 * header when it calls out, so a request to
 * `http://localhost:<lavalink-port>/spotify-token` always comes back 401
 * before SpotifyTokenController's code ever runs.
 *
 * FIX: run a second, tiny listener (plain JDK HttpServer — no Spring MVC,
 * no Undertow, no filter chain involved at all) on its own port, and point
 * LavaSrc's `customTokenEndpoint` at THIS port instead. The request never
 * touches RequestAuthorizationFilter, so no auth header is ever needed.
 *
 * Configure the port in application.yml:
 * ```yaml
 * plugins:
 *   spotifytoken:
 *     publicPort: 40100   # any free port, defaults to 40100
 *     publicBind: "127.0.0.1"  # keep this loopback-only; see security note below
 * ```
 *
 * SECURITY NOTE: this listener has no authentication by design (that's the
 * whole point — it exists to serve LavaSrc's internal call). Keep
 * `publicBind` on `127.0.0.1` so it's only reachable from the same machine,
 * and don't expose this port publicly / through a reverse proxy.
 */
@Component
class SpotifyTokenPublicServer(
    private val tokenService: SpotifyTokenService,
    @Value("\${plugins.spotifytoken.publicPort:40100}") private val port: Int,
    @Value("\${plugins.spotifytoken.publicBind:127.0.0.1}") private val bindAddress: String
) {
    private val log = LoggerFactory.getLogger(SpotifyTokenPublicServer::class.java)
    private val mapper = ObjectMapper().registerKotlinModule()
    private var server: HttpServer? = null

    @EventListener(ApplicationReadyEvent::class)
    fun start() {
        val httpServer = HttpServer.create(InetSocketAddress(bindAddress, port), 0)
        httpServer.createContext("/spotify-token") { exchange ->
            try {
                if (exchange.requestMethod != "GET") {
                    exchange.sendResponseHeaders(405, -1)
                    exchange.close()
                    return@createContext
                }
                val token = tokenService.getToken()
                val body = mapper.writeValueAsBytes(token)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            } catch (e: Exception) {
                log.error("Failed to serve /spotify-token", e)
                val msg = "{\"error\":\"failed to fetch token\"}".toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(500, msg.size.toLong())
                exchange.responseBody.use { it.write(msg) }
            } finally {
                exchange.close()
            }
        }
        httpServer.start()
        server = httpServer
        log.info(
            "spotify-token-plugin: public unauthenticated token server listening on {}:{} " +
                "(separate from Lavalink's main REST port — bypasses RequestAuthorizationFilter by design)",
            bindAddress, port
        )
    }

    @EventListener(ContextClosedEvent::class)
    fun stop() {
        server?.stop(0)
    }
}
