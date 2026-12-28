package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.Extension
import dev.brahmkshatriya.echo.dsl.extension
import dev.brahmkshatriya.echo.models.FormField
import dev.brahmkshatriya.echo.models.TrackerScope
import dev.brahmkshatriya.echo.models.WebProfile

@Extension
val soundcloud = extension {
    val hideSnip by settings.switch(
        key = "hide_snip",
        title = "Hide Preview-Only Tracks",
        default = false,
        summary = "Hide tracks that only play a 30-second preview (Go+ tracks)",
    )
    val trackPlayback by settings.switch(
        key = "track_playback",
        title = "Track Listening History",
        default = true,
        summary = "Report plays to SoundCloud listening count and play history",
    )

    val api = SoundCloudApi(
        http = http,
        storage = storage,
        credentials = credentials,
        webView = webView,
        log = log,
        hideSnip = hideSnip::value,
        trackPlayback = trackPlayback::value,
    )

    onStart(api::initialize)

    auth {
        onAccountChanged(api::onAccountChanged)

        webLogin("webview", "Sign in with SoundCloud", initialUrl = "https://soundcloud.com/signin") {
            profile = WebProfile.Ephemeral
            stopUrlPattern = "^https://(?:www\\.|m\\.)?soundcloud\\.com/(?:discover|feed|you|stream|library)(?:[/?#].*)?$"
            evaluateJsOnStop = SoundCloudDataDome.CLIENT_HINTS_CAPTURE_JS
            captureCookieUrls = listOf(
                "https://soundcloud.com",
                "https://soundcloud.com/n/api/refresh-token",
                "https://soundcloud.com/-/refresh-token",
                "https://soundcloud.com/api/refresh-token",
                "https://m.soundcloud.com",
                "https://secure.soundcloud.com",
            )
            onComplete(api::completeWebLogin)
        }

        formLogin("token", "OAuth Token") {
            field(
                key = "oauth_token",
                label = "oauth_token",
                type = FormField.FieldType.Password,
                required = true,
            )
            field(
                key = "refresh_token",
                label = "oauth_refresh_token (optional)",
                type = FormField.FieldType.Password,
                required = false,
            )
            onSubmit(api::submitFormLogin)
        }
    }

    home {
        feed {
            tabs(api::homeTabs)
            page { _, cursor -> api.homePage(cursor) }
        }
    }

    library {
        feed {
            tabs(
                "overview" to "Overview",
                "likes" to "Likes",
                "playlists" to "Playlists",
                "albums" to "Albums",
                "stations" to "Stations",
                "following" to "Following",
                "history" to "History",
            )
            page(api::libraryPage)
        }
    }

    feeds {
        feed { ref ->
            page { _, cursor -> api.dynamicFeed(ref, cursor) }
        }
    }

    search {
        suggestions {
            load(api::quickSearch)
        }
        feed { query ->
            tabs { api.searchTabs(query) }
            page { tab, cursor -> api.searchResults(query, tab, cursor) }
        }
    }

    tracks {
        load(api::loadTrack)
        stream(api::resolveStream)
        feed { track ->
            page { _, _ -> api.trackFeed(track) }
        }
    }

    artists {
        load(api::loadArtist)
        feed { artist ->
            tabs(
                "all" to "All",
                "popular" to "Popular tracks",
                "tracks" to "Tracks",
                "albums" to "Albums",
                "playlists" to "Playlists",
                "reposts" to "Reposts",
            )
            page { tab, cursor -> api.artistFeed(artist, tab, cursor) }
        }
    }

    playlists {
        load(api::loadPlaylist)
        tracks(api::playlistTracks)
    }

    radio {
        from(api::radioFrom)
        tracks(api::radioTracks)
    }

    actions {
        like {
            check(api::isLiked)
            set(api::setLiked)
        }
        follow {
            check(api::isFollowing)
            count(api::followCount)
            set(api::setFollowing)
        }
        share(api::shareUrl)
    }

    links {
        resolve(api::resolveLink)
    }

    tracker {
        scope = TrackerScope.OwnExtension
        onTrackChanged(api::onTrackChanged)
        onPlayingChanged(api::onPlayingChanged)
        onSeek(api::onSeek)
        onProgress(
            intervalMs = SoundCloudPlaybackTracker.PROGRESS_TICK_INTERVAL_MS,
            listener = api::onProgress,
        )
        mark {
            thresholdMs(api::trackerMarkThresholdMs)
            handle(api::markTrackPlayed)
        }
    }
}
