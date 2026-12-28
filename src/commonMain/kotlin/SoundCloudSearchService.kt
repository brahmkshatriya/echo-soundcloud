package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.FeedButtons
import dev.brahmkshatriya.echo.models.FeedFilter
import dev.brahmkshatriya.echo.models.FeedFilterGroup
import dev.brahmkshatriya.echo.models.FeedFilterOption
import dev.brahmkshatriya.echo.models.FeedPage
import dev.brahmkshatriya.echo.models.FeedRef
import dev.brahmkshatriya.echo.models.FeedSearch
import dev.brahmkshatriya.echo.models.FeedSort
import dev.brahmkshatriya.echo.models.MediaItem
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.QuickSearchItem
import dev.brahmkshatriya.echo.models.StandardFeedItem
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.toFeedPage
import kotlinx.serialization.json.JsonObject

internal class SoundCloudSearchService(
    private val httpClient: SoundCloudHttpClient,
    private val mapper: SoundCloudMapper,
    private val parser: SoundCloudCollectionParser,
    private val playlistRadioService: SoundCloudPlaylistRadioService,
    private val socialService: SoundCloudSocialService,
    private val hideSnip: () -> Boolean,
) {
    suspend fun quickSearch(query: String): List<QuickSearchItem> {
        if (query.isBlank()) return emptyList()
        val shortcutItems = loadQuickSearchShortcutsIfNeeded()
            ?.let { matchQuickSearchShortcuts(it, query) }
            .orEmpty()
        val encoded = SoundCloudSession.encodeUrlComponent(query)
        val root = httpClient.getJsonObject(
            "${SoundCloudApi.API_V2}/search/queries?q=$encoded&client_id={client_id}&limit=$QUICK_SEARCH_MAX_RESULTS",
            authMode = AuthMode.Optional,
        )
        val queryItems = root?.arrayOrNull("collection")
            ?.mapNotNull { elem -> elem.asJsonObjectOrNull()?.stringOrNull("output") }
            ?.map { output -> QuickSearchItem.Query(query = output, isHistory = false) }
            .orEmpty()
        return (shortcutItems + queryItems).take(QUICK_SEARCH_MAX_RESULTS)
    }

    fun searchTabs(query: String): List<Tab> = if (query.isBlank()) {
        if (httpClient.oauthToken != null) {
            listOf(
                Tab(TAB_CHARTS, "Charts"),
                Tab(TAB_FEED, "Feed"),
            )
        } else {
            emptyList()
        }
    } else {
        listOf(
            Tab(TAB_SEARCH_ALL, "All"),
            Tab(TAB_SEARCH_TRACKS, "Tracks"),
            Tab(TAB_SEARCH_PEOPLE, "People"),
            Tab(TAB_SEARCH_ALBUMS, "Albums"),
            Tab(TAB_SEARCH_PLAYLISTS, "Playlists"),
        )
    }

    suspend fun searchQueryResults(
        query: String,
        tab: Tab?,
        cursor: String?,
    ): FeedPage<StandardFeedItem> = fetchSearchPage(
        query = query,
        tabId = tab?.id ?: TAB_SEARCH_ALL,
        filters = emptyMap(),
        cursor = cursor,
        includeButtons = cursor == null,
    )

    suspend fun dynamicSearchFeed(ref: FeedRef, cursor: String?): FeedPage<StandardFeedItem> {
        val query = ref.extras["query"].orEmpty().ifBlank { ref.title.orEmpty() }
        if (query.isBlank()) return emptyList<StandardFeedItem>().toFeedPage()
        val tabId = ref.extras["tab"] ?: ref.id.removePrefix(FEED_SEARCH_PREFIX)
        val filters = ref.query?.filters.orEmpty()
        return fetchSearchPage(
            query = query,
            tabId = tabId,
            filters = filters,
            cursor = cursor,
            includeButtons = false,
        )
    }

    private suspend fun loadQuickSearchShortcutsIfNeeded(): QuickSearchShortcuts? {
        if (httpClient.oauthToken == null) return null
        val userId = httpClient.currentAccount?.id ?: return null
        socialService.getFreshQuickSearchShortcuts(userId)?.let { return it }

        val followingsBody = httpClient.getText(
            "${SoundCloudApi.API_V2}/me/shortcuts/followings?client_id={client_id}&app_locale=en",
            authMode = AuthMode.Optional,
        )
        val likedTracksBody = httpClient.getText(
            "${SoundCloudApi.API_V2}/me/shortcuts/track-likes?client_id={client_id}&app_locale=en",
            authMode = AuthMode.Optional,
        )
        val ownTracksBody = httpClient.getText(
            "${SoundCloudApi.API_V2}/me/shortcuts/own-tracks?client_id={client_id}&app_locale=en",
            authMode = AuthMode.Optional,
        )
        val libraryBody = httpClient.getText(
            "${SoundCloudApi.API_V2}/me/library/all?client_id={client_id}&limit=$QUICK_SEARCH_LIBRARY_FETCH_LIMIT&offset=0&linked_partitioning=1&app_locale=en",
            authMode = AuthMode.Optional,
        )
        if (httpClient.currentAccount?.id != userId || httpClient.oauthToken == null) {
            return null
        }
        if (followingsBody == null && likedTracksBody == null && ownTracksBody == null && libraryBody == null) {
            httpClient.log.warn("Failed to load SoundCloud quick search shortcuts for account $userId")
            return null
        }

        val followings = followingsBody?.let(parser::parseShortcutArtists).orEmpty()
        val likedTracks = likedTracksBody?.let { parser.parseShortcutTracks(it, filterSnip = false) }.orEmpty()
        val ownTracks = ownTracksBody?.let { parser.parseShortcutTracks(it, filterSnip = false) }.orEmpty()
        val libraryPlaylists = libraryBody?.let(parser::parseShortcutPlaylists).orEmpty()
        httpClient.log.info(
            "Loaded quick search shortcuts: followings=${followings.size}, " +
                "likes=${likedTracks.size}, own=${ownTracks.size}, playlists=${libraryPlaylists.size}",
        )
        val loaded = QuickSearchShortcuts(
            followings = followings,
            likedTracks = likedTracks,
            ownTracks = ownTracks,
            libraryPlaylists = libraryPlaylists,
            fetchedAtEpochSeconds = socialService.currentEpochSeconds(),
        )
        socialService.saveQuickSearchShortcuts(userId, loaded)
        return loaded
    }

    private fun matchQuickSearchShortcuts(
        shortcuts: QuickSearchShortcuts,
        query: String,
    ): List<QuickSearchItem.Media> {
        val terms = query.trim().lowercase().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (terms.isEmpty()) return emptyList()
        val shouldHideSnip = hideSnip()
        val seenKeys = hashSetOf<String>()
        val results = mutableListOf<QuickSearchItem.Media>()
        appendMatchingShortcuts(shortcuts.followings, terms, seenKeys, results)
        appendMatchingShortcuts(
            shortcuts.likedTracks.filter { it.isVisibleWithSnipFilter(shouldHideSnip) },
            terms,
            seenKeys,
            results,
        )
        appendMatchingShortcuts(
            shortcuts.ownTracks.filter { it.isVisibleWithSnipFilter(shouldHideSnip) },
            terms,
            seenKeys,
            results,
        )
        appendMatchingShortcuts(shortcuts.libraryPlaylists, terms, seenKeys, results)
        return results
    }

    private fun appendMatchingShortcuts(
        items: List<MediaItem>,
        terms: List<String>,
        seenKeys: MutableSet<String>,
        out: MutableList<QuickSearchItem.Media>,
    ) {
        var added = 0
        for (item in items) {
            val haystack = quickSearchHaystack(item)
            if (terms.any { it !in haystack }) continue
            if (!seenKeys.add(mediaItemIdentityKey(item))) continue
            out += QuickSearchItem.Media(item)
            added++
            if (added >= QUICK_SEARCH_SHORTCUT_BUCKET_LIMIT) return
        }
    }

    private fun quickSearchHaystack(item: MediaItem): String = when (item) {
        is Track -> formatTitleWithArtists(item.title, item.artists)
        is Playlist -> formatTitleWithArtists(item.title, item.artists)
        else -> item.title
    }.lowercase()

    private fun formatTitleWithArtists(title: String, artists: List<Artist>): String = buildString {
        append(title)
        for (artist in artists) {
            append(' ')
            append(artist.name)
        }
    }

    private suspend fun fetchSearchPage(
        query: String,
        tabId: String,
        filters: Map<String, List<String>>,
        cursor: String?,
        includeButtons: Boolean,
    ): FeedPage<StandardFeedItem> {
        val url = cursor ?: buildSearchUrl(query = query, tabId = tabId, filters = filters)
        val root = httpClient.getJsonObject(url, authMode = AuthMode.Optional, rethrowNetworkErrors = true)
            ?: return emptyList<StandardFeedItem>().toFeedPage()
        val next = httpClient.nextCursorUrl(root, currentUrl = url)
        val items = parseSearchItems(root = root, tabId = tabId)
        val buttons = if (includeButtons) buildSearchButtons(query = query, tabId = tabId, root = root) else null
        return items.toFeedPage(nextCursor = next, buttons = buttons)
    }

    private fun buildSearchUrl(
        query: String,
        tabId: String,
        filters: Map<String, List<String>>,
    ): String {
        val encoded = SoundCloudSession.encodeUrlComponent(query)
        val base = when (tabId) {
            TAB_SEARCH_TRACKS -> "${SoundCloudApi.API_V2}/search/tracks?q=$encoded&client_id={client_id}&limit=$SEARCH_PAGE_LIMIT&facet=genre&app_locale=en"
            TAB_SEARCH_PEOPLE -> "${SoundCloudApi.API_V2}/search/users?q=$encoded&client_id={client_id}&limit=$SEARCH_PAGE_LIMIT&facet=place&app_locale=en"
            TAB_SEARCH_ALBUMS -> "${SoundCloudApi.API_V2}/search/albums?q=$encoded&client_id={client_id}&limit=$SEARCH_PAGE_LIMIT&facet=genre&app_locale=en"
            TAB_SEARCH_PLAYLISTS -> "${SoundCloudApi.API_V2}/search/playlists_without_albums?q=$encoded&client_id={client_id}&limit=$SEARCH_PAGE_LIMIT&facet=genre&app_locale=en"
            else -> "${SoundCloudApi.API_V2}/search?q=$encoded&client_id={client_id}&limit=$SEARCH_PAGE_LIMIT&facet=model&app_locale=en"
        }
        if (filters.isEmpty()) return base
        return buildString {
            append(base)
            for (param in SEARCH_FILTER_QUERY_PARAMS) {
                val value = filters[param.filterKey]?.firstOrNull()?.takeIf { it.isNotBlank() } ?: continue
                append('&').append(param.paramName).append('=')
                append(SoundCloudSession.encodeUrlComponent(value))
            }
        }
    }

    private suspend fun parseSearchItems(root: JsonObject, tabId: String): List<StandardFeedItem> = when (tabId) {
        TAB_SEARCH_TRACKS -> parser.parseTracksFromCollection(root, filterSnip = hideSnip())
            .map(StandardFeedItem::Media)
        TAB_SEARCH_PEOPLE -> parser.parseArtistsFromCollection(root)
            .map(StandardFeedItem::Media)
        TAB_SEARCH_ALBUMS, TAB_SEARCH_PLAYLISTS -> playlistRadioService.hydrateMissingPlaylistCovers(
            parser.parsePlaylistCandidatesFromCollection(root),
        ).map(StandardFeedItem::Media)
        else -> parseUniversalSearchItems(root)
    }

    private suspend fun parseUniversalSearchItems(root: JsonObject): List<StandardFeedItem> {
        val collection = root.arrayOrNull("collection") ?: return emptyList()
        val shouldHideSnip = hideSnip()
        val parsed = mutableListOf<Any>()
        val playlistCandidates = mutableListOf<ParsedPlaylistCandidate>()
        for (elem in collection) {
            val obj = elem.asJsonObjectOrNull() ?: continue
            when (obj.stringOrNull("kind")) {
                "user" -> mapper.toArtist(obj)?.let { parsed += it }
                "track" -> mapper.toTrack(obj)
                    ?.takeIf { it.isVisibleWithSnipFilter(shouldHideSnip) }
                    ?.let { parsed += it }
                "playlist" -> mapper.toPlaylistCandidate(obj)?.let { candidate ->
                    parsed += candidate
                    playlistCandidates += candidate
                }
                KIND_SYSTEM_PLAYLIST -> parser.mapSystemPlaylistOrStation(obj)?.let { parsed += it }
            }
        }
        val hydratedById = if (playlistCandidates.any { it.needsCoverHydration }) {
            playlistRadioService.hydrateMissingPlaylistCovers(playlistCandidates).associateBy { it.id }
        } else {
            emptyMap()
        }
        val mediaItems = parsed.mapNotNull { entry ->
            when (entry) {
                is MediaItem -> entry
                is ParsedPlaylistCandidate -> hydratedById[entry.playlist.id] ?: entry.playlist
                else -> null
            }
        }
        return coalesceMediaItems(mediaItems, coalesceByPresentation = false).map(StandardFeedItem::Media)
    }

    private fun buildSearchButtons(query: String, tabId: String, root: JsonObject): FeedButtons {
        val filterRef = FeedRef(
            id = "$FEED_SEARCH_PREFIX$tabId",
            title = query,
            extras = mapOf("query" to query, "tab" to tabId),
        )
        return when (tabId) {
            TAB_SEARCH_TRACKS -> buildTrackSearchButtons(root, filterRef)
            TAB_SEARCH_PEOPLE -> buildSingleFacetSearchButtons(
                root = root,
                facetName = "place",
                groupId = SEARCH_FILTER_PLACE,
                groupTitle = "Location",
                filterRef = filterRef,
                formatLabel = ::formatFacetPlaceLabel,
            )
            TAB_SEARCH_ALBUMS, TAB_SEARCH_PLAYLISTS -> buildSingleFacetSearchButtons(
                root = root,
                facetName = "genre",
                groupId = SEARCH_FILTER_TAG,
                groupTitle = "Tag",
                filterRef = filterRef,
                formatLabel = { value -> "# ${formatFacetTagLabel(value)}" },
            )
            else -> FeedButtons.None
        }
    }

    private fun buildTrackSearchButtons(root: JsonObject, filterRef: FeedRef): FeedButtons {
        val tagOptions = parseSearchFacetValues(root, "genre").map { value ->
            FeedFilterOption(id = value, title = "# ${formatFacetTagLabel(value)}")
        }
        val groups = mutableListOf<FeedFilterGroup>()
        if (tagOptions.isNotEmpty()) {
            groups += FeedFilterGroup.Single(
                id = SEARCH_FILTER_TAG,
                title = "Tag",
                options = tagOptions,
                inline = true,
            )
        }
        groups += FeedFilterGroup.Single(
            id = SEARCH_FILTER_CREATED_AT,
            title = "Added",
            options = TRACK_ADDED_FILTER_OPTIONS,
            inline = false,
        )
        groups += FeedFilterGroup.Single(
            id = SEARCH_FILTER_DURATION,
            title = "Length",
            options = TRACK_DURATION_FILTER_OPTIONS,
            inline = false,
        )
        groups += FeedFilterGroup.Single(
            id = SEARCH_FILTER_LICENSE,
            title = "License",
            options = TRACK_LICENSE_FILTER_OPTIONS,
            inline = false,
        )
        return FeedButtons(
            search = FeedSearch.Disabled,
            sort = FeedSort.Disabled,
            filter = FeedFilter.Custom(groups = groups, feed = filterRef),
            customFeed = filterRef,
            showPlayAndShuffle = true,
        )
    }

    private fun buildSingleFacetSearchButtons(
        root: JsonObject,
        facetName: String,
        groupId: String,
        groupTitle: String,
        filterRef: FeedRef,
        formatLabel: (String) -> String,
    ): FeedButtons {
        val options = parseSearchFacetValues(root, facetName).map { value ->
            FeedFilterOption(id = value, title = formatLabel(value))
        }
        if (options.isEmpty()) return FeedButtons.None
        val group = FeedFilterGroup.Single(
            id = groupId,
            title = groupTitle,
            options = options,
            inline = true,
        )
        return FeedButtons(
            search = FeedSearch.Disabled,
            sort = FeedSort.Disabled,
            filter = FeedFilter.Custom(groups = listOf(group), feed = filterRef),
            customFeed = filterRef,
            showPlayAndShuffle = false,
        )
    }

    private fun parseSearchFacetValues(root: JsonObject, facetName: String): List<String> {
        val facetGroups = root.arrayOrNull("facets") ?: return emptyList()
        val matching = facetGroups.firstNotNullOfOrNull { elem ->
            val obj = elem.asJsonObjectOrNull() ?: return@firstNotNullOfOrNull null
            obj.takeIf { it.stringOrNull("name") == facetName }
        } ?: return emptyList()
        val entries = matching.arrayOrNull("facets") ?: return emptyList()
        val seen = hashSetOf<String>()
        val result = mutableListOf<String>()
        for (elem in entries) {
            val raw = elem.asJsonObjectOrNull()?.nonBlankStringOrNull("value")?.trim() ?: continue
            if (seen.add(raw.lowercase())) {
                result += raw
                if (result.size >= SEARCH_MAX_FACET_OPTIONS) break
            }
        }
        return result
    }

    private fun formatFacetTagLabel(raw: String): String =
        raw.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }

    private fun formatFacetPlaceLabel(raw: String): String =
        raw.split(WHITESPACE_REGEX)
            .filter { it.isNotEmpty() }
            .joinToString(" ") { word ->
                if (word.lowercase() in UPPERCASE_PLACE_CODES) {
                    word.uppercase()
                } else {
                    word.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                }
            }

    internal companion object {
        const val TAB_CHARTS: String = "charts"
        const val TAB_FEED: String = "feed"

        private const val TAB_SEARCH_ALL: String = "all"
        private const val TAB_SEARCH_TRACKS: String = "tracks"
        private const val TAB_SEARCH_PEOPLE: String = "users"
        private const val TAB_SEARCH_ALBUMS: String = "albums"
        private const val TAB_SEARCH_PLAYLISTS: String = "playlists"
        private const val SEARCH_PAGE_LIMIT: Int = 20
        private const val SEARCH_MAX_FACET_OPTIONS: Int = 12
        private const val QUICK_SEARCH_MAX_RESULTS: Int = 10
        private const val QUICK_SEARCH_SHORTCUT_BUCKET_LIMIT: Int = 2
        private const val QUICK_SEARCH_LIBRARY_FETCH_LIMIT: Int = 50
        private const val SEARCH_FILTER_TAG: String = "tag"
        private const val SEARCH_FILTER_CREATED_AT: String = "created_at"
        private const val SEARCH_FILTER_DURATION: String = "duration"
        private const val SEARCH_FILTER_LICENSE: String = "license"
        private const val SEARCH_FILTER_PLACE: String = "place"

        private data class SearchFilterParam(
            val filterKey: String,
            val paramName: String,
        )

        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val UPPERCASE_PLACE_CODES = setOf("la", "uk", "us")
        private val SEARCH_FILTER_QUERY_PARAMS = listOf(
            SearchFilterParam(SEARCH_FILTER_TAG, "filter.genre_or_tag"),
            SearchFilterParam(SEARCH_FILTER_CREATED_AT, "filter.created_at"),
            SearchFilterParam(SEARCH_FILTER_DURATION, "filter.duration"),
            SearchFilterParam(SEARCH_FILTER_LICENSE, "filter.license"),
            SearchFilterParam(SEARCH_FILTER_PLACE, "filter.place"),
        )
        private val TRACK_ADDED_FILTER_OPTIONS = listOf(
            FeedFilterOption("last_hour", "Past hour"),
            FeedFilterOption("last_day", "Past day"),
            FeedFilterOption("last_week", "Past week"),
            FeedFilterOption("last_month", "Past month"),
            FeedFilterOption("last_year", "Past year"),
        )
        private val TRACK_DURATION_FILTER_OPTIONS = listOf(
            FeedFilterOption("short", "Under 2 min"),
            FeedFilterOption("medium", "2–10 min"),
            FeedFilterOption("long", "10–30 min"),
            FeedFilterOption("epic", "Over 30 min"),
        )
        private val TRACK_LICENSE_FILTER_OPTIONS = listOf(
            FeedFilterOption("to_share", "To share"),
            FeedFilterOption("to_use_commercially", "To use commercially"),
            FeedFilterOption("to_modify_commercially", "To modify commercially"),
        )
    }
}
