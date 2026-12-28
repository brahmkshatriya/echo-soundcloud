package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.dsl.EchoCredentials
import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.dsl.EchoStorage
import dev.brahmkshatriya.echo.dsl.EchoWebView
import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.Actionable
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.AuthResult
import dev.brahmkshatriya.echo.models.DeepLinkTarget
import dev.brahmkshatriya.echo.models.FeedPage
import dev.brahmkshatriya.echo.models.FeedRef
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.QuickSearchItem
import dev.brahmkshatriya.echo.models.Radio
import dev.brahmkshatriya.echo.models.StandardFeedItem
import dev.brahmkshatriya.echo.models.StreamMedia
import dev.brahmkshatriya.echo.models.Streamable
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.TrackPlaybackDetails
import dev.brahmkshatriya.echo.models.WebViewResult
import io.ktor.client.HttpClient

internal class SoundCloudApi(
    http: HttpClient,
    storage: EchoStorage,
    credentials: EchoCredentials,
    log: EchoLogger,
    hideSnip: () -> Boolean,
    trackPlayback: () -> Boolean = { true },
    webView: EchoWebView? = null,
) {
    private val tokenManager = SoundCloudTokenManager(
        http = http,
        credentials = credentials,
        log = log,
        currentWebClientId = ::currentWebClientId,
        userAgent = ::currentUserAgent,
    )

    private val httpClient = SoundCloudHttpClient(
        http = http,
        storage = storage,
        credentials = credentials,
        log = log,
        tokenManager = tokenManager,
        webView = webView,
    )

    private val mapper = SoundCloudMapper(
        isAuthenticated = { httpClient.oauthToken != null },
        currentAccountId = { httpClient.currentAccount?.id },
    )

    private val parser = SoundCloudCollectionParser(
        mapper = mapper,
        hideSnip = hideSnip,
    )

    private val playlistRadioService = SoundCloudPlaylistRadioService(
        httpClient = httpClient,
        mapper = mapper,
        parser = parser,
        hideSnip = hideSnip,
    )

    private val socialService = SoundCloudSocialService(httpClient = httpClient)

    private val searchService = SoundCloudSearchService(
        httpClient = httpClient,
        mapper = mapper,
        parser = parser,
        playlistRadioService = playlistRadioService,
        socialService = socialService,
        hideSnip = hideSnip,
    )

    private val feedLibraryService = SoundCloudFeedLibraryService(
        httpClient = httpClient,
        parser = parser,
        playlistRadioService = playlistRadioService,
        socialService = socialService,
        searchService = searchService,
        hideSnip = hideSnip,
    )

    private val linkResolver = SoundCloudLinkResolver(
        httpClient = httpClient,
        mapper = mapper,
        parser = parser,
        playlistRadioService = playlistRadioService,
    )

    private val playbackTracker = SoundCloudPlaybackTracker(
        storage = storage,
        log = log,
        currentAccount = { currentAccount },
        oauthToken = { oauthToken },
        appVersion = { appVersion },
        fetchTrackTelemetry = ::fetchTrackTelemetry,
        postEventGateway = httpClient::postEventGatewayBatch,
        postPlayHistory = httpClient::postAuthenticatedPlayHistory,
        isEnabled = trackPlayback,
    )

    private val trackArtistService = SoundCloudTrackArtistService(
        httpClient = httpClient,
        mapper = mapper,
        parser = parser,
        playlistRadioService = playlistRadioService,
        hideSnip = hideSnip,
        recordResolvedStream = playbackTracker::recordResolvedStream,
    )

    private val appVersion: String?
        get() = httpClient.appVersion

    private val currentAccount: Account?
        get() = tokenManager.currentAccount

    private val oauthToken: String?
        get() = tokenManager.accessToken

    suspend fun initialize() {
        httpClient.initialize()
    }

    suspend fun onAccountChanged(account: Account?) {
        playlistRadioService.clearCache()
        socialService.clearAllCaches()
        playbackTracker.onAccountChanged()
        httpClient.onAccountChanged(account)
    }

    fun trackerMarkThresholdMs(details: TrackPlaybackDetails): Long =
        playbackTracker.playHistoryThresholdMs(details)

    suspend fun onTrackChanged(details: TrackPlaybackDetails?) {
        playbackTracker.onTrackChanged(details)
    }

    suspend fun onPlayingChanged(details: TrackPlaybackDetails?, isPlaying: Boolean) {
        playbackTracker.onPlayingChanged(details, isPlaying)
    }

    suspend fun onSeek(details: TrackPlaybackDetails) {
        playbackTracker.onSeek(details)
    }

    suspend fun onProgress(details: TrackPlaybackDetails) {
        playbackTracker.onProgress(details)
    }

    suspend fun markTrackPlayed(details: TrackPlaybackDetails) {
        playbackTracker.onMark(details)
    }

    suspend fun completeWebLogin(result: WebViewResult): AuthResult =
        httpClient.completeWebLogin(result)

    suspend fun submitFormLogin(values: Map<String, String>): AuthResult =
        httpClient.submitFormLogin(values)

    fun homeTabs(): List<Tab> = feedLibraryService.homeTabs()

    suspend fun homePage(cursor: String? = null): FeedPage<StandardFeedItem> =
        feedLibraryService.homePage(cursor)

    suspend fun libraryPage(tab: Tab? = null, cursor: String? = null): FeedPage<StandardFeedItem> =
        feedLibraryService.libraryPage(tab, cursor)

    suspend fun dynamicFeed(ref: FeedRef, cursor: String?): FeedPage<StandardFeedItem> =
        feedLibraryService.dynamicFeed(ref, cursor)

    suspend fun quickSearch(query: String): List<QuickSearchItem> =
        searchService.quickSearch(query)

    fun searchTabs(query: String): List<Tab> =
        searchService.searchTabs(query)

    suspend fun searchResults(query: String, tab: Tab?, cursor: String?): FeedPage<StandardFeedItem> {
        if (query.isBlank()) {
            return when (tab?.id) {
                SoundCloudSearchService.TAB_FEED -> feedLibraryService.followingFeedPage(cursor)
                else -> feedLibraryService.chartsPage(cursor)
            }
        }
        return searchService.searchQueryResults(query, tab, cursor)
    }

    suspend fun loadTrack(track: Track): Track =
        trackArtistService.loadTrack(track)

    suspend fun trackFeed(trackItem: Track): FeedPage<StandardFeedItem> =
        trackArtistService.trackFeed(trackItem)

    suspend fun resolveStream(track: Track, streamable: Streamable): StreamMedia =
        trackArtistService.resolveStream(track, streamable)

    suspend fun loadArtist(artistItem: Artist): Artist =
        trackArtistService.loadArtist(artistItem)

    suspend fun artistFeed(
        artistItem: Artist,
        tab: Tab? = null,
        cursor: String? = null,
    ): FeedPage<StandardFeedItem> = trackArtistService.artistFeed(artistItem, tab, cursor)

    suspend fun loadPlaylist(playlistItem: Playlist): Playlist =
        playlistRadioService.loadPlaylist(playlistItem)

    suspend fun playlistTracks(playlistItem: Playlist, cursor: String? = null): FeedPage<Track> =
        playlistRadioService.playlistTracks(playlistItem, cursor)

    fun radioFrom(item: Actionable, context: Actionable? = null): Radio =
        playlistRadioService.radioFrom(item, context)

    suspend fun radioTracks(radioItem: Radio, cursor: String? = null): FeedPage<Track> =
        playlistRadioService.radioTracks(radioItem, cursor)

    suspend fun isLiked(item: Actionable): Boolean =
        socialService.isLiked(item)

    suspend fun setLiked(item: Actionable, liked: Boolean) {
        socialService.setLiked(item, liked)
    }

    suspend fun isFollowing(item: Actionable): Boolean =
        socialService.isFollowing(item)

    suspend fun setFollowing(item: Actionable, following: Boolean) {
        socialService.setFollowing(item, following)
    }

    suspend fun followCount(item: Actionable): Long? =
        socialService.followCount(item)

    fun shareUrl(item: Actionable): String =
        socialService.shareUrl(item)

    suspend fun resolveLink(url: String): DeepLinkTarget? =
        linkResolver.resolveLink(url)

    private fun currentWebClientId(): String = httpClient.clientId

    private fun currentUserAgent(): String = httpClient.currentUserAgent()

    private suspend fun fetchTrackTelemetry(trackId: String): TrackTelemetryMetadata? =
        trackArtistService.fetchTrackTelemetryMetadata(trackId)

    internal companion object {
        const val DEFAULT_CLIENT_ID: String = "wWpjnJprPZHR7iMxKjkXiVEcOEGPrC6t"
        const val API_V2: String = "https://api-v2.soundcloud.com"
        const val WEB_HOME_URL: String = "https://soundcloud.com"
        const val CLIENT_ID_KEY: String = "client_id"
    }
}
