# Echo SoundCloud Extension

Echo Kotlin/Wasm extension for streaming tracks, albums, playlists, artist profiles, and radio stations from SoundCloud.

## Features

- **Discovery & Feeds**: Discover selections, Charts, and your authenticated Following feed.
- **Search & Filters**: Universal and tabbed search (`All`, `Tracks`, `People`, `Albums`, `Playlists`) with facet filters and quick-search shortcuts.
- **Library & Social**: Overview, Likes, Playlists, Albums, Stations, Following, and History tabs, plus Like, Follow, Playlist editing, Radio, and Share actions.
- **Deep Links**: Opens `soundcloud.com`, `m.soundcloud.com`, `on.soundcloud.com`, and `soundcloud://` links directly in Echo.
- **Authentication**: SoundCloud WebView sign-in and OAuth token login with encrypted credential storage, automatic token refresh, and interactive DataDome verification handling.
- **Listening History**: Optional SoundCloud playback telemetry and `/me/play-history` reporting via Echo's tracker capability.

## Build & Test

Requires **JDK 21**.

```bash
./gradlew wasmWasiWasmtimeTest echoCheck echoPackage
```

Packaged output: `build/echo/soundcloud-<version>.ewasm`
