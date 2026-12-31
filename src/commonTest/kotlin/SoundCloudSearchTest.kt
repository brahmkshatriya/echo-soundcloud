package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.Artist
import dev.brahmkshatriya.echo.models.FeedFilter
import dev.brahmkshatriya.echo.models.FeedFilterGroup
import dev.brahmkshatriya.echo.models.FeedItem
import dev.brahmkshatriya.echo.models.FeedQuery
import dev.brahmkshatriya.echo.models.Playlist
import dev.brahmkshatriya.echo.models.QuickSearchItem
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.Track
import dev.brahmkshatriya.echo.models.track
import dev.brahmkshatriya.echo.testing.EchoTestHttpResponse
import dev.brahmkshatriya.echo.testing.test
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonArray

class SoundCloudSearchTest {
    @Test
    fun quickSearchIncludesMatchingAccountShortcutsBeforeQuerySuggestions() = runTest {
        var shortcutFetchCount = 0

        val likedTracksCollection = mockCollectionJson(
            mockTrackJson(id = 101, title = "Skrillex & Habstrakt - Chicken Soup", userId = 10, username = "Skrillex"),
            mockTrackJson(id = 102, title = "Dillon Francis & Skrillex - Bun Up The Dance", userId = 11, username = "Dillon Francis"),
            mockTrackJson(id = 103, title = "Skrillex - Third Match", userId = 10, username = "Skrillex"),
            mockTrackJson(id = 104, title = "Unrelated Track", userId = 12, username = "Other"),
        )

        fun handleShortcutHttp(url: String): EchoTestHttpResponse = when {
            url.contains("/tracks?ids=1") -> jsonResponse("[]")
            url.contains("/me/shortcuts/followings") -> {
                shortcutFetchCount++
                jsonResponse(mockCollectionJson(mockUserJson(id = 10, username = "Skrillex")))
            }
            url.contains("/me/shortcuts/track-likes") -> {
                shortcutFetchCount++
                jsonResponse(likedTracksCollection)
            }
            url.contains("/me/shortcuts/own-tracks") || url.contains("/me/library/all") -> {
                shortcutFetchCount++
                emptyCollectionResponse()
            }
            url.contains("/search/queries") -> jsonResponse(
                """{"collection":[{"output":"skrillex live"},{"output":"skrillex set"}]}""",
            )
            else -> emptyCollectionResponse()
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                account(
                    account = Account(id = "111111", name = "Vump"),
                    secrets = mapOf(SoundCloudTokenManager.AUTH_TOKEN_KEY to "token-account-a"),
                )
                http { req -> handleShortcutHttp(req.url) }
            },
        ) {
            extension.notifyAccountChanged(Account(id = "111111", name = "Vump"), accounts.getSecrets("111111"))

            val first = extension.quickSearch("skrillex")
            val mediaTitles = first.filterIsInstance<QuickSearchItem.Media>().map { it.item.title }
            val queries = first.filterIsInstance<QuickSearchItem.Query>().map { it.query }
            assertEquals(
                listOf(
                    "Skrillex",
                    "Skrillex & Habstrakt - Chicken Soup",
                    "Dillon Francis & Skrillex - Bun Up The Dance",
                ),
                mediaTitles,
            )
            assertEquals(listOf("skrillex live", "skrillex set"), queries)
            assertEquals(4, shortcutFetchCount, "Expected shortcut collections fetched once")

            // Second keystroke reuses cached shortcuts without refetching
            val second = extension.quickSearch("chicken")
            assertEquals(
                listOf("Skrillex & Habstrakt - Chicken Soup"),
                second.filterIsInstance<QuickSearchItem.Media>().map { it.item.title },
            )
            assertEquals(4, shortcutFetchCount, "Expected cached shortcuts reused on subsequent keystrokes")
        }
    }

    @Test
    fun quickSearchParsesLightweightShortcutsWithoutUserAndSkipsCachingFailures() = runTest {
        var shortcutAttempt = 0

        fun handleLightweightHttp(url: String): EchoTestHttpResponse {
            if (url.contains("/tracks?ids=1")) return jsonResponse("[]")
            if (url.contains("/search/queries")) {
                return jsonResponse("""{"collection":[{"output":"skrillex live"}]}""")
            }
            if (!url.contains("/me/shortcuts/") && !url.contains("/me/library/all")) {
                return emptyCollectionResponse()
            }
            assertFalse(
                url.contains("/me/shortcuts/") && url.contains("limit="),
                "Shortcut endpoints should not pass a limit parameter: $url",
            )
            if (shortcutAttempt == 0) return jsonResponse("{}", statusCode = 500)
            return when {
                url.contains("/me/shortcuts/track-likes") -> jsonResponse(
                    """
                    {
                      "collection": [
                        {"urn":"soundcloud:tracks:501","title":"Skrillex & Habstrakt - Chicken Soup","artwork_url":"https://i1.sndcdn.com/artworks-1-large.jpg","permalink_url":"https://soundcloud.com/skrillex/chicken-soup"},
                        {"id":502,"title":"Dillon Francis & Skrillex - Bun Up The Dance","artwork_url":"https://i1.sndcdn.com/artworks-2-large.jpg"}
                      ]
                    }
                    """.trimIndent(),
                )
                url.contains("/me/shortcuts/followings") -> jsonResponse(
                    """{"collection":[{"urn":"soundcloud:users:77","username":"Skrillex","avatar_url":"https://i1.sndcdn.com/avatars-77-large.jpg"}]}""",
                )
                else -> emptyCollectionResponse()
            }
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                account(
                    account = Account(id = "111111", name = "Vump"),
                    secrets = mapOf(SoundCloudTokenManager.AUTH_TOKEN_KEY to "token-account-a"),
                )
                http { req -> handleLightweightHttp(req.url) }
            },
        ) {
            extension.notifyAccountChanged(Account(id = "111111", name = "Vump"), accounts.getSecrets("111111"))

            // First call fails all shortcut requests -> should return queries and NOT poison cache
            val first = extension.quickSearch("skrillex")
            assertEquals(emptyList(), first.filterIsInstance<QuickSearchItem.Media>())
            assertEquals(listOf("skrillex live"), first.filterIsInstance<QuickSearchItem.Query>().map { it.query })

            // Second call succeeds -> parses lightweight shortcuts without user/kind fields
            shortcutAttempt = 1
            val second = extension.quickSearch("skrillex")
            val mediaItems = second.filterIsInstance<QuickSearchItem.Media>().map { it.item }
            assertEquals(listOf("77", "501", "502"), mediaItems.map { it.id })
            assertEquals(
                listOf(
                    "Skrillex",
                    "Skrillex & Habstrakt - Chicken Soup",
                    "Dillon Francis & Skrillex - Bun Up The Dance",
                ),
                mediaItems.map { it.title },
            )
        }
    }

    @Test
    fun searchSupportsUniversalAllTabAlbumsPlaylistsAndInlineFacetFilters() = runTest {
        val seenUrls = mutableListOf<String>()
        val skrillexUser = mockUserJson(id = 10, username = "Skrillex", followersCount = 6_720_000)
        val skrillexTrack = mockTrackJson(id = 1001, title = "My Name Is Skrillex", userId = 10, username = "Skrillex", duration = 271_000)
        val somaAlbum = mockPlaylistJson(id = 2001, title = "SOMA", userId = 10, username = "Skrillex", artworkUrl = "https://i1.sndcdn.com/soma-large.jpg", isAlbum = true)
        val dgtcPlaylist = mockPlaylistJson(id = 3001, title = "Don't Get Too Close", userId = 10, username = "Skrillex", artworkUrl = "https://i1.sndcdn.com/dgtc-large.jpg", isAlbum = false)

        fun handleSearchHttp(url: String): EchoTestHttpResponse = when {
            url.contains("/search/tracks?") && url.contains("offset=500") -> jsonResponse(
                mockCollectionJson(nextHref = "https://api-v2.soundcloud.com/search/tracks?q=skrillex&offset=520"),
            )
            url.contains("/search/tracks?") -> jsonResponse(
                mockCollectionJson(
                    skrillexTrack,
                    nextHref = "https://api-v2.soundcloud.com/search/tracks?q=skrillex&offset=500",
                    facets = buildJsonArray {
                        add(mockFacetGroupJson("genre", MockFacetOption("dubstep", 44_174), MockFacetOption("dance & edm", 22_032)))
                    },
                ),
            )
            url.contains("/search/users?") -> jsonResponse(
                mockCollectionJson(
                    skrillexUser,
                    facets = buildJsonArray {
                        add(mockFacetGroupJson("place", MockFacetOption("los angeles", 33), MockFacetOption("la", 4)))
                    },
                ),
            )
            url.contains("/search/albums?") -> jsonResponse(
                mockCollectionJson(
                    somaAlbum,
                    facets = buildJsonArray {
                        add(mockFacetGroupJson("genre", MockFacetOption("edm", 40), MockFacetOption("dubstep", 615)))
                    },
                ),
            )
            url.contains("/search/playlists_without_albums?") -> jsonResponse(
                mockCollectionJson(
                    dgtcPlaylist,
                    facets = buildJsonArray {
                        add(mockFacetGroupJson("genre", MockFacetOption("electronic", 2_334)))
                    },
                ),
            )
            url.contains("/search?") -> jsonResponse(
                mockCollectionJson(
                    skrillexUser,
                    somaAlbum,
                    skrillexTrack,
                    nextHref = "https://api-v2.soundcloud.com/search?q=skrillex&offset=20",
                ),
            )
            else -> emptyCollectionResponse()
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                http { req ->
                    seenUrls += req.url
                    handleSearchHttp(req.url)
                }
            },
        ) {
            assertEquals(
                listOf("All", "Tracks", "People", "Albums", "Playlists"),
                extension.searchTabs("skrillex").map { it.title },
            )

            // Universal "All" tab uses /search and preserves mixed relevance order
            val allPage = extension.searchResults("skrillex", Tab("all", "All"))
            val allMedia = allPage.items.map { (it as FeedItem.Media).item }
            assertEquals(listOf("Skrillex", "SOMA", "My Name Is Skrillex"), allMedia.map { it.title })
            assertTrue(allMedia[0] is Artist)
            assertTrue(allMedia[1] is Playlist)
            assertTrue(allMedia[2] is Track)

            // Tracks tab exposes inline # Tag chips + Added/Length/License groups in Filter sheet
            val tracksPage = extension.searchResults("skrillex", Tab("tracks", "Tracks"))
            assertEquals(listOf("My Name Is Skrillex"), tracksPage.items.map { (it as FeedItem.Media).item.title })
            val trackFilter = assertNotNull(tracksPage.buttons?.filter as? FeedFilter.Custom)
            val tagGroup = assertNotNull(trackFilter.groups.firstOrNull { it.id == "tag" } as? FeedFilterGroup.Single)
            assertTrue(tagGroup.inline, "Expected Tracks tag group to be inline")
            assertEquals(listOf("# Dubstep", "# Dance & edm"), tagGroup.options.map { it.title })
            assertEquals(listOf("tag", "created_at", "duration", "license"), trackFilter.groups.map { it.id })

            // Applying custom filters routes via dynamicFeed and preserves base chips (buttons = null)
            val appliedFilters = mapOf(
                "tag" to listOf("dubstep"),
                "created_at" to listOf("last_month"),
                "duration" to listOf("medium"),
                "license" to listOf("to_share"),
            )
            val filteredRef = assertNotNull(trackFilter.feed).copy(query = FeedQuery(filters = appliedFilters))
            val filteredPage = extension.loadFeed(filteredRef)
            assertEquals(null, filteredPage.buttons, "Filtered responses should omit buttons so base facet chips stay intact")
            val filterUrl = seenUrls.last()
            assertTrue("filter.genre_or_tag=dubstep" in filterUrl, filterUrl)
            assertTrue("filter.created_at=last_month" in filterUrl, filterUrl)
            assertTrue("filter.duration=medium" in filterUrl, filterUrl)
            assertTrue("filter.license=to_share" in filterUrl, filterUrl)

            // Empty collection at high offset clears nextCursor even when SoundCloud returns next_href
            val emptyTailPage = extension.searchResults("skrillex", Tab("tracks", "Tracks"), cursor = tracksPage.nextCursor)
            assertEquals(emptyList(), emptyTailPage.items)
            assertEquals(null, emptyTailPage.nextCursor)

            // People tab exposes inline Location chips and applies filter.place
            val peoplePage = extension.searchResults("skrillex", Tab("users", "People"))
            val peopleFilter = assertNotNull(peoplePage.buttons?.filter as? FeedFilter.Custom)
            val placeGroup = assertNotNull(peopleFilter.groups.single() as? FeedFilterGroup.Single)
            assertTrue(placeGroup.inline)
            assertEquals(listOf("Los Angeles", "LA"), placeGroup.options.map { it.title })
            extension.loadFeed(assertNotNull(peopleFilter.feed).copy(query = FeedQuery(filters = mapOf("place" to listOf("los angeles")))))
            assertTrue("filter.place=los%20angeles" in seenUrls.last(), seenUrls.last())

            // Albums and Playlists tabs hit dedicated endpoints with inline Tag chips
            val albumsPage = extension.searchResults("skrillex", Tab("albums", "Albums"))
            assertEquals(listOf("SOMA"), albumsPage.items.map { (it as FeedItem.Media).item.title })
            assertTrue((albumsPage.buttons?.filter as FeedFilter.Custom).groups.single().inline)

            val playlistsPage = extension.searchResults("skrillex", Tab("playlists", "Playlists"))
            assertEquals(listOf("Don't Get Too Close"), playlistsPage.items.map { (it as FeedItem.Media).item.title })
            assertTrue((playlistsPage.buttons?.filter as FeedFilter.Custom).groups.single().inline)
        }
    }

    @Test
    fun hideSnipToggleAppliesToCachedShortcutsAndSocialMutationInvalidatesCache() = runTest {
        var shortcutFetchCount = 0

        val likesPayload = mockCollectionJson(
            mockTrackJson(id = 201, title = "Midnight Mix Full", userId = 10, username = "DJ", policy = "ALLOW"),
            mockTrackJson(id = 202, title = "Midnight Mix Preview", userId = 10, username = "DJ", policy = "SNIP"),
        )

        fun handleHttp(url: String): EchoTestHttpResponse = when {
            url.contains("/me/shortcuts/track-likes") -> {
                shortcutFetchCount++
                jsonResponse(likesPayload)
            }
            url.contains("/me/shortcuts/") || url.contains("/me/library/all") -> {
                shortcutFetchCount++
                emptyCollectionResponse()
            }
            url.contains("/users/111111/track_likes/999") -> jsonResponse("{}")
            url.contains("/search/queries") -> jsonResponse("""{"collection":[]}""")
            else -> emptyCollectionResponse()
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                setting("hide_snip", false)
                account(
                    account = Account(id = "111111", name = "Vump"),
                    secrets = mapOf(SoundCloudTokenManager.AUTH_TOKEN_KEY to "token-account-a"),
                )
                http { req -> handleHttp(req.url) }
            },
        ) {
            extension.notifyAccountChanged(Account(id = "111111", name = "Vump"), accounts.getSecrets("111111"))

            val initial = extension.quickSearch("midnight").filterIsInstance<QuickSearchItem.Media>()
            assertEquals(listOf("Midnight Mix Full", "Midnight Mix Preview"), initial.map { it.item.title })
            assertEquals(4, shortcutFetchCount)

            // Toggling hide_snip filters cached shortcuts immediately without refetching
            setSetting("hide_snip", "true")
            val filtered = extension.quickSearch("midnight").filterIsInstance<QuickSearchItem.Media>()
            assertEquals(listOf("Midnight Mix Full"), filtered.map { it.item.title })
            assertEquals(4, shortcutFetchCount)

            setSetting("hide_snip", "false")
            val restored = extension.quickSearch("midnight").filterIsInstance<QuickSearchItem.Media>()
            assertEquals(listOf("Midnight Mix Full", "Midnight Mix Preview"), restored.map { it.item.title })
            assertEquals(4, shortcutFetchCount)

            // Social mutation invalidates cached quick-search shortcuts
            extension.setLiked(track("999", "Another"), true)
            extension.quickSearch("midnight")
            assertEquals(8, shortcutFetchCount)
        }
    }
}
