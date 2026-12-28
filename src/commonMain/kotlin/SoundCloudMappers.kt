package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.ImageSource
import dev.brahmkshatriya.echo.models.ItemAction
import dev.brahmkshatriya.echo.models.PartialDate
import dev.brahmkshatriya.echo.models.Playability
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.Radio
import dev.brahmkshatriya.echo.models.Streamable
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.artist
import dev.brahmkshatriya.echo.models.playlist
import dev.brahmkshatriya.echo.models.radio
import dev.brahmkshatriya.echo.models.toImageSource
import dev.brahmkshatriya.echo.models.track
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

internal const val KIND_SYSTEM_PLAYLIST: String = "system-playlist"
internal const val SYSTEM_PLAYLIST_URN_PREFIX: String = "soundcloud:system-playlists:"
internal const val ARTIST_STATION_URN_PREFIX: String = "soundcloud:system-playlists:artist-stations:"
internal const val TRACK_STATION_URN_PREFIX: String = "soundcloud:system-playlists:track-stations:"

private const val ARTWORK_SIZE_THUMB: String = "t500x500"
private const val ARTWORK_SIZE_HD: String = "t1080x1080"
private val IMAGE_SIZE_REGEX =
    Regex("""-(?:large|small|mini|badge|t\d+x\d+|crop)(?=\.[a-z0-9]+(?:[?#]|$))""", RegexOption.IGNORE_CASE)
private val SNDCDN_IMAGE_HOST_REGEX =
    Regex("""^https?://i\d+\.sndcdn\.com/""", RegexOption.IGNORE_CASE)
private val ISO_DATE_REGEX = Regex("""^(\d{4})[-/](\d{2})[-/](\d{2})""")
private val PRESET_BITRATE_REGEX = Regex("""_(\d+)k\b""", RegexOption.IGNORE_CASE)

private val LIKEABLE_AUTH_ACTIONS = arrayOf(ItemAction.Like, ItemAction.Radio, ItemAction.Share)
private val FOLLOWABLE_AUTH_ACTIONS = arrayOf(ItemAction.Follow, ItemAction.Radio, ItemAction.Share)
private val PUBLIC_MEDIA_ACTIONS = arrayOf(ItemAction.Radio, ItemAction.Share)

internal data class ParsedPlaylistCandidate(
    val playlist: Playlist,
    val needsCoverHydration: Boolean,
    val firstStubTrackId: String?,
)

internal fun isPlayableProtocol(protocol: String?): Boolean {
    val normalized = protocol?.trim()?.lowercase() ?: return false
    if ("encrypted" in normalized) return false
    return normalized == "progressive" || normalized == "hls"
}

internal fun isSystemPlaylist(playlist: Playlist): Boolean =
    playlist.extras["kind"] == KIND_SYSTEM_PLAYLIST ||
        playlist.id.startsWith(SYSTEM_PLAYLIST_URN_PREFIX)

internal fun isStationUrn(urn: String?): Boolean =
    urn != null && (
        urn.startsWith(ARTIST_STATION_URN_PREFIX) ||
            urn.startsWith(TRACK_STATION_URN_PREFIX)
        )

internal fun encodeSystemPlaylistUrn(urn: String): String =
    urn.split(':').joinToString(":") { SoundCloudSession.encodeUrlComponent(it) }

internal fun String.upgradeArtworkUrl(size: String = ARTWORK_SIZE_THUMB): String =
    replace(IMAGE_SIZE_REGEX, "-$size")

internal fun String.upgradeHdArtworkUrl(): String {
    val targetSize = if (SNDCDN_IMAGE_HOST_REGEX.containsMatchIn(this)) {
        ARTWORK_SIZE_HD
    } else {
        ARTWORK_SIZE_THUMB
    }
    return upgradeArtworkUrl(targetSize)
}

internal fun ImageSource.upgradeHdCover(): ImageSource = when (this) {
    is ImageSource.Url -> copy(url = url.upgradeHdArtworkUrl())
    else -> this
}

internal fun Track.withHdCover(): Track = copy(cover = cover?.upgradeHdCover())

internal fun Playlist.withHdCover(): Playlist = copy(cover = cover?.upgradeHdCover())

internal fun Artist.withHdCover(): Artist = copy(cover = cover?.upgradeHdCover())

internal fun Radio.withHdCover(): Radio = copy(cover = cover?.upgradeHdCover())

internal fun parsePartialDate(raw: String?): PartialDate? {
    if (raw.isNullOrBlank()) return null
    val match = ISO_DATE_REGEX.find(raw.trim()) ?: return null
    val year = match.groupValues[1].toIntOrNull() ?: return null
    val month = match.groupValues[2].toIntOrNull()?.takeIf { it in 1..12 }
    val day = if (month != null) match.groupValues[3].toIntOrNull()?.takeIf { it in 1..31 } else null
    return PartialDate(year = year, month = month, day = day)
}

internal fun JsonObject.toTrackTelemetryMetadata(trackId: String): TrackTelemetryMetadata {
    val firstTranscoding = objectOrNull("media")
        ?.arrayOrNull("transcodings")
        ?.mapNotNull { it.asJsonObjectOrNull() }
        ?.firstOrNull { isPlayableProtocol(it.objectOrNull("format")?.stringOrNull("protocol")) }
    val ownerId = objectOrNull("user")?.longOrNull("id")?.toString()
        ?: longOrNull("user_id")?.toString()
    return TrackTelemetryMetadata(
        trackId = trackId,
        ownerId = ownerId,
        durationMs = longOrNull("duration")?.takeIf { it > 0L },
        trackAuthorization = nonBlankStringOrNull("track_authorization"),
        policy = nonBlankStringOrNull("policy"),
        monetizationModel = nonBlankStringOrNull("monetization_model"),
        permalinkUrl = nonBlankStringOrNull("permalink_url"),
        protocol = firstTranscoding?.objectOrNull("format")?.stringOrNull("protocol"),
        preset = firstTranscoding?.stringOrNull("preset"),
        quality = firstTranscoding?.stringOrNull("quality"),
    )
}

internal class SoundCloudMapper(
    private val isAuthenticated: () -> Boolean,
    private val currentAccountId: () -> String? = { null },
) {
    fun likeableActions(): Array<ItemAction> =
        if (isAuthenticated()) LIKEABLE_AUTH_ACTIONS else PUBLIC_MEDIA_ACTIONS

    fun followableActions(artistId: String? = null): Array<ItemAction> {
        if (!isAuthenticated()) return PUBLIC_MEDIA_ACTIONS
        val selfId = currentAccountId()
        if (artistId != null && selfId != null && artistId == selfId) {
            return PUBLIC_MEDIA_ACTIONS
        }
        return FOLLOWABLE_AUTH_ACTIONS
    }

    fun toTrack(obj: JsonObject): Track? {
        val id = obj.longOrNull("id")?.toString() ?: return null
        val title = obj.nonBlankStringOrNull("title") ?: return null
        val duration = obj.longOrNull("duration") ?: 0L
        val user = obj.objectOrNull("user") ?: return null
        val userId = user.longOrNull("id")?.toString() ?: return null
        val username = user.nonBlankStringOrNull("username") ?: "Unknown Artist"
        val userAvatar = user.nonBlankStringOrNull("avatar_url")?.upgradeArtworkUrl()
        val artwork = (obj.nonBlankStringOrNull("artwork_url") ?: userAvatar)?.upgradeArtworkUrl()
        val permalinkUrl = obj.nonBlankStringOrNull("permalink_url")
        val policy = obj.stringOrNull("policy")
        val monetizationModel = obj.stringOrNull("monetization_model")
        val trackAuthorization = obj.nonBlankStringOrNull("track_authorization")
        val secretToken = obj.nonBlankStringOrNull("secret_token")
        val isSnip = policy == "SNIP"
        val streamableFlag = obj.boolOrNull("streamable")
        val playbackCount = obj.longOrNull("playback_count")?.takeIf { it > 0 }
        val genre = obj.nonBlankStringOrNull("genre")
        val tagList = obj.stringOrNull("tag_list")?.trim()
        val publisherMetadata = obj.objectOrNull("publisher_metadata")
        val trackIsrc = publisherMetadata?.nonBlankStringOrNull("isrc")
        val explicitFlag = publisherMetadata?.boolOrNull("explicit") == true
        val desc = formatSoundCloudDescription(obj.stringOrNull("description"))
        val date = parsePartialDate(
            obj.stringOrNull("release_date")
                ?: obj.stringOrNull("display_date")
                ?: obj.stringOrNull("created_at"),
        )
        val parsedStreamables = obj.objectOrNull("media")?.arrayOrNull("transcodings")
            ?.mapNotNull { it.asJsonObjectOrNull()?.let(::toStreamable) }
            ?.sortedWith(
                compareByDescending<Streamable> { it.quality }
                    .thenByDescending { it.extras["protocol"] == "progressive" }
                    .thenBy { it.extras["preset"]?.startsWith("abr", ignoreCase = true) == true },
            )
            ?.distinctBy { "${it.extras["protocol"]}|${it.label}" }
            .orEmpty()
        val trackPlayability = when {
            policy == "BLOCK" -> Playability.RegionLocked
            streamableFlag == false && parsedStreamables.isEmpty() -> Playability.Unavailable("Not streamable")
            else -> Playability.Playable
        }

        return track(id = id, title = title) {
            durationMs = duration.takeIf { it > 0 }
            plays = playbackCount
            releaseDate = date
            description = desc
            if (genre != null) genres = listOf(genre)
            isrc = trackIsrc
            isExplicit = explicitFlag
            playability = trackPlayability
            if (artwork != null) coverUrl(artwork)
            artist(id = userId, name = username) {
                if (userAvatar != null) coverUrl(userAvatar)
            }
            streamables(parsedStreamables)
            actions(*likeableActions())
            if (isSnip) extra("snip", "true")
            if (policy != null) extra("policy", policy)
            if (monetizationModel != null) extra("monetization_model", monetizationModel)
            if (trackAuthorization != null) extra("track_authorization", trackAuthorization)
            if (secretToken != null) extra("secret_token", secretToken)
            if (permalinkUrl != null) extra("permalink_url", permalinkUrl)
            if (tagList != null) extra("tag_list", tagList)
        }
    }

    fun toShortcutTrack(obj: JsonObject): Track? {
        val id = obj.extractShortcutId() ?: return null
        val title = obj.nonBlankStringOrNull("title") ?: return null
        val userObj = obj.objectOrNull("user")
        val userId = userObj?.extractShortcutId()
        val username = userObj?.nonBlankStringOrNull("username")
        val userAvatar = userObj?.nonBlankStringOrNull("avatar_url")?.upgradeArtworkUrl()
        val artwork = (obj.nonBlankStringOrNull("artwork_url") ?: userAvatar)?.upgradeArtworkUrl()
        val permalinkUrl = obj.nonBlankStringOrNull("permalink_url")
        val duration = obj.longOrNull("duration")?.takeIf { it > 0 }
        val policy = obj.stringOrNull("policy")
        val isSnip = policy == "SNIP"
        val trackPlayability = if (policy == "BLOCK") Playability.RegionLocked else Playability.Playable

        return track(id = id, title = title) {
            durationMs = duration
            playability = trackPlayability
            if (artwork != null) coverUrl(artwork)
            if (userId != null && username != null) {
                artist(id = userId, name = username) {
                    if (userAvatar != null) coverUrl(userAvatar)
                }
            }
            actions(*likeableActions())
            if (isSnip) extra("snip", "true")
            if (permalinkUrl != null) extra("permalink_url", permalinkUrl)
        }
    }

    fun toStreamable(obj: JsonObject): Streamable? {
        val url = obj.nonBlankStringOrNull("url") ?: return null
        val format = obj.objectOrNull("format")
        val rawProtocol = format?.nonBlankStringOrNull("protocol") ?: return null
        if (!isPlayableProtocol(rawProtocol)) return null
        val protocol = rawProtocol.trim().lowercase()
        val mime = format.nonBlankStringOrNull("mime_type")
        val preset = obj.nonBlankStringOrNull("preset")
        val qualityStr = obj.nonBlankStringOrNull("quality")

        val codec = when {
            mime?.contains("opus", ignoreCase = true) == true || preset?.contains("opus", ignoreCase = true) == true -> "Opus"
            mime?.contains("mp4", ignoreCase = true) == true ||
                mime?.contains("aac", ignoreCase = true) == true ||
                preset?.contains("aac", ignoreCase = true) == true -> "AAC"
            mime?.contains("mpeg", ignoreCase = true) == true || preset?.contains("mp3", ignoreCase = true) == true -> "MP3"
            else -> "Audio"
        }
        val presetBitrate = preset?.let { PRESET_BITRATE_REGEX.find(it)?.groupValues?.get(1)?.toIntOrNull() }
        val isHq = qualityStr.equals("hq", ignoreCase = true)
        val bitrateKbps = when {
            presetBitrate != null -> presetBitrate
            isHq -> 256
            codec == "Opus" -> 64
            codec == "AAC" -> 160
            else -> 128
        }
        val streamType = if (protocol == "progressive") "Progressive" else "HLS"
        val label = "$codec $bitrateKbps kbps ($streamType)"
        val qualityInt = when {
            isHq -> maxOf(bitrateKbps, 256)
            codec == "MP3" && protocol == "hls" && presetBitrate == null -> 120
            else -> bitrateKbps
        }
        return Streamable(
            id = url,
            kind = Streamable.Kind.Audio,
            quality = qualityInt,
            label = label,
            mimeType = mime,
            bitrate = bitrateKbps,
            extras = buildMap {
                this["protocol"] = protocol
                preset?.let { this["preset"] = it }
                qualityStr?.let { this["quality"] = it }
            },
        )
    }

    fun toPlaylist(obj: JsonObject): Playlist? = toPlaylistCandidate(obj)?.playlist

    fun toPlaylistCandidate(obj: JsonObject): ParsedPlaylistCandidate? {
        val isSystem = obj.stringOrNull("kind") == KIND_SYSTEM_PLAYLIST
        val urn = obj.nonBlankStringOrNull("urn")
        val id = resolvePlaylistId(obj, isSystem, urn) ?: return null
        val title = obj.nonBlankStringOrNull("title") ?: obj.nonBlankStringOrNull("short_title") ?: return null
        val user = obj.objectOrNull("user")
        val userId = user?.longOrNull("id")?.toString()
        val username = user?.nonBlankStringOrNull("username")
        val userAvatar = user?.nonBlankStringOrNull("avatar_url")?.upgradeArtworkUrl()
        val tracksArray = obj.arrayOrNull("tracks")
        val firstTrackArt = findFirstTrackArtwork(tracksArray)
        val firstStubTrackId = findFirstStubTrackId(tracksArray)
        val explicitArtwork = obj.nonBlankStringOrNull("artwork_url")
            ?: obj.nonBlankStringOrNull("calculated_artwork_url")
            ?: firstTrackArt
        val artwork = (explicitArtwork ?: userAvatar)?.upgradeArtworkUrl()
        val permalinkUrl = obj.nonBlankStringOrNull("permalink_url")
        val secretToken = obj.nonBlankStringOrNull("secret_token")
        val tracksCount = obj.longOrNull("track_count") ?: tracksArray?.size?.toLong()?.takeIf { it > 0 }
        val duration = obj.longOrNull("duration")?.takeIf { it > 0 }
        val shortDesc = obj.nonBlankStringOrNull("short_description")
        val desc = formatSoundCloudDescription(obj.nonBlankStringOrNull("description") ?: shortDesc)
        val isAlbum = obj.boolOrNull("is_album") == true
        val privateFlag = obj.stringOrNull("sharing") == "private" || obj.boolOrNull("public") == false
        val date = parsePartialDate(
            obj.stringOrNull("release_date")
                ?: obj.stringOrNull("display_date")
                ?: obj.stringOrNull("created_at"),
        )

        val parsed = playlist(id = id, title = title) {
            if (artwork != null) coverUrl(artwork)
            if (userId != null && username != null) {
                author(id = userId, name = username) {
                    if (userAvatar != null) coverUrl(userAvatar)
                }
            }
            subtitle = when {
                isSystem -> shortDesc
                isAlbum -> "Album"
                else -> null
            }
            trackCount = tracksCount
            durationMs = duration
            creationDate = date
            isPrivate = privateFlag
            description = desc
            actions(*likeableActions())
            if (permalinkUrl != null) extra("permalink_url", permalinkUrl)
            if (secretToken != null) extra("secret_token", secretToken)
            if (isSystem) {
                extra("kind", KIND_SYSTEM_PLAYLIST)
                extra("urn", urn ?: id)
            }
        }
        val hasTracksToCheck = tracksCount == null || tracksCount > 0L
        return ParsedPlaylistCandidate(
            playlist = parsed,
            needsCoverHydration = !isSystem && explicitArtwork == null && hasTracksToCheck,
            firstStubTrackId = firstStubTrackId,
        )
    }

    fun toStationRadio(obj: JsonObject): Radio? {
        val urn = obj.nonBlankStringOrNull("urn") ?: obj.nonBlankStringOrNull("id") ?: return null
        val baseTitle = obj.nonBlankStringOrNull("title") ?: obj.nonBlankStringOrNull("short_title") ?: return null
        val title = if (baseTitle.endsWith("Station", ignoreCase = true)) baseTitle else "$baseTitle Station"
        val artwork = (
            obj.nonBlankStringOrNull("artwork_url")
                ?: obj.nonBlankStringOrNull("calculated_artwork_url")
            )?.upgradeArtworkUrl()
        val rawDesc = obj.nonBlankStringOrNull("description") ?: obj.nonBlankStringOrNull("short_description")
        val desc = formatSoundCloudDescription(rawDesc)
        val permalinkUrl = obj.nonBlankStringOrNull("permalink_url")
        val tracksCount = obj.arrayOrNull("tracks")?.size?.toLong()?.takeIf { it > 0 }
        val seedKind = if (urn.startsWith(ARTIST_STATION_URN_PREFIX)) "artist" else "track"
        val seedId = urn.substringAfterLast(':').takeIf { it.isNotBlank() } ?: urn

        return radio(id = urn, title = title) {
            if (artwork != null) coverUrl(artwork)
            subtitle = rawDesc
            description = desc
            trackCount = tracksCount
            actions(ItemAction.Share)
            extra("seed_id", seedId)
            extra("seed_kind", seedKind)
            extra("station_urn", urn)
            if (permalinkUrl != null) extra("permalink_url", permalinkUrl)
        }
    }

    fun toArtist(
        obj: JsonObject,
        fallbackName: String? = null,
        fallbackCover: ImageSource? = null,
    ): Artist? {
        val id = obj.longOrNull("id")?.toString() ?: return null
        val name = obj.nonBlankStringOrNull("username") ?: fallbackName?.takeIf { it.isNotBlank() } ?: return null
        val avatar = obj.nonBlankStringOrNull("avatar_url")?.upgradeArtworkUrl()
        val followersCount = obj.longOrNull("followers_count")
        val bioText = formatSoundCloudDescription(obj.stringOrNull("description"))
        val permalinkUrl = obj.nonBlankStringOrNull("permalink_url")
        val bannerImages = obj.objectOrNull("visuals")?.arrayOrNull("visuals")
            ?.mapNotNull { elem ->
                elem.asJsonObjectOrNull()?.nonBlankStringOrNull("visual_url")?.toImageSource()
            }
            .orEmpty()

        return artist(id = id, name = name) {
            if (avatar != null) {
                coverUrl(avatar)
            } else {
                cover = fallbackCover
            }
            if (bannerImages.isNotEmpty()) {
                banners = bannerImages
            }
            bio = bioText
            subtitle = followersCount?.takeIf { it > 0 }?.let(::formatCompactFollowers)
            actions(*followableActions(id))
            if (permalinkUrl != null) extra("permalink_url", permalinkUrl)
        }
    }

    fun toShortcutArtist(obj: JsonObject): Artist? {
        val id = obj.extractShortcutId() ?: return null
        val name = obj.nonBlankStringOrNull("username")
            ?: obj.nonBlankStringOrNull("full_name")
            ?: obj.nonBlankStringOrNull("title")
            ?: return null
        val avatar = obj.nonBlankStringOrNull("avatar_url")?.upgradeArtworkUrl()
        val permalinkUrl = obj.nonBlankStringOrNull("permalink_url")

        return artist(id = id, name = name) {
            if (avatar != null) coverUrl(avatar)
            actions(*followableActions(id))
            if (permalinkUrl != null) extra("permalink_url", permalinkUrl)
        }
    }

    private fun formatCompactFollowers(count: Long): String {
        if (count == 1L) return "1 follower"
        val compact = when {
            count >= 1_000_000_000L -> formatOneDecimal(count, 1_000_000_000L) + "B"
            count >= 1_000_000L -> formatOneDecimal(count, 1_000_000L) + "M"
            count >= 1_000L -> formatOneDecimal(count, 1_000L) + "K"
            else -> count.toString()
        }
        return "$compact followers"
    }

    private fun formatOneDecimal(value: Long, unit: Long): String {
        val tenths = (value * 10L) / unit
        val whole = tenths / 10L
        val frac = tenths % 10L
        return if (frac == 0L || whole >= 100L) "$whole" else "$whole.$frac"
    }

    private fun resolvePlaylistId(obj: JsonObject, isSystem: Boolean, urn: String?): String? =
        if (isSystem) {
            urn ?: obj.nonBlankStringOrNull("id")
        } else {
            obj.longOrNull("id")?.toString() ?: obj.nonBlankStringOrNull("id")
        }

    private fun findFirstTrackArtwork(tracksArray: JsonArray?): String? =
        tracksArray?.firstNotNullOfOrNull { elem ->
            val trackObj = elem.asJsonObjectOrNull() ?: return@firstNotNullOfOrNull null
            trackObj.nonBlankStringOrNull("artwork_url")
                ?: trackObj.objectOrNull("user")?.nonBlankStringOrNull("avatar_url")
        }

    private fun findFirstStubTrackId(tracksArray: JsonArray?): String? =
        tracksArray?.firstNotNullOfOrNull { elem ->
            val trackObj = elem.asJsonObjectOrNull() ?: return@firstNotNullOfOrNull null
            if (trackObj.nonBlankStringOrNull("artwork_url") != null) {
                null
            } else {
                trackObj.longOrNull("id")?.toString()
            }
        }

    private fun JsonObject.extractShortcutId(): String? =
        longOrNull("id")?.toString()
            ?: nonBlankStringOrNull("id")
            ?: nonBlankStringOrNull("urn")?.substringAfterLast(':')?.takeIf { it.isNotBlank() }
}
