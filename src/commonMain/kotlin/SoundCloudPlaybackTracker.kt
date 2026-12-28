package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.dsl.EchoStorage
import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.PlaybackContext
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.Radio
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.TrackPlaybackDetails
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

internal data class TrackTelemetryMetadata(
    val trackId: String,
    val ownerId: String? = null,
    val durationMs: Long? = null,
    val trackAuthorization: String? = null,
    val policy: String? = null,
    val monetizationModel: String? = null,
    val permalinkUrl: String? = null,
    val protocol: String? = null,
    val preset: String? = null,
    val quality: String? = null,
)

/**
 * Replicates SoundCloud Web's listening-count and play-history reporting:
 * 1. EventGateway `audio` v1.27.47 (`POST https://api-v2.soundcloud.com/me?client_id=...`)
 *    reporting `play` (with `track_authorization`), 30-second `checkpoint`s, and `pause`.
 * 2. Play history (`POST https://api-v2.soundcloud.com/me/play-history?client_id=...`)
 *    after SoundCloud's 1-second minimum play threshold (`waitForPlayThreshold`) when signed in.
 */
internal class SoundCloudPlaybackTracker(
    private val storage: EchoStorage,
    private val log: EchoLogger,
    private val currentAccount: () -> Account?,
    private val oauthToken: () -> String?,
    private val appVersion: () -> String?,
    private val fetchTrackTelemetry: suspend (trackId: String) -> TrackTelemetryMetadata?,
    private val postEventGateway: suspend (buildBody: (authToken: String?) -> String) -> Boolean,
    private val postPlayHistory: suspend (jsonBody: String) -> Boolean,
    private val isEnabled: () -> Boolean = { true },
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private data class SessionSnapshot(
        val trackId: String,
        val queueId: String,
        val queueSourceId: String,
        val sessionId: String,
        val accountId: String?,
    )

    private val resolvedStreams = linkedMapOf<String, TrackTelemetryMetadata>()
    private var anonymousId: String? = null
    private var sessionId: String = generateUuidV4()
    private var queueId: String = generateUuidV4()
    private var activeContext: PlaybackContext? = null

    private var activeTrackId: String? = null
    private var activeDetails: TrackPlaybackDetails? = null
    private var queueSourceId: String = generateUuidV4()
    private var isPlaying: Boolean = false
    private var playEventSent: Boolean = false
    private var playHistorySent: Boolean = false
    private var lastPlayOrCheckpointPosMs: Long = 0L
    private var lastPlayOrCheckpointWallMs: Long = 0L
    private var lastReportedAction: String? = null
    private var lastReportedWallMs: Long = 0L

    fun onAccountChanged() {
        resolvedStreams.clear()
        sessionId = generateUuidV4()
        queueId = generateUuidV4()
        activeContext = null
        resetActiveTrack()
    }

    fun recordResolvedStream(metadata: TrackTelemetryMetadata) {
        resolvedStreams.remove(metadata.trackId)
        resolvedStreams[metadata.trackId] = metadata
        while (resolvedStreams.size > MAX_CACHED_STREAMS) {
            val oldestKey = resolvedStreams.entries.firstOrNull()?.key ?: break
            resolvedStreams.remove(oldestKey)
        }
    }

    fun playHistoryThresholdMs(details: TrackPlaybackDetails): Long {
        val duration = details.durationMs?.takeIf { it > 0L }
            ?: details.track.durationMs?.takeIf { it > 0L }
        return if (duration != null && duration < PLAY_HISTORY_MIN_MS) {
            duration
        } else {
            PLAY_HISTORY_MIN_MS
        }
    }

    suspend fun onTrackChanged(details: TrackPlaybackDetails?) {
        if (details == null) {
            flushAndResetOnClear()
            return
        }
        if (!isEnabled()) {
            resetActiveTrack()
            return
        }
        val previous = activeDetails
        if (isPlaying && previous != null && previous.track.id != details.track.id) {
            val now = nowMs()
            sendPauseAndCheckpoints(estimatedDetailsSnapshot(previous, now), now)
        }
        startTrackSession(details)
    }

    suspend fun onPlayingChanged(details: TrackPlaybackDetails?, playing: Boolean) {
        if (details == null) {
            flushAndResetOnClear()
            return
        }
        if (!isEnabled()) {
            resetActiveTrack()
            return
        }
        if (activeTrackId != details.track.id) {
            flushActiveTrackIfPlaying()
            startTrackSession(details)
        } else {
            activeDetails = details
        }

        if (playing) {
            handlePlayStarted(details)
        } else {
            handlePlayPaused(details)
        }
    }

    suspend fun onSeek(details: TrackPlaybackDetails) {
        if (!isEnabled()) {
            resetActiveTrack()
            return
        }
        if (activeTrackId != details.track.id) {
            flushActiveTrackIfPlaying()
            startTrackSession(details)
            return
        }
        activeDetails = details
        lastPlayOrCheckpointPosMs = details.positionMs.coerceAtLeast(0L)
        lastPlayOrCheckpointWallMs = nowMs()
    }

    suspend fun onProgress(details: TrackPlaybackDetails) {
        if (!isEnabled()) {
            resetActiveTrack()
            return
        }
        if (activeTrackId != details.track.id) {
            flushActiveTrackIfPlaying()
            startTrackSession(details)
            return
        }
        activeDetails = details
        if (!isPlaying) return

        val now = nowMs()
        val currentPosMs = details.positionMs.coerceAtLeast(0L)
        val wallElapsedMs = (now - lastPlayOrCheckpointWallMs).coerceAtLeast(0L)
        val posDeltaMs = (currentPosMs - lastPlayOrCheckpointPosMs).coerceAtLeast(0L)
        val effectiveElapsedMs = minOf(wallElapsedMs, posDeltaMs)
        val checkpointCount = (effectiveElapsedMs / CHECKPOINT_INTERVAL_MS)
            .toInt()
            .coerceIn(0, MAX_CHECKPOINTS_PER_BATCH)
        if (checkpointCount <= 0) return

        val basePosMs = lastPlayOrCheckpointPosMs
        val baseWallMs = lastPlayOrCheckpointWallMs
        val consumedMs = checkpointCount * CHECKPOINT_INTERVAL_MS
        lastPlayOrCheckpointPosMs = basePosMs + consumedMs
        lastPlayOrCheckpointWallMs = baseWallMs + consumedMs

        val snapshot = captureSessionSnapshot(details.track.id)
        val meta = resolveTelemetryMetadata(details)
        val anonId = getOrCreateAnonymousId()
        val events = buildCheckpointEvents(
            details = details,
            meta = meta,
            snapshot = snapshot,
            anonymousId = anonId,
            basePosMs = basePosMs,
            baseWallMs = baseWallMs,
            checkpointCount = checkpointCount,
        )
        sendEventBatch(events, now, snapshot.trackId)
    }

    private suspend fun flushAndResetOnClear() {
        if (isEnabled()) {
            flushActiveTrackIfPlaying()
        }
        resetActiveTrack()
    }

    private suspend fun flushActiveTrackIfPlaying(now: Long = nowMs()) {
        val previous = activeDetails
        if (isPlaying && previous != null) {
            sendPauseAndCheckpoints(estimatedDetailsSnapshot(previous, now), now)
        }
    }

    private fun estimatedDetailsSnapshot(
        details: TrackPlaybackDetails,
        now: Long,
    ): TrackPlaybackDetails {
        val elapsedMs = (now - lastPlayOrCheckpointWallMs).coerceAtLeast(0L)
        val estimatedPos = lastPlayOrCheckpointPosMs + elapsedMs
        val duration = details.durationMs?.takeIf { it > 0L }
            ?: details.track.durationMs?.takeIf { it > 0L }
        val clampedPos = duration?.let { minOf(estimatedPos, it) } ?: estimatedPos
        return details.copy(positionMs = maxOf(details.positionMs, clampedPos))
    }

    suspend fun onMark(details: TrackPlaybackDetails) {
        if (!isEnabled()) {
            resetActiveTrack()
            return
        }
        if (activeTrackId != details.track.id) {
            flushActiveTrackIfPlaying()
            startTrackSession(details)
        } else {
            activeDetails = details
        }

        if (!playEventSent) {
            handlePlayStarted(details)
        }

        if (activeTrackId != details.track.id ||
            playHistorySent ||
            oauthToken() == null ||
            isHistoryContext(details.context)
        ) {
            return
        }
        playHistorySent = true
        val payload = buildPlayHistoryPayload(details)
        val ok = postPlayHistory(payload)
        if (!ok) {
            log.warn("SoundCloud play-history update failed for track=${details.track.id}")
        }
    }

    private fun startTrackSession(details: TrackPlaybackDetails) {
        if (details.context != activeContext) {
            activeContext = details.context
            queueId = generateUuidV4()
        }
        activeTrackId = details.track.id
        activeDetails = details
        queueSourceId = generateUuidV4()
        isPlaying = false
        playEventSent = false
        playHistorySent = false
        lastPlayOrCheckpointPosMs = details.positionMs.coerceAtLeast(0L)
        lastPlayOrCheckpointWallMs = nowMs()
        lastReportedAction = null
        lastReportedWallMs = 0L
    }

    private fun resetActiveTrack() {
        activeTrackId = null
        activeDetails = null
        queueSourceId = generateUuidV4()
        isPlaying = false
        playEventSent = false
        playHistorySent = false
        lastPlayOrCheckpointPosMs = 0L
        lastPlayOrCheckpointWallMs = 0L
        lastReportedAction = null
        lastReportedWallMs = 0L
    }

    private fun captureSessionSnapshot(trackId: String): SessionSnapshot = SessionSnapshot(
        trackId = trackId,
        queueId = queueId,
        queueSourceId = queueSourceId,
        sessionId = sessionId,
        accountId = currentAccount()?.id,
    )

    private suspend fun handlePlayStarted(details: TrackPlaybackDetails) {
        val now = nowMs()
        if (isDuplicateTransition(ACTION_PLAY, now)) return
        val startPosMs = details.positionMs.coerceAtLeast(0L)
        isPlaying = true
        lastPlayOrCheckpointPosMs = startPosMs
        lastPlayOrCheckpointWallMs = now
        lastReportedAction = ACTION_PLAY
        lastReportedWallMs = now
        playEventSent = true

        val snapshot = captureSessionSnapshot(details.track.id)
        val meta = resolveTelemetryMetadata(details)
        val event = buildAudioEvent(
            details = details,
            meta = meta,
            snapshot = snapshot,
            action = ACTION_PLAY,
            playheadPositionMs = startPosMs,
            timestampMs = now,
            trigger = TRIGGER_MANUAL,
            pauseReason = null,
            includeTrackAuthorization = true,
            anonymousId = getOrCreateAnonymousId(),
        )
        sendEventBatch(listOf(event), now, snapshot.trackId)
    }

    private suspend fun handlePlayPaused(details: TrackPlaybackDetails) {
        if (!isPlaying && (lastReportedAction == null || lastReportedAction == ACTION_PAUSE)) return
        val now = nowMs()
        if (isDuplicateTransition(ACTION_PAUSE, now)) return
        sendPauseAndCheckpoints(details, now)
    }

    private suspend fun sendPauseAndCheckpoints(
        details: TrackPlaybackDetails,
        now: Long = nowMs(),
    ) {
        val wasPlaying = isPlaying
        val basePosMs = lastPlayOrCheckpointPosMs
        val baseWallMs = lastPlayOrCheckpointWallMs
        val endPosMs = details.positionMs.coerceAtLeast(0L)
        val snapshot = captureSessionSnapshot(details.track.id)

        isPlaying = false
        lastReportedAction = ACTION_PAUSE
        lastReportedWallMs = now
        lastPlayOrCheckpointPosMs = endPosMs
        lastPlayOrCheckpointWallMs = now

        val meta = resolveTelemetryMetadata(details)
        val anonId = getOrCreateAnonymousId()
        val events = mutableListOf<JsonObject>()

        if (wasPlaying) {
            val wallElapsedMs = (now - baseWallMs).coerceAtLeast(0L)
            val posDeltaMs = (endPosMs - basePosMs).coerceAtLeast(0L)
            val effectiveElapsedMs = minOf(wallElapsedMs, posDeltaMs)
            val checkpointCount = (effectiveElapsedMs / CHECKPOINT_INTERVAL_MS)
                .toInt()
                .coerceIn(0, MAX_CHECKPOINTS_PER_BATCH)
            if (checkpointCount > 0) {
                events += buildCheckpointEvents(
                    details = details,
                    meta = meta,
                    snapshot = snapshot,
                    anonymousId = anonId,
                    basePosMs = basePosMs,
                    baseWallMs = baseWallMs,
                    checkpointCount = checkpointCount,
                )
            }
        }

        events += buildAudioEvent(
            details = details,
            meta = meta,
            snapshot = snapshot,
            action = ACTION_PAUSE,
            playheadPositionMs = endPosMs,
            timestampMs = now,
            trigger = TRIGGER_MANUAL,
            pauseReason = PAUSE_REASON_PAUSE,
            includeTrackAuthorization = false,
            anonymousId = anonId,
        )

        sendEventBatch(events, now, snapshot.trackId)
    }

    private fun buildCheckpointEvents(
        details: TrackPlaybackDetails,
        meta: TrackTelemetryMetadata,
        snapshot: SessionSnapshot,
        anonymousId: String,
        basePosMs: Long,
        baseWallMs: Long,
        checkpointCount: Int,
    ): List<JsonObject> = buildList(checkpointCount) {
        for (step in 1..checkpointCount) {
            val offsetMs = step * CHECKPOINT_INTERVAL_MS
            add(
                buildAudioEvent(
                    details = details,
                    meta = meta,
                    snapshot = snapshot,
                    action = ACTION_CHECKPOINT,
                    playheadPositionMs = basePosMs + offsetMs,
                    timestampMs = baseWallMs + offsetMs,
                    trigger = TRIGGER_AUTO,
                    pauseReason = null,
                    includeTrackAuthorization = false,
                    anonymousId = anonymousId,
                ),
            )
        }
    }

    private fun isDuplicateTransition(action: String, now: Long): Boolean =
        lastReportedAction == action && now - lastReportedWallMs < DUPLICATE_EVENT_WINDOW_MS

    private suspend fun sendEventBatch(
        events: List<JsonObject>,
        sentAtMs: Long,
        trackId: String,
    ) {
        val sentAtIso = Instant.fromEpochMilliseconds(sentAtMs).toString()
        val ok = postEventGateway { authToken ->
            buildJsonObject {
                put("events", buildJsonArray { events.forEach(::add) })
                put("sent_at", JsonPrimitive(sentAtIso))
                if (!authToken.isNullOrBlank()) {
                    put("auth_token", JsonPrimitive(authToken))
                }
            }.toString()
        }
        if (!ok) {
            log.warn("SoundCloud EventGateway audio report failed for track=$trackId")
        }
    }

    private suspend fun resolveTelemetryMetadata(details: TrackPlaybackDetails): TrackTelemetryMetadata {
        val track = details.track
        val cached = resolvedStreams[track.id]
        val firstStreamable = track.streamables.firstOrNull()
        val base = TrackTelemetryMetadata(
            trackId = track.id,
            ownerId = cached?.ownerId ?: track.artists.firstOrNull()?.id ?: track.extras["user_id"],
            durationMs = details.durationMs?.takeIf { it > 0L }
                ?: track.durationMs?.takeIf { it > 0L }
                ?: cached?.durationMs,
            trackAuthorization = cached?.trackAuthorization ?: track.extras["track_authorization"],
            policy = cached?.policy ?: track.extras["policy"],
            monetizationModel = cached?.monetizationModel ?: track.extras["monetization_model"],
            permalinkUrl = cached?.permalinkUrl ?: track.extras["permalink_url"],
            protocol = cached?.protocol ?: firstStreamable?.extras?.get("protocol"),
            preset = cached?.preset ?: firstStreamable?.extras?.get("preset"),
            quality = cached?.quality ?: firstStreamable?.extras?.get("quality"),
        )
        val needsRemote = base.trackAuthorization.isNullOrBlank() ||
            base.ownerId.isNullOrBlank() ||
            base.policy.isNullOrBlank() ||
            base.monetizationModel.isNullOrBlank()
        if (!needsRemote) return base

        val remote = fetchTrackTelemetry(track.id) ?: return base
        val merged = TrackTelemetryMetadata(
            trackId = track.id,
            ownerId = base.ownerId ?: remote.ownerId,
            durationMs = base.durationMs ?: remote.durationMs,
            trackAuthorization = base.trackAuthorization ?: remote.trackAuthorization,
            policy = base.policy ?: remote.policy,
            monetizationModel = base.monetizationModel ?: remote.monetizationModel,
            permalinkUrl = base.permalinkUrl ?: remote.permalinkUrl,
            protocol = base.protocol ?: remote.protocol,
            preset = base.preset ?: remote.preset,
            quality = base.quality ?: remote.quality,
        )
        recordResolvedStream(merged)
        return merged
    }

    private fun buildAudioEvent(
        details: TrackPlaybackDetails,
        meta: TrackTelemetryMetadata,
        snapshot: SessionSnapshot,
        action: String,
        playheadPositionMs: Long,
        timestampMs: Long,
        trigger: String,
        pauseReason: String?,
        includeTrackAuthorization: Boolean,
        anonymousId: String,
    ): JsonObject {
        val protocol = meta.protocol?.takeIf { it.isNotBlank() } ?: DEFAULT_PROTOCOL
        val quality = meta.quality?.takeIf { it.isNotBlank() } ?: DEFAULT_QUALITY
        val audioQualityMode = if (quality.equals("hq", ignoreCase = true)) "high" else "standard"
        val playerType = if (protocol.equals("progressive", ignoreCase = true)) {
            PLAYER_TYPE_HTML5
        } else {
            PLAYER_TYPE_HLS_MSE
        }
        val trackLength = meta.durationMs?.takeIf { it > 0L } ?: details.durationMs?.takeIf { it > 0L } ?: 0L
        val userId = snapshot.accountId
        val inPlaylistUrn = playlistUrnForAudioEvent(details.context)

        val payload = buildJsonObject {
            put("action", JsonPrimitive(action))
            put("track", JsonPrimitive("soundcloud:tracks:${details.track.id}"))
            meta.ownerId?.takeIf { it.isNotBlank() }?.let { owner ->
                put("track_owner", JsonPrimitive("soundcloud:users:$owner"))
            }
            put("track_length", JsonPrimitive(trackLength))
            put("playhead_position", JsonPrimitive(playheadPositionMs))
            if (includeTrackAuthorization) {
                meta.trackAuthorization?.takeIf { it.isNotBlank() }?.let { auth ->
                    put("track_authorization", JsonPrimitive(auth))
                }
            }
            meta.policy?.takeIf { it.isNotBlank() }?.let { put("policy", JsonPrimitive(it)) }
            meta.monetizationModel?.takeIf { it.isNotBlank() }?.let { put("monetization_model", JsonPrimitive(it)) }
            put("protocol", JsonPrimitive(protocol))
            put("preset", JsonPrimitive(meta.preset.orEmpty()))
            put("quality", JsonPrimitive(quality))
            put("audio_quality_mode", JsonPrimitive(audioQualityMode))
            put("player_type", JsonPrimitive(playerType))
            put("app_state", JsonPrimitive(APP_STATE_FOREGROUND))
            put("trigger", JsonPrimitive(trigger))
            if (pauseReason != null) {
                put("pause_reason", JsonPrimitive(pauseReason))
            }
            put("source", JsonPrimitive(sourceName(details.context)))
            if (inPlaylistUrn != null) {
                put("in_playlist", JsonPrimitive(inPlaylistUrn))
            }
            put("queue_id", JsonPrimitive(snapshot.queueId))
            put("queue_source_id", JsonPrimitive(snapshot.queueSourceId))
            if (!userId.isNullOrBlank()) {
                put("user", JsonPrimitive("soundcloud:users:$userId"))
            }
            put("anonymous_id", JsonPrimitive(anonymousId))
            put("session_id", JsonPrimitive(snapshot.sessionId))
            put("client_id", JsonPrimitive(CLIENT_APPLICATION_ID))
            put("app_version", JsonPrimitive(appVersion()?.takeIf { it.isNotBlank() } ?: DEFAULT_APP_VERSION))
            put("url", JsonPrimitive(meta.permalinkUrl ?: SoundCloudApi.WEB_HOME_URL))
            put("ts", JsonPrimitive(timestampMs))
        }

        return buildJsonObject {
            put("event", JsonPrimitive(EVENT_NAME_AUDIO))
            put("version", JsonPrimitive(AUDIO_EVENT_VERSION))
            put("payload", payload)
        }
    }

    private fun buildPlayHistoryPayload(details: TrackPlaybackDetails): String {
        val contextUrn = playHistoryContextUrn(details.context)
        return buildJsonObject {
            put("track_urn", JsonPrimitive("soundcloud:tracks:${details.track.id}"))
            if (contextUrn != null) {
                put("context_urn", JsonPrimitive(contextUrn))
            }
        }.toString()
    }

    private fun playHistoryContextUrn(context: PlaybackContext?): String? {
        val media = (context as? PlaybackContext.Media)?.item ?: return null
        return when (media) {
            is Playlist -> {
                if (isSystemPlaylist(media)) {
                    media.extras["urn"]?.takeIf { it.isNotBlank() } ?: media.id
                } else {
                    "soundcloud:playlists:${media.id}"
                }
            }
            is Radio -> media.extras["station_urn"]?.takeIf { it.isNotBlank() }
                ?: media.id.takeIf { it.startsWith("soundcloud:") }
            is Artist -> "soundcloud:users:${media.id}"
            else -> null
        }
    }

    private fun playlistUrnForAudioEvent(context: PlaybackContext?): String? {
        val playlist = (context as? PlaybackContext.Media)?.item as? Playlist ?: return null
        if (isSystemPlaylist(playlist)) return null
        return "soundcloud:playlists:${playlist.id}"
    }

    private fun isHistoryContext(context: PlaybackContext?): Boolean = when (context) {
        is PlaybackContext.Library -> context.tab?.id == "history"
        is PlaybackContext.Feed -> context.ref.id == "history"
        else -> false
    }

    private fun sourceName(context: PlaybackContext?): String = when (context) {
        is PlaybackContext.Home -> "discover"
        is PlaybackContext.Search -> when (context.tab?.id) {
            "charts" -> "charts"
            "feed" -> "stream"
            else -> "search"
        }
        is PlaybackContext.Library -> when (context.tab?.id) {
            "history" -> "history"
            "likes" -> "likes"
            else -> "collection"
        }
        is PlaybackContext.Media -> when (val item = context.item) {
            is Artist -> "user-profile"
            is Playlist -> if (isSystemPlaylist(item)) "system-playlist" else "playlist"
            is Radio -> "station"
            is Track -> "single"
            else -> "playlist"
        }
        is PlaybackContext.Feed -> when {
            context.ref.id == "history" -> "history"
            context.ref.id == "likes" -> "likes"
            context.ref.id.startsWith("related:") -> "related"
            context.ref.id.startsWith("playlist:") -> "playlist"
            else -> "collection"
        }
        PlaybackContext.Queue -> "queue"
        null -> "single"
    }

    private suspend fun getOrCreateAnonymousId(): String {
        anonymousId?.let { return it }
        val stored = storage.readPersistentTextOrNull(ANONYMOUS_ID_STORAGE_KEY)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (stored != null) {
            anonymousId = stored
            return stored
        }
        val generated = generateAnonymousId()
        anonymousId = generated
        storage.writePersistentTextQuietly(ANONYMOUS_ID_STORAGE_KEY, generated)
        return generated
    }

    internal companion object {
        const val CLIENT_APPLICATION_ID: Int = 46941
        const val DEFAULT_APP_VERSION: String = "1797597402"
        const val EVENT_NAME_AUDIO: String = "audio"
        const val AUDIO_EVENT_VERSION: String = "v1.27.47"
        const val ACTION_PLAY: String = "play"
        const val ACTION_CHECKPOINT: String = "checkpoint"
        const val ACTION_PAUSE: String = "pause"
        const val TRIGGER_MANUAL: String = "manual"
        const val TRIGGER_AUTO: String = "auto"
        const val PAUSE_REASON_PAUSE: String = "pause"
        const val PLAY_HISTORY_MIN_MS: Long = 1_000L
        const val CHECKPOINT_INTERVAL_MS: Long = 30_000L
        const val PROGRESS_TICK_INTERVAL_MS: Long = 15_000L

        private const val DUPLICATE_EVENT_WINDOW_MS: Long = 50L
        private const val MAX_CHECKPOINTS_PER_BATCH: Int = 20
        private const val MAX_CACHED_STREAMS: Int = 32
        private const val ANONYMOUS_ID_STORAGE_KEY: String = "sc_anonymous_id"
        private const val DEFAULT_PROTOCOL: String = "hls"
        private const val DEFAULT_QUALITY: String = "sq"
        private const val PLAYER_TYPE_HLS_MSE: String = "MaestroHLSMSE"
        private const val PLAYER_TYPE_HTML5: String = "MaestroHTML5"
        private const val APP_STATE_FOREGROUND: String = "foreground"

        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        fun generateAnonymousId(random: Random = Random.Default): String =
            List(4) { random.nextInt(0, 1_000_000).toString() }.joinToString("-")

        fun generateUuidV4(random: Random = Random.Default): String {
            val bytes = random.nextBytes(16)
            bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x40).toByte()
            bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
            val out = CharArray(36)
            var outIdx = 0
            for (i in 0 until 16) {
                if (i == 4 || i == 6 || i == 8 || i == 10) {
                    out[outIdx++] = '-'
                }
                val b = bytes[i].toInt() and 0xFF
                out[outIdx++] = HEX_CHARS[b ushr 4]
                out[outIdx++] = HEX_CHARS[b and 0x0F]
            }
            return out.concatToString()
        }
    }
}
