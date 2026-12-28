package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.models.DeepLinkTarget
import dev.brahmkshatriya.echo.models.Track
import io.ktor.http.decodeURLQueryComponent
import kotlinx.serialization.json.JsonObject
import kotlin.math.roundToLong

internal class SoundCloudLinkResolver(
    private val httpClient: SoundCloudHttpClient,
    private val mapper: SoundCloudMapper,
    private val parser: SoundCloudCollectionParser,
    private val playlistRadioService: SoundCloudPlaylistRadioService,
) {
    private sealed interface CustomSchemeResult {
        data class Handled(val target: DeepLinkTarget?) : CustomSchemeResult
        data object FallbackToWeb : CustomSchemeResult
    }

    suspend fun resolveLink(url: String): DeepLinkTarget? {
        val raw = url.trim()
        if (raw.isBlank()) return null

        val rawStartMs = extractStartMs(raw)
        val candidate = if (raw.startsWith("soundcloud://", ignoreCase = true)) {
            when (val custom = resolveCustomScheme(raw, rawStartMs)) {
                is CustomSchemeResult.Handled -> return custom.target
                CustomSchemeResult.FallbackToWeb -> {
                    val remainder = raw.substring("soundcloud://".length).trimStart('/')
                    if (remainder.isBlank()) return null
                    "${SoundCloudApi.WEB_HOME_URL}/$remainder"
                }
            }
        } else {
            raw
        }

        if (!candidate.startsWith("http://", ignoreCase = true) &&
            !candidate.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }

        val initialHost = SoundCloudSession.extractUrlHost(candidate) ?: return null
        if (initialHost !in SOUNDCLOUD_LINK_HOSTS) return null

        val resolvedShortUrl = if (initialHost == "on.soundcloud.com") {
            httpClient.followShortLink(candidate.substringBefore('#'), SOUNDCLOUD_LINK_HOSTS)
        } else {
            candidate
        }
        val finalHost = SoundCloudSession.extractUrlHost(resolvedShortUrl) ?: return null
        if (finalHost !in SOUNDCLOUD_LINK_HOSTS) return null

        val startMs = extractStartMs(resolvedShortUrl) ?: extractStartMs(candidate)
        val normalizedUrl = normalizeSoundCloudWebUrl(resolvedShortUrl)
        extractSearchQuery(normalizedUrl)?.let { return DeepLinkTarget.Search(it) }
        extractTagQuery(normalizedUrl)?.let { return DeepLinkTarget.Search(it) }

        val resolveUrl = normalizedUrl.substringBefore('#')
        val root = httpClient.getJsonObject(
            "${SoundCloudApi.API_V2}/resolve?url=${SoundCloudSession.encodeUrlComponent(resolveUrl)}&client_id={client_id}",
            includeAuth = httpClient.oauthToken != null,
        ) ?: return null
        return mapResolvedObject(root, resolveUrl, startMs)
    }

    private fun mapResolvedObject(
        root: JsonObject,
        resolvedUrl: String? = null,
        startMs: Long? = null,
    ): DeepLinkTarget? =
        when (root.stringOrNull("kind")) {
            "track" -> mapper.toTrack(root)?.let { DeepLinkTarget.Media(applyStartMs(it.withHdCover(), startMs)) }
            "playlist" -> mapResolvedPlaylist(root, resolvedUrl)
            KIND_SYSTEM_PLAYLIST -> mapResolvedSystemPlaylist(root)
            "user" -> mapper.toArtist(root)?.let { DeepLinkTarget.Media(it.withHdCover()) }
            else -> null
        }

    private fun mapResolvedPlaylist(root: JsonObject, resolvedUrl: String?): DeepLinkTarget? {
        val parsed = mapper.toPlaylist(root) ?: return null
        val withSecret = if ("secret_token" !in parsed.extras && resolvedUrl != null) {
            val urlSecret = extractPlaylistSecretToken(resolvedUrl)
            if (urlSecret != null) {
                parsed.copy(extras = parsed.extras + ("secret_token" to urlSecret))
            } else {
                parsed
            }
        } else {
            parsed
        }
        parser.extractPlaylistTrackEntries(root)?.takeIf { it.isNotEmpty() }?.let { entries ->
            playlistRadioService.cachePlaylistEntries(withSecret.id, entries)
        }
        return DeepLinkTarget.Media(withSecret.withHdCover())
    }

    private fun mapResolvedSystemPlaylist(root: JsonObject): DeepLinkTarget? {
        val urn = root.stringOrNull("urn")
        if (isStationUrn(urn)) {
            parser.extractPlaylistTrackEntries(root)?.let { entries ->
                if (urn != null && entries.isNotEmpty()) {
                    playlistRadioService.cachePlaylistEntries(urn, entries)
                }
            }
            return mapper.toStationRadio(root)?.let { DeepLinkTarget.Media(it.withHdCover()) }
        }
        return mapper.toPlaylist(root)?.let { DeepLinkTarget.Media(it.withHdCover()) }
    }

    private suspend fun resolveCustomScheme(raw: String, startMs: Long?): CustomSchemeResult {
        val afterScheme = raw.substring("soundcloud://".length).trimStart('/')
        val pathPart = afterScheme.substringBefore('?').substringBefore('#')
        if (pathPart.equals("search", ignoreCase = true) ||
            pathPart.startsWith("search/", ignoreCase = true)
        ) {
            val query = extractSearchQueryParam(raw)
            return CustomSchemeResult.Handled(query?.let(DeepLinkTarget::Search))
        }
        val colonMatch = SOUNDCLOUD_CUSTOM_COLON_REGEX.find(pathPart)
        if (colonMatch != null) {
            val target = resolveEntityByKindAndId(colonMatch.groupValues[1], colonMatch.groupValues[2], startMs)
            return CustomSchemeResult.Handled(target)
        }
        val slashMatch = SOUNDCLOUD_CUSTOM_SLASH_REGEX.find(pathPart)
        if (slashMatch != null) {
            val target = resolveEntityByKindAndId(slashMatch.groupValues[1], slashMatch.groupValues[2], startMs)
            return CustomSchemeResult.Handled(target)
        }
        return CustomSchemeResult.FallbackToWeb
    }

    private suspend fun resolveEntityByKindAndId(
        rawKind: String,
        id: String,
        startMs: Long?,
    ): DeepLinkTarget? {
        val kind = rawKind.lowercase()
        val endpoint = when (kind) {
            "sounds", "tracks" -> "${SoundCloudApi.API_V2}/tracks/$id?client_id={client_id}"
            "playlists" -> "${SoundCloudApi.API_V2}/playlists/$id?client_id={client_id}&representation=full"
            "users" -> "${SoundCloudApi.API_V2}/users/$id?client_id={client_id}"
            else -> return null
        }
        val root = httpClient.getJsonObject(endpoint, includeAuth = httpClient.oauthToken != null) ?: return null
        return when (kind) {
            "sounds", "tracks" -> mapper.toTrack(root)?.let { DeepLinkTarget.Media(applyStartMs(it.withHdCover(), startMs)) }
            "playlists" -> mapResolvedPlaylist(root, resolvedUrl = null)
            "users" -> mapper.toArtist(root)?.let { DeepLinkTarget.Media(it.withHdCover()) }
            else -> null
        }
    }

    private fun applyStartMs(track: Track, startMs: Long?): Track {
        val validStart = startMs?.takeIf { it > 0L } ?: return track
        val duration = track.durationMs
        if (duration != null && duration > 0L && validStart >= duration) return track
        return track.copy(startMs = validStart)
    }

    private fun extractStartMs(url: String): Long? {
        val fragment = url.substringAfter('#', "")
        val fromFragment = extractTimestampParam(fragment)?.let(::parseTimestampMs)
        if (fromFragment != null) return fromFragment
        val query = url.substringAfter('?', "").substringBefore('#')
        return extractTimestampParam(query)?.let(::parseTimestampMs)
    }

    private fun extractTimestampParam(section: String): String? {
        if (section.isBlank()) return null
        for (pair in section.split('&')) {
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) continue
            if (!pair.substring(0, eqIdx).equals("t", ignoreCase = true)) continue
            val decoded = decodeUrlSegment(pair.substring(eqIdx + 1), plusIsSpace = false)
            if (decoded.isNotEmpty()) return decoded
        }
        return null
    }

    private fun parseTimestampMs(raw: String): Long? {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return null
        val ms = if (':' in cleaned) {
            parseColonTimestampMs(cleaned)
        } else {
            parseUnitTimestampMs(cleaned)
        }
        return ms?.takeIf { it > 0L }
    }

    private fun parseColonTimestampMs(value: String): Long? {
        val parts = value.split(':')
        if (parts.size !in 2..3) return null
        val seconds = parts.last().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
        val minutes = parts[parts.lastIndex - 1].toLongOrNull()?.takeIf { it >= 0L } ?: return null
        val hours = if (parts.size == 3) {
            parts[0].toLongOrNull()?.takeIf { it >= 0L } ?: return null
        } else {
            0L
        }
        val totalSeconds = hours * 3600.0 + minutes * 60.0 + seconds
        return (totalSeconds * 1000.0).roundToLong()
    }

    private fun parseUnitTimestampMs(value: String): Long? {
        val match = TIMESTAMP_UNIT_REGEX.matchEntire(value) ?: return null
        val h = match.groupValues[1]
        val m = match.groupValues[2]
        val s = match.groupValues[3]
        if (h.isEmpty() && m.isEmpty() && s.isEmpty()) return null
        val hours = if (h.isEmpty()) 0L else h.toLongOrNull() ?: return null
        val minutes = if (m.isEmpty()) 0L else m.toLongOrNull() ?: return null
        val seconds = if (s.isEmpty()) 0.0 else s.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        val totalSeconds = hours * 3600.0 + minutes * 60.0 + seconds
        return (totalSeconds * 1000.0).roundToLong()
    }

    private fun normalizeSoundCloudWebUrl(url: String): String {
        val host = SoundCloudSession.extractUrlHost(url) ?: return url
        val schemeIdx = url.indexOf("://")
        val afterScheme = if (schemeIdx >= 0) url.substring(schemeIdx + 3) else url
        val pathIdx = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
        val rest = if (pathIdx >= 0) afterScheme.substring(pathIdx) else ""
        val normalizedHost = if (host == "www.soundcloud.com" || host == "m.soundcloud.com") {
            "soundcloud.com"
        } else {
            host
        }
        return "https://$normalizedHost$rest"
    }

    private fun extractPlaylistSecretToken(url: String): String? {
        val path = url.substringAfter("://").substringAfter('/', "").substringBefore('?').substringBefore('#')
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.size >= 4 && segments[1].equals("sets", ignoreCase = true) && segments[3].startsWith("s-")) {
            return segments[3]
        }
        return null
    }

    private fun extractSearchQuery(url: String): String? {
        val path = url.substringAfter("://").substringAfter('/', "").substringBefore('?').substringBefore('#')
        if (!path.equals("search", ignoreCase = true) && !path.startsWith("search/", ignoreCase = true)) {
            return null
        }
        return extractSearchQueryParam(url)
    }

    private fun extractSearchQueryParam(url: String): String? {
        val queryStr = url.substringAfter('?', "").substringBefore('#')
        if (queryStr.isBlank()) return null
        for (pair in queryStr.split('&')) {
            val eqIdx = pair.indexOf('=')
            if (eqIdx < 0) continue
            if (pair.substring(0, eqIdx) != "q") continue
            val decoded = decodeUrlSegment(pair.substring(eqIdx + 1), plusIsSpace = true)
            if (decoded.isNotEmpty()) return decoded
        }
        return null
    }

    private fun extractTagQuery(url: String): String? {
        val path = url.substringAfter("://").substringAfter('/', "").substringBefore('?').substringBefore('#')
        if (!path.startsWith("tags/", ignoreCase = true)) return null
        val rawTag = path.substring("tags/".length).substringBefore('/').trim()
        if (rawTag.isEmpty()) return null
        return decodeUrlSegment(rawTag, plusIsSpace = false).takeIf { it.isNotEmpty() }
    }

    private fun decodeUrlSegment(raw: String, plusIsSpace: Boolean): String =
        try {
            raw.decodeURLQueryComponent(plusIsSpace = plusIsSpace).trim()
        } catch (_: Throwable) {
            raw.trim()
        }

    private companion object {
        val SOUNDCLOUD_LINK_HOSTS = setOf(
            "soundcloud.com",
            "www.soundcloud.com",
            "m.soundcloud.com",
            "on.soundcloud.com",
        )
        val SOUNDCLOUD_CUSTOM_COLON_REGEX = Regex("""^(sounds|tracks|playlists|users):(\d+)$""", RegexOption.IGNORE_CASE)
        val SOUNDCLOUD_CUSTOM_SLASH_REGEX = Regex("""^(sounds|tracks|playlists|users)/(\d+)$""", RegexOption.IGNORE_CASE)
        val TIMESTAMP_UNIT_REGEX = Regex("""^(?:(\d+)h)?(?:(\d+)m)?(?:(\d+(?:\.\d+)?)s?)?$""", RegexOption.IGNORE_CASE)
    }
}
