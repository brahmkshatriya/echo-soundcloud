package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.Capability
import dev.brahmkshatriya.echo.models.ImageSource
import dev.brahmkshatriya.echo.models.PlaybackContext
import dev.brahmkshatriya.echo.models.SettingSchemaItem
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.TrackPlaybackDetails
import dev.brahmkshatriya.echo.models.TrackerScope
import dev.brahmkshatriya.echo.models.artist
import dev.brahmkshatriya.echo.models.playlist
import dev.brahmkshatriya.echo.models.radio
import dev.brahmkshatriya.echo.models.track
import dev.brahmkshatriya.echo.testing.EchoTestHttpResponse
import dev.brahmkshatriya.echo.testing.test
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

class SoundCloudPlaybackTrackerTest {
    @Test
    fun playbackTrackerReportsListeningCountAndPlayHistory() = runTest {
        val mediaUrls = mutableListOf<String>()
        val eventGatewayPosts = mutableListOf<RecordedPost>()
        val playHistoryPosts = mutableListOf<RecordedPost>()

        fun handleTrackerHttp(
            method: String,
            url: String,
            authHeader: String?,
            bodyText: String,
        ): EchoTestHttpResponse = when {
            url.contains("/tracks?ids=1") -> jsonResponse("[]")
            url.contains("/tracks/24715050") -> jsonResponse(CINEMA_TRACK_JSON)
            url.contains("/media/soundcloud:tracks:24715050") -> {
                mediaUrls += url
                jsonResponse("""{"url":"https://cf-hls-media.sndcdn.com/playlist/test.m3u8"}""")
            }
            method.equals("POST", ignoreCase = true) && url.contains("/me/play-history") -> {
                playHistoryPosts += RecordedPost(url, authHeader, bodyText)
                jsonResponse("""{"status":"ok"}""")
            }
            method.equals("POST", ignoreCase = true) && url.contains("/me?") -> {
                eventGatewayPosts += RecordedPost(url, authHeader, bodyText)
                jsonResponse("")
            }
            else -> emptyCollectionResponse()
        }

        soundcloud.test(
            start = true,
            configure = {
                configureSoundCloud()
                account(
                    account = Account(id = "900", name = "Listener"),
                    secrets = mapOf(SoundCloudTokenManager.AUTH_TOKEN_KEY to "sc-live-oauth-token"),
                )
                http { req ->
                    handleTrackerHttp(req.method, req.url, req.header("Authorization"), req.body.decodeToString())
                }
            },
        ) {
            assertTrue(Capability.Tracker in extension.capabilities)
            assertTrue(Capability.TrackerMark in extension.capabilities)
            assertEquals(TrackerScope.OwnExtension, extension.trackerScope)

            extension.notifyAccountChanged(Account(id = "900", name = "Listener"), accounts.getSecrets("900"))

            val loaded = extension.loadTrack(track("24715050", "Cinema"))
            assertEquals("jwt-track-auth-123", loaded.extras["track_authorization"])
            assertEquals("ALLOW", loaded.extras["policy"])
            assertEquals("NOT_APPLICABLE", loaded.extras["monetization_model"])
            assertEquals("aac_160k", loaded.streamables.first().extras["preset"])
            assertEquals("sq", loaded.streamables.first().extras["quality"])
            assertEquals(
                "https://i1.sndcdn.com/artworks-cinema-t1080x1080.jpg",
                (loaded.cover as? ImageSource.Url)?.url,
            )

            extension.resolveStream(loaded, loaded.streamables.first())
            val resolvedMediaUrl = assertNotNull(mediaUrls.singleOrNull())
            assertTrue("track_authorization=jwt-track-auth-123" in resolvedMediaUrl, resolvedMediaUrl)
            assertTrue("secret_token=s-secret" in resolvedMediaUrl, resolvedMediaUrl)

            val playlistContext = PlaybackContext.Media(playlist(id = "555", title = "Favorites"))
            val startDetails = TrackPlaybackDetails(
                extensionId = "soundcloud",
                track = loaded,
                context = playlistContext,
                positionMs = 0L,
                durationMs = 307_977L,
            )

            assertEquals(1_000L, extension.trackerMarkThresholdMs(startDetails))
            val shortDetails = startDetails.copy(
                track = track("99", "Tiny") { durationMs = 650L },
                durationMs = 650L,
            )
            assertEquals(650L, extension.trackerMarkThresholdMs(shortDetails))

            extension.trackChanged(startDetails)
            extension.playingChanged(startDetails, isPlaying = true)

            assertEquals(1, eventGatewayPosts.size, "Expected EventGateway play post")
            val playPost = eventGatewayPosts[0]
            assertNull(playPost.authHeader, "EventGateway sends auth_token in body, not Authorization header")
            val playEnvelope = parseTestJsonObject(playPost.body)
            assertEquals("sc-live-oauth-token", playEnvelope.stringOrNull("auth_token"))
            assertNotNull(playEnvelope.stringOrNull("sent_at"))
            val playEvent = playEnvelope.arrayOrNull("events")!!.single().jsonObject
            assertEquals("audio", playEvent.stringOrNull("event"))
            assertEquals("v1.27.47", playEvent.stringOrNull("version"))
            val playPayload = playEvent.objectOrNull("payload")!!
            assertEquals("play", playPayload.stringOrNull("action"))
            assertEquals("soundcloud:tracks:24715050", playPayload.stringOrNull("track"))
            assertEquals("soundcloud:users:856062", playPayload.stringOrNull("track_owner"))
            assertEquals("jwt-track-auth-123", playPayload.stringOrNull("track_authorization"))
            assertEquals("ALLOW", playPayload.stringOrNull("policy"))
            assertEquals("NOT_APPLICABLE", playPayload.stringOrNull("monetization_model"))
            assertEquals("hls", playPayload.stringOrNull("protocol"))
            assertEquals("aac_160k", playPayload.stringOrNull("preset"))
            assertEquals("sq", playPayload.stringOrNull("quality"))
            assertEquals("standard", playPayload.stringOrNull("audio_quality_mode"))
            assertEquals("MaestroHLSMSE", playPayload.stringOrNull("player_type"))
            assertEquals("playlist", playPayload.stringOrNull("source"))
            assertEquals("soundcloud:playlists:555", playPayload.stringOrNull("in_playlist"))
            assertEquals("soundcloud:users:900", playPayload.stringOrNull("user"))
            assertEquals(46941, playPayload.intOrNull("client_id"))
            assertNull(playPayload["pause_reason"])

            // At >= 1s playback, trackerMark posts /me/play-history with context_urn
            extension.trackerMark(startDetails.copy(positionMs = 1_200L))
            assertEquals(1, playHistoryPosts.size)
            assertEquals("OAuth sc-live-oauth-token", playHistoryPosts[0].authHeader)
            val historyBody = parseTestJsonObject(playHistoryPosts[0].body)
            assertEquals("soundcloud:tracks:24715050", historyBody.stringOrNull("track_urn"))
            assertEquals("soundcloud:playlists:555", historyBody.stringOrNull("context_urn"))

            // Pausing sends EventGateway pause without track_authorization
            extension.playingChanged(startDetails.copy(positionMs = 18_500L), isPlaying = false)
            assertEquals(2, eventGatewayPosts.size)
            val pausePayload = parseSingleEventPayload(eventGatewayPosts[1].body)
            assertEquals("pause", pausePayload.stringOrNull("action"))
            assertEquals("pause", pausePayload.stringOrNull("pause_reason"))
            assertEquals(18_500L, pausePayload.longOrNull("playhead_position"))
            assertNull(pausePayload["track_authorization"])

            // History tab context skips /me/play-history (matches SoundCloud waitForPlayThreshold)
            val historyDetails = startDetails.copy(
                track = loaded.copy(id = "24715051"),
                context = PlaybackContext.Library(tab = Tab("history", "History")),
            )
            extension.trackChanged(historyDetails)
            extension.playingChanged(historyDetails, isPlaying = true)
            extension.trackerMark(historyDetails.copy(positionMs = 2_000L))
            assertEquals(1, playHistoryPosts.size, "Plays from History tab must not repost to /me/play-history")

            // Artist and Station (Radio) contexts populate context_urn cleanly
            val artistDetails = startDetails.copy(
                track = loaded.copy(id = "24715052"),
                context = PlaybackContext.Media(artist(id = "856062", name = "Skrillex")),
            )
            extension.trackChanged(artistDetails)
            extension.trackerMark(artistDetails.copy(positionMs = 1_500L))
            assertEquals("soundcloud:users:856062", parseTestJsonObject(playHistoryPosts.last().body).stringOrNull("context_urn"))

            val stationRadio = radio(
                id = "soundcloud:system-playlists:track-stations:24715050",
                title = "Cinema Station",
            ) {
                extra("station_urn", "soundcloud:system-playlists:track-stations:24715050")
            }
            val radioDetails = startDetails.copy(
                track = loaded.copy(id = "24715053"),
                context = PlaybackContext.Media(stationRadio),
            )
            extension.trackChanged(radioDetails)
            extension.trackerMark(radioDetails.copy(positionMs = 1_500L))
            assertEquals(
                "soundcloud:system-playlists:track-stations:24715050",
                parseTestJsonObject(playHistoryPosts.last().body).stringOrNull("context_urn"),
            )

            // Logged-out playback still reports anonymous EventGateway plays but skips /me/play-history
            val historyCountBeforeLogout = playHistoryPosts.size
            val gatewayCountBeforeLogout = eventGatewayPosts.size
            extension.notifyAccountChanged(null)
            val guestDetails = startDetails.copy(
                track = loaded.copy(id = "24715054"),
                context = PlaybackContext.Home(),
            )
            extension.trackChanged(guestDetails)
            extension.playingChanged(guestDetails, isPlaying = true)
            extension.trackerMark(guestDetails.copy(positionMs = 2_000L))
            assertEquals(historyCountBeforeLogout, playHistoryPosts.size)
            assertEquals(gatewayCountBeforeLogout + 1, eventGatewayPosts.size)
            val guestEnvelope = parseTestJsonObject(eventGatewayPosts.last().body)
            assertNull(guestEnvelope["auth_token"])
            val guestPayload = parseSingleEventPayload(eventGatewayPosts.last().body)
            assertNull(guestPayload["user"])
            assertNotNull(guestPayload.stringOrNull("anonymous_id"))
            assertEquals("discover", guestPayload.stringOrNull("source"))
        }
    }

    @Test
    fun playbackTrackerEmitsThirtySecondCheckpointsOnlyForGenuineElapsedPlayback() = runTest {
        var fakeClockMs = 1_700_000_000_000L
        val postedBodies = mutableListOf<String>()
        val tracker = SoundCloudPlaybackTracker(
            storage = InMemoryEchoStorage(),
            log = NoOpEchoLogger,
            currentAccount = { null },
            oauthToken = { null },
            appVersion = { "1797597402" },
            fetchTrackTelemetry = { null },
            postEventGateway = { buildBody ->
                postedBodies += buildBody(null)
                true
            },
            postPlayHistory = { true },
            nowMs = { fakeClockMs },
        )

        val sampleTrack = track("1001", "Long Mix") {
            durationMs = 180_000L
            artist("42", "DJ")
            extra("track_authorization", "auth-jwt")
            extra("policy", "ALLOW")
            extra("monetization_model", "NOT_APPLICABLE")
        }
        val start = TrackPlaybackDetails("soundcloud", sampleTrack, PlaybackContext.Home(), positionMs = 0L, durationMs = 180_000L)

        // Genuine 75-second listen emits play, then [checkpoint@30s, checkpoint@60s, pause@75s]
        tracker.onTrackChanged(start)
        tracker.onPlayingChanged(start, playing = true)
        fakeClockMs += 75_000L
        tracker.onPlayingChanged(start.copy(positionMs = 75_000L), playing = false)

        assertEquals(2, postedBodies.size)
        val pauseBatch = parseTestJsonObject(postedBodies[1])["events"]!!.jsonArray
        assertEquals(3, pauseBatch.size)
        val actions = pauseBatch.map { it.jsonObject.objectOrNull("payload")!!.stringOrNull("action") }
        val positions = pauseBatch.map { it.jsonObject.objectOrNull("payload")!!.longOrNull("playhead_position") }
        assertEquals(listOf("checkpoint", "checkpoint", "pause"), actions)
        assertEquals(listOf(30_000L, 60_000L, 75_000L), positions)
        pauseBatch.forEach { ev ->
            assertNull(ev.jsonObject.objectOrNull("payload")!!["track_authorization"])
        }

        // Seeking ahead without real elapsed time must NOT fabricate checkpoints
        fakeClockMs += 1_000L
        tracker.onPlayingChanged(start.copy(positionMs = 75_000L), playing = true)
        fakeClockMs += 5_000L
        tracker.onPlayingChanged(start.copy(positionMs = 165_000L), playing = false)
        val seekPauseBatch = parseTestJsonObject(postedBodies.last())["events"]!!.jsonArray
        assertEquals(1, seekPauseBatch.size)
        assertEquals("pause", seekPauseBatch[0].jsonObject.objectOrNull("payload")!!.stringOrNull("action"))
    }

    @Test
    fun playbackTrackerRespectsTrackPlaybackSetting() = runTest {
        var eventGatewayCount = 0
        var playHistoryCount = 0

        fun handleHttp(method: String, url: String): EchoTestHttpResponse = when {
            method.equals("POST", ignoreCase = true) && url.contains("/me/play-history") -> {
                playHistoryCount++
                jsonResponse("""{"status":"ok"}""")
            }
            method.equals("POST", ignoreCase = true) && url.contains("/me?") -> {
                eventGatewayCount++
                jsonResponse("")
            }
            else -> emptyCollectionResponse()
        }

        soundcloud.test(
            start = true,
            configure = {
                configureSoundCloud()
                setting("track_playback", false)
                account(
                    account = Account(id = "900", name = "Listener"),
                    secrets = mapOf(SoundCloudTokenManager.AUTH_TOKEN_KEY to "sc-live-oauth-token"),
                )
                http { req -> handleHttp(req.method, req.url) }
            },
        ) {
            val toggle = extension.settingsSchema
                .filterIsInstance<SettingSchemaItem.Switch>()
                .firstOrNull { it.key == "track_playback" }
            assertNotNull(toggle, "Expected track_playback switch in settings schema")
            assertEquals(true, toggle.default)

            extension.notifyAccountChanged(Account(id = "900", name = "Listener"), accounts.getSecrets("900"))
            val sampleTrack = track("24715050", "Cinema") {
                durationMs = 307_977L
                artist("856062", "Skrillex")
                extra("track_authorization", "jwt-track-auth-123")
                extra("policy", "ALLOW")
                extra("monetization_model", "NOT_APPLICABLE")
            }
            val details = TrackPlaybackDetails(
                extensionId = "soundcloud",
                track = sampleTrack,
                context = PlaybackContext.Home(),
                positionMs = 0L,
                durationMs = 307_977L,
            )

            // Disabled setting emits zero EventGateway or play-history requests
            extension.trackChanged(details)
            extension.playingChanged(details, isPlaying = true)
            extension.trackerMark(details.copy(positionMs = 2_000L))
            extension.playingChanged(details.copy(positionMs = 15_000L), isPlaying = false)
            assertEquals(0, eventGatewayCount)
            assertEquals(0, playHistoryCount)

            // Re-enabling at runtime resumes reporting
            extension.applySettingSnapshotUpdate("track_playback", "true")
            extension.playingChanged(details.copy(positionMs = 15_000L), isPlaying = true)
            extension.trackerMark(details.copy(positionMs = 17_000L))
            assertEquals(1, eventGatewayCount)
            assertEquals(1, playHistoryCount)

            // Disabling mid-playback suppresses subsequent pause/change/mark requests
            extension.applySettingSnapshotUpdate("track_playback", "false")
            extension.playingChanged(details.copy(positionMs = 35_000L), isPlaying = false)
            extension.trackChanged(details.copy(track = sampleTrack.copy(id = "24715051")))
            extension.trackerMark(details.copy(track = sampleTrack.copy(id = "24715051"), positionMs = 2_000L))
            assertEquals(1, eventGatewayCount)
            assertEquals(1, playHistoryCount)
        }
    }

    @Test
    fun playbackTrackerHandlesAutoAdvancePrePlayPauseSeekAndProgress() = runTest {
        var fakeClockMs = 1_700_000_000_000L
        val postedBodies = mutableListOf<String>()
        val tracker = SoundCloudPlaybackTracker(
            storage = InMemoryEchoStorage(),
            log = NoOpEchoLogger,
            currentAccount = { null },
            oauthToken = { null },
            appVersion = { "1797597402" },
            fetchTrackTelemetry = { null },
            postEventGateway = { buildBody ->
                postedBodies += buildBody(null)
                true
            },
            postPlayHistory = { true },
            nowMs = { fakeClockMs },
        )

        val trackA = track("101", "First Track") {
            durationMs = 120_000L
            artist("42", "DJ")
            extra("track_authorization", "auth-a")
            extra("policy", "ALLOW")
            extra("monetization_model", "NOT_APPLICABLE")
        }
        val trackB = track("102", "Second Track") {
            durationMs = 200_000L
            artist("42", "DJ")
            extra("track_authorization", "auth-b")
            extra("policy", "ALLOW")
            extra("monetization_model", "NOT_APPLICABLE")
        }
        val detailsA = TrackPlaybackDetails("soundcloud", trackA, PlaybackContext.Home(), positionMs = 0L, durationMs = 120_000L)
        val detailsB = TrackPlaybackDetails("soundcloud", trackB, PlaybackContext.Home(), positionMs = 0L, durationMs = 200_000L)

        // Pause before play ever started must be ignored
        tracker.onTrackChanged(detailsA)
        tracker.onPlayingChanged(detailsA, playing = false)
        assertEquals(0, postedBodies.size, "Expected no bogus pause event before play")

        // Play + periodic onProgress emits 30s checkpoint during continuous playback
        tracker.onPlayingChanged(detailsA, playing = true)
        assertEquals(1, postedBodies.size)
        fakeClockMs += 15_000L
        tracker.onProgress(detailsA.copy(positionMs = 15_000L))
        assertEquals(1, postedBodies.size)
        fakeClockMs += 15_000L
        tracker.onProgress(detailsA.copy(positionMs = 30_000L))
        assertEquals(2, postedBodies.size)
        val progressPayload = parseSingleEventPayload(postedBodies[1])
        assertEquals("checkpoint", progressPayload.stringOrNull("action"))
        assertEquals(30_000L, progressPayload.longOrNull("playhead_position"))

        // Auto-advance via onTrackChanged estimates elapsed time and flushes 60s, 90s checkpoints + pause
        fakeClockMs += 65_000L
        tracker.onTrackChanged(detailsB)
        assertEquals(3, postedBodies.size)
        val autoAdvanceEvents = parseTestJsonObject(postedBodies[2])["events"]!!.jsonArray
        assertEquals(
            listOf("checkpoint", "checkpoint", "pause"),
            autoAdvanceEvents.map { it.jsonObject.objectOrNull("payload")!!.stringOrNull("action") },
        )
        assertEquals(
            listOf(60_000L, 90_000L, 95_000L),
            autoAdvanceEvents.map { it.jsonObject.objectOrNull("payload")!!.longOrNull("playhead_position") },
        )

        // Seeking rebases playhead/wall clock cleanly without fabricating checkpoints across skipped range
        tracker.onPlayingChanged(detailsB, playing = true)
        fakeClockMs += 10_000L
        tracker.onSeek(detailsB.copy(positionMs = 120_000L))
        fakeClockMs += 35_000L
        tracker.onPlayingChanged(detailsB.copy(positionMs = 155_000L), playing = false)
        val postSeekEvents = parseTestJsonObject(postedBodies.last())["events"]!!.jsonArray
        assertEquals(
            listOf("checkpoint", "pause"),
            postSeekEvents.map { it.jsonObject.objectOrNull("payload")!!.stringOrNull("action") },
        )
        assertEquals(
            listOf(150_000L, 155_000L),
            postSeekEvents.map { it.jsonObject.objectOrNull("payload")!!.longOrNull("playhead_position") },
        )
    }

    @Test
    fun extensionWiresTrackerSeekAndProgressHooks() = runTest {
        val sampleTrack = track("24715050", "Cinema") {
            durationMs = 180_000L
            artist("856062", "Skrillex")
            extra("track_authorization", "jwt-auth")
            extra("policy", "ALLOW")
            extra("monetization_model", "NOT_APPLICABLE")
        }
        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                http { jsonResponse("") }
            },
        ) {
            assertEquals(SoundCloudPlaybackTracker.PROGRESS_TICK_INTERVAL_MS, extension.trackerProgressIntervalMs)
            val details = TrackPlaybackDetails("soundcloud", sampleTrack, PlaybackContext.Home(), positionMs = 0L, durationMs = 180_000L)
            extension.trackChanged(details)
            extension.playingChanged(details, isPlaying = true)
            extension.seeked(details.copy(positionMs = 40_000L))
            extension.trackerProgress(details.copy(positionMs = 50_000L))
        }
    }

    private companion object {
        val CINEMA_TRACK_JSON: String = """
            {
              "kind": "track",
              "id": 24715050,
              "user_id": 856062,
              "title": "Cinema (Skrillex Remix)",
              "duration": 307977,
              "policy": "ALLOW",
              "monetization_model": "NOT_APPLICABLE",
              "track_authorization": "jwt-track-auth-123",
              "secret_token": "s-secret",
              "tag_list": "dubstep",
              "permalink_url": "https://soundcloud.com/skrillex/cinema",
              "artwork_url": "https://i1.sndcdn.com/artworks-cinema-large.jpg",
              "user": { "id": 856062, "username": "Skrillex" },
              "media": {
                "transcodings": [
                  {
                    "url": "https://api-v2.soundcloud.com/media/soundcloud:tracks:24715050/uuid/stream/hls",
                    "preset": "aac_160k",
                    "quality": "sq",
                    "format": { "protocol": "hls", "mime_type": "audio/mp4; codecs=\"mp4a.40.2\"" }
                  }
                ]
              }
            }
        """.trimIndent()
    }
}
