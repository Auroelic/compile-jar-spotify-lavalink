# spotify-token-plugin

A native Lavalink plugin (Kotlin) that replaces the standalone Node/Express +
Playwright token server. It builds straight into a `.jar` you drop into
Lavalink's `plugins/` folder — no separate Node process, no Chromium.

## What changed vs. the Node version

- The Node server launched a real headless Chromium via Playwright to render
  `open.spotify.com/embed/track/...` and scrape `__NEXT_DATA__` for the token.
- This plugin calls Spotify's underlying token endpoint
  (`open.spotify.com/get_access_token?reason=transport&productType=embed`)
  directly over HTTP with OkHttp. Same JSON shape comes back
  (`clientId`, `accessToken`, `accessTokenExpirationTimestampMs`,
  `isAnonymous`), but there's no browser to launch, so it's a much lighter
  dependency to run inside Lavalink's JVM.
- The cache/refresh logic (refresh 5 minutes before expiry, fall back to a
  stale token instead of failing outright) is ported as-is, just using a
  `ReentrantLock` instead of the JS `isFetching` + promise-queue pattern.

## Project layout

```
spotify-token-plugin/
├── build.gradle.kts
├── settings.gradle.kts
└── src/main/kotlin/com/example/spotifytoken/
    ├── SpotifyToken.kt            # the token DTO
    ├── SpotifyTokenService.kt     # fetch + cache logic
    └── SpotifyTokenController.kt  # GET /spotify-token, GET /spotify-token/health
```

## Building the jar via GitHub Actions (recommended)

This project was written against the real files/structure documented at
lavalink.dev (Plugin Development page) and the official
`lavalink-devs/lavalink-plugin-template`. **I couldn't compile it in my
sandbox** — the container's network allowlist doesn't include Maven Central
or the Gradle Plugin Portal, which this build needs. A GitHub Actions runner
has no such restriction, so `.github/workflows/build.yml` is included and
does the build for you:

1. Push this project to a GitHub repo (as-is, no need to add a Gradle
   wrapper — the workflow installs a real Gradle via
   `gradle/actions/setup-gradle`).
2. Go to the repo's **Actions** tab. The workflow runs automatically on push
   (or trigger it manually with "Run workflow").
3. Once it's green, open the finished run → **Artifacts** → download
   `spotify-token-plugin`. Unzip it and you'll have
   `spotify-token-plugin-1.0.0.jar`.

## Building locally instead

If you'd rather build on your own machine:

1. Make sure you have JDK 17+ installed and Gradle 8.x on your `PATH` (this
   repo doesn't ship a `gradlew` wrapper — use a system Gradle, or run
   `gradle wrapper --gradle-version 8.10` once to generate one).
2. From the `spotify-token-plugin/` folder:
   ```bash
   gradle build
   ```
3. The plugin jar will be in `build/libs/spotify-token-plugin-1.0.0.jar`.

If you want to sanity-check it against a real Lavalink server first, drop an
`application.yml` in the project root ([example here](https://github.com/lavalink-devs/Lavalink/blob/master/LavalinkServer/application.yml.example))
and run `./gradlew runLavalink`.

## Installing it

Copy the built jar into your Lavalink server's `plugins` folder (create it
next to `application.yml` if it doesn't exist yet):

```
Lavalink/
├── Lavalink.jar
├── application.yml
└── plugins/
    └── spotify-token-plugin-1.0.0.jar
```

Restart Lavalink. The endpoint is served on the same host/port as the rest of
the Lavalink API, at `GET /spotify-token`.

## Wiring it into LavaSrc

`/spotify-token` on Lavalink's *main* port (the one behind
`lavalink.server.password`) is protected by Lavalink's global
`RequestAuthorizationFilter`. That filter is a servlet Filter, so it runs
**before** Spring MVC dispatch — earlier than any plugin `RestInterceptor`
could act. LavaSrc's `customTokenEndpoint` HTTP client does not send an
`Authorization` header, so a request to
`http://localhost:<lavalink-port>/spotify-token` always gets rejected with
`401` before `SpotifyTokenController` ever runs. A `RestInterceptor` cannot
fix this — it only runs after routing, i.e. after the filter has already
rejected the request.

To work around this, the plugin also starts a **second, plain HTTP listener**
on its own port (`SpotifyTokenPublicServer.kt`) — a raw JDK `HttpServer`,
completely outside Lavalink's Undertow/servlet-filter stack. Point LavaSrc at
*that* port instead:

```yaml
plugins:
  spotifytoken:
    publicPort: 40100        # any free port; defaults to 40100 if omitted
    publicBind: "127.0.0.1"  # keep this loopback-only, see security note below
  lavasrc:
    spotify:
      customTokenEndpoint: "http://localhost:40100/spotify-token"
```

Restart Lavalink and check the startup log for:

```
spotify-token-plugin: public unauthenticated token server listening on 127.0.0.1:40100 ...
```

Then verify directly (no `Authorization` header needed, and none should be
sent):

```bash
curl http://localhost:40100/spotify-token
```

That should return the token JSON straight away.

### Security note

`SpotifyTokenPublicServer` has **no authentication by design** — that's the
whole point, since LavaSrc's client can't send one. Keep `publicBind` on
`127.0.0.1` so the port is only reachable from the same machine, and never
expose it publicly or through a reverse proxy. The existing
`GET /spotify-token` route on Lavalink's main port (via
`SpotifyTokenController`) is still there too, still behind the normal
`Authorization: <server password>` header, if you want an authenticated way
to check the token manually.

## Renaming things

Currently under `com.example.spotifytoken` / group `com.example` — swap those
in `build.gradle.kts` and the package declarations if you want your own
namespace before publishing anywhere.
