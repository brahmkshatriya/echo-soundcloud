package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.dsl.EchoStorage
import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.DeepLinkTarget
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.EchoException
import dev.brahmkshatriya.echo.models.FeedItem
import dev.brahmkshatriya.echo.models.FeedRef
import dev.brahmkshatriya.echo.models.ImageSource
import dev.brahmkshatriya.echo.models.ItemAction
import dev.brahmkshatriya.echo.models.Playability
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.Radio
import dev.brahmkshatriya.echo.models.StreamMedia
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.artist
import dev.brahmkshatriya.echo.models.categories
import dev.brahmkshatriya.echo.models.mediaItems
import dev.brahmkshatriya.echo.models.playlist
import dev.brahmkshatriya.echo.models.track
import dev.brahmkshatriya.echo.testing.EchoTestHttpResponse
import dev.brahmkshatriya.echo.testing.EchoTestRuntime
import dev.brahmkshatriya.echo.testing.test
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

class SoundCloudExtensionTest {
    @Test
    fun discoverChartsStreamLibrarySystemPlaylistAndTrackFeedWork() = runTest(timeout = 30.seconds) {
        val requestedUrls = mutableListOf<String>()
        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                http { req ->
                    requestedUrls += req.url
                    mockCatalogResponse(req.url, req.header("Authorization"))
                }
            },
        ) {
            verifyLoggedOutDiscoverAndPlaylists()
            verifyTrackFeedShelves()
            verifyArtistProfileAndStation()
            verifyMarkdownDescriptionFormatting()
            verifyAuthenticatedLibraryAndSocial()
            verifyExpiredTokenHandling(requestedUrls)
        }

        // Cold-start with an expired token verifies client_id via tiny probe instead of scraping soundcloud.com
        val coldUrls = mutableListOf<String>()
        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                http { req ->
                    coldUrls += req.url
                    mockCatalogResponse(req.url, req.header("Authorization"))
                }
            },
        ) {
            accounts.upsert(
                account = Account(id = "999", name = "Me"),
                secrets = mapOf(SoundCloudTokenManager.AUTH_TOKEN_KEY to "expired-token"),
                replaceSecrets = true,
                select = true,
            )
            val err = assertFailsWith<EchoException> { extension.homePage() }
            assertEquals(EchoError.LoginRequired, err.error)
            assertTrue(coldUrls.any { "/tracks?ids=1" in it }, "Expected lightweight client_id probe, got: $coldUrls")
            assertTrue(coldUrls.none { it == "https://soundcloud.com" }, "Expected no soundcloud.com scrape, got: $coldUrls")
        }
    }

    private suspend fun EchoTestRuntime.verifyLoggedOutDiscoverAndPlaylists() {
        // Home has no tabs (always Discover); empty search has no tabs when logged out
        assertEquals(emptyList(), extension.homeTabs())

        // Logged-out Library & Search Feed tab require login
        val libError = assertFailsWith<EchoException> { extension.libraryPage() }
        assertEquals(EchoError.LoginRequired, libError.error)
        val feedError = assertFailsWith<EchoException> {
            extension.searchResults("", Tab("feed", "Feed"))
        }
        assertEquals(EchoError.LoginRequired, feedError.error)

        // Discover parses playlists, editorial single-playlist track section + more, and system-playlist
        val discover = extension.homePage()
        val spotlight = discover.items.filterIsInstance<FeedItem.Section>()
            .firstOrNull { it.title == "Our Editor's Latest Discoveries" }
        assertNotNull(spotlight, "Expected single-playlist spotlight rendered as Section")
        assertEquals("The Upload", spotlight.subtitle)
        assertEquals(1, spotlight.mediaItems().filterIsInstance<Track>().size)
        val moreRef = assertNotNull(spotlight.more, "Expected spotlight.more FeedRef")
        assertEquals(
            "https://soundcloud.com/soundcloud-stories/sets/the-upload",
            extension.shareUrl(moreRef),
        )
        val morePage = extension.loadFeed(moreRef)
        assertEquals(2, morePage.items.size)
        assertEquals(
            Playability.RegionLocked,
            ((morePage.items[1] as FeedItem.Media).item as Track).playability,
        )

        val trendingByGenre = discover.items.filterIsInstance<FeedItem.Section>()
            .firstOrNull { it.title == "Trending by genre" }
        assertNotNull(trendingByGenre, "Expected Trending by genre section")
        val trapPlaylist = assertNotNull(trendingByGenre.mediaItems().firstOrNull() as? Playlist, "Expected Trap system-playlist")
        assertEquals("soundcloud:system-playlists:trending-by-genre:trap", trapPlaylist.id)
        assertEquals("https://i1.sndcdn.com/artworks-trap-t500x500.jpg", (trapPlaylist.cover as? ImageSource.Url)?.url)

        // Loading a system-playlist resolves and hydrates track stubs and upgrades the cover to HD
        val loadedTrap = extension.loadPlaylist(trapPlaylist)
        assertEquals("Trap", loadedTrap.title)
        assertEquals("https://i1.sndcdn.com/artworks-trap-t1080x1080.jpg", (loadedTrap.cover as? ImageSource.Url)?.url)
        val trapTracks = extension.loadPlaylistTracks(loadedTrap)
        assertEquals(listOf("Trap Hit 1", "Trap Hit 2"), trapTracks.items.map { it.title })

        // Loading an already-hydrated feed track still upgrades its cover to 1080x1080 HD
        val loadedTrapTrack = extension.loadTrack(trapTracks.items.first())
        assertEquals("https://i1.sndcdn.com/artworks-9001-t1080x1080.jpg", (loadedTrapTrack.cover as? ImageSource.Url)?.url)

        // Deep link resolves discover/sets system-playlist URL
        val deepLink = extension.resolveLink("https://soundcloud.com/discover/sets/trending-by-genre:trap")
        val mediaTarget = assertNotNull(deepLink as? DeepLinkTarget.Media, "Expected deepLink Media target")
        assertEquals("soundcloud:system-playlists:trending-by-genre:trap", (mediaTarget.item as? Playlist)?.id)

        // Empty search query has no tabs and returns Music Charts US; non-empty query returns search tabs
        assertEquals(emptyList(), extension.searchTabs(""))
        assertEquals(listOf("all", "tracks", "users", "albums", "playlists"), extension.searchTabs("voltra").map { it.id })
        val charts = extension.searchResults("")
        assertEquals("Music Charts US", (charts.items.firstOrNull() as? FeedItem.Section)?.title)
    }

    private suspend fun EchoTestRuntime.verifyTrackFeedShelves() {
        val showcaseTrack = track("2406663504", "Stariah 2026 Showcase Mix") {
            extra("tag_list", """Stariah "Future Bass" Mix""")
        }
        val trackFeed = extension.loadTrackFeed(showcaseTrack)
        val topFans = trackFeed.items.filterIsInstance<FeedItem.Section>().firstOrNull { it.id == "top_fans" }
        assertNotNull(topFans, "Expected top_fans section, got: ${trackFeed.items.map { it.id }}")
        val topFan = assertNotNull(topFans.mediaItems().firstOrNull() as? Artist, "Expected topFan artist")
        assertEquals("1034301232", topFan.id)
        assertEquals("xxxxxX?", topFan.name)
        assertEquals("#1 · 41 plays", topFan.subtitle)

        val firstFans = trackFeed.items.filterIsInstance<FeedItem.Section>().firstOrNull { it.id == "first_fans" }
        assertNotNull(firstFans, "Expected first_fans section")
        assertEquals("Fans who played in the first 7 days", firstFans.subtitle)
        val firstFan = assertNotNull(firstFans.mediaItems().firstOrNull() as? Artist, "Expected firstFan artist")
        assertEquals("Josiah/redsin", firstFan.name)
        assertEquals("#1 · 22 plays", firstFan.subtitle)

        val relatedShelf = trackFeed.items.filterIsInstance<FeedItem.Section>().firstOrNull { it.id == "related_tracks" }
        assertNotNull(relatedShelf, "Expected related_tracks shelf")
        assertEquals("Music's Dead", relatedShelf.mediaItems().filterIsInstance<Track>().first().title)
        val relatedMore = extension.loadFeed(assertNotNull(relatedShelf.more, "Expected relatedShelf.more"))
        assertEquals(1, relatedMore.items.size)

        val playlistsShelf = trackFeed.items.filterIsInstance<FeedItem.Section>().firstOrNull { it.id == "in_playlists" }
        assertNotNull(playlistsShelf, "Expected in_playlists shelf")
        assertEquals("2026 Showcase", (playlistsShelf.mediaItems().first() as Playlist).title)
        val playlistsMore = extension.loadFeed(assertNotNull(playlistsShelf.more, "Expected playlistsShelf.more"))
        assertEquals(1, playlistsMore.items.size)

        val tagsShelf = trackFeed.items.filterIsInstance<FeedItem.Section>().firstOrNull { it.id == "track_tags" }
        assertNotNull(tagsShelf, "Expected track_tags shelf")
        assertEquals(listOf("#Stariah", "#Future Bass", "#Mix"), tagsShelf.categories().map { it.title })
        val stariahTagFeed = extension.loadFeed(assertNotNull(tagsShelf.categories().first().feed, "Expected tag feed ref"))
        assertEquals("Stariah - Only U", ((stariahTagFeed.items.first() as FeedItem.Media).item as Track).title)
    }

    private suspend fun EchoTestRuntime.verifyArtistProfileAndStation() {
        val voltra = extension.loadArtist(artist("191260243", "voltra"))
        assertTrue(ItemAction.Radio in voltra.actions, "Expected Artist to support Radio/Station action")
        assertEquals(1, voltra.banners.size)
        assertEquals(
            listOf("all", "popular", "tracks", "albums", "playlists", "reposts"),
            extension.loadArtistFeedTabs(voltra).map { it.id },
        )
        val allTab = extension.loadArtistFeed(voltra, Tab("all", "All"))
        assertTrue(
            allTab.items.filterIsInstance<FeedItem.Header>().any { it.title == "Spotlight" },
            "Expected Spotlight header in All tab",
        )
        assertTrue(
            allTab.items.filterIsInstance<FeedItem.Header>().any { it.title == "Recent" },
            "Expected Recent header in All tab",
        )
        val popularTab = extension.loadArtistFeed(voltra, Tab("popular", "Popular tracks"))
        assertEquals("LONE VOID", ((popularTab.items.first() as FeedItem.Media).item as Track).title)
        val tracksTab = extension.loadArtistFeed(voltra, Tab("tracks", "Tracks"))
        assertEquals("SNOWBLIND (VOLTRA & EMPLEXX REMIX)", ((tracksTab.items.first() as FeedItem.Media).item as Track).title)
        val albumsTab = extension.loadArtistFeed(voltra, Tab("albums", "Albums"))
        assertEquals("LUMA", ((albumsTab.items.first() as FeedItem.Media).item as Playlist).title)
        val playlistsTab = extension.loadArtistFeed(voltra, Tab("playlists", "Playlists"))
        assertEquals("Voltra Selects", ((playlistsTab.items.first() as FeedItem.Media).item as Playlist).title)
        val repostsTab = extension.loadArtistFeed(voltra, Tab("reposts", "Reposts"))
        assertEquals("Reposted Track", ((repostsTab.items.first() as FeedItem.Media).item as Track).title)

        val artistStation = extension.radioFrom(voltra)
        assertEquals("voltra Station", artistStation.title)
        val artistStationTracks = extension.loadRadioTracks(artistStation)
        assertEquals(listOf("COMPOSITE", "Station Track 2"), artistStationTracks.items.map { it.title })

        val resolvedStation = extension.resolveLink("https://soundcloud.com/discover/sets/artist-stations:191260243")
        val stationMedia = assertNotNull((resolvedStation as? DeepLinkTarget.Media)?.item as? Radio)
        assertEquals("voltra Station", stationMedia.title)

        val resolvedTag = extension.resolveLink("https://soundcloud.com/tags/future%20bass")
        assertEquals(DeepLinkTarget.Search("future bass"), resolvedTag)
    }

    private fun verifyMarkdownDescriptionFormatting() {
        val sampleDesc = """
            Subscribe: bit.ly/180kJFX
            SC: soundcloud.com/Dubstep and @soundcloud.com/culturecode
            Arranged by @snowtoucan. Contact booking@aaske.com
            [Ellie Snow Mix] 0:00 Track (Remix)* https://claws.world/discord.
            Art: @mikochaa_wu
        """.trimIndent()
        val formattedDesc = assertNotNull(formatSoundCloudDescription(sampleDesc))
        assertTrue("[bit.ly/180kJFX](https://bit.ly/180kJFX)" in formattedDesc, formattedDesc)
        assertTrue("[soundcloud.com/Dubstep](https://soundcloud.com/Dubstep)" in formattedDesc, formattedDesc)
        assertTrue("[@soundcloud.com/culturecode](https://soundcloud.com/culturecode)" in formattedDesc, formattedDesc)
        assertTrue("[@snowtoucan](https://soundcloud.com/snowtoucan)." in formattedDesc, formattedDesc)
        assertTrue("[booking@aaske.com](mailto:booking@aaske.com)" in formattedDesc, formattedDesc)
        assertTrue("""\[Ellie Snow Mix\] 0:00 Track (Remix)\*""" in formattedDesc, formattedDesc)
        assertTrue("[https://claws.world/discord](https://claws.world/discord)." in formattedDesc, formattedDesc)
        assertTrue("""[@mikochaa\_wu](https://soundcloud.com/mikochaa_wu)""" in formattedDesc, formattedDesc)

        // Markdown escaping for URL parentheses, Setext lines, and indented code blocks
        val edgeDesc = """
            Info: https://en.wikipedia.org/wiki/Dubstep_(genre)
            Title
            ---
            Heading
            ===
                indented code line
        """.trimIndent()
        val formattedEdge = assertNotNull(formatSoundCloudDescription(edgeDesc))
        assertTrue(
            """[https://en.wikipedia.org/wiki/Dubstep\_(genre)](https://en.wikipedia.org/wiki/Dubstep_%28genre%29)""" in formattedEdge,
            formattedEdge,
        )
        assertTrue("\n\\---\n" in formattedEdge, formattedEdge)
        assertTrue("\n\\===\n" in formattedEdge, formattedEdge)
        assertTrue(formattedEdge.endsWith("\nindented code line"), formattedEdge)
    }

    private suspend fun EchoTestRuntime.verifyAuthenticatedLibraryAndSocial() {
        accounts.upsert(
            account = Account(id = "999", name = "Me"),
            secrets = mapOf(SoundCloudTokenManager.AUTH_TOKEN_KEY to "test-token"),
            replaceSecrets = true,
            select = true,
        )
        assertEquals(emptyList(), extension.homeTabs())
        assertEquals(listOf("charts", "feed"), extension.searchTabs("").map { it.id })

        val authedDiscover = extension.homePage()
        assertTrue(
            authedDiscover.items.filterIsInstance<FeedItem.Section>()
                .any { it.title == "Artists to Follow" && it.mediaItems().firstOrNull() is Artist },
        )

        val authedCharts = extension.searchResults("", Tab("charts", "Charts"))
        assertEquals("Music Charts US", (authedCharts.items.firstOrNull() as? FeedItem.Section)?.title)

        val streamPage = extension.searchResults("", Tab("feed", "Feed"))
        assertEquals(2, streamPage.items.size)

        assertEquals(
            listOf("overview", "likes", "playlists", "albums", "stations", "following", "history"),
            extension.libraryTabs().map { it.id },
        )
        val libOverview = extension.libraryPage(Tab("overview", "Overview"))
        val overviewTitles = libOverview.items.filterIsInstance<FeedItem.Section>().map { it.title }
        assertEquals(
            listOf("Recently played", "Likes", "Playlists", "Albums", "Stations", "Following"),
            overviewTitles,
        )
        val recentShelf = libOverview.items.filterIsInstance<FeedItem.Section>().first()
        assertEquals(2, recentShelf.items.size, "Expected duplicate recently played context coalesced")
        val recentMore = extension.loadFeed(assertNotNull(recentShelf.more, "Expected recently played more FeedRef"))
        assertEquals(2, recentMore.items.size)

        val libLikes = extension.libraryPage(Tab("likes", "Likes"))
        val likedTrack = (libLikes.items.first() as FeedItem.Media).item as Track
        assertEquals("Liked Song", likedTrack.title)
        assertTrue(extension.isLiked(likedTrack), "Expected liked song from /me/track_likes/ids to report isLiked=true")
        val unlikedTrack = track("6102", "New Song")
        assertTrue(!extension.isLiked(unlikedTrack), "Expected unliked song to report isLiked=false")
        extension.setLiked(unlikedTrack, true)
        assertTrue(extension.isLiked(unlikedTrack), "Expected setLiked(true) to update cached like state")
        val followedArtist = artist("63", "Followed Creator")
        assertTrue(extension.isFollowing(followedArtist), "Expected followed artist from followings/ids to report true")

        val libPlaylists = extension.libraryPage(Tab("playlists", "Playlists"))
        val parsedLibPlaylists = libPlaylists.items.map { (it as FeedItem.Media).item as Playlist }
        assertEquals(listOf("My Favorites", "Trap"), parsedLibPlaylists.map { it.title })
        assertEquals(
            "https://i1.sndcdn.com/artworks-3101-t500x500.jpg",
            (parsedLibPlaylists.first().cover as? ImageSource.Url)?.url,
            "Expected coverless library playlist to hydrate first track's artwork immediately",
        )
        val libAlbums = extension.libraryPage(Tab("albums", "Albums"))
        assertEquals(
            listOf("Favorite Album"),
            libAlbums.items.map { ((it as FeedItem.Media).item as Playlist).title },
        )
        val libStations = extension.libraryPage(Tab("stations", "Stations"))
        assertEquals(
            listOf("voltra Station"),
            libStations.items.map { ((it as FeedItem.Media).item as Radio).title },
        )
        val libFollowing = extension.libraryPage(Tab("following", "Following"))
        assertEquals("Followed Creator", ((libFollowing.items.first() as FeedItem.Media).item as Artist).name)
        val libHistory = extension.libraryPage(Tab("history", "History"))
        assertEquals("Recent Song", ((libHistory.items.first() as FeedItem.Media).item as Track).title)
    }

    private suspend fun EchoTestRuntime.verifyExpiredTokenHandling(requestedUrls: MutableList<String>) {
        // Expired OAuth token prompts LoginRequired on Discover, Empty-Search Charts, Feed, and Library without scraping soundcloud.com
        requestedUrls.clear()
        accounts.putSecret(SoundCloudTokenManager.AUTH_TOKEN_KEY, "expired-token", "999")
        extension.notifyAccountChanged(Account(id = "999", name = "Me"), accounts.getSecrets("999"))
        val expiredDiscoverErr = assertFailsWith<EchoException> { extension.homePage() }
        assertEquals(EchoError.LoginRequired, expiredDiscoverErr.error)
        val expiredChartsErr = assertFailsWith<EchoException> { extension.searchResults("") }
        assertEquals(EchoError.LoginRequired, expiredChartsErr.error)
        val expiredFeedErr = assertFailsWith<EchoException> { extension.searchResults("", Tab("feed", "Feed")) }
        assertEquals(EchoError.LoginRequired, expiredFeedErr.error)
        val expiredLibErr = assertFailsWith<EchoException> { extension.libraryPage(Tab("overview", "Overview")) }
        assertEquals(EchoError.LoginRequired, expiredLibErr.error)
        assertTrue(requestedUrls.none { it == "https://soundcloud.com" })
    }

    // Opt-in live SoundCloud smoke test (also runnable via `./gradlew echoTest -PechoTestLive=true`).
    @Ignore
    @Test
    fun homeSearchStreamArtistPlaylistTrackFeedAndRadioWork() = runTest(timeout = 90.seconds) {
        soundcloud.test(start = true, configure = { configureSoundCloud() }) {
            val clientId = storage.readText(EchoStorage.StorageArea.Persistent, "client_id")
            assertNotNull(clientId, "Expected start() to discover and persist SoundCloud client_id")

            assertEquals(emptyList(), extension.homeTabs())

            val home = extension.homePage()
            assertTrue(home.items.isNotEmpty(), "Expected Discover homePage() to return shelves")

            val systemPlaylist = home.items
                .filterIsInstance<FeedItem.Section>()
                .flatMap { it.mediaItems() }
                .filterIsInstance<Playlist>()
                .firstOrNull { it.extras["kind"] == "system-playlist" }
            if (systemPlaylist != null) {
                val loadedSystem = extension.loadPlaylist(systemPlaylist)
                assertTrue(loadedSystem.title.isNotBlank())
                val sysTracks = extension.loadPlaylistTracks(loadedSystem)
                assertTrue(sysTracks.items.isNotEmpty(), "Expected hydrated tracks from system-playlist ${loadedSystem.id}")
            }

            assertEquals(emptyList(), extension.searchTabs(""))
            val charts = extension.searchResults("")
            assertTrue(charts.items.isNotEmpty(), "Expected empty search to return chart shelves")

            val resolvedSystem = extension.resolveLink("https://soundcloud.com/discover/sets/trending-by-genre:trap")
            val resolvedPlaylist = (resolvedSystem as? DeepLinkTarget.Media)?.item as? Playlist
            assertNotNull(resolvedPlaylist, "Expected discover/sets system-playlist deep link to resolve")

            val showcaseTrack = extension.loadTrack(track("2406663504", "Stariah 2026 Showcase Mix"))
            val trackFeed = extension.loadTrackFeed(showcaseTrack)
            assertTrue(trackFeed.items.any { it.id == "top_fans" }, "Expected Top Fans in live track feed, got: ${trackFeed.items.map { it.id }}")
            assertTrue(trackFeed.items.any { it.id == "first_fans" }, "Expected First Fans in live track feed, got: ${trackFeed.items.map { it.id }}")
            assertTrue(trackFeed.items.any { it.id == "related_tracks" }, "Expected Related Tracks in live track feed")
            assertTrue(trackFeed.items.any { it.id == "in_playlists" }, "Expected In Playlists in live track feed")
            val tagsShelf = trackFeed.items.filterIsInstance<FeedItem.Section>().firstOrNull { it.id == "track_tags" }
            assertNotNull(tagsShelf, "Expected Tags shelf in live track feed")
            assertTrue(tagsShelf.categories().isNotEmpty(), "Expected at least one tag chip")
            val tagFeed = extension.loadFeed(assertNotNull(tagsShelf.categories().first().feed))
            assertTrue(tagFeed.items.isNotEmpty(), "Expected tracks from live tag feed")

            val suggestions = extension.quickSearch("electronic")
            assertTrue(suggestions.isNotEmpty(), "Expected quickSearch() to return suggestions")

            val trackSearch = extension.searchResults("electronic", Tab("tracks", "Tracks"))
            val sampleTrack = assertNotNull(firstTrack(trackSearch.items), "Expected a track from search")

            val loadedTrack = extension.loadTrack(sampleTrack)
            assertTrue(loadedTrack.streamables.isNotEmpty(), "Expected loadTrack() to populate streamables")

            val resolved = extension.resolveStream(loadedTrack, loadedTrack.streamables.first())
            val httpStream = assertNotNull(resolved as? StreamMedia.Http, "Expected HTTP StreamMedia")
            assertTrue(httpStream.url.startsWith("https://"), "Expected HTTPS stream URL, got: ${httpStream.url}")

            val radio = extension.radioFrom(loadedTrack)
            val radioTracks = extension.loadRadioTracks(radio)
            assertTrue(radioTracks.items.isNotEmpty(), "Expected radio tracks")

            val playlistSearch = extension.searchResults("electronic", Tab("playlists", "Playlists"))
            val samplePlaylist = assertNotNull(firstPlaylist(playlistSearch.items), "Expected a playlist from search")
            val loadedPlaylist = extension.loadPlaylist(samplePlaylist)
            assertTrue(loadedPlaylist.title.isNotBlank())
            val playlistTracks = extension.loadPlaylistTracks(loadedPlaylist)
            assertTrue(playlistTracks.items.isNotEmpty(), "Expected tracks from playlist")

            val artistSearch = extension.searchResults("electronic", Tab("users", "Users"))
            assertNotNull(firstArtist(artistSearch.items), "Expected an artist from search")

            val voltraArtist = extension.loadArtist(artist("191260243", "voltra"))
            assertTrue(voltraArtist.name.isNotBlank())
            assertTrue(ItemAction.Radio in voltraArtist.actions, "Expected live artist to expose Radio action")
            assertEquals(
                listOf("all", "popular", "tracks", "albums", "playlists", "reposts"),
                extension.loadArtistFeedTabs(voltraArtist).map { it.id },
            )
            val voltraAll = extension.loadArtistFeed(voltraArtist, Tab("all", "All"))
            assertTrue(voltraAll.items.isNotEmpty(), "Expected items in live artist All tab")
            val voltraPopular = extension.loadArtistFeed(voltraArtist, Tab("popular", "Popular tracks"))
            assertTrue(voltraPopular.items.isNotEmpty(), "Expected items in live artist Popular tracks tab")
            val voltraAlbums = extension.loadArtistFeed(voltraArtist, Tab("albums", "Albums"))
            assertTrue(voltraAlbums.items.isNotEmpty(), "Expected items in live artist Albums tab")
            val voltraReposts = extension.loadArtistFeed(voltraArtist, Tab("reposts", "Reposts"))
            assertTrue(voltraReposts.items.isNotEmpty(), "Expected items in live artist Reposts tab")
            val voltraStation = extension.radioFrom(voltraArtist)
            val voltraStationTracks = extension.loadRadioTracks(voltraStation)
            assertTrue(voltraStationTracks.items.isNotEmpty(), "Expected tracks from live artist station")
            val resolvedStation = extension.resolveLink("https://soundcloud.com/discover/sets/artist-stations:191260243")
            assertNotNull((resolvedStation as? DeepLinkTarget.Media)?.item as? Radio, "Expected artist station deep link to resolve as Radio")
        }
    }

    @Test
    fun recentlyPlayedAndHistoryCoalesceDuplicateItems() = runTest {
        val playbackItem1 = mockSystemPlaylistJson(
            urn = "soundcloud:system-playlists:playback:2022:1",
            title = "Your 2022 Playback",
            shortDescription = "Made for Vump",
            calculatedArtworkUrl = "https://i1.sndcdn.com/artworks-pb2022-large.jpg",
            permalinkUrl = "https://soundcloud.com/discover/sets/your-2022-playback",
        )
        val playbackItem2 = mockSystemPlaylistJson(
            urn = "soundcloud:system-playlists:playback:2022:2",
            title = "Your 2022 Playback",
            shortDescription = "Made for Vump",
            calculatedArtworkUrl = "https://i1.sndcdn.com/artworks-pb2022-large.jpg",
        )
        val trackA = buildJsonObject { put("track", mockTrackJson(id = 101, title = "Track A", userId = 1, username = "Artist", duration = 120_000)) }
        val trackB = buildJsonObject { put("track", mockTrackJson(id = 102, title = "Track B", userId = 2, username = "Artist 2", duration = 140_000)) }
        val dubstepPlaylist = mockPlaylistJson(id = 888, title = "Dubstep Favorites", userId = 9, username = "Vump", artworkUrl = "https://i1.sndcdn.com/artworks-888-large.jpg")
        val discoverResponse = jsonResponse(
            mockCollectionJson(
                mockSelectionJson("soundcloud:selections:recently-played", "Recently Played", playbackItem1, playbackItem1, playbackItem2, dubstepPlaylist),
            ),
        )
        val historyResponse = jsonResponse(mockCollectionJson(trackA, trackA, trackB, trackA))

        fun handleCoalesceHttp(url: String) = when {
            url.contains("/tracks?ids=1") -> jsonResponse("[]")
            url.contains("/mixed-selections") -> discoverResponse
            url.contains("/me/play-history/tracks") -> historyResponse
            else -> emptyCollectionResponse()
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                http { req -> handleCoalesceHttp(req.url) }
            },
        ) {
            accounts.upsert(
                account = Account(id = "999", name = "Vump"),
                secrets = mapOf(SoundCloudTokenManager.AUTH_TOKEN_KEY to "valid-token"),
                replaceSecrets = true,
                select = true,
            )

            val discover = extension.homePage()
            val recent = assertNotNull(
                discover.items.filterIsInstance<FeedItem.Section>().firstOrNull { it.title == "Recently Played" },
            )
            assertEquals(listOf("Your 2022 Playback", "Dubstep Favorites"), recent.mediaItems().map { it.title })

            val history = extension.libraryPage(Tab("history", "History"))
            val historyTracks = history.items.filterIsInstance<FeedItem.Media>().map { it.item.title }
            assertEquals(listOf("Track A", "Track B"), historyTracks)
        }
    }

    @Test
    fun loadTrackPopulatesIsrcAndExplicitFromPublisherMetadata() = runTest {
        val trackJson = buildJsonObject {
            put("kind", JsonPrimitive("track"))
            put("id", JsonPrimitive(99001))
            put("title", JsonPrimitive("Explicit Track"))
            put("duration", JsonPrimitive(210_000))
            put("policy", JsonPrimitive("ALLOW"))
            put("tag_list", JsonPrimitive("electronic"))
            put("track_authorization", JsonPrimitive("auth-token"))
            put(
                "publisher_metadata",
                buildJsonObject {
                    put("isrc", JsonPrimitive("USUG12345678"))
                    put("explicit", JsonPrimitive(true))
                },
            )
            put(
                "user",
                buildJsonObject {
                    put("id", JsonPrimitive(42))
                    put("username", JsonPrimitive("Producer"))
                },
            )
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                http { req ->
                    if (req.url.contains("/tracks/99001")) jsonResponse(trackJson) else emptyCollectionResponse()
                }
            },
        ) {
            val loaded = extension.loadTrack(track("99001", "Explicit Track"))
            assertEquals("USUG12345678", loaded.isrc)
            assertTrue(loaded.isExplicit)
        }
    }

    @Test
    fun shortLinkHtmlCanonicalOgUrlCustomSchemesAndTagDecodingWork() = runTest {
        val seenUrls = mutableListOf<String>()

        fun handleHttp(url: String): EchoTestHttpResponse {
            seenUrls += url
            return when {
                url == "https://on.soundcloud.com/canonical" -> htmlResponse(
                    """<html><head><link href="https://soundcloud.com/artist/canonical-song" rel="canonical"></head></html>""",
                )
                url == "https://on.soundcloud.com/ogonly" -> htmlResponse(
                    """<html><head><meta property="og:url" content="https://m.soundcloud.com/artist/og-song"></head></html>""",
                )
                url == "https://on.soundcloud.com/evil" -> htmlResponse(
                    """<html><head><link rel="canonical" href="https://evil.example/phish"></head></html>""",
                )
                url.contains("/resolve?url=") && url.contains("canonical-song") -> jsonResponse(
                    mockTrackJson(id = 401, title = "Canonical Song", userId = 1, username = "Artist"),
                )
                url.contains("/resolve?url=") && url.contains("og-song") -> jsonResponse(
                    mockTrackJson(id = 402, title = "OG Song", userId = 1, username = "Artist"),
                )
                url.contains("/tracks/555?") -> jsonResponse(
                    mockTrackJson(id = 555, title = "Sound Scheme Track", userId = 2, username = "Creator"),
                )
                url.contains("/tracks/999?") -> jsonResponse("""{"error":"not_found"}""", statusCode = 404)
                else -> jsonResponse("""{}""", statusCode = 404)
            }
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                http { req -> handleHttp(req.url) }
            },
        ) {
            val canonicalTarget = extension.resolveLink("https://on.soundcloud.com/canonical")
            assertEquals("Canonical Song", ((canonicalTarget as? DeepLinkTarget.Media)?.item as? Track)?.title)

            val ogTarget = extension.resolveLink("https://on.soundcloud.com/ogonly")
            assertEquals("OG Song", ((ogTarget as? DeepLinkTarget.Media)?.item as? Track)?.title)

            val evilTarget = extension.resolveLink("https://on.soundcloud.com/evil")
            assertNull(evilTarget)
            assertTrue(seenUrls.none { "evil.example" in it }, "Evil canonical host must never be forwarded to /resolve")

            val soundSlashTarget = extension.resolveLink("soundcloud://sounds/555")
            assertEquals("Sound Scheme Track", ((soundSlashTarget as? DeepLinkTarget.Media)?.item as? Track)?.title)

            seenUrls.clear()
            assertNull(extension.resolveLink("soundcloud://tracks:999"))
            assertTrue(seenUrls.none { "/resolve?" in it }, "404 custom scheme ID must not fall through to /resolve")

            assertEquals(DeepLinkTarget.Search("synth wave"), extension.resolveLink("soundcloud://search?q=synth+wave"))
            assertEquals(DeepLinkTarget.Search("r+b"), extension.resolveLink("https://soundcloud.com/tags/r+b"))
        }
    }

    @Test
    fun resolveLinkParsesTimestampFragmentsAndQueryParamsIntoTrackStartMs() = runTest {
        val seenResolveUrls = mutableListOf<String>()

        fun handleHttp(url: String): EchoTestHttpResponse {
            if ("/resolve?url=" in url) seenResolveUrls += url
            return when {
                url == "https://on.soundcloud.com/tslink" -> htmlResponse(
                    """<html><head><link href="https://soundcloud.com/artist/ts-song" rel="canonical"></head></html>""",
                )
                url.contains("/resolve?url=") && url.contains("ts-song") -> jsonResponse(
                    mockTrackJson(id = 601, title = "Timestamp Song", userId = 1, username = "Artist", duration = 240_000L),
                )
                url.contains("/tracks/602?") -> jsonResponse(
                    mockTrackJson(id = 602, title = "Custom Scheme Song", userId = 1, username = "Artist", duration = 240_000L),
                )
                else -> jsonResponse("""{}""", statusCode = 404)
            }
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                http { req -> handleHttp(req.url) }
            },
        ) {
            val colonTarget = extension.resolveLink("https://soundcloud.com/artist/ts-song#t=1:23")
            val colonTrack = (colonTarget as? DeepLinkTarget.Media)?.item as? Track
            assertEquals(83_000L, colonTrack?.playedDurationMs)
            assertTrue(
                "#" !in seenResolveUrls.last() && "%23" !in seenResolveUrls.last(),
                "Fragment must be stripped before calling /resolve",
            )

            val fractionalTarget = extension.resolveLink("https://soundcloud.com/artist/ts-song#t=0:12.5")
            assertEquals(12_500L, ((fractionalTarget as? DeepLinkTarget.Media)?.item as? Track)?.playedDurationMs)

            val hmsTarget = extension.resolveLink("https://soundcloud.com/artist/ts-song#t=0:02:05")
            assertEquals(125_000L, ((hmsTarget as? DeepLinkTarget.Media)?.item as? Track)?.playedDurationMs)

            val unitTarget = extension.resolveLink("https://soundcloud.com/artist/ts-song#t=1m30s")
            assertEquals(90_000L, ((unitTarget as? DeepLinkTarget.Media)?.item as? Track)?.playedDurationMs)

            val queryTarget = extension.resolveLink("https://soundcloud.com/artist/ts-song?in=artist/sets/mix&t=45s")
            assertEquals(45_000L, ((queryTarget as? DeepLinkTarget.Media)?.item as? Track)?.playedDurationMs)

            val shortLinkTarget = extension.resolveLink("https://on.soundcloud.com/tslink#t=2:00")
            assertEquals(120_000L, ((shortLinkTarget as? DeepLinkTarget.Media)?.item as? Track)?.playedDurationMs)

            val customSchemeTarget = extension.resolveLink("soundcloud://tracks/602#t=35")
            assertEquals(35_000L, ((customSchemeTarget as? DeepLinkTarget.Media)?.item as? Track)?.playedDurationMs)

            val zeroTarget = extension.resolveLink("https://soundcloud.com/artist/ts-song#t=0:00")
            assertNull(((zeroTarget as? DeepLinkTarget.Media)?.item as? Track)?.playedDurationMs)

            val pastEndTarget = extension.resolveLink("https://soundcloud.com/artist/ts-song#t=10:00")
            assertNull(((pastEndTarget as? DeepLinkTarget.Media)?.item as? Track)?.playedDurationMs)

            val invalidTarget = extension.resolveLink("https://soundcloud.com/artist/ts-song#t=not-a-time")
            assertNull(((invalidTarget as? DeepLinkTarget.Media)?.item as? Track)?.playedDurationMs)

            val loaded = extension.loadTrack(track("602", "Custom Scheme Song") { playedDurationMs = 35_000L })
            assertEquals(35_000L, loaded.playedDurationMs)
        }
    }

    @Test
    fun selfArtistOmitsFollowActionAndRejectsSelfFollowWhileOtherArtistsKeepFollow() = runTest {
        val seenFollowRequests = mutableListOf<String>()
        val account = Account(id = "999", name = "SelfUser", subtitle = "self@example.com")

        fun handleHttp(url: String): EchoTestHttpResponse {
            if ("followings" in url) seenFollowRequests += url
            return when {
                url.contains("/users/999?") -> jsonResponse(
                    mockUserJson(id = 999, username = "SelfUser", followersCount = 12_345L),
                )
                url.contains("/users/63?") -> jsonResponse(
                    mockUserJson(id = 63, username = "OtherCreator", followersCount = 1L),
                )
                else -> jsonResponse("""{}""", statusCode = 404)
            }
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                http { req -> handleHttp(req.url) }
            },
        ) {
            accounts.upsert(
                account = account,
                secrets = mapOf(SoundCloudTokenManager.AUTH_TOKEN_KEY to "valid-self-token"),
                replaceSecrets = true,
                select = true,
            )

            val selfArtist = extension.loadArtist(artist("999", "SelfUser"))
            assertTrue(ItemAction.Follow !in selfArtist.actions, "Self profile must not expose ItemAction.Follow")
            assertTrue(ItemAction.Share in selfArtist.actions)
            assertEquals("12.3K followers", selfArtist.subtitle)
            assertEquals(12_345L, extension.followCount(selfArtist))
            assertTrue(!extension.isFollowing(selfArtist))
            assertTrue(seenFollowRequests.isEmpty(), "isFollowing(self) must not query followings/ids")

            val err = assertFailsWith<EchoException> {
                extension.setFollowing(selfArtist, true)
            }
            assertEquals("cannot-follow-self", (err.error as? EchoError.Custom)?.code)
            assertTrue(seenFollowRequests.isEmpty(), "setFollowing(self) must not send mutation request")

            val otherArtist = extension.loadArtist(artist("63", "OtherCreator"))
            assertTrue(ItemAction.Follow in otherArtist.actions, "Other artists must keep ItemAction.Follow")
            assertEquals("1 follower", otherArtist.subtitle)
        }
    }

    @Test
    fun encryptedHlsFilteredDistinctBitratesAndProgressiveFallbackFormat() = runTest {
        val transcodings = buildJsonArray {
            add(mockTranscodingJson("https://api-v2.soundcloud.com/media/1/ctr/stream/hls", "ctr-encrypted-hls", "aac_160k", "sq", "audio/mp4"))
            add(mockTranscodingJson("https://api-v2.soundcloud.com/media/1/cbc/stream/hls", "cbc-encrypted-hls", "aac_160k", "sq", "audio/mp4"))
            add(mockTranscodingJson("https://api-v2.soundcloud.com/media/1/opus/stream/hls", "hls", "opus_0_0", "sq", "audio/ogg; codecs=\"opus\""))
            add(mockTranscodingJson("https://api-v2.soundcloud.com/media/1/aac96/stream/hls", "hls", "aac_96k", "sq", "audio/mp4"))
            add(mockTranscodingJson("https://api-v2.soundcloud.com/media/1/aac160/stream/hls", "hls", "aac_160k", "sq", "audio/mp4"))
            add(mockTranscodingJson("https://api-v2.soundcloud.com/media/1/mp3/stream/progressive", "progressive", "mp3_0_0", "sq", "audio/mpeg"))
        }
        val trackJson = buildJsonObject {
            put("kind", JsonPrimitive("track"))
            put("id", JsonPrimitive(707))
            put("title", JsonPrimitive("Multi Codec Track"))
            put("duration", JsonPrimitive(200_000))
            put("policy", JsonPrimitive("ALLOW"))
            put("track_authorization", JsonPrimitive("ta-707"))
            put("tag_list", JsonPrimitive("electronic"))
            put("user", buildJsonObject { put("id", JsonPrimitive(1)); put("username", JsonPrimitive("Producer")) })
            put("media", buildJsonObject { put("transcodings", transcodings) })
        }

        val seenUrls = mutableListOf<String>()
        fun handleHttp(url: String): EchoTestHttpResponse {
            seenUrls += url
            return when {
                url.contains("/tracks/707") -> jsonResponse(trackJson)
                url.contains("/media/1/mp3/stream/progressive") -> jsonResponse(
                    """{"url":"https://cf-media.sndcdn.com/track-707.mp3"}""",
                )
                url.contains("/media/1/") -> jsonResponse("""{"error":"unavailable"}""", statusCode = 404)
                else -> emptyCollectionResponse()
            }
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                http { req -> handleHttp(req.url) }
            },
        ) {
            val loaded = extension.loadTrack(track("707", "Multi Codec Track"))
            assertEquals(
                listOf("aac_160k", "mp3_0_0", "aac_96k", "opus_0_0"),
                loaded.streamables.map { it.extras["preset"] },
            )
            assertEquals(listOf(160, 128, 96, 64), loaded.streamables.map { it.bitrate })

            // Failing HLS stream falls back to progressive MP3 and MUST be classified Progressive, not HLS
            val resolved = extension.resolveStream(loaded, loaded.streamables.first())
            val httpMedia = assertIs<StreamMedia.Http>(resolved)
            assertEquals("https://cf-media.sndcdn.com/track-707.mp3", httpMedia.url)
            assertEquals(StreamMedia.Http.Format.Progressive, httpMedia.format)
            assertTrue(
                seenUrls.none { it == SoundCloudApi.WEB_HOME_URL || "sndcdn.com/assets/" in it },
                "404 transcoding must not scrape soundcloud.com/assets to refresh client_id: $seenUrls",
            )
            assertEquals(
                1,
                seenUrls.count { "/media/1/aac160/stream/hls" in it },
                "Dead 404 transcoding should not be retried with unchanged track_authorization: $seenUrls",
            )
        }
    }

    @Test
    fun privatePlaylistSecretTokenPaginationTerminationArtistDedupAndRadioGuard() = runTest {
        var playlistFetches = 0
        val seenPlaylistUrls = mutableListOf<String>()

        val privatePlaylistJson = buildJsonObject {
            put("kind", JsonPrimitive("playlist"))
            put("id", JsonPrimitive(4040))
            put("title", JsonPrimitive("Secret Mix"))
            put("sharing", JsonPrimitive("private"))
            put("secret_token", JsonPrimitive("s-priv123"))
            put("user", buildJsonObject { put("id", JsonPrimitive(9)); put("username", JsonPrimitive("Owner")) })
            put(
                "tracks",
                buildJsonArray {
                    add(mockTrackJson(id = 4041, title = "Secret Track 1", userId = 9, username = "Owner"))
                },
            )
        }

        fun handleHttp(url: String): EchoTestHttpResponse = when {
            url.contains("/playlists/4040") -> {
                playlistFetches++
                seenPlaylistUrls += url
                jsonResponse(privatePlaylistJson)
            }
            url.contains("/me/library/all") && url.contains("cursor-fail") -> jsonResponse("{}", statusCode = 500)
            url.contains("/me/library/all") && url.contains("cursor-loop") -> jsonResponse(
                mockCollectionJson(
                    buildJsonObject {
                        put("type", JsonPrimitive("playlist"))
                        put("playlist", mockPlaylistJson(id = 501, title = "Loop PL", userId = 1, username = "U"))
                    },
                    nextHref = url,
                ),
            )
            url.contains("/users/50/spotlight") -> jsonResponse(
                mockCollectionJson(mockTrackJson(id = 901, title = "Pinned Track", userId = 50, username = "Artist")),
            )
            url.contains("/stream/users/50") -> jsonResponse(
                mockCollectionJson(
                    buildJsonObject {
                        put("type", JsonPrimitive("track"))
                        put("track", mockTrackJson(id = 901, title = "Pinned Track", userId = 50, username = "Artist"))
                    },
                    buildJsonObject {
                        put("type", JsonPrimitive("track"))
                        put("track", mockTrackJson(id = 902, title = "Newer Track", userId = 50, username = "Artist"))
                    },
                ),
            )
            else -> emptyCollectionResponse()
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                account(
                    account = Account(id = "999", name = "User"),
                    secrets = mapOf(SoundCloudTokenManager.AUTH_TOKEN_KEY to "valid-token"),
                )
                http { req -> handleHttp(req.url) }
            },
        ) {
            extension.notifyAccountChanged(Account(id = "999", name = "User"), accounts.getSecrets("999"))

            // Private playlist preserves secret_token and reuses freshly cached tracks on immediate page-0 load
            val stub = playlist("4040", "Secret Mix") { extra("secret_token", "s-priv123") }
            val loaded = extension.loadPlaylist(stub)
            assertEquals("s-priv123", loaded.extras["secret_token"])
            val tracks = extension.loadPlaylistTracks(loaded)
            assertEquals(listOf("Secret Track 1"), tracks.items.map { it.title })
            assertEquals(1, playlistFetches, "Immediate loadPlaylistTracks(cursor=null) should reuse fresh cache")
            assertTrue("secret_token=s-priv123" in seenPlaylistUrls.single(), seenPlaylistUrls.single())

            // Failed cursor terminates pagination instead of looping the same cursor
            val failedPage = extension.libraryPage(
                Tab("playlists", "Playlists"),
                cursor = "https://api-v2.soundcloud.com/me/library/all?cursor-fail=1",
            )
            assertEquals(emptyList(), failedPage.items)
            assertNull(failedPage.nextCursor)

            // Self-referencing next_href terminates pagination cleanly
            val loopPage = extension.libraryPage(
                Tab("playlists", "Playlists"),
                cursor = "https://api-v2.soundcloud.com/me/library/all?cursor-loop=1&client_id=${SoundCloudApi.DEFAULT_CLIENT_ID}",
            )
            assertEquals(1, loopPage.items.size)
            assertNull(loopPage.nextCursor)

            // Artist All tab deduplicates spotlight items from recent stream
            val artistAll = extension.loadArtistFeed(artist("50", "Artist"), Tab("all", "All"))
            val mediaIds = artistAll.items.filterIsInstance<FeedItem.Media>().map { it.item.id }
            assertEquals(listOf("901", "902"), mediaIds)

            // Unsupported Actionable type in radioFrom throws EchoError.NotSupported
            val radioErr = assertFailsWith<EchoException> {
                extension.radioFrom(FeedRef(id = "tag:dubstep", title = "#dubstep"))
            }
            assertEquals(EchoError.NotSupported, radioErr.error)
        }
    }

    private fun mockTranscodingJson(
        url: String,
        protocol: String,
        preset: String,
        quality: String,
        mimeType: String,
    ) = buildJsonObject {
        put("url", JsonPrimitive(url))
        put("preset", JsonPrimitive(preset))
        put("quality", JsonPrimitive(quality))
        put(
            "format",
            buildJsonObject {
                put("protocol", JsonPrimitive(protocol))
                put("mime_type", JsonPrimitive(mimeType))
            },
        )
    }
}
