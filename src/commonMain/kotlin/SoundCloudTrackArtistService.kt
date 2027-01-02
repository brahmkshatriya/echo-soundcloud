package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.CategoryStyle
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.FeedButtons
import dev.brahmkshatriya.echo.models.FeedItem
import dev.brahmkshatriya.echo.models.FeedPage
import dev.brahmkshatriya.echo.models.FeedRef
import dev.brahmkshatriya.echo.models.ItemAction
import dev.brahmkshatriya.echo.models.MediaItem
import dev.brahmkshatriya.echo.models.SectionLayout
import dev.brahmkshatriya.echo.models.StreamMedia
import dev.brahmkshatriya.echo.models.Streamable
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.artist
import dev.brahmkshatriya.echo.models.asException
import dev.brahmkshatriya.echo.models.toFeedPage
import dev.brahmkshatriya.echo.models.toSection
import dev.brahmkshatriya.echo.models.toStreamMedia
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

internal class SoundCloudTrackArtistService(
    private val httpClient: SoundCloudHttpClient,
    private val mapper: SoundCloudMapper,
    private val parser: SoundCloudCollectionParser,
    private val playlistRadioService: SoundCloudPlaylistRadioService,
    private val hideSnip: () -> Boolean,
    private val recordResolvedStream: (TrackTelemetryMetadata) -> Unit,
) {
    private data class ResolvedStreamAttempt(
        val url: String?,
        val metadata: TrackTelemetryMetadata,
    )

    suspend fun loadTrack(track: Track): Track {
        val hasMetadata = track.streamables.isNotEmpty() &&
            "tag_list" in track.extras &&
            "track_authorization" in track.extras
        val loaded = if (hasMetadata) {
            track
        } else {
            val root = httpClient.getJsonObject(
                "${SoundCloudApi.API_V2}/tracks/${track.id}?client_id={client_id}&app_locale=en",
                includeAuth = httpClient.oauthToken != null,
            )
            root?.let(mapper::toTrack)?.let { fetched ->
                if (fetched.playedDurationMs == null && track.playedDurationMs != null) {
                    fetched.copy(playedDurationMs = track.playedDurationMs)
                } else {
                    fetched
                }
            } ?: track
        }
        return loaded.withHdCover()
    }

    suspend fun trackFeed(trackItem: Track): FeedPage<FeedItem> {
        val items = mutableListOf<FeedItem>()
        items += fetchTrackFansShelves(trackItem.id)
        fetchRelatedTracksShelf(trackItem)?.let { items += it }
        fetchInPlaylistsShelf(trackItem)?.let { items += it }
        buildTrackTagsShelf(trackItem)?.let { items += it }
        return items.toFeedPage()
    }

    suspend fun fetchTrackTelemetryMetadata(trackId: String): TrackTelemetryMetadata? {
        val obj = httpClient.getJsonObject(
            "${SoundCloudApi.API_V2}/tracks/$trackId?client_id={client_id}&app_locale=en",
            includeAuth = httpClient.oauthToken != null,
        ) ?: return null
        return obj.toTrackTelemetryMetadata(trackId)
    }

    suspend fun resolveStream(track: Track, streamable: Streamable): StreamMedia {
        httpClient.ensureFreshAccessTokenIfNeeded()

        val baseMeta = TrackTelemetryMetadata(
            trackId = track.id,
            ownerId = track.artists.firstOrNull()?.id,
            durationMs = track.durationMs,
            trackAuthorization = track.extras["track_authorization"],
            policy = track.extras["policy"],
            monetizationModel = track.extras["monetization_model"],
            permalinkUrl = track.extras["permalink_url"],
            protocol = streamable.extras["protocol"],
            preset = streamable.extras["preset"],
            quality = streamable.extras["quality"],
        )
        val secretToken = track.extras["secret_token"]
        val targetId = streamable.id
        val canTryDirect = targetId.startsWith("http") &&
            (baseMeta.protocol == null || isPlayableProtocol(baseMeta.protocol))
        val directUrl = if (canTryDirect) {
            httpClient.resolveMediaStreamUrlWithRetry(targetId, baseMeta.trackAuthorization, secretToken)
        } else {
            null
        }

        val resolved = if (directUrl != null) {
            ResolvedStreamAttempt(url = directUrl, metadata = baseMeta)
        } else {
            resolveStreamFromTrackFallback(targetId, track.id, baseMeta, secretToken)
        }

        val resolvedUrl = resolved.url
            ?: throw EchoError.Custom(
                code = "stream-unavailable",
                message = "Failed to resolve stream URL from SoundCloud for '$targetId'",
            ).asException()
        val resolvedProtocol = resolved.metadata.protocol?.trim()?.lowercase()
        val isHls = when (resolvedProtocol) {
            "hls" -> true
            "progressive" -> ".m3u8" in resolvedUrl.substringBefore('?').lowercase()
            else -> ".m3u8" in resolvedUrl.substringBefore('?').lowercase() ||
                (directUrl != null && "hls" in targetId.lowercase())
        }
        recordResolvedStream(
            resolved.metadata.copy(
                protocol = resolvedProtocol ?: if (isHls) "hls" else "progressive",
            ),
        )
        return resolvedUrl.toStreamMedia(
            format = if (isHls) StreamMedia.Http.Format.Hls else StreamMedia.Http.Format.Progressive,
        )
    }

    suspend fun loadArtist(artistItem: Artist): Artist {
        val root = httpClient.getJsonObject(
            "${SoundCloudApi.API_V2}/users/${artistItem.id}?client_id={client_id}",
            authMode = AuthMode.Optional,
        ) ?: return artistItem.withHdCover()
        val mapped = mapper.toArtist(root, fallbackName = artistItem.name, fallbackCover = artistItem.cover)
        return (mapped ?: artistItem).withHdCover()
    }

    suspend fun artistFeed(
        artistItem: Artist,
        tab: Tab? = null,
        cursor: String? = null,
    ): FeedPage<FeedItem> = when (tab?.id ?: TAB_ARTIST_ALL) {
        TAB_ARTIST_POPULAR -> artistTracksPage(
            endpoint = "${SoundCloudApi.API_V2}/users/${artistItem.id}/toptracks?client_id={client_id}&limit=20&linked_partitioning=1&app_locale=en",
            cursor = cursor,
        )
        TAB_ARTIST_TRACKS -> artistTracksPage(
            endpoint = "${SoundCloudApi.API_V2}/users/${artistItem.id}/tracks?client_id={client_id}&limit=20&linked_partitioning=1&app_locale=en",
            cursor = cursor,
        )
        TAB_ARTIST_ALBUMS -> artistPlaylistsPage(
            endpoint = "${SoundCloudApi.API_V2}/users/${artistItem.id}/albums?client_id={client_id}&limit=20&linked_partitioning=1&app_locale=en",
            cursor = cursor,
        )
        TAB_ARTIST_PLAYLISTS -> artistPlaylistsPage(
            endpoint = "${SoundCloudApi.API_V2}/users/${artistItem.id}/playlists_without_albums?client_id={client_id}&limit=20&linked_partitioning=1&app_locale=en",
            cursor = cursor,
        )
        TAB_ARTIST_REPOSTS -> artistStreamPage(
            endpoint = "${SoundCloudApi.API_V2}/stream/users/${artistItem.id}/reposts?client_id={client_id}&limit=20&linked_partitioning=1&app_locale=en",
            cursor = cursor,
        )
        else -> artistAllPage(artistItem.id, cursor)
    }

    private suspend fun resolveStreamFromTrackFallback(
        targetId: String,
        fallbackTrackId: String,
        baseMeta: TrackTelemetryMetadata,
        baseSecretToken: String?,
    ): ResolvedStreamAttempt {
        val trackId = TRACK_ID_FALLBACK_REGEX.find(targetId)?.groupValues?.get(1) ?: fallbackTrackId
        val trackObj = httpClient.getJsonObject(
            "${SoundCloudApi.API_V2}/tracks/$trackId?client_id={client_id}",
            includeAuth = httpClient.oauthToken != null,
        ) ?: return ResolvedStreamAttempt(url = null, metadata = baseMeta)

        val remoteMeta = trackObj.toTrackTelemetryMetadata(fallbackTrackId)
        val mergedMeta = TrackTelemetryMetadata(
            trackId = baseMeta.trackId,
            ownerId = remoteMeta.ownerId ?: baseMeta.ownerId,
            durationMs = remoteMeta.durationMs ?: baseMeta.durationMs,
            trackAuthorization = remoteMeta.trackAuthorization ?: baseMeta.trackAuthorization,
            policy = remoteMeta.policy ?: baseMeta.policy,
            monetizationModel = remoteMeta.monetizationModel ?: baseMeta.monetizationModel,
            permalinkUrl = remoteMeta.permalinkUrl ?: baseMeta.permalinkUrl,
            protocol = baseMeta.protocol,
            preset = baseMeta.preset,
            quality = baseMeta.quality,
        )
        val effectiveSecretToken = trackObj.nonBlankStringOrNull("secret_token") ?: baseSecretToken
        val transcodings = trackObj.objectOrNull("media")?.arrayOrNull("transcodings")
            ?: return ResolvedStreamAttempt(url = null, metadata = mergedMeta)
        val candidates = transcodings
            .mapNotNull { it.asJsonObjectOrNull()?.let(mapper::toStreamable) }
            .sortedWith(
                compareByDescending(Streamable::quality)
                    .thenByDescending { it.extras["protocol"] == "progressive" }
                    .thenBy { it.extras["preset"]?.startsWith("abr", ignoreCase = true) == true },
            )

        val authChanged = !mergedMeta.trackAuthorization.isNullOrBlank() &&
            mergedMeta.trackAuthorization != baseMeta.trackAuthorization
        val secretChanged = !effectiveSecretToken.isNullOrBlank() &&
            effectiveSecretToken != baseSecretToken
        val skipTargetId = targetId.takeIf { !authChanged && !secretChanged }

        for (candidate in candidates) {
            if (skipTargetId != null && candidate.id == skipTargetId) continue
            val resolved = httpClient.resolveMediaStreamUrl(
                targetUrl = candidate.id,
                trackAuth = mergedMeta.trackAuthorization,
                secretToken = effectiveSecretToken,
            ) ?: continue
            return ResolvedStreamAttempt(
                url = resolved,
                metadata = mergedMeta.copy(
                    protocol = candidate.extras["protocol"],
                    preset = candidate.extras["preset"],
                    quality = candidate.extras["quality"],
                ),
            )
        }
        return ResolvedStreamAttempt(url = null, metadata = mergedMeta)
    }

    private suspend fun fetchRelatedTracksShelf(trackItem: Track): FeedItem.Section? {
        val root = httpClient.getJsonObject(
            "${SoundCloudApi.API_V2}/tracks/${trackItem.id}/related?client_id={client_id}&limit=12&linked_partitioning=1&app_locale=en",
            includeAuth = httpClient.oauthToken != null,
        ) ?: return null
        val related = parser.parseTracksFromCollection(root, filterSnip = hideSnip())
        if (related.isEmpty()) return null
        return related.toSection(
            id = "related_tracks",
            title = "Related Tracks",
            layout = SectionLayout.Horizontal(rows = 3),
            more = FeedRef(
                id = "$FEED_RELATED_PREFIX${trackItem.id}",
                title = "Related Tracks",
                subtitle = trackItem.title,
                extras = mapOf("track_id" to trackItem.id),
                cover = trackItem.cover,
                actions = setOf(ItemAction.Play),
            ),
        )
    }

    private suspend fun fetchInPlaylistsShelf(trackItem: Track): FeedItem.Section? {
        val root = httpClient.getJsonObject(
            "${SoundCloudApi.API_V2}/tracks/${trackItem.id}/playlists_without_albums?client_id={client_id}&limit=12&linked_partitioning=1&app_locale=en",
            includeAuth = httpClient.oauthToken != null,
        ) ?: return null
        val playlists = parser.parsePlaylistsFromCollection(root)
        if (playlists.isEmpty()) return null
        return playlists.toSection(
            id = "in_playlists",
            title = "In Playlists",
            more = FeedRef(
                id = "$FEED_TRACK_PLAYLISTS_PREFIX${trackItem.id}",
                title = "In Playlists",
                subtitle = trackItem.title,
                extras = mapOf("track_id" to trackItem.id),
            ),
        )
    }

    private suspend fun fetchTrackFansShelves(trackId: String): List<FeedItem> {
        val payload = buildJsonObject {
            put("operationName", JsonPrimitive("TopFans"))
            put("query", JsonPrimitive(TOP_FANS_GRAPHQL_QUERY))
            put(
                "variables",
                buildJsonObject {
                    put("trackUrn", JsonPrimitive("soundcloud:tracks:$trackId"))
                },
            )
        }.toString()
        val topFansObj = httpClient.postJsonObject(
            urlTemplate = "${SoundCloudHttpClient.GRAPHQL_URL}?client_id={client_id}",
            jsonBody = payload,
            includeAuth = httpClient.oauthToken != null,
        )?.objectOrNull("data")?.objectOrNull("topFans") ?: return emptyList()

        val shelves = mutableListOf<FeedItem>()
        val topFans = parseFanArtists(topFansObj.objectOrNull("allTime"))
        if (topFans.isNotEmpty()) {
            shelves += topFans.toSection(
                id = "top_fans",
                title = "Top Fans",
                subtitle = "Most plays of all time",
            )
        }
        val firstPeriodDays = topFansObj.intOrNull("firstPeriodDays") ?: 7
        val firstFans = parseFanArtists(topFansObj.objectOrNull("firstPeriod"))
        if (firstFans.isNotEmpty()) {
            shelves += firstFans.toSection(
                id = "first_fans",
                title = "First Fans",
                subtitle = "Fans who played in the first $firstPeriodDays days",
            )
        }
        return shelves
    }

    private fun parseFanArtists(bucket: JsonObject?): List<Artist> {
        val fans = bucket?.arrayOrNull("fans") ?: return emptyList()
        return fans.mapIndexedNotNull { index, elem ->
            val entry = elem.asJsonObjectOrNull() ?: return@mapIndexedNotNull null
            val userObj = entry.objectOrNull("fan") ?: return@mapIndexedNotNull null
            val urn = userObj.nonBlankStringOrNull("urn") ?: return@mapIndexedNotNull null
            val userId = urn.substringAfterLast(':').takeIf { it.isNotBlank() } ?: urn
            val username = userObj.nonBlankStringOrNull("username") ?: return@mapIndexedNotNull null
            val avatar = userObj.nonBlankStringOrNull("avatarUrl")?.upgradeArtworkUrl()
            val permalinkUrl = userObj.nonBlankStringOrNull("permalinkUrl")
            val playsLabel = entry.longOrNull("totalPlays")?.takeIf { it > 0 }?.let { count ->
                if (count == 1L) "1 play" else "$count plays"
            }
            artist(id = userId, name = username) {
                if (avatar != null) coverUrl(avatar)
                subtitle = if (playsLabel != null) "#${index + 1} · $playsLabel" else "#${index + 1}"
                actions(*mapper.followableActions(userId))
                if (permalinkUrl != null) extra("permalink_url", permalinkUrl)
            }
        }
    }

    private suspend fun buildTrackTagsShelf(trackItem: Track): FeedItem.Section? {
        val resolvedTrack = if (trackItem.extras["tag_list"] == null && trackItem.genres.isEmpty()) {
            loadTrack(trackItem)
        } else {
            trackItem
        }
        val parsedTags = parseSoundCloudTags(resolvedTrack.extras["tag_list"])
            .ifEmpty { resolvedTrack.genres.filter { it.isNotBlank() } }
        if (parsedTags.isEmpty()) return null

        val categories = parsedTags.mapIndexed { idx, tag ->
            val slug = tag.lowercase()
            val encodedTag = SoundCloudSession.encodeUrlComponent(tag)
            val tagUrl = "${SoundCloudApi.WEB_HOME_URL}/tags/$encodedTag"
            val tagExtras = mapOf("tag" to tag, "permalink_url" to tagUrl)
            val tagActions = setOf(ItemAction.Play, ItemAction.Share)
            FeedItem.Category(
                id = "tag_${idx}_$slug",
                title = "#$tag",
                feed = FeedRef(
                    id = "$FEED_TAG_PREFIX$slug",
                    title = "#$tag",
                    extras = tagExtras,
                    actions = tagActions,
                ),
                extras = tagExtras,
                actions = tagActions,
            )
        }
        return categories.toSection(
            id = "track_tags",
            title = "Tags",
            categoryStyle = CategoryStyle.Chip,
            layout = SectionLayout.Horizontal(),
        )
    }

    private fun parseSoundCloudTags(tagList: String?): List<String> {
        if (tagList.isNullOrBlank()) return emptyList()
        val seen = hashSetOf<String>()
        val result = mutableListOf<String>()
        for (match in TAG_TOKEN_REGEX.findAll(tagList)) {
            val raw = (match.groupValues[1].ifEmpty { match.groupValues[2] })
                .trim()
                .trim('"')
                .trimStart('#')
                .trim()
            if (raw.isNotBlank() && seen.add(raw.lowercase())) {
                result += raw
            }
        }
        return result
    }

    private suspend fun artistAllPage(artistId: String, cursor: String?): FeedPage<FeedItem> {
        if (cursor != null) {
            return artistStreamPage(endpoint = cursor, cursor = cursor)
        }
        val items = mutableListOf<FeedItem>()
        val spotlightItems = fetchArtistSpotlightItems(artistId)
        val spotlightKeys = spotlightItems.mapTo(hashSetOf(), ::mediaItemIdentityKey)
        if (spotlightItems.isNotEmpty()) {
            items += FeedItem.Header(id = "artist_spotlight", title = "Spotlight")
            items += spotlightItems.map(FeedItem::Media)
        }
        val recentUrl =
            "${SoundCloudApi.API_V2}/stream/users/$artistId?client_id={client_id}&limit=20&linked_partitioning=1&app_locale=en"
        val recentRoot = httpClient.getJsonObject(
            recentUrl,
            authMode = AuthMode.Optional,
            rethrowNetworkErrors = true,
        )
        val recentItems = recentRoot?.let(parser::parseStreamItems).orEmpty()
            .filter { feedItem ->
                val media = (feedItem as? FeedItem.Media)?.item ?: return@filter true
                mediaItemIdentityKey(media) !in spotlightKeys
            }
        if (recentItems.isNotEmpty()) {
            if (spotlightItems.isNotEmpty()) {
                items += FeedItem.Header(id = "artist_recent", title = "Recent")
            }
            items += recentItems
        }
        return items.toFeedPage(
            nextCursor = recentRoot?.let { httpClient.nextCursorUrl(it, currentUrl = recentUrl) },
            buttons = FeedButtons(showPlayAndShuffle = true),
        )
    }

    private suspend fun fetchArtistSpotlightItems(artistId: String): List<MediaItem> {
        val collection = httpClient.getJsonObject(
            "${SoundCloudApi.API_V2}/users/$artistId/spotlight?client_id={client_id}&limit=10&linked_partitioning=1&app_locale=en",
            authMode = AuthMode.Optional,
            rethrowNetworkErrors = true,
        )?.arrayOrNull("collection") ?: return emptyList()
        val shouldHideSnip = hideSnip()
        return collection.mapNotNull { elem ->
            parser.parseSelectionMediaItem(elem.asJsonObjectOrNull() ?: return@mapNotNull null, shouldHideSnip)
        }
    }

    private suspend fun artistTracksPage(endpoint: String, cursor: String?): FeedPage<FeedItem> {
        val requestUrl = cursor ?: endpoint
        val root = httpClient.getJsonObject(
            requestUrl,
            authMode = AuthMode.Optional,
            rethrowNetworkErrors = true,
        ) ?: return emptyList<FeedItem>().toFeedPage()
        val tracks = coalesceMediaItems(
            parser.parseTracksFromCollection(root, filterSnip = hideSnip()),
            coalesceByPresentation = false,
        )
        return tracks.map(FeedItem::Media).toFeedPage(
            nextCursor = httpClient.nextCursorUrl(root, currentUrl = requestUrl),
            buttons = FeedButtons(showPlayAndShuffle = true),
        )
    }

    private suspend fun artistPlaylistsPage(endpoint: String, cursor: String?): FeedPage<FeedItem> {
        val requestUrl = cursor ?: endpoint
        val root = httpClient.getJsonObject(
            requestUrl,
            authMode = AuthMode.Optional,
            rethrowNetworkErrors = true,
        ) ?: return emptyList<FeedItem>().toFeedPage()
        val playlists = playlistRadioService.hydrateMissingPlaylistCovers(
            parser.parsePlaylistCandidatesFromCollection(root),
        )
        return playlists.map(FeedItem::Media).toFeedPage(
            nextCursor = httpClient.nextCursorUrl(root, currentUrl = requestUrl),
        )
    }

    private suspend fun artistStreamPage(endpoint: String, cursor: String?): FeedPage<FeedItem> {
        val requestUrl = cursor ?: endpoint
        val root = httpClient.getJsonObject(
            requestUrl,
            authMode = AuthMode.Optional,
            rethrowNetworkErrors = true,
        ) ?: return emptyList<FeedItem>().toFeedPage()
        return parser.parseStreamItems(root).toFeedPage(
            nextCursor = httpClient.nextCursorUrl(root, currentUrl = requestUrl),
            buttons = FeedButtons(showPlayAndShuffle = true),
        )
    }

    private companion object {
        const val TAB_ARTIST_ALL: String = "all"
        const val TAB_ARTIST_POPULAR: String = "popular"
        const val TAB_ARTIST_TRACKS: String = "tracks"
        const val TAB_ARTIST_ALBUMS: String = "albums"
        const val TAB_ARTIST_PLAYLISTS: String = "playlists"
        const val TAB_ARTIST_REPOSTS: String = "reposts"

        const val TOP_FANS_GRAPHQL_QUERY: String =
            "query TopFans(\$trackUrn: ID!) { topFans(input: {trackUrn: \$trackUrn}) { firstPeriodDays allTime { fans { totalPlays fan { urn username avatarUrl permalinkUrl } } } firstPeriod { fans { totalPlays fan { urn username avatarUrl permalinkUrl } } } } }"
        val TRACK_ID_FALLBACK_REGEX = Regex("""tracks[:/](\d+)""")
        val TAG_TOKEN_REGEX = Regex(""""([^"]+)"|(\S+)""")
    }
}
