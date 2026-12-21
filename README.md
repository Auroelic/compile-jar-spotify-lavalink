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
   lewat `providers` yang lo set (default: Deezer dulu, lalu YouTube).
3. **Belum nge-cover artist/episode/show/podcast** — cuma track, album,
   playlist. Bentuk data buat tipe lain kemungkinan beda struktur dan belum
   saya implementasikan.
4. **Sudah di-compile & dites** dengan `apiVersion = "4.0.7"` (JDK 17). Kalau
   server Lavalink lo versinya beda jauh dan muncul compile error soal
   signature (`AudioSourceManager`, `AudioTrackInfo`, dll), sesuaikan
   `apiVersion` di `build.gradle.kts`.

Kalau batasan #1 dan #3 bikin ini kurang cocok buat kebutuhan lo, bilang aja
— saya bisa bantu evaluasi ulang pendekatannya.

## Konfigurasi (`application.yml` di server Lavalink)

```yaml
plugins:
  spotifyscraper:
    fetch-timeout-ms: 10000        # timeout fetch ke open.spotify.com
    # Urutan sumber audio saat lagu diputar: Deezer -> YouTube Music -> YouTube.
    # dzsearch butuh LavaSrc dengan source Deezer aktif.
    # Hasil karaoke/instrumental/cover/nightcore/sped up/dll otomatis ditolak,
    # upload resmi (channel artis, "- Topic", VEVO) diutamakan.
    providers: "dzsearch:%QUERY%,ytmsearch:%QUERY%,ytsearch:%QUERY%"
    duration-tolerance-ms: 10000   # hasil Deezer dianggap cocok kalau selisih durasi <= 10 detik
    enrich-tracks: true            # album/playlist: judul, artis & cover diambil per lagu
    enrich-concurrency: 8          # jumlah halaman lagu yang diambil paralel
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
