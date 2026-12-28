package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.models.Actionable
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.MediaItem
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.asException
import kotlin.time.Clock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

internal data class QuickSearchShortcuts(
    val followings: List<Artist>,
    val likedTracks: List<Track>,
    val ownTracks: List<Track>,
    val libraryPlaylists: List<Playlist>,
    val fetchedAtEpochSeconds: Long,
)

internal class SoundCloudSocialService(
    private val httpClient: SoundCloudHttpClient,
    private val nowEpochSeconds: () -> Long = { Clock.System.now().epochSeconds },
) {
    private data class CachedIdSet(
        val ids: MutableSet<String>,
        val fetchedAtEpochSeconds: Long,
    )

    private class IdCacheSlot {
        var entry: CachedIdSet? = null

        fun freshIds(now: Long): Set<String>? =
            entry?.takeIf { now - it.fetchedAtEpochSeconds < SOCIAL_CACHE_TTL_SECONDS }?.ids?.toSet()

        fun clearIfBounceExpired(now: Long): Boolean {
            val current = entry ?: return false
            if (now - current.fetchedAtEpochSeconds < SOCIAL_REFRESH_BOUNCE_SECONDS) return false
            entry = null
            return true
        }

        fun updateMembership(id: String, present: Boolean) {
            entry?.ids?.let { ids ->
                if (present) ids.add(id) else ids.remove(id)
            }
        }
    }

    private var cachedSocialAccountId: String? = null
    private var lastSocialLibraryInvalidationEpochSeconds: Long = Long.MIN_VALUE
    private val likedTrackIds = IdCacheSlot()
    private val likedPlaylistIds = IdCacheSlot()
    private val likedSystemPlaylistUrns = IdCacheSlot()
    private val followingArtistIds = IdCacheSlot()
    private val allIdSlots = listOf(
        likedTrackIds,
        likedPlaylistIds,
        likedSystemPlaylistUrns,
        followingArtistIds,
    )
    private var quickSearchShortcutsCache: QuickSearchShortcuts? = null

    fun clearAllCaches() {
        cachedSocialAccountId = null
        lastSocialLibraryInvalidationEpochSeconds = Long.MIN_VALUE
        allIdSlots.forEach { it.entry = null }
        quickSearchShortcutsCache = null
    }

    fun invalidateOnLibraryRefresh(userId: String) {
        resetIfAccountChanged(userId)
        val now = nowEpochSeconds()
        val lastInvalidated = lastSocialLibraryInvalidationEpochSeconds
        if (lastInvalidated != Long.MIN_VALUE && now - lastInvalidated < SOCIAL_REFRESH_BOUNCE_SECONDS) {
            return
        }
        var invalidatedAny = false
        for (slot in allIdSlots) {
            if (slot.clearIfBounceExpired(now)) {
                invalidatedAny = true
            }
        }
        val cachedShortcuts = quickSearchShortcutsCache
        if (cachedShortcuts != null && now - cachedShortcuts.fetchedAtEpochSeconds >= SOCIAL_REFRESH_BOUNCE_SECONDS) {
            quickSearchShortcutsCache = null
            invalidatedAny = true
        }
        if (invalidatedAny) {
            lastSocialLibraryInvalidationEpochSeconds = now
        }
    }

    fun getFreshQuickSearchShortcuts(userId: String): QuickSearchShortcuts? {
        resetIfAccountChanged(userId)
        val cached = quickSearchShortcutsCache ?: return null
        return cached.takeIf { nowEpochSeconds() - it.fetchedAtEpochSeconds < SOCIAL_CACHE_TTL_SECONDS }
    }

    fun saveQuickSearchShortcuts(userId: String, shortcuts: QuickSearchShortcuts) {
        if (httpClient.currentAccount?.id == userId && cachedSocialAccountId == userId) {
            quickSearchShortcutsCache = shortcuts
        }
    }

    fun currentEpochSeconds(): Long = nowEpochSeconds()

    suspend fun isLiked(item: Actionable): Boolean {
        val userId = httpClient.currentAccount?.id?.takeIf { httpClient.oauthToken != null } ?: return false
        return when (item) {
            is Track -> item.id in ensureCachedIds(
                userId = userId,
                slot = likedTrackIds,
                url = "${SoundCloudApi.API_V2}/me/track_likes/ids?client_id={client_id}&limit=5000&linked_partitioning=1",
            )
            is Playlist -> if (isSystemPlaylist(item)) {
                val urn = item.extras["urn"] ?: item.id
                urn in ensureCachedIds(
                    userId = userId,
                    slot = likedSystemPlaylistUrns,
                    url = "${SoundCloudApi.API_V2}/me/system_playlist_likes/urns?client_id={client_id}&limit=5000&linked_partitioning=1",
                )
            } else {
                item.id in ensureCachedIds(
                    userId = userId,
                    slot = likedPlaylistIds,
                    url = "${SoundCloudApi.API_V2}/me/playlist_likes/ids?client_id={client_id}&limit=5000&linked_partitioning=1",
                )
            }
            else -> false
        }
    }

    suspend fun setLiked(item: Actionable, liked: Boolean) {
        val userId = httpClient.currentAccount?.id
            ?: throw EchoError.LoginRequired.asException("Sign in to SoundCloud to like items.")
        val mediaItem = item as? MediaItem ?: return
        val urlTemplate = likeMutationUrl(userId, mediaItem) ?: return
        httpClient.putOrDeleteAuthenticated(
            actionName = if (liked) "like" else "unlike",
            urlTemplate = urlTemplate,
            isPut = liked,
        )
        updateCachedLikeState(userId, mediaItem, liked)
    }

    suspend fun isFollowing(item: Actionable): Boolean {
        val userId = httpClient.currentAccount?.id ?: return false
        if (httpClient.oauthToken == null) return false
        val artistId = (item as? Artist)?.id ?: return false
        if (artistId == userId) return false
        return artistId in ensureCachedIds(
            userId = userId,
            slot = followingArtistIds,
            url = "${SoundCloudApi.API_V2}/users/$userId/followings/ids?client_id={client_id}&limit=5000&linked_partitioning=1",
        )
    }

    suspend fun setFollowing(item: Actionable, following: Boolean) {
        val userId = httpClient.currentAccount?.id
            ?: throw EchoError.LoginRequired.asException("Sign in to SoundCloud to follow artists.")
        val artistId = (item as? Artist)?.id ?: return
        if (artistId == userId) {
            throw EchoError.Custom(
                code = "cannot-follow-self",
                message = "You cannot follow yourself.",
            ).asException()
        }
        val baseUrl = "${SoundCloudApi.API_V2}/me/followings/$artistId?client_id={client_id}&app_locale=en"
        if (following) {
            // SoundCloud web requires a signature query parameter on POST /me/followings/:id and
            // returns 404 without it.
            val signature = SoundCloudSession.followSignature(
                myUserId = userId,
                artistId = artistId,
                clientId = httpClient.clientId,
                userAgent = httpClient.currentUserAgent(),
            )
            httpClient.postFollowAuthenticated(
                actionName = "follow",
                urlTemplate = "$baseUrl&signature=${SoundCloudSession.encodeUrlComponent(signature)}",
            )
        } else {
            httpClient.putOrDeleteAuthenticated(
                actionName = "unfollow",
                urlTemplate = baseUrl,
                isPut = false,
            )
        }
        if (cachedSocialAccountId == userId) {
            followingArtistIds.updateMembership(artistId, following)
            quickSearchShortcutsCache = null
        }
    }

    suspend fun followCount(item: Actionable): Long? {
        val artistId = (item as? Artist)?.id ?: return null
        val root = httpClient.getJsonObject(
            "${SoundCloudApi.API_V2}/users/$artistId?client_id={client_id}",
            authMode = AuthMode.Optional,
        ) ?: return null
        return root.longOrNull("followers_count")
    }

    fun shareUrl(item: Actionable): String =
        item.extras["permalink_url"]?.takeIf { it.isNotBlank() } ?: SoundCloudApi.WEB_HOME_URL

    private fun likeMutationUrl(userId: String, mediaItem: MediaItem): String? = when (mediaItem) {
        is Track -> "${SoundCloudApi.API_V2}/users/$userId/track_likes/${mediaItem.id}?client_id={client_id}&app_locale=en"
        is Playlist -> if (isSystemPlaylist(mediaItem)) {
            val encodedUrn = encodeSystemPlaylistUrn(mediaItem.extras["urn"] ?: mediaItem.id)
            "${SoundCloudApi.API_V2}/users/$userId/system_playlist_likes/$encodedUrn?client_id={client_id}&app_locale=en"
        } else {
            "${SoundCloudApi.API_V2}/users/$userId/playlist_likes/${mediaItem.id}?client_id={client_id}&app_locale=en"
        }
        else -> null
    }

    private suspend fun ensureCachedIds(
        userId: String,
        slot: IdCacheSlot,
        url: String,
    ): Set<String> {
        resetIfAccountChanged(userId)
        slot.freshIds(nowEpochSeconds())?.let { return it }
        val loaded = fetchIdSetPages(url) ?: return emptySet()
        if (httpClient.currentAccount?.id == userId && cachedSocialAccountId == userId) {
            slot.entry = CachedIdSet(loaded, nowEpochSeconds())
        }
        return loaded.toSet()
    }

    private fun resetIfAccountChanged(userId: String) {
        if (cachedSocialAccountId != userId) {
            cachedSocialAccountId = userId
            lastSocialLibraryInvalidationEpochSeconds = Long.MIN_VALUE
            allIdSlots.forEach { it.entry = null }
            quickSearchShortcutsCache = null
        }
    }

    private fun updateCachedLikeState(userId: String, item: MediaItem, liked: Boolean) {
        if (cachedSocialAccountId != userId) return
        when (item) {
            is Track -> likedTrackIds.updateMembership(item.id, liked)
            is Playlist -> if (isSystemPlaylist(item)) {
                likedSystemPlaylistUrns.updateMembership(item.extras["urn"] ?: item.id, liked)
            } else {
                likedPlaylistIds.updateMembership(item.id, liked)
            }
            else -> Unit
        }
        quickSearchShortcutsCache = null
    }

    private suspend fun fetchIdSetPages(initialUrl: String): MutableSet<String>? {
        val ids = hashSetOf<String>()
        var nextUrl: String? = initialUrl
        var pageCount = 0
        while (nextUrl != null && pageCount < MAX_ID_SET_PAGES) {
            val currentUrl = nextUrl
            val root = httpClient.getJsonObject(currentUrl, authMode = AuthMode.Required) ?: return null
            val collection = root.arrayOrNull("collection") ?: return null
            for (elem in collection) {
                val prim = elem as? JsonPrimitive ?: continue
                val value = prim.longOrNull?.toString() ?: prim.contentOrNull?.takeIf { it.isNotBlank() }
                if (value != null) ids.add(value)
            }
            nextUrl = httpClient.nextCursorUrl(root, currentUrl = currentUrl)
            pageCount++
        }
        return ids
    }

    private companion object {
        const val MAX_ID_SET_PAGES: Int = 5
        const val SOCIAL_CACHE_TTL_SECONDS: Long = 300L
        const val SOCIAL_REFRESH_BOUNCE_SECONDS: Long = 30L
    }
}
