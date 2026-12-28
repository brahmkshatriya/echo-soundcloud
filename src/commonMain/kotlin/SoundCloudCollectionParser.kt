package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.ImageSource
import dev.brahmkshatriya.echo.models.MediaItem
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.Radio
import dev.brahmkshatriya.echo.models.StandardFeedItem
import dev.brahmkshatriya.echo.models.Track
import kotlinx.serialization.json.JsonObject

internal sealed interface PlaylistTrackEntry {
    data class Loaded(val track: Track) : PlaylistTrackEntry
    data class Stub(val id: String) : PlaylistTrackEntry
}

internal data class PagedItems<T>(
    val items: List<T> = emptyList(),
    val nextCursor: String? = null,
)

internal data class LibraryCollections(
    val playlists: List<ParsedPlaylistCandidate> = emptyList(),
    val albums: List<ParsedPlaylistCandidate> = emptyList(),
)

internal fun Track.isVisibleWithSnipFilter(filterSnip: Boolean): Boolean =
    !filterSnip || "snip" !in extras

internal fun <T : MediaItem> coalesceMediaItems(
    items: List<T>,
    coalesceByPresentation: Boolean,
): List<T> {
    if (items.size <= 1) return items
    val seenKeys = HashSet<String>(items.size)
    val seenPresentation = if (coalesceByPresentation) HashSet<String>(items.size) else null
    return buildList(items.size) {
        for (item in items) {
            val idKey = mediaItemIdentityKey(item)
            val permalinkKey = normalizePermalinkKey(item.extras["permalink_url"])
                ?.let { "${mediaItemKindTag(item)}:url:$it" }
            val presentationKey = if (coalesceByPresentation) mediaItemPresentationKey(item) else null
            val isDuplicate = idKey in seenKeys ||
                (permalinkKey != null && permalinkKey in seenKeys) ||
                (presentationKey != null && seenPresentation != null && presentationKey in seenPresentation)
            if (isDuplicate) continue
            seenKeys += idKey
            if (permalinkKey != null) seenKeys += permalinkKey
            if (presentationKey != null && seenPresentation != null) seenPresentation += presentationKey
            add(item)
        }
    }
}

internal fun mediaItemIdentityKey(item: MediaItem): String {
    val kind = mediaItemKindTag(item)
    val canonicalId = when (item) {
        is Playlist -> item.extras["urn"]?.takeIf { it.isNotBlank() } ?: item.id
        is Radio -> item.extras["station_urn"]?.takeIf { it.isNotBlank() } ?: item.id
        else -> item.id
    }
    return "$kind:id:$canonicalId"
}

private fun mediaItemKindTag(item: MediaItem): String = when (item) {
    is Track -> "track"
    is Playlist -> "playlist"
    is Artist -> "artist"
    is Radio -> "radio"
    else -> item::class.simpleName.orEmpty().lowercase()
}

private fun mediaItemPresentationKey(item: MediaItem): String? {
    val kind = mediaItemKindTag(item)
    val title = item.title.trim().lowercase().takeIf { it.isNotEmpty() } ?: return null
    val subtitle = item.subtitle?.trim()?.lowercase().orEmpty()
    val cover = (item.cover as? ImageSource.Url)?.url?.substringBefore('?')?.lowercase().orEmpty()
    return "$kind:pres:$title|$subtitle|$cover"
}

private fun normalizePermalinkKey(raw: String?): String? =
    raw?.trim()
        ?.substringBefore('?')
        ?.substringBefore('#')
        ?.trimEnd('/')
        ?.lowercase()
        ?.takeIf { it.isNotEmpty() }

internal class SoundCloudCollectionParser(
    private val mapper: SoundCloudMapper,
    private val hideSnip: () -> Boolean,
) {
    fun parseTracksFromCollection(root: JsonObject, filterSnip: Boolean = hideSnip()): List<Track> {
        val collection = root.arrayOrNull("collection") ?: return emptyList()
        return collection.mapNotNull { elem ->
            val obj = elem.asJsonObjectOrNull() ?: return@mapNotNull null
            val trackObj = obj.objectOrNull("track")
                ?: obj.takeIf { it.stringOrNull("kind") == "track" }
            trackObj?.let(mapper::toTrack)
        }.filter { it.isVisibleWithSnipFilter(filterSnip) }
    }

    fun parsePlaylistsFromCollection(root: JsonObject): List<Playlist> =
        parsePlaylistCandidatesFromCollection(root).map { it.playlist }

    fun parsePlaylistCandidatesFromCollection(root: JsonObject): List<ParsedPlaylistCandidate> {
        val collection = root.arrayOrNull("collection") ?: return emptyList()
        return collection.mapNotNull { elem ->
            elem.asJsonObjectOrNull()?.let(mapper::toPlaylistCandidate)
        }
    }

    fun parseArtistsFromCollection(root: JsonObject): List<Artist> {
        val collection = root.arrayOrNull("collection") ?: return emptyList()
        return collection.mapNotNull { elem ->
            elem.asJsonObjectOrNull()?.let { mapper.toArtist(it) }
        }
    }

    fun parseStreamItems(root: JsonObject): List<StandardFeedItem> {
        val collection = root.arrayOrNull("collection") ?: return emptyList()
        val shouldHideSnip = hideSnip()
        val seenIds = hashSetOf<String>()
        val result = mutableListOf<StandardFeedItem>()
        for (elem in collection) {
            val obj = elem.asJsonObjectOrNull() ?: continue
            val media = parseStreamMediaItem(obj, shouldHideSnip) ?: continue
            if (seenIds.add(media.id)) {
                result += StandardFeedItem.Media(media)
            }
        }
        return result
    }

    fun parseSelectionMediaItem(obj: JsonObject, shouldHideSnip: Boolean = hideSnip()): MediaItem? =
        when (obj.stringOrNull("kind")) {
            "playlist" -> mapper.toPlaylist(obj)
            KIND_SYSTEM_PLAYLIST -> mapSystemPlaylistOrStation(obj)
            "user" -> mapper.toArtist(obj)
            "track" -> mapper.toTrack(obj)?.takeIf { it.isVisibleWithSnipFilter(shouldHideSnip) }
            else -> null
        }

    fun mapSystemPlaylistOrStation(obj: JsonObject): MediaItem? {
        val urn = obj.stringOrNull("urn")
        return if (isStationUrn(urn)) mapper.toStationRadio(obj) else mapper.toPlaylist(obj)
    }

    fun parseLibraryCollections(root: JsonObject): LibraryCollections {
        val collection = root.arrayOrNull("collection") ?: return LibraryCollections()
        val playlists = mutableListOf<ParsedPlaylistCandidate>()
        val albums = mutableListOf<ParsedPlaylistCandidate>()
        val seenIds = hashSetOf<String>()
        for (elem in collection) {
            val obj = elem.asJsonObjectOrNull() ?: continue
            val rawObj = extractLibraryCollectionObject(obj) ?: continue
            if (isStationUrn(rawObj.stringOrNull("urn"))) continue
            val candidate = mapper.toPlaylistCandidate(rawObj) ?: continue
            if (!seenIds.add(candidate.playlist.id)) continue
            if (rawObj.boolOrNull("is_album") == true) {
                albums += candidate
            } else {
                playlists += candidate
            }
        }
        return LibraryCollections(playlists = playlists, albums = albums)
    }

    fun parseLibraryStations(root: JsonObject): List<MediaItem> {
        val collection = root.arrayOrNull("collection") ?: return emptyList()
        return collection.mapNotNull { elem ->
            val obj = elem.asJsonObjectOrNull() ?: return@mapNotNull null
            val target = obj.objectOrNull("station")
                ?: obj.objectOrNull("system_playlist")
                ?: obj.objectOrNull("playlist")
                ?: obj
            mapper.toStationRadio(target) ?: mapper.toPlaylist(target)
        }
    }

    fun parsePlayHistoryContexts(root: JsonObject): List<MediaItem> {
        val collection = root.arrayOrNull("collection") ?: return emptyList()
        val shouldHideSnip = hideSnip()
        return collection.mapNotNull { elem ->
            parsePlayHistoryContextEntry(elem.asJsonObjectOrNull() ?: return@mapNotNull null, shouldHideSnip)
        }
    }

    fun extractPlaylistTrackEntries(root: JsonObject): List<PlaylistTrackEntry>? {
        val trackObjs = root.arrayOrNull("tracks") ?: return null
        return trackObjs.mapNotNull { element ->
            val obj = element.asJsonObjectOrNull() ?: return@mapNotNull null
            val id = obj.longOrNull("id")?.toString() ?: return@mapNotNull null
            if ("title" in obj && obj.stringOrNull("title") != null) {
                mapper.toTrack(obj)?.let { PlaylistTrackEntry.Loaded(it) } ?: PlaylistTrackEntry.Stub(id)
            } else {
                PlaylistTrackEntry.Stub(id)
            }
        }
    }

    fun parseShortcutTracks(raw: String, filterSnip: Boolean): List<Track> =
        parseShortcutElements(raw).mapNotNull { obj ->
            val trackObj = obj.objectOrNull("track") ?: obj
            mapper.toTrack(trackObj) ?: mapper.toShortcutTrack(trackObj)
        }.filter { it.isVisibleWithSnipFilter(filterSnip) }

    fun parseShortcutArtists(raw: String): List<Artist> =
        parseShortcutElements(raw).mapNotNull { obj ->
            val userObj = obj.objectOrNull("user") ?: obj
            mapper.toArtist(userObj) ?: mapper.toShortcutArtist(userObj)
        }

    fun parseShortcutPlaylists(raw: String): List<Playlist> {
        val root = parseJsonObjectOrNull(raw) ?: return emptyList()
        val collections = parseLibraryCollections(root)
        return (collections.playlists + collections.albums).map { it.playlist }
    }

    private fun parseShortcutElements(raw: String): List<JsonObject> {
        val array = parseJsonObjectOrNull(raw)?.arrayOrNull("collection")
            ?: parseJsonArrayOrNull(raw)
            ?: return emptyList()
        return array.mapNotNull { it.asJsonObjectOrNull() }
    }

    private fun parseStreamMediaItem(obj: JsonObject, shouldHideSnip: Boolean): MediaItem? {
        val type = obj.stringOrNull("type")
        val trackObj = obj.objectOrNull("track")
        if (trackObj != null || type == "track" || type == "track-repost") {
            return mapper.toTrack(trackObj ?: obj)?.takeIf { it.isVisibleWithSnipFilter(shouldHideSnip) }
        }
        val playlistObj = obj.objectOrNull("playlist")
        if (playlistObj != null || type == "playlist" || type == "playlist-repost") {
            return mapper.toPlaylist(playlistObj ?: obj)
        }
        return null
    }

    private fun extractLibraryCollectionObject(obj: JsonObject): JsonObject? {
        val entryType = obj.stringOrNull("type")
        return when (entryType) {
            "system-playlist-like" -> obj.objectOrNull("system_playlist")
            else -> obj.objectOrNull("playlist")
                ?: obj.objectOrNull("system_playlist")
                ?: obj.takeIf { it.stringOrNull("kind") in PLAYLIST_OR_SYSTEM_KINDS }
        }
    }

    private fun parsePlayHistoryContextEntry(obj: JsonObject, shouldHideSnip: Boolean): MediaItem? {
        obj.objectOrNull("system_playlist")?.let { sys ->
            return mapSystemPlaylistOrStation(sys)
        }
        obj.objectOrNull("station")?.let { station ->
            return mapper.toStationRadio(station) ?: mapper.toPlaylist(station)
        }
        obj.objectOrNull("playlist")?.let { playlistObj ->
            return mapper.toPlaylist(playlistObj)
        }
        obj.objectOrNull("track")?.let { trackObj ->
            return mapper.toTrack(trackObj)?.takeIf { it.isVisibleWithSnipFilter(shouldHideSnip) }
        }
        obj.objectOrNull("context")?.let { ctx ->
            parseSelectionMediaItem(ctx, shouldHideSnip)?.let { return it }
        }
        obj.objectOrNull("user")?.let { userObj ->
            return mapper.toArtist(userObj)
        }
        return parseSelectionMediaItem(obj, shouldHideSnip)
    }

    private companion object {
        val PLAYLIST_OR_SYSTEM_KINDS = setOf("playlist", KIND_SYSTEM_PLAYLIST)
    }
}
