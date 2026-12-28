package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.models.Actionable
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.FeedPage
import dev.brahmkshatriya.echo.models.ImageSource
import dev.brahmkshatriya.echo.models.ItemAction
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.Radio
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.asException
import dev.brahmkshatriya.echo.models.playlist
import dev.brahmkshatriya.echo.models.radio
import dev.brahmkshatriya.echo.models.toFeedPage
import kotlin.time.Clock
import kotlinx.serialization.json.JsonObject

internal class SoundCloudPlaylistRadioService(
    private val httpClient: SoundCloudHttpClient,
    private val mapper: SoundCloudMapper,
    private val parser: SoundCloudCollectionParser,
    private val hideSnip: () -> Boolean,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private data class CachedPlaylistEntries(
        val entries: List<PlaylistTrackEntry>,
        val cachedAtMs: Long,
    )

    private val playlistEntriesCache = linkedMapOf<String, CachedPlaylistEntries>()

    private data class FetchedPlaylistCover(
        val playlistId: String,
        val candidate: ParsedPlaylistCandidate?,
    )

    fun clearCache() {
        playlistEntriesCache.clear()
    }

    suspend fun loadPlaylist(playlistItem: Playlist): Playlist {
        val root = fetchPlaylistRoot(playlistItem) ?: return playlistItem.withHdCover()
        parser.extractPlaylistTrackEntries(root)?.let { cachePlaylistEntries(playlistItem.id, it) }
        return (mapper.toPlaylist(root) ?: playlistItem).withHdCover()
    }

    suspend fun playlistTracks(playlistItem: Playlist, cursor: String? = null): FeedPage<Track> {
        val offset = cursor?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val entries = loadPlaylistTrackEntries(playlistItem, refresh = offset == 0)
            ?: return emptyList<Track>().toFeedPage()
        return hydratePlaylistPage(entries = entries, offset = offset, limit = PLAYLIST_PAGE_SIZE)
    }

    suspend fun hydrateMissingPlaylistCovers(
        candidates: List<ParsedPlaylistCandidate>,
    ): List<Playlist> {
        if (candidates.none { it.needsCoverHydration }) {
            return candidates.map { it.playlist }
        }
        val stubIds = candidates.mapNotNull { candidate ->
            candidate.firstStubTrackId.takeIf { candidate.needsCoverHydration }
        }.distinct()
        val hydratedStubTracks = if (stubIds.isNotEmpty()) fetchTracksByIds(stubIds) else emptyMap()

        val resolvedByPlaylistId = hashMapOf<String, ImageSource>()
        val needFullPlaylistFetch = mutableListOf<Playlist>()
        for (candidate in candidates) {
            if (!candidate.needsCoverHydration) continue
            val trackCover = candidate.firstStubTrackId?.let { hydratedStubTracks[it]?.cover }
            if (trackCover != null) {
                resolvedByPlaylistId[candidate.playlist.id] = trackCover
            } else if (needFullPlaylistFetch.size < MAX_PLAYLIST_COVER_HYDRATIONS) {
                needFullPlaylistFetch += candidate.playlist
            }
        }

        if (needFullPlaylistFetch.isNotEmpty()) {
            resolvedByPlaylistId.putAll(fetchCoversFromFullPlaylists(needFullPlaylistFetch))
        }

        return candidates.map { candidate ->
            val hydratedCover = resolvedByPlaylistId[candidate.playlist.id]
            if (hydratedCover != null) candidate.playlist.copy(cover = hydratedCover) else candidate.playlist
        }
    }

    suspend fun loadPlaylistSpotlightPreview(playlistItem: Playlist): List<Track> {
        val entries = loadPlaylistTrackEntries(playlistItem, refresh = true) ?: return emptyList()
        val shouldHideSnip = hideSnip()
        val embedded = entries.mapNotNull { (it as? PlaylistTrackEntry.Loaded)?.track }
            .filter { it.isVisibleWithSnipFilter(shouldHideSnip) }
            .take(SPOTLIGHT_PREVIEW_LIMIT)
        if (embedded.isNotEmpty()) return embedded
        return hydratePlaylistPage(entries = entries, offset = 0, limit = SPOTLIGHT_PREVIEW_LIMIT).items
    }

    fun playlistRefExtras(playlistItem: Playlist): Map<String, String> = buildMap {
        this["playlist_id"] = playlistItem.id
        playlistItem.extras["kind"]?.let { this["kind"] = it }
        playlistItem.extras["urn"]?.let { this["urn"] = it }
        playlistItem.extras["secret_token"]?.let { this["secret_token"] = it }
        playlistItem.extras["permalink_url"]?.let { this["permalink_url"] = it }
    }

    fun cachePlaylistEntries(id: String, entries: List<PlaylistTrackEntry>) {
        playlistEntriesCache.remove(id)
        playlistEntriesCache[id] = CachedPlaylistEntries(entries = entries, cachedAtMs = nowMs())
        if (playlistEntriesCache.size > MAX_CACHED_PLAYLISTS) {
            val oldestKey = playlistEntriesCache.keys.firstOrNull()
            if (oldestKey != null) playlistEntriesCache.remove(oldestKey)
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun radioFrom(item: Actionable, context: Actionable? = null): Radio = when (item) {
        is Radio -> item
        is Artist -> {
            val urn = "$ARTIST_STATION_URN_PREFIX${item.id}"
            radio(id = urn, title = "${item.name} Station") {
                subtitle = "Based on ${item.name}"
                cover = item.cover
                actions(ItemAction.Share)
                extra("seed_id", item.id)
                extra("seed_kind", "artist")
                extra("station_urn", urn)
                extra("permalink_url", "${SoundCloudApi.WEB_HOME_URL}/discover/sets/artist-stations:${item.id}")
            }
        }
        is Playlist -> {
            val existingUrn = item.extras["urn"]?.takeIf(::isStationUrn)
            radio(id = existingUrn ?: "playlist-station:${item.id}", title = "${item.title} Station") {
                subtitle = "Based on ${item.title}"
                cover = item.cover
                actions(ItemAction.Share)
                extra("seed_id", item.id)
                extra("seed_kind", "playlist")
                if (existingUrn != null) extra("station_urn", existingUrn)
                item.extras["kind"]?.let { extra("kind", it) }
                item.extras["urn"]?.let { extra("urn", it) }
                item.extras["secret_token"]?.let { extra("secret_token", it) }
                item.extras["permalink_url"]?.let { extra("permalink_url", it) }
            }
        }
        is Track -> {
            val urn = "$TRACK_STATION_URN_PREFIX${item.id}"
            radio(id = urn, title = "${item.title} Station") {
                subtitle = "Based on ${item.title}"
                cover = item.cover
                actions(ItemAction.Share)
                extra("seed_id", item.id)
                extra("seed_kind", "track")
                extra("station_urn", urn)
                extra("permalink_url", "${SoundCloudApi.WEB_HOME_URL}/discover/sets/track-stations:${item.id}")
            }
        }
        else -> throw EchoError.NotSupported.asException("SoundCloud radio is not supported for this item")
    }

    suspend fun radioTracks(radioItem: Radio, cursor: String? = null): FeedPage<Track> {
        val offset = cursor?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val directStationUrn = radioItem.extras["station_urn"]
            ?: radioItem.id.takeIf { it.startsWith(SYSTEM_PLAYLIST_URN_PREFIX) }
        if (directStationUrn != null) {
            loadSystemPlaylistStationPage(directStationUrn, offset)?.let { return it }
        }
        if (offset > 0) {
            playlistEntriesCache[radioItem.id]?.let { cached ->
                return hydratePlaylistPage(entries = cached.entries, offset = offset, limit = STATION_PAGE_SIZE)
            }
            if (radioItem.extras["seed_kind"] == "playlist") {
                val rawSeedId = radioItem.extras["seed_id"] ?: radioItem.id
                val seedTrackId = resolveFirstPlaylistTrackId(rawSeedId, radioItem.title, radioItem.extras)
                    ?: return emptyList<Track>().toFeedPage()
                return loadSystemPlaylistStationPage(
                    stationUrn = "$TRACK_STATION_URN_PREFIX$seedTrackId",
                    offset = offset,
                    cacheKey = radioItem.id,
                ) ?: emptyList<Track>().toFeedPage()
            }
            return emptyList<Track>().toFeedPage()
        }

        val rawSeedId = radioItem.extras["seed_id"] ?: radioItem.id
        return when (radioItem.extras["seed_kind"]) {
            "playlist" -> {
                val seedTrackId = resolveFirstPlaylistTrackId(rawSeedId, radioItem.title, radioItem.extras)
                    ?: return emptyList<Track>().toFeedPage()
                loadSystemPlaylistStationPage(
                    stationUrn = "$TRACK_STATION_URN_PREFIX$seedTrackId",
                    offset = 0,
                    cacheKey = radioItem.id,
                ) ?: fetchRelatedTracksPage(seedTrackId)
            }
            "artist" -> fetchArtistStationFallback(rawSeedId)
            else -> fetchRelatedTracksPage(rawSeedId)
        }
    }

    private suspend fun fetchCoversFromFullPlaylists(playlists: List<Playlist>): Map<String, ImageSource> {
        val fetched = playlists.mapNotNull { item ->
            val root = fetchPlaylistRoot(item) ?: return@mapNotNull null
            parser.extractPlaylistTrackEntries(root)?.let { cachePlaylistEntries(item.id, it) }
            FetchedPlaylistCover(playlistId = item.id, candidate = mapper.toPlaylistCandidate(root))
        }

        val covers = hashMapOf<String, ImageSource>()
        val extraStubByPlaylistId = linkedMapOf<String, String>()
        for (entry in fetched) {
            val candidate = entry.candidate ?: continue
            if (!candidate.needsCoverHydration) {
                candidate.playlist.cover?.let { covers[entry.playlistId] = it }
            } else if (candidate.firstStubTrackId != null) {
                extraStubByPlaylistId[entry.playlistId] = candidate.firstStubTrackId
            }
        }
        if (extraStubByPlaylistId.isNotEmpty()) {
            val stubTracks = fetchTracksByIds(extraStubByPlaylistId.values.toList())
            for ((playlistId, stubId) in extraStubByPlaylistId) {
                stubTracks[stubId]?.cover?.let { covers[playlistId] = it }
            }
        }
        return covers
    }

    private suspend fun loadPlaylistTrackEntries(
        playlistItem: Playlist,
        refresh: Boolean,
    ): List<PlaylistTrackEntry>? {
        val cached = playlistEntriesCache[playlistItem.id]
        if (cached != null && (!refresh || isCacheFresh(cached))) {
            return cached.entries
        }
        val root = fetchPlaylistRoot(playlistItem) ?: return null
        val entries = parser.extractPlaylistTrackEntries(root) ?: return null
        cachePlaylistEntries(playlistItem.id, entries)
        return entries
    }

    private fun isCacheFresh(cached: CachedPlaylistEntries): Boolean =
        (nowMs() - cached.cachedAtMs) < PAGE_ZERO_CACHE_TTL_MS

    private suspend fun fetchPlaylistRoot(playlistItem: Playlist): JsonObject? {
        val isSystem = isSystemPlaylist(playlistItem)
        val baseUrl = if (isSystem) {
            val urn = playlistItem.extras["urn"] ?: playlistItem.id
            val encodedUrn = encodeSystemPlaylistUrn(urn)
            "${SoundCloudApi.API_V2}/system-playlists/$encodedUrn?client_id={client_id}&app_locale=en"
        } else {
            "${SoundCloudApi.API_V2}/playlists/${playlistItem.id}?client_id={client_id}&representation=full&app_locale=en"
        }
        val secretToken = playlistItem.extras["secret_token"]?.takeIf { it.isNotBlank() }
        val url = if (!isSystem && secretToken != null) {
            "$baseUrl&secret_token=${SoundCloudSession.encodeUrlComponent(secretToken)}"
        } else {
            baseUrl
        }
        return httpClient.getJsonObject(url, authMode = AuthMode.Optional)
    }

    private suspend fun hydratePlaylistPage(
        entries: List<PlaylistTrackEntry>,
        offset: Int,
        limit: Int,
    ): FeedPage<Track> {
        if (offset >= entries.size) return emptyList<Track>().toFeedPage()
        val shouldHideSnip = hideSnip()
        var currentOffset = offset
        var slicesChecked = 0
        var tracks = emptyList<Track>()
        while (currentOffset < entries.size && tracks.isEmpty() && slicesChecked < MAX_EMPTY_SLICE_SKIPS) {
            val end = minOf(currentOffset + limit, entries.size)
            val slice = entries.subList(currentOffset, end)
            val stubIds = slice.mapNotNull { (it as? PlaylistTrackEntry.Stub)?.id }
            val hydrated = fetchTracksByIds(stubIds)
            tracks = slice.mapNotNull { entry ->
                when (entry) {
                    is PlaylistTrackEntry.Loaded -> entry.track
                    is PlaylistTrackEntry.Stub -> hydrated[entry.id]
                }
            }.filter { it.isVisibleWithSnipFilter(shouldHideSnip) }
            currentOffset = end
            slicesChecked++
        }
        val nextCursor = if (currentOffset < entries.size) currentOffset.toString() else null
        return tracks.toFeedPage(nextCursor = nextCursor)
    }

    private suspend fun fetchTracksByIds(ids: List<String>): Map<String, Track> {
        if (ids.isEmpty()) return emptyMap()
        val trackMap = linkedMapOf<String, Track>()
        for (chunk in ids.distinct().chunked(PLAYLIST_PAGE_SIZE)) {
            val idsParam = chunk.joinToString(",")
            val array = httpClient.getJsonArray(
                "${SoundCloudApi.API_V2}/tracks?ids=$idsParam&client_id={client_id}&app_locale=en",
                includeAuth = httpClient.oauthToken != null,
            ) ?: continue
            for (elem in array) {
                val track = elem.asJsonObjectOrNull()?.let(mapper::toTrack) ?: continue
                trackMap[track.id] = track
            }
        }
        return trackMap
    }

    private suspend fun loadSystemPlaylistStationPage(
        stationUrn: String,
        offset: Int,
        cacheKey: String = stationUrn,
    ): FeedPage<Track>? {
        val cachedEntry = playlistEntriesCache[cacheKey]
        val cached = when {
            cachedEntry == null -> null
            offset > 0 || isCacheFresh(cachedEntry) -> cachedEntry.entries
            else -> null
        }
        val entries = cached ?: run {
            val encodedUrn = encodeSystemPlaylistUrn(stationUrn)
            val root = httpClient.getJsonObject(
                "${SoundCloudApi.API_V2}/system-playlists/$encodedUrn?client_id={client_id}&app_locale=en",
                authMode = AuthMode.Optional,
            ) ?: return null
            val parsed = parser.extractPlaylistTrackEntries(root)?.takeIf { it.isNotEmpty() } ?: return null
            cachePlaylistEntries(cacheKey, parsed)
            parsed
        }
        return hydratePlaylistPage(entries = entries, offset = offset, limit = STATION_PAGE_SIZE)
    }

    private suspend fun resolveFirstPlaylistTrackId(
        playlistId: String,
        title: String,
        extras: Map<String, String>,
    ): String? {
        val stub = playlist(id = playlistId, title = title) {
            extras { putAll(extras) }
        }
        val firstEntry = loadPlaylistTrackEntries(stub, refresh = false)?.firstOrNull() ?: return null
        return when (firstEntry) {
            is PlaylistTrackEntry.Loaded -> firstEntry.track.id
            is PlaylistTrackEntry.Stub -> firstEntry.id
        }
    }

    private suspend fun fetchArtistStationFallback(artistId: String): FeedPage<Track> {
        val seedTracks = fetchArtistSeedTracks(artistId)
        val firstTrackId = seedTracks.firstOrNull()?.id ?: return emptyList<Track>().toFeedPage()
        val related = fetchRelatedTracksPage(firstTrackId)
        return if (related.items.isNotEmpty()) related else seedTracks.toFeedPage()
    }

    private suspend fun fetchArtistSeedTracks(artistId: String): List<Track> {
        val endpoints = listOf(
            "${SoundCloudApi.API_V2}/users/$artistId/toptracks?client_id={client_id}&limit=10&app_locale=en",
            "${SoundCloudApi.API_V2}/users/$artistId/tracks?client_id={client_id}&limit=10&app_locale=en",
        )
        for (endpoint in endpoints) {
            val root = httpClient.getJsonObject(endpoint, authMode = AuthMode.Optional) ?: continue
            val tracks = parser.parseTracksFromCollection(root)
            if (tracks.isNotEmpty()) return tracks
        }
        return emptyList()
    }

    private suspend fun fetchRelatedTracksPage(seedTrackId: String): FeedPage<Track> {
        val root = httpClient.getJsonObject(
            "${SoundCloudApi.API_V2}/tracks/$seedTrackId/related?client_id={client_id}&limit=25&app_locale=en",
            authMode = AuthMode.Optional,
        ) ?: return emptyList<Track>().toFeedPage()
        return parser.parseTracksFromCollection(root).toFeedPage()
    }

    private companion object {
        const val PLAYLIST_PAGE_SIZE: Int = 50
        const val STATION_PAGE_SIZE: Int = 25
        const val SPOTLIGHT_PREVIEW_LIMIT: Int = 15
        const val MAX_CACHED_PLAYLISTS: Int = 16
        const val MAX_PLAYLIST_COVER_HYDRATIONS: Int = 12
        const val MAX_EMPTY_SLICE_SKIPS: Int = 4
        const val PAGE_ZERO_CACHE_TTL_MS: Long = 15_000L
    }
}
