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

In `application.yml`, point LavaSrc's custom Spotify token endpoint at this
plugin's route:

```yaml
plugins:
  lavasrc:
    spotify:
      customTokenEndpoint: "http://localhost:2333/spotify-token"
```

## One thing to verify on your setup

Lavalink normally requires the `Authorization: <server password>` header on
its REST API. Whether that requirement also applies to a plugin's own
`@RestController` routes (like `/spotify-token`) can depend on your Lavalink
version's security filter configuration. Test it directly first:

```bash
curl http://localhost:2333/spotify-token
```

- If that returns the token JSON, you're good — LavaSrc's HTTP client can
  call it as-is.
- If it comes back `401 Unauthorized`, the global auth filter is catching the
  route. In that case you'd add a `RestInterceptor` bean that allows
  unauthenticated access to `/spotify-token`, or check whether LavaSrc's
  config supports sending an `Authorization` header with its
  `customTokenEndpoint` request. Happy to write that interceptor if you hit
  this — I didn't add it up front since it depends on which behavior your
  Lavalink version actually has.

## Renaming things

Currently under `com.example.spotifytoken` / group `com.example` — swap those
in `build.gradle.kts` and the package declarations if you want your own
namespace before publishing anywhere.
