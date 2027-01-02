package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.FeedButtons
import dev.brahmkshatriya.echo.models.FeedFilter
import dev.brahmkshatriya.echo.models.FeedItem
import dev.brahmkshatriya.echo.models.FeedPage
import dev.brahmkshatriya.echo.models.FeedRef
import dev.brahmkshatriya.echo.models.FeedSearch
import dev.brahmkshatriya.echo.models.FeedSort
import dev.brahmkshatriya.echo.models.ItemAction
import dev.brahmkshatriya.echo.models.MediaItem
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.SectionLayout
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.playlist
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.toSection
import kotlinx.serialization.json.JsonObject

internal const val FEED_PLAYLIST_PREFIX: String = "playlist:"
internal const val FEED_RELATED_PREFIX: String = "related:"
internal const val FEED_TRACK_PLAYLISTS_PREFIX: String = "track_playlists:"
internal const val FEED_TAG_PREFIX: String = "tag:"
internal const val FEED_SEARCH_PREFIX: String = "search_filter:"

internal class SoundCloudFeedLibraryService(
    private val httpClient: SoundCloudHttpClient,
    private val parser: SoundCloudCollectionParser,
    private val playlistRadioService: SoundCloudPlaylistRadioService,
    private val socialService: SoundCloudSocialService,
    private val searchService: SoundCloudSearchService,
    private val hideSnip: () -> Boolean,
) {
    private data class HydratedLibraryCollections(
        val playlists: List<Playlist> = emptyList(),
        val albums: List<Playlist> = emptyList(),
    )

    fun homeTabs(): List<Tab> = emptyList()

    suspend fun homePage(cursor: String? = null): FeedPage<FeedItem> =
        discoverPage(cursor)

    suspend fun discoverPage(cursor: String?): FeedPage<FeedItem> {
        val url = cursor ?: "${SoundCloudApi.API_V2}/mixed-selections?client_id={client_id}&limit=10&offset=0&linked_partitioning=1&app_locale=en"
        val root = httpClient.getJsonObject(url, authMode = AuthMode.AccountAware, rethrowNetworkErrors = true)
        val selections = root?.let { parseSelections(it) }.orEmpty()
        return selections.toFeedPage(nextCursor = root?.let { httpClient.nextCursorUrl(it, currentUrl = url) })
    }

    suspend fun chartsPage(cursor: String?): FeedPage<FeedItem> {
        val url = cursor ?: "${SoundCloudApi.API_V2}/charts/selections?client_id={client_id}&limit=10&offset=0&linked_partitioning=1&app_locale=en"
        val root = httpClient.getJsonObject(url, authMode = AuthMode.AccountAware, rethrowNetworkErrors = true)
        val selections = root?.let { parseSelections(it) }.orEmpty()
        if (selections.isNotEmpty() || cursor != null) {
            return selections.toFeedPage(nextCursor = root?.let { httpClient.nextCursorUrl(it, currentUrl = url) })
        }
        val fallbackTracks = fetchFallbackTrendingTracks()
        val fallbackItems = if (fallbackTracks.isEmpty()) {
            emptyList()
        } else {
            listOf(
                fallbackTracks.toSection(
                    id = "trending",
                    title = "Trending",
                    layout = SectionLayout.Horizontal(rows = 3),
                ),
            )
        }
        return fallbackItems.toFeedPage()
    }

    suspend fun followingFeedPage(cursor: String?): FeedPage<FeedItem> {
        httpClient.requireAuth("Sign in to SoundCloud to view your following feed")
        val primaryUrl = cursor
            ?: "${SoundCloudApi.API_V2}/stream?promoted_playlist=true&activityTypes=TrackPost,TrackRepost,PlaylistPost&client_id={client_id}&limit=20&offset=0&linked_partitioning=1&app_locale=en"
        var activeUrl = primaryUrl
        var root = httpClient.getJsonObject(primaryUrl, authMode = AuthMode.Required, rethrowNetworkErrors = true)
        if (root == null && cursor == null) {
            val fallbackUrl = "${SoundCloudApi.API_V2}/stream?client_id={client_id}&limit=20&linked_partitioning=1&app_locale=en"
            activeUrl = fallbackUrl
            root = httpClient.getJsonObject(
                fallbackUrl,
                authMode = AuthMode.Required,
                rethrowNetworkErrors = true,
            )
        }
        if (root == null) return emptyList<FeedItem>().toFeedPage()
        return parser.parseStreamItems(root).toFeedPage(
            nextCursor = httpClient.nextCursorUrl(root, currentUrl = activeUrl),
        )
    }

    suspend fun libraryPage(tab: Tab? = null, cursor: String? = null): FeedPage<FeedItem> {
        val userId = requireLibraryUserId()
        if (cursor == null) {
            socialService.invalidateOnLibraryRefresh(userId)
        }
        return when (tab?.id ?: TAB_OVERVIEW) {
            TAB_LIKES -> libraryLikesPage(userId, cursor)
            TAB_PLAYLISTS -> libraryCollectionPage(userId, cursor, wantAlbums = false)
            TAB_ALBUMS -> libraryCollectionPage(userId, cursor, wantAlbums = true)
            TAB_STATIONS -> libraryStationsPage(cursor)
            TAB_FOLLOWING -> libraryFollowingPage(userId, cursor)
            TAB_HISTORY -> libraryHistoryPage(cursor)
            else -> libraryOverviewPage(userId)
        }
    }

    suspend fun dynamicFeed(ref: FeedRef, cursor: String?): FeedPage<FeedItem> = when {
        ref.id == FEED_RECENTLY_PLAYED_ID -> libraryRecentlyPlayedPage(cursor)
        ref.id == FEED_LIKES_ID -> libraryLikesPage(requireLibraryUserId(), cursor)
        ref.id == FEED_PLAYLISTS_ID -> libraryCollectionPage(requireLibraryUserId(), cursor, wantAlbums = false)
        ref.id == FEED_ALBUMS_ID -> libraryCollectionPage(requireLibraryUserId(), cursor, wantAlbums = true)
        ref.id == FEED_STATIONS_ID -> {
            httpClient.requireAuth("Sign in to SoundCloud to view your stations")
            libraryStationsPage(cursor)
        }
        ref.id == FEED_FOLLOWING_ID -> libraryFollowingPage(requireLibraryUserId(), cursor)
        ref.id == FEED_HISTORY_ID -> libraryHistoryPage(cursor)
        ref.id.startsWith(FEED_PLAYLIST_PREFIX) -> dynamicPlaylistFeed(ref, cursor)
        ref.id.startsWith(FEED_RELATED_PREFIX) -> dynamicRelatedTracksFeed(ref, cursor)
        ref.id.startsWith(FEED_TRACK_PLAYLISTS_PREFIX) -> dynamicTrackPlaylistsFeed(ref, cursor)
        ref.id.startsWith(FEED_TAG_PREFIX) -> dynamicTagFeed(ref, cursor)
        ref.id.startsWith(FEED_SEARCH_PREFIX) -> searchService.dynamicSearchFeed(ref, cursor)
        else -> emptyList<FeedItem>().toFeedPage()
    }

    private fun requireLibraryUserId(): String =
        httpClient.requireAccountId("Sign in to SoundCloud to view your library")

    private suspend fun fetchFallbackTrendingTracks(): List<Track> {
        httpClient.log.warn("SoundCloud charts/selections returned no items; falling back to trending track search")
        val root = httpClient.getJsonObject(
            "${SoundCloudApi.API_V2}/search/tracks?q=trending&client_id={client_id}&limit=20&app_locale=en",
            authMode = AuthMode.Optional,
        ) ?: return emptyList()
        return parser.parseTracksFromCollection(root, filterSnip = hideSnip())
    }

    private suspend fun libraryOverviewPage(userId: String): FeedPage<FeedItem> {
        httpClient.ensureFreshAccessTokenIfNeeded()
        val recent = fetchPlayHistoryContextsPage(limit = OVERVIEW_SHELF_LIMIT, cursor = null).items
        val likes = fetchLikedTracksPage(userId, limit = OVERVIEW_SHELF_LIMIT, cursor = null).items
        val (playlists, albums) = fetchLibraryCollectionsPreview()
        val stations = fetchLibraryStationsPage(limit = OVERVIEW_SHELF_LIMIT, cursor = null).items
        val following = fetchFollowingPage(userId, limit = OVERVIEW_SHELF_LIMIT, cursor = null).items

        return buildList {
            addOverviewSection("library_overview_recent", "Recently played", recent, FEED_RECENTLY_PLAYED_ID)
            addOverviewSection(
                sectionId = "library_overview_likes",
                title = "Likes",
                items = likes,
                feedId = FEED_LIKES_ID,
                moreActions = setOf(ItemAction.Play),
            )
            addOverviewSection("library_overview_playlists", "Playlists", playlists, FEED_PLAYLISTS_ID)
            addOverviewSection("library_overview_albums", "Albums", albums, FEED_ALBUMS_ID)
            addOverviewSection("library_overview_stations", "Stations", stations, FEED_STATIONS_ID)
            addOverviewSection("library_overview_following", "Following", following, FEED_FOLLOWING_ID)
        }.toFeedPage()
    }

    private fun MutableList<FeedItem>.addOverviewSection(
        sectionId: String,
        title: String,
        items: List<MediaItem>,
        feedId: String,
        moreActions: Set<ItemAction> = emptySet(),
    ) {
        if (items.isEmpty()) return
        val layout = if (items.all { it is Track }) SectionLayout.Horizontal(rows = 3) else SectionLayout.Horizontal()
        add(
            items.toSection(
                id = sectionId,
                title = title,
                layout = layout,
                more = FeedRef(id = feedId, title = title, actions = moreActions),
            ),
        )
    }

    private suspend fun fetchLibraryCollectionsPreview(): HydratedLibraryCollections {
        val url = "${SoundCloudApi.API_V2}/me/library/all?client_id={client_id}&limit=30&offset=0&linked_partitioning=1&app_locale=en"
        val root = httpClient.getJsonObject(url, authMode = AuthMode.Required, rethrowNetworkErrors = true)
            ?: return HydratedLibraryCollections()
        val parsed = parser.parseLibraryCollections(root)
        val playlistSlice = parsed.playlists.take(OVERVIEW_SHELF_LIMIT)
        val albumSlice = parsed.albums.take(OVERVIEW_SHELF_LIMIT)
        val combined = playlistRadioService.hydrateMissingPlaylistCovers(playlistSlice + albumSlice)
        return HydratedLibraryCollections(
            playlists = combined.take(playlistSlice.size),
            albums = combined.drop(playlistSlice.size),
        )
    }

    private suspend fun libraryCollectionPage(
        userId: String,
        cursor: String?,
        wantAlbums: Boolean,
    ): FeedPage<FeedItem> {
        var nextUrl: String? = cursor
            ?: "${SoundCloudApi.API_V2}/me/library/all?client_id={client_id}&limit=50&offset=0&linked_partitioning=1&app_locale=en"
        val collected = mutableListOf<ParsedPlaylistCandidate>()
        var pagesFetched = 0
        while (nextUrl != null && collected.isEmpty() && pagesFetched < MAX_LIBRARY_FILTER_PAGES) {
            val currentUrl = nextUrl
            val root = httpClient.getJsonObject(currentUrl, authMode = AuthMode.Required, rethrowNetworkErrors = true)
            if (root == null) {
                nextUrl = null
                break
            }
            val parsed = parser.parseLibraryCollections(root)
            collected += if (wantAlbums) parsed.albums else parsed.playlists
            nextUrl = httpClient.nextCursorUrl(root, currentUrl = currentUrl)
            pagesFetched++
        }
        if (collected.isNotEmpty() || cursor != null) {
            val hydrated = playlistRadioService.hydrateMissingPlaylistCovers(collected)
            return coalesceMediaItems(hydrated, coalesceByPresentation = false)
                .map(FeedItem::Media)
                .toFeedPage(nextCursor = nextUrl, buttons = LIBRARY_LIST_BUTTONS)
        }
        val fallbackPath = if (wantAlbums) "albums" else "playlists_without_albums"
        val fallbackUrl =
            "${SoundCloudApi.API_V2}/users/$userId/$fallbackPath?client_id={client_id}&limit=25&offset=0&linked_partitioning=1&app_locale=en"
        val fallbackRoot = httpClient.getJsonObject(
            fallbackUrl,
            authMode = AuthMode.Required,
            rethrowNetworkErrors = true,
        ) ?: return emptyList<FeedItem>().toFeedPage(nextCursor = nextUrl, buttons = LIBRARY_LIST_BUTTONS)
        val fallbackCandidates = parser.parsePlaylistCandidatesFromCollection(fallbackRoot)
        if (fallbackCandidates.isEmpty()) {
            return emptyList<FeedItem>().toFeedPage(nextCursor = nextUrl, buttons = LIBRARY_LIST_BUTTONS)
        }
        return playlistRadioService.hydrateMissingPlaylistCovers(fallbackCandidates)
            .map(FeedItem::Media)
            .toFeedPage(
                nextCursor = httpClient.nextCursorUrl(fallbackRoot, currentUrl = fallbackUrl),
                buttons = LIBRARY_LIST_BUTTONS,
            )
    }

    private suspend fun <T : MediaItem> fetchRequiredPagedItems(
        url: String,
        extract: (JsonObject) -> List<T>,
    ): PagedItems<T> {
        val root = httpClient.getJsonObject(url, authMode = AuthMode.Required, rethrowNetworkErrors = true)
            ?: return PagedItems()
        return PagedItems(items = extract(root), nextCursor = httpClient.nextCursorUrl(root, currentUrl = url))
    }

    private fun <T : MediaItem> PagedItems<T>.toMediaFeedPage(buttons: FeedButtons? = null): FeedPage<FeedItem> =
        items.map(FeedItem::Media).toFeedPage(nextCursor = nextCursor, buttons = buttons)

    private suspend fun fetchLikedTracksPage(userId: String, limit: Int, cursor: String?): PagedItems<Track> =
        fetchRequiredPagedItems(
            url = cursor ?: "${SoundCloudApi.API_V2}/users/$userId/track_likes?client_id={client_id}&limit=$limit&offset=0&linked_partitioning=1&app_locale=en",
        ) { root ->
            coalesceMediaItems(
                parser.parseTracksFromCollection(root, filterSnip = hideSnip()),
                coalesceByPresentation = false,
            )
        }

    private suspend fun libraryLikesPage(userId: String, cursor: String?): FeedPage<FeedItem> =
        fetchLikedTracksPage(userId, limit = 25, cursor = cursor).toMediaFeedPage(LIBRARY_TRACKS_BUTTONS)

    private suspend fun fetchLibraryStationsPage(limit: Int, cursor: String?): PagedItems<MediaItem> =
        fetchRequiredPagedItems(
            url = cursor ?: "${SoundCloudApi.API_V2}/me/library/stations?client_id={client_id}&limit=$limit&offset=0&linked_partitioning=1&app_locale=en",
        ) { root ->
            coalesceMediaItems(parser.parseLibraryStations(root), coalesceByPresentation = true)
        }

    private suspend fun libraryStationsPage(cursor: String?): FeedPage<FeedItem> =
        fetchLibraryStationsPage(limit = 25, cursor = cursor).toMediaFeedPage(LIBRARY_LIST_BUTTONS)

    private suspend fun fetchPlayHistoryContextsPage(limit: Int, cursor: String?): PagedItems<MediaItem> =
        fetchRequiredPagedItems(
            url = cursor ?: "${SoundCloudApi.API_V2}/me/play-history/contexts?client_id={client_id}&limit=$limit&offset=0&linked_partitioning=1&app_locale=en",
        ) { root ->
            coalesceMediaItems(parser.parsePlayHistoryContexts(root), coalesceByPresentation = true)
        }

    private suspend fun libraryRecentlyPlayedPage(cursor: String?): FeedPage<FeedItem> {
        httpClient.requireAuth("Sign in to SoundCloud to view recently played items")
        return fetchPlayHistoryContextsPage(limit = 25, cursor = cursor).toMediaFeedPage(LIBRARY_LIST_BUTTONS)
    }

    private suspend fun fetchFollowingPage(userId: String, limit: Int, cursor: String?): PagedItems<Artist> =
        fetchRequiredPagedItems(
            url = cursor ?: "${SoundCloudApi.API_V2}/users/$userId/followings?client_id={client_id}&limit=$limit&offset=0&linked_partitioning=1&app_locale=en",
            extract = parser::parseArtistsFromCollection,
        )

    private suspend fun libraryFollowingPage(userId: String, cursor: String?): FeedPage<FeedItem> =
        fetchFollowingPage(userId, limit = 25, cursor = cursor).toMediaFeedPage(LIBRARY_LIST_BUTTONS)

    private suspend fun libraryHistoryPage(cursor: String?): FeedPage<FeedItem> {
        httpClient.requireAuth("Sign in to SoundCloud to view your listening history")
        val url = cursor ?: "${SoundCloudApi.API_V2}/me/play-history/tracks?client_id={client_id}&limit=25&offset=0&linked_partitioning=1&app_locale=en"
        return fetchRequiredPagedItems(url) { root ->
            coalesceMediaItems(
                parser.parseTracksFromCollection(root, filterSnip = hideSnip()),
                coalesceByPresentation = false,
            )
        }.toMediaFeedPage(LIBRARY_TRACKS_BUTTONS)
    }

    private suspend fun dynamicPlaylistFeed(ref: FeedRef, cursor: String?): FeedPage<FeedItem> {
        val playlistId = ref.extras["playlist_id"] ?: ref.id.removePrefix(FEED_PLAYLIST_PREFIX)
        val stub = playlist(id = playlistId, title = ref.title.orEmpty()) {
            extras { putAll(ref.extras) }
        }
        val trackPage = playlistRadioService.playlistTracks(stub, cursor)
        return trackPage.items
            .map(FeedItem::Media)
            .toFeedPage(
                nextCursor = trackPage.nextCursor,
                buttons = FeedButtons(showPlayAndShuffle = true),
            )
    }

    private suspend fun dynamicRelatedTracksFeed(ref: FeedRef, cursor: String?): FeedPage<FeedItem> {
        val trackId = ref.extras["track_id"] ?: ref.id.removePrefix(FEED_RELATED_PREFIX)
        val url = cursor ?: "${SoundCloudApi.API_V2}/tracks/$trackId/related?client_id={client_id}&limit=20&linked_partitioning=1&app_locale=en"
        return fetchDynamicTracksPage(url)
    }

    private suspend fun dynamicTrackPlaylistsFeed(ref: FeedRef, cursor: String?): FeedPage<FeedItem> {
        val trackId = ref.extras["track_id"] ?: ref.id.removePrefix(FEED_TRACK_PLAYLISTS_PREFIX)
        val url = cursor ?: "${SoundCloudApi.API_V2}/tracks/$trackId/playlists_without_albums?client_id={client_id}&limit=20&linked_partitioning=1&app_locale=en"
        val root = httpClient.getJsonObject(url, authMode = AuthMode.Optional, rethrowNetworkErrors = true)
            ?: return emptyList<FeedItem>().toFeedPage()
        return parser.parsePlaylistsFromCollection(root)
            .map(FeedItem::Media)
            .toFeedPage(nextCursor = httpClient.nextCursorUrl(root, currentUrl = url))
    }

    private suspend fun dynamicTagFeed(ref: FeedRef, cursor: String?): FeedPage<FeedItem> {
        val tag = ref.extras["tag"]?.takeIf { it.isNotBlank() } ?: ref.id.removePrefix(FEED_TAG_PREFIX)
        val encoded = SoundCloudSession.encodeUrlComponent(tag)
        val url = cursor ?: "${SoundCloudApi.API_V2}/recent-tracks/$encoded?client_id={client_id}&limit=20&linked_partitioning=1&app_locale=en"
        return fetchDynamicTracksPage(url)
    }

    private suspend fun fetchDynamicTracksPage(url: String): FeedPage<FeedItem> {
        val root = httpClient.getJsonObject(url, authMode = AuthMode.Optional, rethrowNetworkErrors = true)
            ?: return emptyList<FeedItem>().toFeedPage()
        val tracks = coalesceMediaItems(
            parser.parseTracksFromCollection(root, filterSnip = hideSnip()),
            coalesceByPresentation = false,
        )
        return tracks.map(FeedItem::Media).toFeedPage(
            nextCursor = httpClient.nextCursorUrl(root, currentUrl = url),
            buttons = FeedButtons(showPlayAndShuffle = true),
        )
    }

    private suspend fun parseSelections(root: JsonObject): List<FeedItem> {
        val collection = root.arrayOrNull("collection") ?: return emptyList()
        val result = mutableListOf<FeedItem>()
        for ((index, value) in collection.withIndex()) {
            val selObj = value.asJsonObjectOrNull() ?: continue
            selectionToFeedItem(selObj, index)?.let { result += it }
        }
        return result
    }

    private suspend fun selectionToFeedItem(
        selObj: JsonObject,
        index: Int,
    ): FeedItem? {
        val selId = selObj.nonBlankStringOrNull("id")
            ?: selObj.nonBlankStringOrNull("urn")
            ?: "selection_$index"
        val selTitle = selObj.nonBlankStringOrNull("title") ?: return null
        val selDesc = selObj.nonBlankStringOrNull("description")
        val itemsArray = selObj.objectOrNull("items")?.arrayOrNull("collection") ?: return null
        val shouldHideSnip = hideSnip()
        val rawMediaItems = itemsArray.mapNotNull { elem ->
            parser.parseSelectionMediaItem(elem.asJsonObjectOrNull() ?: return@mapNotNull null, shouldHideSnip)
        }
        val mediaItems = coalesceMediaItems(
            items = rawMediaItems,
            coalesceByPresentation = isRecentlyPlayedSelection(selId, selTitle),
        )
        if (mediaItems.isEmpty()) return null

        val singlePlaylist = mediaItems.singleOrNull() as? Playlist
        if (rawMediaItems.size == 1 && singlePlaylist != null && !isSystemPlaylist(singlePlaylist)) {
            val previewTracks = playlistRadioService.loadPlaylistSpotlightPreview(singlePlaylist)
            if (previewTracks.isNotEmpty()) {
                return buildSpotlightTrackList(selId, selTitle, selDesc, singlePlaylist, previewTracks)
            }
        }

        if (mediaItems.all { it is Track }) {
            return mediaItems.filterIsInstance<Track>().toSection(
                id = selId,
                title = selTitle,
                subtitle = selDesc,
                layout = SectionLayout.Horizontal(rows = 3),
            )
        }

        return mediaItems.toSection(
            id = selId,
            title = selTitle,
            subtitle = selDesc,
        )
    }

    private fun buildSpotlightTrackList(
        selId: String,
        selTitle: String,
        selDesc: String?,
        playlist: Playlist,
        previewTracks: List<Track>,
    ): FeedItem.Section = previewTracks.toSection(
        id = selId,
        title = selTitle,
        subtitle = selDesc ?: playlist.title,
        layout = SectionLayout.Horizontal(rows = 3),
        more = FeedRef(
            id = "$FEED_PLAYLIST_PREFIX${playlist.id}",
            title = playlist.title,
            extras = playlistRadioService.playlistRefExtras(playlist),
            cover = playlist.cover,
            actions = setOf(ItemAction.Play, ItemAction.Share),
        ),
    )

    private fun isRecentlyPlayedSelection(id: String, title: String): Boolean {
        val lowerId = id.lowercase()
        val lowerTitle = title.lowercase()
        return "recently" in lowerId ||
            "recently" in lowerTitle ||
            "play-history" in lowerId ||
            "play_history" in lowerId ||
            "history" in lowerId
    }

    private companion object {
        const val TAB_OVERVIEW: String = "overview"
        const val TAB_LIKES: String = "likes"
        const val TAB_PLAYLISTS: String = "playlists"
        const val TAB_ALBUMS: String = "albums"
        const val TAB_STATIONS: String = "stations"
        const val TAB_FOLLOWING: String = "following"
        const val TAB_HISTORY: String = "history"

        const val FEED_RECENTLY_PLAYED_ID: String = "recently_played"
        const val FEED_LIKES_ID: String = "likes"
        const val FEED_PLAYLISTS_ID: String = "playlists"
        const val FEED_ALBUMS_ID: String = "albums"
        const val FEED_STATIONS_ID: String = "stations"
        const val FEED_FOLLOWING_ID: String = "following"
        const val FEED_HISTORY_ID: String = "history"

        const val OVERVIEW_SHELF_LIMIT: Int = 15
        const val MAX_LIBRARY_FILTER_PAGES: Int = 4

        val LIBRARY_LIST_BUTTONS = FeedButtons(
            search = FeedSearch.Local,
            sort = FeedSort.Local,
            filter = FeedFilter.Local,
            showPlayAndShuffle = false,
        )
        val LIBRARY_TRACKS_BUTTONS = FeedButtons(
            search = FeedSearch.Local,
            sort = FeedSort.Local,
            filter = FeedFilter.Local,
            showPlayAndShuffle = true,
        )
    }
}
