# spotify-scraper-lavalink-plugin

Plugin Lavalink terpisah yang jalan **bareng LavaSrc**, khusus buat resolve
link/URI Spotify (track, album, playlist) tanpa butuh Spotify client
ID/secret — pakai trik yang sama kayak scraper Node.js lo: `__NEXT_DATA__`
yang sudah ada di HTML mentah halaman embed Spotify.

## ⚠️ Batasan penting (baca dulu sebelum pasang)

1. **Cuma bisa resolve link/URI, bukan pencarian teks bebas.** Endpoint embed
   Spotify cuma nyedia-in data buat ID yang udah diketahui. Ngetik nama lagu
   pakai `spsearch:` butuh Spotify Web/Partner API asli (yang butuh
   client ID/secret) — itu di luar cakupan plugin ini. Kalau user bot lo
   ngetik nama lagu langsung, itu akan tetap lewat search default (biasanya
   YouTube), bukan lewat plugin ini.
2. **Audio Spotify sendiri tetap nggak bisa diputar langsung** (DRM). Sama
   kayak LavaSrc, plugin ini cuma ambil metadata (judul/artis/durasi) dari
   Spotify, lalu pas lagu beneran diputar, dia nyari versi yang bisa diputar
   lewat provider yang lo set (default: `ytsearch:%QUERY%`).
3. **Belum nge-cover artist/episode/show/podcast** — cuma track, album,
   playlist. Bentuk data buat tipe lain kemungkinan beda struktur dan belum
   saya implementasikan.
4. **Saya nggak bisa compile-test kode Kotlin ini di sandbox saya** (nggak
   ada akses ke Maven Central / repo Lavalink dari sandbox, beda sama waktu
   saya benerin scraper Node.js lo yang bisa langsung saya jalanin & test).
   Jadi build pertama lewat GitHub Actions ini adalah tes nyata yang
   pertama. Saya udah nulis kodenya seteliti mungkin berdasarkan dokumentasi
   resmi Lavalink plugin API + pola yang dipakai LavaSrc sendiri, tapi kalau
   ada **compile error soal signature** (`AudioSourceManager`, konstruktor
   `AudioTrackInfo`, dll), kemungkinan besar itu karena versi Lavaplayer di
   `apiVersion` lo beda dari yang saya asumsikan — buka source code
   `SpotifySourceManager.java` di [repo LavaSrc](https://github.com/topi314/LavaSrc)
   sebagai pembanding versi yang persis sama dengan yang lo pakai.

Kalau batasan #1 dan #3 bikin ini kurang cocok buat kebutuhan lo, bilang aja
— saya bisa bantu evaluasi ulang pendekatannya.

## Konfigurasi (`application.yml` di server Lavalink)

```yaml
plugins:
  spotifyscraper:
    fetch-timeout-ms: 10000        # timeout fetch ke open.spotify.com
    provider: "ytsearch:%QUERY%"   # dipakai buat cari versi yang bisa diputar
```

Kalau mau LavaSrc tetap pegang Spotify search (`spsearch:`) sementara plugin
ini cuma nangani link/URI langsung, itu otomatis — keduanya bisa jalan
bareng selama `sourceName` beda (LavaSrc pakai `"spotify"`, plugin ini pakai
`"spotifyscraper"`).

## Build lewat GitHub Actions

1. Push repo ini ke GitHub-mu.
2. Actions otomatis jalan tiap push ke `main` / bikin tag `v*` (lihat
   `.github/workflows/build.yml`).
3. Jar hasil build ada di tab **Actions → run terkait → Artifacts**
   (`spotify-scraper-plugin`), atau otomatis nempel ke GitHub Release kalau
   lo push tag `v1.0.0` misalnya.
4. Sebelum push: cek `build.gradle.kts`, field `apiVersion` — samain dengan
   versi Lavalink server yang lo jalanin.

## Build & test lokal (opsional, butuh Gradle + akses internet ke Maven)

```bash
gradle jar    # jar keluar di build/libs/
```

## Pasang ke Lavalink

Taruh file `.jar` dari `build/libs/` ke folder `plugins/` server Lavalink-mu,
di samping jar LavaSrc, lalu restart Lavalink.
