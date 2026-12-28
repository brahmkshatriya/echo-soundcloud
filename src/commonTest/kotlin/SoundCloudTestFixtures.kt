package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.dsl.EchoCredentials
import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.dsl.EchoStorage
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.StandardFeedItem
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.testing.EchoTestConfig
import dev.brahmkshatriya.echo.testing.EchoTestHttpResponse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

internal data class RecordedPost(
    val url: String,
    val authHeader: String?,
    val body: String,
)

internal class InMemoryEchoStorage : EchoStorage {
    private val storedTexts = mutableMapOf<String, String>()

    override suspend fun readBytes(area: EchoStorage.StorageArea, path: String): ByteArray? =
        storedTexts[path]?.encodeToByteArray()

    override suspend fun writeBytes(area: EchoStorage.StorageArea, path: String, bytes: ByteArray) {
        storedTexts[path] = bytes.decodeToString()
    }

    override suspend fun delete(area: EchoStorage.StorageArea, path: String): Boolean =
        storedTexts.remove(path) != null

    override suspend fun list(area: EchoStorage.StorageArea, dir: String): List<String> =
        storedTexts.keys.filter { it.startsWith(dir) }
}

internal class InMemoryEchoCredentials : EchoCredentials {
    private val values = mutableMapOf<String, String>()

    override suspend fun get(key: String): String? = values[key]

    override suspend fun put(key: String, value: String) {
        values[key] = value
    }

    override suspend fun remove(key: String) {
        values.remove(key)
    }

    override suspend fun bindHttpHeader(
        name: String,
        headerName: String,
        headerValue: String,
        allowedHosts: List<String>,
    ) = Unit
}

internal object NoOpEchoLogger : EchoLogger {
    override suspend fun debug(message: String) = Unit
    override suspend fun info(message: String) = Unit
    override suspend fun warn(message: String) = Unit
    override suspend fun error(message: String, cause: String?) = Unit
}

internal data class MockFacetOption(
    val value: String,
    val count: Int,
)

internal suspend fun EchoCredentials.putSecret(key: String, value: String) {
    @Suppress("ReplacePutWithAssignment")
    put(key, value)
}

internal fun EchoTestConfig.configureSoundCloud() {
    id = "soundcloud"
    packageId = "dev.brahmkshatriya.echo.extension.soundcloud"
    name = "SoundCloud"
    version = "1.0.0"
    printLogs = true
    permissions {
        http("soundcloud.com", "*.soundcloud.com", "sndcdn.com", "*.sndcdn.com")
        storage()
        credentials()
        webView("soundcloud.com", "*.soundcloud.com", "*.captcha-delivery.com", "*.datado.me")
    }
}

internal fun jsonResponse(
    body: String,
    statusCode: Int = 200,
    extraHeaders: Map<String, List<String>> = emptyMap(),
): EchoTestHttpResponse =
    EchoTestHttpResponse(
        statusCode = statusCode,
        headers = mapOf("Content-Type" to listOf("application/json")) + extraHeaders,
        body = body.encodeToByteArray(),
    )

internal fun htmlResponse(
    body: String,
    statusCode: Int = 200,
    extraHeaders: Map<String, List<String>> = emptyMap(),
): EchoTestHttpResponse =
    EchoTestHttpResponse(
        statusCode = statusCode,
        headers = mapOf("Content-Type" to listOf("text/html; charset=utf-8")) + extraHeaders,
        body = body.encodeToByteArray(),
    )

internal fun jsonResponse(element: JsonElement, statusCode: Int = 200): EchoTestHttpResponse =
    jsonResponse(element.toString(), statusCode)

internal fun emptyCollectionResponse(): EchoTestHttpResponse =
    jsonResponse("""{"collection":[]}""")

internal fun refreshedDiscoverPayload(): EchoTestHttpResponse = jsonResponse(
    mockCollectionJson(
        mockSelectionJson(
            id = "sel-refreshed",
            title = "Refreshed Discover",
            mockTrackJson(id = 9001, title = "Fresh Track", userId = 1, username = "Artist"),
        ),
    ),
)

internal fun parseTestJsonObject(body: String): JsonObject =
    Json.parseToJsonElement(body).jsonObject

internal fun parseSingleEventPayload(body: String): JsonObject =
    parseTestJsonObject(body)["events"]!!.jsonArray.single().jsonObject["payload"]!!.jsonObject

internal fun firstTrack(items: List<StandardFeedItem>): Track? =
    items.firstNotNullOfOrNull { item ->
        when (item) {
            is StandardFeedItem.TrackList -> item.tracks.firstOrNull()
            is StandardFeedItem.Section -> item.items.filterIsInstance<Track>().firstOrNull()
            is StandardFeedItem.Media -> item.item as? Track
            else -> null
        }
    }

internal fun firstPlaylist(items: List<StandardFeedItem>): Playlist? =
    items.firstNotNullOfOrNull { item ->
        when (item) {
            is StandardFeedItem.Section -> item.items.filterIsInstance<Playlist>().firstOrNull()
            is StandardFeedItem.Media -> item.item as? Playlist
            else -> null
        }
    }

internal fun firstArtist(items: List<StandardFeedItem>): Artist? =
    items.firstNotNullOfOrNull { item ->
        when (item) {
            is StandardFeedItem.Section -> item.items.filterIsInstance<Artist>().firstOrNull()
            is StandardFeedItem.Media -> item.item as? Artist
            else -> null
        }
    }

internal fun mockUserJson(
    id: Long,
    username: String,
    avatarUrl: String? = null,
    followersCount: Long? = null,
    permalinkUrl: String? = null,
    visualUrl: String? = null,
): JsonObject = buildJsonObject {
    put("kind", JsonPrimitive("user"))
    put("id", JsonPrimitive(id))
    put("username", JsonPrimitive(username))
    if (avatarUrl != null) put("avatar_url", JsonPrimitive(avatarUrl))
    if (followersCount != null) put("followers_count", JsonPrimitive(followersCount))
    if (permalinkUrl != null) put("permalink_url", JsonPrimitive(permalinkUrl))
    if (visualUrl != null) {
        val visualEntry = buildJsonObject { put("visual_url", JsonPrimitive(visualUrl)) }
        put("visuals", buildJsonObject { put("visuals", buildJsonArray { add(visualEntry) }) })
    }
}

internal fun mockTrackJson(
    id: Long,
    title: String,
    userId: Long,
    username: String,
    duration: Long = 180_000L,
    policy: String = "ALLOW",
    artworkUrl: String? = null,
    tagList: String? = null,
    genre: String? = null,
): JsonObject = buildJsonObject {
    put("kind", JsonPrimitive("track"))
    put("id", JsonPrimitive(id))
    put("title", JsonPrimitive(title))
    put("duration", JsonPrimitive(duration))
    put("policy", JsonPrimitive(policy))
    if (artworkUrl != null) put("artwork_url", JsonPrimitive(artworkUrl))
    if (tagList != null) put("tag_list", JsonPrimitive(tagList))
    if (genre != null) put("genre", JsonPrimitive(genre))
    put(
        "user",
        buildJsonObject {
            put("id", JsonPrimitive(userId))
            put("username", JsonPrimitive(username))
        },
    )
}

internal fun mockPlaylistJson(
    id: Long,
    title: String,
    userId: Long,
    username: String,
    artworkUrl: String? = null,
    explicitNullArtwork: Boolean = false,
    trackCount: Int? = null,
    isAlbum: Boolean? = null,
    permalinkUrl: String? = null,
    userAvatarUrl: String? = null,
    tracks: JsonArray? = null,
): JsonObject = buildJsonObject {
    put("kind", JsonPrimitive("playlist"))
    put("id", JsonPrimitive(id))
    put("title", JsonPrimitive(title))
    when {
        artworkUrl != null -> put("artwork_url", JsonPrimitive(artworkUrl))
        explicitNullArtwork -> put("artwork_url", JsonNull)
    }
    if (isAlbum != null) put("is_album", JsonPrimitive(isAlbum))
    if (trackCount != null) put("track_count", JsonPrimitive(trackCount))
    if (permalinkUrl != null) put("permalink_url", JsonPrimitive(permalinkUrl))
    if (tracks != null) put("tracks", tracks)
    put(
        "user",
        buildJsonObject {
            put("id", JsonPrimitive(userId))
            put("username", JsonPrimitive(username))
            if (userAvatarUrl != null) put("avatar_url", JsonPrimitive(userAvatarUrl))
        },
    )
}

internal fun mockSystemPlaylistJson(
    urn: String,
    title: String,
    shortDescription: String? = null,
    description: String? = null,
    artworkUrl: String? = null,
    explicitNullArtwork: Boolean = false,
    calculatedArtworkUrl: String? = null,
    permalinkUrl: String? = null,
    trackIds: List<Long>? = null,
    includeSoundCloudUser: Boolean = false,
): JsonObject = buildJsonObject {
    put("kind", JsonPrimitive("system-playlist"))
    put("id", JsonPrimitive(urn))
    put("urn", JsonPrimitive(urn))
    put("title", JsonPrimitive(title))
    if (shortDescription != null) put("short_description", JsonPrimitive(shortDescription))
    if (description != null) put("description", JsonPrimitive(description))
    when {
        artworkUrl != null -> put("artwork_url", JsonPrimitive(artworkUrl))
        explicitNullArtwork -> put("artwork_url", JsonNull)
    }
    if (calculatedArtworkUrl != null) put("calculated_artwork_url", JsonPrimitive(calculatedArtworkUrl))
    if (permalinkUrl != null) put("permalink_url", JsonPrimitive(permalinkUrl))
    if (trackIds != null) {
        put(
            "tracks",
            buildJsonArray {
                trackIds.forEach { trackId -> add(buildJsonObject { put("id", JsonPrimitive(trackId)) }) }
            },
        )
    }
    if (includeSoundCloudUser) {
        put(
            "user",
            buildJsonObject {
                put("id", JsonPrimitive(193))
                put("username", JsonPrimitive("SoundCloud"))
            },
        )
    }
}

internal fun mockCollectionJson(
    vararg items: JsonElement,
    nextHref: String? = null,
    facets: JsonArray? = null,
): JsonObject = buildJsonObject {
    put("collection", buildJsonArray { items.forEach(::add) })
    if (facets != null) put("facets", facets)
    put("next_href", nextHref?.let(::JsonPrimitive) ?: JsonNull)
}

internal fun mockSelectionJson(
    id: String,
    title: String,
    vararg items: JsonElement,
): JsonObject = buildJsonObject {
    put("id", JsonPrimitive(id))
    put("title", JsonPrimitive(title))
    put("items", buildJsonObject { put("collection", buildJsonArray { items.forEach(::add) }) })
}

internal fun mockFacetGroupJson(name: String, vararg values: MockFacetOption): JsonObject {
    val entries = buildJsonArray {
        for (option in values) {
            add(
                buildJsonObject {
                    put("value", JsonPrimitive(option.value))
                    put("count", JsonPrimitive(option.count))
                },
            )
        }
    }
    return buildJsonObject {
        put("name", JsonPrimitive(name))
        put("facets", entries)
    }
}

internal fun mockCatalogResponse(url: String, authHeader: String?): EchoTestHttpResponse {
    if (authHeader == "OAuth expired-token") return jsonResponse("", statusCode = 401)
    return mockDiscoverAndPlaylistCatalog(url, authHeader)
        ?: mockArtistCatalog(url)
        ?: mockLibraryAndSocialCatalog(url)
        ?: mockTrackFeedCatalog(url)
        ?: emptyCollectionResponse()
}

private val TrapSystemPlaylistJson: JsonObject = mockSystemPlaylistJson(
    urn = "soundcloud:system-playlists:trending-by-genre:trap",
    title = "Trap",
    shortDescription = "Trending",
    description = "Trending tracks in Trap",
    explicitNullArtwork = true,
    calculatedArtworkUrl = "https://i1.sndcdn.com/artworks-trap-large.jpg",
    permalinkUrl = "https://soundcloud.com/discover/sets/trending-by-genre:trap",
    trackIds = listOf(9001, 9002),
    includeSoundCloudUser = true,
)

private val VoltraStationJson: JsonObject = mockSystemPlaylistJson(
    urn = "soundcloud:system-playlists:artist-stations:191260243",
    title = "voltra",
    description = "Based on voltra",
    artworkUrl = "https://al.sndcdn.com/labs-station-t500x500.jpg",
    permalinkUrl = "https://soundcloud.com/discover/sets/artist-stations:191260243",
    trackIds = listOf(9101, 9102),
)

private fun buildMixedSelectionsResponse(authHeader: String?): EchoTestHttpResponse {
    val buzzingElectronic = mockPlaylistJson(
        id = 1001,
        title = "Buzzing Electronic",
        userId = 10,
        username = "Buzzing Playlists",
        artworkUrl = "https://i1.sndcdn.com/artworks-buzz-large.jpg",
        trackCount = 50,
        permalinkUrl = "https://soundcloud.com/buzzing/sets/electronic",
    )
    val buzzingPop = mockPlaylistJson(
        id = 1002,
        title = "Buzzing Pop",
        userId = 10,
        username = "Buzzing Playlists",
        artworkUrl = "https://i1.sndcdn.com/artworks-pop-large.jpg",
        trackCount = 50,
        permalinkUrl = "https://soundcloud.com/buzzing/sets/pop",
    )
    val theUpload = mockPlaylistJson(
        id = 2271795395,
        title = "The Upload",
        userId = 11,
        username = "SoundCloud Stories",
        artworkUrl = "https://i1.sndcdn.com/artworks-upload-large.jpg",
        trackCount = 2,
        permalinkUrl = "https://soundcloud.com/soundcloud-stories/sets/the-upload",
    )
    val selections = mutableListOf(
        mockSelectionJson("soundcloud:selections:buzzing", "Artists to watch out for", buzzingElectronic, buzzingPop),
        mockSelectionJson("soundcloud:selections:spotlight", "Our Editor's Latest Discoveries", theUpload),
        mockSelectionJson("soundcloud:selections:trending-by-genre-playlists", "Trending by genre", TrapSystemPlaylistJson),
    )
    if (authHeader == "OAuth test-token") {
        val novaArtist = mockUserJson(
            id = 501,
            username = "Nova Artist",
            avatarUrl = "https://i1.sndcdn.com/avatars-nova-large.jpg",
            followersCount = 4200,
            permalinkUrl = "https://soundcloud.com/nova",
        )
        selections += mockSelectionJson("soundcloud:selections:artists-to-follow", "Artists to Follow", novaArtist)
    }
    return jsonResponse(mockCollectionJson(*selections.toTypedArray()))
}

private fun buildChartsSelectionsResponse(): EchoTestHttpResponse {
    val allGenres = mockPlaylistJson(
        id = 1714689261,
        title = "All music genres",
        userId = 20,
        username = "Music Charts US",
        artworkUrl = "https://i1.sndcdn.com/artworks-chart-large.jpg",
        trackCount = 49,
        permalinkUrl = "https://soundcloud.com/music-charts-us/sets/all-music-genres",
    )
    val newAndHot = mockPlaylistJson(
        id = 1714689262,
        title = "New & Hot",
        userId = 20,
        username = "Music Charts US",
        artworkUrl = "https://i1.sndcdn.com/artworks-newhot-large.jpg",
        trackCount = 50,
        permalinkUrl = "https://soundcloud.com/music-charts-us/sets/new-hot",
    )
    return jsonResponse(
        mockCollectionJson(
            mockSelectionJson("soundcloud:selections:music-charts-us", "Music Charts US", allGenres, newAndHot),
        ),
    )
}

private fun buildUploadPlaylistResponse(): EchoTestHttpResponse {
    val sayGoodbye = mockTrackJson(
        id = 8001,
        title = "say goodbye",
        userId = 30,
        username = "s0rrow",
        artworkUrl = "https://i1.sndcdn.com/artworks-saygoodbye-large.jpg",
        tagList = "Indie \"Dream Pop\"",
        genre = "Indie",
    )
    val stubTrack = buildJsonObject { put("id", JsonPrimitive(8002)) }
    val tracks = buildJsonArray {
        add(sayGoodbye)
        add(stubTrack)
    }
    return jsonResponse(
        mockPlaylistJson(
            id = 2271795395,
            title = "The Upload",
            userId = 11,
            username = "SoundCloud Stories",
            artworkUrl = "https://i1.sndcdn.com/artworks-upload-large.jpg",
            trackCount = 2,
            tracks = tracks,
        ),
    )
}

private fun buildBlockedTrackResponse(): EchoTestHttpResponse {
    val blocked = mockTrackJson(
        id = 8002,
        title = "Blocked Track",
        userId = 31,
        username = "Artist B",
        duration = 150_000,
        policy = "BLOCK",
        artworkUrl = "https://i1.sndcdn.com/artworks-8002-large.jpg",
    )
    return jsonResponse(buildJsonArray { add(blocked) })
}

private fun mockDiscoverAndPlaylistCatalog(url: String, authHeader: String?): EchoTestHttpResponse? = when {
    url.contains("/mixed-selections") -> buildMixedSelectionsResponse(authHeader)
    url.contains("/charts/selections") -> buildChartsSelectionsResponse()
    url.contains("/playlists/2271795395") -> buildUploadPlaylistResponse()
    url.contains("/resolve?url=") && url.contains("artist-stations") -> jsonResponse(VoltraStationJson)
    url.contains("/system-playlists/soundcloud:system-playlists:artist-stations:191260243") ->
        jsonResponse(VoltraStationJson)
    url.contains("/system-playlists/soundcloud:system-playlists:trending-by-genre:trap") ||
        url.contains("/resolve?url=") -> jsonResponse(TrapSystemPlaylistJson)
    url.contains("/tracks?ids=9101,9102") -> jsonResponse(
        buildJsonArray {
            add(mockTrackJson(id = 9101, title = "COMPOSITE", userId = 191260243, username = "voltra", duration = 351_000))
            add(mockTrackJson(id = 9102, title = "Station Track 2", userId = 191260244, username = "Similar Artist", duration = 210_000))
        },
    )
    url.contains("/tracks?ids=8002") -> buildBlockedTrackResponse()
    url.contains("/tracks?ids=9001,9002") -> jsonResponse(
        buildJsonArray {
            add(mockTrackJson(id = 9001, title = "Trap Hit 1", userId = 41, username = "Producer 1", duration = 200_000, artworkUrl = "https://i1.sndcdn.com/artworks-9001-large.jpg"))
            add(mockTrackJson(id = 9002, title = "Trap Hit 2", userId = 42, username = "Producer 2", duration = 210_000, artworkUrl = "https://i1.sndcdn.com/artworks-9002-large.jpg"))
        },
    )
    else -> null
}

private fun mockArtistCatalog(url: String): EchoTestHttpResponse? = when {
    url.contains("/users/191260243/spotlight") -> jsonResponse(
        mockCollectionJson(
            mockTrackJson(id = 2159450301, title = "SNOWBLIND (VOLTRA & EMPLEXX REMIX)", userId = 191260243, username = "voltra", duration = 380_000),
            mockPlaylistJson(id = 1191037201, title = "BARELY ALIVE & VOLTRA - FUSION CORE", userId = 191260243, username = "voltra", isAlbum = true, trackCount = 1),
        ),
    )
    url.contains("/stream/users/191260243/reposts") -> jsonResponse(
        mockCollectionJson(
            buildJsonObject {
                put("type", JsonPrimitive("track-repost"))
                put("track", mockTrackJson(id = 2436550290, title = "Reposted Track", userId = 801, username = "Other Artist"))
            },
        ),
    )
    url.contains("/stream/users/191260243") -> jsonResponse(
        mockCollectionJson(
            buildJsonObject {
                put("type", JsonPrimitive("track"))
                put("track", mockTrackJson(id = 1973081271, title = "COMPOSITE", userId = 191260243, username = "voltra", duration = 351_000))
            },
        ),
    )
    url.contains("/users/191260243/toptracks") -> jsonResponse(
        mockCollectionJson(mockTrackJson(id = 1657427055, title = "LONE VOID", userId = 191260243, username = "voltra", duration = 300_000)),
    )
    url.contains("/users/191260243/tracks") -> jsonResponse(
        mockCollectionJson(mockTrackJson(id = 2159450301, title = "SNOWBLIND (VOLTRA & EMPLEXX REMIX)", userId = 191260243, username = "voltra", duration = 380_000)),
    )
    url.contains("/users/191260243/albums") -> jsonResponse(
        mockCollectionJson(mockPlaylistJson(id = 1130240467, title = "LUMA", userId = 191260243, username = "voltra", isAlbum = true, trackCount = 4)),
    )
    url.contains("/users/191260243/playlists_without_albums") -> jsonResponse(
        mockCollectionJson(mockPlaylistJson(id = 1130240999, title = "Voltra Selects", userId = 191260243, username = "voltra", isAlbum = false, trackCount = 10)),
    )
    url.contains("/users/191260243?") -> jsonResponse(
        mockUserJson(
            id = 191260243,
            username = "voltra",
            avatarUrl = "https://i1.sndcdn.com/avatars-voltra-large.jpg",
            followersCount = 15_000,
            visualUrl = "https://i1.sndcdn.com/visuals-000191260243-YXtrG2-original.jpg",
        ),
    )
    else -> null
}

private fun buildLibraryAllResponse(): EchoTestHttpResponse {
    val myFavorites = mockPlaylistJson(
        id = 3001,
        title = "My Favorites",
        userId = 999,
        username = "Me",
        explicitNullArtwork = true,
        isAlbum = false,
        trackCount = 20,
        userAvatarUrl = "https://i1.sndcdn.com/avatars-999-large.jpg",
    )
    val favoriteAlbum = mockPlaylistJson(
        id = 3002,
        title = "Favorite Album",
        userId = 998,
        username = "Album Artist",
        isAlbum = true,
        trackCount = 10,
    )
    val entry1 = buildJsonObject {
        put("type", JsonPrimitive("playlist"))
        put("playlist", myFavorites)
    }
    val entry2 = buildJsonObject {
        put("type", JsonPrimitive("playlist-like"))
        put("playlist", favoriteAlbum)
    }
    val entry3 = buildJsonObject {
        put("type", JsonPrimitive("system-playlist-like"))
        put("system_playlist", TrapSystemPlaylistJson)
    }
    return jsonResponse(mockCollectionJson(entry1, entry2, entry3))
}

private fun buildPlayHistoryContextsResponse(): EchoTestHttpResponse {
    val playback = mockSystemPlaylistJson(
        urn = "soundcloud:system-playlists:playback:2022",
        title = "Your 2022 Playback",
        shortDescription = "Made for Me",
        calculatedArtworkUrl = "https://i1.sndcdn.com/artworks-playback-large.jpg",
    )
    val playbackContext = buildJsonObject {
        put("context_type", JsonPrimitive("system-playlist"))
        put("system_playlist", playback)
    }
    val userContext = buildJsonObject {
        put("context_type", JsonPrimitive("user"))
        put("user", mockUserJson(id = 64, username = "X4V14", avatarUrl = "https://i1.sndcdn.com/avatars-64-large.jpg", followersCount = 33))
    }
    return jsonResponse(mockCollectionJson(playbackContext, playbackContext, userContext))
}

private fun mockLibraryAndSocialCatalog(url: String): EchoTestHttpResponse? = when {
    url.contains("/stream") -> jsonResponse(
        mockCollectionJson(
            buildJsonObject {
                put("type", JsonPrimitive("track-repost"))
                put("track", mockTrackJson(id = 7001, title = "Reposted Gem", userId = 51, username = "DJ Echo", duration = 195_000))
            },
            buildJsonObject {
                put("type", JsonPrimitive("playlist"))
                put("playlist", mockPlaylistJson(id = 7002, title = "Weekend Mix", userId = 52, username = "Curator", trackCount = 12))
            },
        ),
    )
    url.contains("/me/play-history/tracks") -> jsonResponse(
        mockCollectionJson(
            buildJsonObject {
                put("track", mockTrackJson(id = 6001, title = "Recent Song", userId = 61, username = "Recent Artist", duration = 170_000))
            },
        ),
    )
    url.contains("/me/play-history/contexts") -> buildPlayHistoryContextsResponse()
    url.contains("/me/library/stations") -> jsonResponse(
        mockCollectionJson(buildJsonObject { put("station", VoltraStationJson) }),
    )
    url.contains("/playlists/3001") -> jsonResponse(
        mockPlaylistJson(
            id = 3001,
            title = "My Favorites",
            userId = 999,
            username = "Me",
            explicitNullArtwork = true,
            trackCount = 1,
            userAvatarUrl = "https://i1.sndcdn.com/avatars-999-large.jpg",
            tracks = buildJsonArray {
                add(mockTrackJson(id = 3101, title = "First Playlist Track", userId = 310, username = "Cover Artist", artworkUrl = "https://i1.sndcdn.com/artworks-3101-large.jpg"))
            },
        ),
    )
    url.contains("/me/library/all") -> buildLibraryAllResponse()
    url.contains("/me/track_likes/ids") -> jsonResponse("""{"collection":[6101,8001],"next_href":null}""")
    url.contains("/users/999/followings/ids") -> jsonResponse("""{"collection":[63],"next_href":null}""")
    url.contains("/users/999/track_likes/6102") -> jsonResponse("""{}""")
    url.contains("/users/999/track_likes") -> jsonResponse(
        mockCollectionJson(
            buildJsonObject {
                put("track", mockTrackJson(id = 6101, title = "Liked Song", userId = 62, username = "Liked Artist", duration = 185_000))
            },
        ),
    )
    url.contains("/users/999/followings") -> jsonResponse(
        mockCollectionJson(
            mockUserJson(id = 63, username = "Followed Creator", avatarUrl = "https://i1.sndcdn.com/avatars-63-large.jpg", followersCount = 980),
        ),
    )
    else -> null
}

private fun mockTrackFeedCatalog(url: String): EchoTestHttpResponse? = when {
    url.contains("graph.soundcloud.com/graphql") -> jsonResponse(
        """
        {
          "data": {
            "topFans": {
              "firstPeriodDays": 7,
              "allTime": {
                "fans": [
                  {
                    "totalPlays": 41,
                    "fan": {
                      "urn": "soundcloud:users:1034301232",
                      "username": "xxxxxX?",
                      "avatarUrl": "https://i1.sndcdn.com/avatars-top1-large.jpg",
                      "permalinkUrl": "https://soundcloud.com/nisemonodaiitchi"
                    }
                  }
                ]
              },
              "firstPeriod": {
                "fans": [
                  {
                    "totalPlays": 22,
                    "fan": {
                      "urn": "soundcloud:users:1458336047",
                      "username": "Josiah/redsin",
                      "avatarUrl": "https://i1.sndcdn.com/avatars-first1-large.jpg",
                      "permalinkUrl": "https://soundcloud.com/josiah"
                    }
                  }
                ]
              }
            }
          }
        }
        """.trimIndent(),
    )
    url.contains("/tracks/2406663504/related") -> jsonResponse(
        mockCollectionJson(mockTrackJson(id = 5501, title = "Music's Dead", userId = 71, username = "Munchkin Kat", duration = 188_000)),
    )
    url.contains("/tracks/2406663504/playlists_without_albums") -> jsonResponse(
        mockCollectionJson(
            mockPlaylistJson(id = 5601, title = "2026 Showcase", userId = 72, username = "Noveci", artworkUrl = "https://i1.sndcdn.com/artworks-5601-large.jpg", trackCount = 14),
        ),
    )
    url.contains("/recent-tracks/Stariah") -> jsonResponse(
        mockCollectionJson(mockTrackJson(id = 5701, title = "Stariah - Only U", userId = 73, username = "Stariah", duration = 199_000)),
    )
    else -> null
}
