@file:OptIn(InternalAPI::class)

package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.dsl.EchoStorage
import dev.brahmkshatriya.echo.dsl.InMemoryEchoAccounts
import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.EchoException
import dev.brahmkshatriya.echo.models.FeedItem
import dev.brahmkshatriya.echo.models.StreamMedia
import dev.brahmkshatriya.echo.models.Streamable
import dev.brahmkshatriya.echo.models.Tab
import dev.brahmkshatriya.echo.models.WebCookie
import dev.brahmkshatriya.echo.models.WebProfile
import dev.brahmkshatriya.echo.models.WebViewResult
import dev.brahmkshatriya.echo.models.WebViewTask
import dev.brahmkshatriya.echo.models.asException
import dev.brahmkshatriya.echo.models.track
import dev.brahmkshatriya.echo.testing.EchoTestHttpRequest
import dev.brahmkshatriya.echo.testing.EchoTestHttpResponse
import dev.brahmkshatriya.echo.testing.test
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.utils.io.InternalAPI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest

class SoundCloudAuthTest {
    @Test
    fun tokenRefreshCapturesRotatesAndHandlesInvalidGrant() = runTest {
        val parsed = assertNotNull(SoundCloudSession.parseJwtClaims(FUTURE_JWT_1))
        assertEquals("JwtClientId1234567890abcd", parsed.clientId)
        assertEquals(4102444800L, parsed.expiresAtEpochSeconds)

        var activeAccessToken = FUTURE_JWT_1
        var activeRefreshToken = "refresh-token-1"
        var refreshRequests = 0
        var lastRefreshBody = ""

        fun handleRefreshPost(body: String): EchoTestHttpResponse {
            refreshRequests++
            lastRefreshBody = body
            return when {
                "refresh_token=refresh-token-1" in body -> {
                    activeAccessToken = FUTURE_JWT_2
                    activeRefreshToken = "refresh-token-2"
                    jsonResponse("""{"access_token":"$FUTURE_JWT_2","refresh_token":"refresh-token-2","expires_in":3600}""")
                }
                "refresh_token=refresh-token-2" in body -> {
                    activeAccessToken = FUTURE_JWT_1
                    activeRefreshToken = "refresh-token-3"
                    jsonResponse("""{"access_token":"$FUTURE_JWT_1","refresh_token":"refresh-token-3","expires_in":3600}""")
                }
                else -> jsonResponse("""{"error":"invalid_grant"}""", statusCode = 400)
            }
        }

        fun handleMockHttp(url: String, auth: String?, body: String): EchoTestHttpResponse = when {
            url.contains("/tracks?ids=1") -> jsonResponse("[]")
            url.contains("/me") -> {
                if (auth == "OAuth $activeAccessToken") {
                    jsonResponse("""{"id":777,"username":"RefreshUser","primary_email":"refresh@example.com","permalink":"refresh-user"}""")
                } else {
                    jsonResponse("""{"error":"unauthorized"}""", statusCode = 401)
                }
            }
            url == SoundCloudTokenManager.OAUTH_TOKEN_URL -> handleRefreshPost(body)
            url.contains("/mixed-selections") -> {
                if (auth == "OAuth $activeAccessToken") refreshedDiscoverPayload()
                else jsonResponse("""{"error":"unauthorized"}""", statusCode = 401)
            }
            else -> emptyCollectionResponse()
        }

        val loginCookies = listOf(
            WebCookie(name = "oauth_token", value = FUTURE_JWT_1, secure = true),
            WebCookie(name = "oauth_refresh_token", value = "refresh-token-1", secure = true, httpOnly = true),
        )

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                http { req -> handleMockHttp(req.url, req.header("Authorization"), req.body.decodeToString()) }
            },
        ) {
            val loginResult = extension.completeWebLogin(
                id = "webview",
                result = WebViewResult(
                    finalUrl = "https://soundcloud.com/discover",
                    cookies = mapOf("https://soundcloud.com" to loginCookies),
                ),
            )
            applyAuthResult(loginResult)
            val account = loginResult.accounts.first()
            assertEquals("777", account.id)
            assertEquals("refresh@example.com", account.subtitle)
            assertTrue(account.extras.isEmpty(), "Expected no raw secrets in Account.extras")

            // Reactive 401 refresh silently rotates to FUTURE_JWT_2
            activeAccessToken = "revoked-server-side"
            val refreshedHome = extension.homePage()
            assertEquals(1, refreshRequests, "Expected exactly one OAuth refresh call")
            assertTrue("client_id=JwtClientId1234567890abcd" in lastRefreshBody, lastRefreshBody)
            assertTrue("grant_type=refresh_token" in lastRefreshBody, lastRefreshBody)
            assertTrue("refresh_token=refresh-token-1" in lastRefreshBody, lastRefreshBody)
            assertEquals("Refreshed Discover", (refreshedHome.items.first() as FeedItem.TrackList).title)

            // Reloading account picks up rotated tokens from account secrets
            extension.notifyAccountChanged(account, accounts.getSecrets(account.id))
            val afterReload = extension.homePage()
            assertEquals(1, refreshRequests, "Expected persisted rotated token to succeed without extra refresh")
            assertEquals("Refreshed Discover", (afterReload.items.first() as FeedItem.TrackList).title)

            // Proactive refresh when stored JWT exp is in the past
            accounts.putSecret(SoundCloudTokenManager.AUTH_TOKEN_KEY, EXPIRED_JWT, account.id)
            extension.notifyAccountChanged(account, accounts.getSecrets(account.id))
            val proactiveHome = extension.homePage()
            assertEquals(2, refreshRequests, "Expected proactive refresh for expired JWT")
            assertTrue("refresh_token=refresh-token-2" in lastRefreshBody, lastRefreshBody)
            assertEquals("Refreshed Discover", (proactiveHome.items.first() as FeedItem.TrackList).title)

            // Revoked refresh token surfaces LoginRequired and deletes persisted refresh token
            activeAccessToken = "revoked-again"
            val err = assertFailsWith<EchoException> { extension.homePage() }
            assertEquals(EchoError.LoginRequired, err.error)
            assertEquals(3, refreshRequests)
            assertEquals("refresh-token-3", activeRefreshToken)
            assertNull(accounts.getSecret(SoundCloudTokenManager.REFRESH_TOKEN_KEY, account.id))
        }
    }

    @Test
    fun concurrent401RefreshCoalescesWithoutWipingRotatedToken() = runTest {
        var activeToken = "stale-token"
        var refreshCalls = 0

        suspend fun handleHttp(url: String, auth: String?, body: String): EchoTestHttpResponse = when {
            url.contains("/tracks?ids=1") -> jsonResponse("[]")
            url == SoundCloudTokenManager.OAUTH_TOKEN_URL -> {
                refreshCalls++
                delay(50.milliseconds)
                if ("refresh_token=rt-1" in body && refreshCalls == 1) {
                    activeToken = FUTURE_JWT_2
                    jsonResponse("""{"access_token":"$FUTURE_JWT_2","refresh_token":"rt-2","expires_in":3600}""")
                } else {
                    jsonResponse("""{"error":"invalid_grant"}""", statusCode = 400)
                }
            }
            url.contains("/mixed-selections") || url.contains("/charts/selections") -> {
                if (auth == "OAuth $activeToken") {
                    refreshedDiscoverPayload()
                } else {
                    jsonResponse("""{"error":"unauthorized"}""", statusCode = 401)
                }
            }
            else -> emptyCollectionResponse()
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                account(
                    account = Account(id = "777", name = "ConcurrentUser"),
                    secrets = mapOf(
                        SoundCloudTokenManager.AUTH_TOKEN_KEY to FUTURE_JWT_1,
                        SoundCloudTokenManager.REFRESH_TOKEN_KEY to "rt-1",
                    ),
                )
                http { req -> handleHttp(req.url, req.header("Authorization"), req.body.decodeToString()) }
            },
        ) {
            extension.notifyAccountChanged(Account(id = "777", name = "ConcurrentUser"), accounts.getSecrets("777"))
            coroutineScope {
                val homeDeferred = async { extension.homePage() }
                val chartsDeferred = async { extension.searchResults("") }
                val home = homeDeferred.await()
                val charts = chartsDeferred.await()
                assertEquals("Refreshed Discover", (home.items.first() as FeedItem.TrackList).title)
                assertEquals("Refreshed Discover", (charts.items.first() as FeedItem.TrackList).title)
            }
            assertEquals(1, refreshCalls, "Concurrent 401s must coalesce into one OAuth refresh")
            assertEquals("rt-2", accounts.getSecret(SoundCloudTokenManager.REFRESH_TOKEN_KEY, "777"))
        }
    }

    @Test
    fun resolveMediaStreamUrlRefreshesOAuthBeforePublicFallback() = runTest {
        var refreshCalls = 0

        fun handleHttp(url: String, auth: String?, body: String): EchoTestHttpResponse = when {
            url == SoundCloudTokenManager.OAUTH_TOKEN_URL -> {
                refreshCalls++
                assertTrue("refresh_token=rt-media" in body, body)
                jsonResponse("""{"access_token":"$FUTURE_JWT_2","refresh_token":"rt-media-2","expires_in":3600}""")
            }
            url.contains("/media/soundcloud:tracks:42/uuid/stream/hls") -> when (auth) {
                "OAuth $FUTURE_JWT_1" -> jsonResponse("""{"error":"unauthorized"}""", statusCode = 401)
                "OAuth $FUTURE_JWT_2" -> jsonResponse("""{"url":"https://cf-hls-media.sndcdn.com/full-hq.m3u8"}""")
                else -> jsonResponse("""{"url":"https://cf-hls-media.sndcdn.com/preview-snip.m3u8"}""")
            }
            else -> emptyCollectionResponse()
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                account(
                    account = Account(id = "888", name = "GoPlusUser"),
                    secrets = mapOf(
                        SoundCloudTokenManager.AUTH_TOKEN_KEY to FUTURE_JWT_1,
                        SoundCloudTokenManager.REFRESH_TOKEN_KEY to "rt-media",
                    ),
                )
                http { req -> handleHttp(req.url, req.header("Authorization"), req.body.decodeToString()) }
            },
        ) {
            extension.notifyAccountChanged(Account(id = "888", name = "GoPlusUser"), accounts.getSecrets("888"))
            val streamable = Streamable(
                id = "https://api-v2.soundcloud.com/media/soundcloud:tracks:42/uuid/stream/hls",
                kind = Streamable.Kind.Audio,
                quality = 160,
                label = "AAC 160 kbps (HLS)",
                extras = mapOf("protocol" to "hls"),
            )
            val resolved = extension.resolveStream(track("42", "GoPlus Track"), streamable)
            val httpMedia = assertIs<StreamMedia.Http>(resolved)
            assertEquals(1, refreshCalls)
            assertEquals("https://cf-hls-media.sndcdn.com/full-hq.m3u8", httpMedia.url)
        }
    }

    @Test
    fun midSessionClientIdRotationRecoversWithoutFalseLoginRequired() = runTest {
        var activeClientId = SoundCloudApi.DEFAULT_CLIENT_ID
        val rotatedClientId = "RotatedClientId1234567890abcdef1"

        fun handleHttp(url: String): EchoTestHttpResponse = when {
            url == SoundCloudApi.WEB_HOME_URL -> htmlResponse(
                """<html><script src="https://a-v2.sndcdn.com/assets/app-rotated.js"></script></html>""",
            )
            url == "https://a-v2.sndcdn.com/assets/app-rotated.js" -> htmlResponse(
                """var cfg = { client_id: "$rotatedClientId" };""",
            )
            url.contains("/tracks?ids=1") -> {
                if ("client_id=$activeClientId" in url) jsonResponse("[]")
                else jsonResponse("""{"error":"invalid_client"}""", statusCode = 401)
            }
            url.contains("/mixed-selections") -> {
                if ("client_id=$activeClientId" in url) refreshedDiscoverPayload()
                else jsonResponse("""{"error":"invalid_client"}""", statusCode = 401)
            }
            else -> emptyCollectionResponse()
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                account(
                    account = Account(id = "555", name = "SessionUser"),
                    secrets = mapOf(SoundCloudTokenManager.AUTH_TOKEN_KEY to "valid-oauth-token"),
                )
                http { req -> handleHttp(req.url) }
            },
        ) {
            extension.notifyAccountChanged(Account(id = "555", name = "SessionUser"), accounts.getSecrets("555"))
            val first = extension.homePage()
            assertEquals("Refreshed Discover", (first.items.first() as FeedItem.TrackList).title)

            // SoundCloud rotates client_id mid-session while verifiedClientId is warm
            activeClientId = rotatedClientId
            val recovered = extension.homePage()
            assertEquals("Refreshed Discover", (recovered.items.first() as FeedItem.TrackList).title)
            assertEquals(rotatedClientId, storage.readText(EchoStorage.StorageArea.Persistent, "client_id"))
        }
    }

    @Test
    fun webLoginPrioritizesPrimaryCookiesAndFormLoginParsesMultiCookieString() = runTest {
        val seenAuths = mutableListOf<String?>()

        fun handleHttp(url: String, auth: String?): EchoTestHttpResponse {
            if (url.contains("/me")) {
                seenAuths += auth
                if (url.contains("api-v2.soundcloud.com") && auth == "OAuth $FUTURE_JWT_1") {
                    return jsonResponse("""{"error":"rejected_client_id"}""", statusCode = 401)
                }
                return jsonResponse("""{"id":321,"username":"CookieUser","permalink":"cookie-user"}""")
            }
            return emptyCollectionResponse()
        }

        val secondaryCookies = listOf(
            WebCookie(name = "oauth_token", value = "secondary-tok"),
            WebCookie(name = "oauth_token", value = ""),
        )
        val primaryCookies = listOf(
            WebCookie(name = "oauth_token", value = ""),
            WebCookie(name = "oauth_token", value = "primary-tok"),
            WebCookie(name = "oauth_refresh_token", value = "primary-refresh", httpOnly = true),
        )
        val capturedCookies = linkedMapOf(
            "https://secure.soundcloud.com" to secondaryCookies,
            "https://soundcloud.com" to primaryCookies,
        )

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                http { req -> handleHttp(req.url, req.header("Authorization")) }
            },
        ) {
            val webResult = extension.completeWebLogin(
                id = "webview",
                result = WebViewResult(
                    finalUrl = "https://soundcloud.com/discover",
                    cookies = capturedCookies,
                ),
            )
            applyAuthResult(webResult)
            assertEquals("321", webResult.accounts.single().id)
            assertEquals("OAuth primary-tok", seenAuths.first())
            assertEquals("primary-refresh", accounts.getSecret(SoundCloudTokenManager.REFRESH_TOKEN_KEY, "321"))

            // Pasted multi-cookie string where oauth_token appears after other cookies
            val formResult = extension.submitFormLogin(
                id = "token",
                values = mapOf(
                    "oauth_token" to "sc_anonymous_id=1-2-3; oauth_token=$FUTURE_JWT_1; oauth_refresh_token=form-refresh",
                ),
            )
            applyAuthResult(formResult)
            assertEquals("321", formResult.accounts.single().id)
            assertEquals("form-refresh", accounts.getSecret(SoundCloudTokenManager.REFRESH_TOKEN_KEY, "321"))
            // Because api-v2/me rejected JWT's client_id and fell back to api.soundcloud.com/me,
            // rejected client_id must NOT overwrite the valid client_id in storage
            assertEquals(
                SoundCloudApi.DEFAULT_CLIENT_ID,
                storage.readText(EchoStorage.StorageArea.Persistent, "client_id"),
            )
        }
    }

    @Test
    fun http429RateLimitAndEchoExceptionAndRequiredAuthAreEnforced() = runTest {
        fun handleHttp(url: String): EchoTestHttpResponse = when {
            url.contains("/mixed-selections") -> jsonResponse(
                body = """{"error":"too_many_requests"}""",
                statusCode = 429,
                extraHeaders = mapOf("Retry-After" to listOf("12")),
            )
            url.contains("/search/tracks") -> {
                throw EchoError.Unauthorized.asException("Blocked by sandbox")
            }
            else -> emptyCollectionResponse()
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                http { req -> handleHttp(req.url) }
            },
        ) {
            val rateErr = assertFailsWith<EchoException> { extension.homePage() }
            val rateLimited = assertIs<EchoError.RateLimited>(rateErr.error)
            assertEquals(12_000L, rateLimited.retryAfterMs)

            val sandboxErr = assertFailsWith<EchoException> {
                extension.searchResults("lofi", Tab("tracks", "Tracks"))
            }
            assertEquals(EchoError.Unauthorized, sandboxErr.error)

            val loginErr = assertFailsWith<EchoException> { extension.libraryPage() }
            assertEquals(EchoError.LoginRequired, loginErr.error)
        }

        // AuthMode.Required directly rejects signed-out calls before touching HTTP transport
        val unreachableHttp = HttpClient(UnreachableTestHttpEngine())
        try {
            val testAccounts = InMemoryEchoAccounts()
            val tokenMgr = SoundCloudTokenManager(
                http = unreachableHttp,
                accounts = testAccounts,
                log = NoOpEchoLogger,
                currentWebClientId = { SoundCloudApi.DEFAULT_CLIENT_ID },
                userAgent = { SoundCloudHttpClient.DESKTOP_USER_AGENT },
            )
            val client = SoundCloudHttpClient(
                http = unreachableHttp,
                storage = InMemoryEchoStorage(),
                log = NoOpEchoLogger,
                tokenManager = tokenMgr,
            )
            val err = assertFailsWith<EchoException> {
                client.getJsonObject(
                    "${SoundCloudApi.API_V2}/me/track_likes/ids?client_id={client_id}",
                    authMode = AuthMode.Required,
                )
            }
            assertEquals(EchoError.LoginRequired, err.error)
        } finally {
            unreachableHttp.close()
        }
    }

    private class UnreachableTestHttpEngine : HttpClientEngineBase("test-unreachable") {
        override val config: HttpClientEngineConfig = HttpClientEngineConfig()

        override suspend fun execute(data: HttpRequestData): HttpResponseData {
            error("Unexpected HTTP request: ${data.url}")
        }
    }

    @Test
    fun switchingAccountsAndIncognitoIsolatesPerAccountTokens() = runTest {
        val seenAuthHeaders = mutableListOf<String?>()

        fun handleHttp(url: String, auth: String?): EchoTestHttpResponse = when {
            url.contains("/tracks?ids=1") -> jsonResponse("[]")
            url.contains("/mixed-selections") -> {
                seenAuthHeaders += auth
                val title = when (auth) {
                    "OAuth token-account-a" -> "Account A Discover"
                    "OAuth token-account-b" -> "Account B Discover"
                    else -> "Guest Discover"
                }
                val track = mockTrackJson(id = 1, title = "T", userId = 1, username = "U", duration = 1_000)
                jsonResponse(mockCollectionJson(mockSelectionJson(id = "sel", title = title, track)))
            }
            else -> emptyCollectionResponse()
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                account(
                    account = Account(id = "111111", name = "Vump"),
                    secrets = mapOf(SoundCloudTokenManager.AUTH_TOKEN_KEY to "token-account-a"),
                    active = false,
                )
                account(
                    account = Account(id = "222222", name = "vump's dump"),
                    secrets = mapOf(SoundCloudTokenManager.AUTH_TOKEN_KEY to "token-account-b"),
                    active = false,
                )
                http { req -> handleHttp(req.url, req.header("Authorization")) }
            },
        ) {
            accounts.select("111111")
            assertEquals("Account A Discover", (extension.homePage().items.first() as FeedItem.TrackList).title)

            accounts.select("222222")
            assertEquals("Account B Discover", (extension.homePage().items.first() as FeedItem.TrackList).title)

            accounts.select(null)
            assertEquals("Guest Discover", (extension.homePage().items.first() as FeedItem.TrackList).title)

            assertEquals(
                listOf("OAuth token-account-a", "OAuth token-account-b", null),
                seenAuthHeaders,
            )
            assertFalse(extension.searchTabs("").isNotEmpty(), "Expected no search tabs in incognito")
        }
    }

    private data class CapturedLikeHeaders(
        val ddHeader: String?,
        val cookie: String?,
        val userAgent: String?,
        val secChUa: String? = null,
    )

    @Test
    fun clientHintsCaptureScriptHasNoUninterpolatedPlaceholders() {
        val js = SoundCloudDataDome.CLIENT_HINTS_CAPTURE_JS
        assertFalse('$' in js)
        assertTrue("sec-ch-ua-platform" in js)
        assertTrue("localStorage.getItem('ddSession_datadome')" in js)
    }

    @Test
    fun clientHintsMatchAndroidAndDesktopUserAgents() {
        val android = SoundCloudDataDome.deriveClientHintsFromUserAgent(
            "Mozilla/5.0 (Linux; Android 16; SM-M346B Build/UP1A.231005.007; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/159.0.8154.107 Mobile Safari/537.36",
        )
        assertEquals("?1", android["sec-ch-ua-mobile"])
        assertEquals("\"Android\"", android["sec-ch-ua-platform"])
        assertTrue(android["sec-ch-ua"]!!.contains("Android WebView"))

        val desktop = SoundCloudDataDome.deriveClientHintsFromUserAgent(
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36",
        )
        assertEquals("?0", desktop["sec-ch-ua-mobile"])
        assertEquals("\"Linux\"", desktop["sec-ch-ua-platform"])
        assertTrue(desktop["sec-ch-ua"]!!.contains("Google Chrome"))
    }

    @Test
    fun followSignatureMatchesSoundCloudWebAlgorithm() {
        assertEquals(
            "1:21d0db",
            SoundCloudSession.followSignature(
                "273129593", "555123", "QhVEWrrJKvW4uSU5u5EoI0FTXYUGzy5k",
                "Mozilla/5.0 (Linux; Android 16; SM-M346B Build/BP4A.251205.007; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/159.0.8154.107 Mobile Safari/537.36",
            ),
        )
        assertEquals(
            "1:7f74c",
            SoundCloudSession.followSignature(
                "273129593", "12345678", "wWpjnJprPZHR7iMxKjkXiVEcOEGPrC6t",
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36",
            ),
        )
        assertEquals(
            "1:65b6c",
            SoundCloudSession.followSignature(
                "273129593", "999", "QhVEWrrJKvW4uSU5u5EoI0FTXYUGzy5k",
                "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36",
            ),
        )
    }

    @Test
    fun sessionCaptureScriptInterpolatesAllParameters() {
        val script = SoundCloudDataDome.buildSessionCaptureScript("abc123Id", "tok.123_x", 16_000L)
        assertFalse('$' in script, "Uninterpolated Kotlin template placeholder in script: $script")
        assertTrue("abc123Id" in script)
        assertTrue("16000" in script)
            }

    @Test
    fun likeRefreshesDataDomeSessionFromWebPageAndSyncsHeaders() = runTest {
        val challengeUrl = "https://geo.captcha-delivery.com/captcha/?initialCid=old&hash=abc&cid=old&t=fe"
        val webTasks = mutableListOf<WebViewTask>()
        val likeCalls = mutableListOf<CapturedLikeHeaders>()

        fun handleHttp(req: EchoTestHttpRequest): EchoTestHttpResponse {
            if (req.url.contains("/users/999/track_likes/2177953593")) {
                val ddHeader = req.header("x-datadome-clientid")
                likeCalls += CapturedLikeHeaders(
                    ddHeader = ddHeader,
                    cookie = req.header("Cookie"),
                    userAgent = req.header("User-Agent"),
                    secChUa = req.header("sec-ch-ua"),
                )
                return if (ddHeader == "fresh_dd_token_123") {
                    jsonResponse(
                        body = "true",
                        statusCode = 200,
                        extraHeaders = mapOf("x-set-cookie" to listOf("datadome=rotated_dd_456; Max-Age=31536000; Path=/")),
                    )
                } else {
                    jsonResponse(
                        body = """{"url":"$challengeUrl"}""",
                        statusCode = 403,
                        extraHeaders = mapOf("x-datadome" to listOf("protected")),
                    )
                }
            }
            if (req.url.contains("/me") && req.method == "GET") {
                return jsonResponse("""{"id":999,"username":"Vump","permalink":"vump"}""")
            }
            return emptyCollectionResponse()
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                account(
                    account = Account(id = "999", name = "Vump"),
                    secrets = mapOf(SoundCloudTokenManager.AUTH_TOKEN_KEY to "valid-token"),
                )
                http(::handleHttp)
                webView { task ->
                    webTasks += task
                    WebViewResult(
                        finalUrl = task.url,
                        jsResult = """{"dd":"fresh_dd_token_123","ua":"Mozilla/5.0 EchoWebKit/1.0","verified":"1"}""",
                        messages = listOf("done"),
                    )
                }
            },
        ) {
            storage.writeText(EchoStorage.StorageArea.Persistent, "sc_dd_verified_999", "stale_dd_000")
            extension.notifyAccountChanged(Account(id = "999", name = "Vump"), accounts.getSecrets("999"))
            extension.setLiked(track("2177953593", "with you"), liked = true)

            assertEquals(1, webTasks.size)
            val task = webTasks.single()
            assertTrue(task.url.startsWith("https://soundcloud.com/discover"), "Must open a real SoundCloud page, not ${task.url}")
            assertEquals(WebProfile.Ephemeral, task.profile)
            assertFalse(task.interactive)

            // 1) initial request with stale token, 2) retry from curl with fresh verified token
            assertEquals(2, likeCalls.size)
            assertEquals("stale_dd_000", likeCalls[0].ddHeader)
            assertEquals("fresh_dd_token_123", likeCalls[1].ddHeader)
            assertEquals("datadome=fresh_dd_token_123", likeCalls[1].cookie)
            assertEquals("Mozilla/5.0 EchoWebKit/1.0", likeCalls[1].userAgent)
            assertNotNull(likeCalls[1].secChUa)

            // x-set-cookie from the 200 response rotates the persistent datadome token
            assertEquals(
                "rotated_dd_456",
                storage.readText(EchoStorage.StorageArea.Persistent, "sc_dd_verified_999"),
            )
            assertNull(accounts.getSecret("sc_datadome_999", "999"))
        }
    }

    @Test
    fun untrustedDataDomeChallengeUrlIsRejectedAndWebLoginCapturesUaAndDdSession() = runTest {
        var webViewCalls = 0
        val seenUas = mutableListOf<String?>()

        fun handleHttp(req: EchoTestHttpRequest): EchoTestHttpResponse {
            seenUas += req.header("User-Agent")
            if (req.url.contains("/users/999/track_likes/555")) {
                return jsonResponse(
                    body = """{"url":"https://evil.example/phish"}""",
                    statusCode = 403,
                    extraHeaders = mapOf("x-datadome" to listOf("protected")),
                )
            }
            if (req.url.contains("/me")) {
                return jsonResponse("""{"id":999,"username":"Vump","permalink":"vump"}""")
            }
            return emptyCollectionResponse()
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                http(::handleHttp)
                webView { task ->
                    webViewCalls++
                    WebViewResult(finalUrl = task.url)
                }
            },
        ) {
            val loginResult = extension.completeWebLogin(
                id = "webview",
                result = WebViewResult(
                    finalUrl = "https://soundcloud.com/discover",
                    cookies = mapOf(
                        "https://soundcloud.com" to listOf(WebCookie(name = "oauth_token", value = "login-tok")),
                    ),
                    jsResult = """"{\"ua\":\"Mozilla/5.0 NativeLogin/2.0\",\"dd\":\"dd_from_localstorage\"}"""",
                ),
            )
            applyAuthResult(loginResult)
            assertNull(
                storage.readText(EchoStorage.StorageArea.Persistent, "sc_dd_verified_999"),
            )
            assertEquals(
                "Mozilla/5.0 NativeLogin/2.0",
                storage.readText(EchoStorage.StorageArea.Persistent, "sc_web_user_agent"),
            )

            val err = assertFailsWith<EchoException> {
                extension.setLiked(track("555", "Blocked"), liked = true)
            }
            val network = assertIs<EchoError.Network>(err.error)
            assertEquals(403, network.statusCode)
            // 1 failed request + 1 clean retry + 1 session-refresh retry + 1 final attempt = 4 calls
            assertEquals(2, webViewCalls)
            assertEquals("Mozilla/5.0 NativeLogin/2.0", seenUas.first())
        }
    }

    @Test
    fun likeHardBlockRenewsViaSoundCloudPageAndReportsNetworkWhenUnsolved() = runTest {
        val hardBlockUrl = "https://geo.captcha-delivery.com/captcha/?initialCid=old&hash=abc&cid=old&t=bv"
        var solveChallenge = false
        var webViewCalls = 0
        val likeCookies = mutableListOf<String?>()
        val webUrls = mutableListOf<String>()

        fun handleHttp(req: EchoTestHttpRequest): EchoTestHttpResponse {
            if (req.url.contains("/users/999/track_likes/555")) {
                val cookie = req.header("Cookie")
                likeCookies += cookie
                return if (cookie == "datadome=fresh_hard_dd") {
                    jsonResponse(body = "true", statusCode = 200)
                } else {
                    jsonResponse(
                        body = """{"url":"$hardBlockUrl"}""",
                        statusCode = 403,
                        extraHeaders = mapOf("x-datadome" to listOf("protected")),
                    )
                }
            }
            if (req.url.contains("/me")) {
                return jsonResponse("""{"id":999,"username":"Vump","permalink":"vump"}""")
            }
            return emptyCollectionResponse()
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                http(::handleHttp)
                webView { task ->
                    webViewCalls++
                    webUrls += task.url
                    if (!solveChallenge) return@webView WebViewResult(finalUrl = task.url)
                    WebViewResult(
                        finalUrl = task.url,
                        jsResult = """{"dd":"fresh_hard_dd","ua":"Mozilla/5.0 Chrome/159.0.0.0","verified":"1"}""",
                        messages = listOf("done"),
                    )
                }
            },
        ) {
            val loginResult = extension.completeWebLogin(
                id = "webview",
                result = WebViewResult(
                    finalUrl = "https://soundcloud.com/discover",
                    cookies = mapOf(
                        "https://soundcloud.com" to listOf(WebCookie(name = "oauth_token", value = "login-tok")),
                    ),
                ),
            )
            applyAuthResult(loginResult)

            val err = assertFailsWith<EchoException> {
                extension.setLiked(track("555", "HardBlocked"), liked = true)
            }
            assertIs<EchoError.Network>(err.error)
            assertEquals(2, webViewCalls)
            assertTrue(webUrls.none { "captcha-delivery.com" in it }, "Must never open a t=bv wall URL: $webUrls")
            assertTrue(webUrls.all { it.startsWith("https://soundcloud.com/discover") })

            solveChallenge = true
            extension.setLiked(track("555", "HardBlocked"), liked = true)
            assertEquals("datadome=fresh_hard_dd", likeCookies.last())
        }
    }

    @Test
    fun dataDome403OnGetSkipsClientIdBurstAndSkipsHardBlockWebView() = runTest {
        val hardBlockUrl = "https://geo.captcha-delivery.com/captcha/?initialCid=old&hash=abc&cid=old&t=bv"
        val solvableUrl = "https://geo.captcha-delivery.com/captcha/?initialCid=old&hash=abc&cid=old&t=fe"
        var webViewCalls = 0
        var homeScrapes = 0
        var probeCalls = 0
        val seenCookies = mutableListOf<String?>()
        var mode = "hard_block"

        fun handleHttp(req: EchoTestHttpRequest): EchoTestHttpResponse = when {
            req.url == SoundCloudApi.WEB_HOME_URL -> {
                homeScrapes++
                htmlResponse("<html></html>")
            }
            req.url.contains("/tracks?ids=1") -> {
                probeCalls++
                jsonResponse("[]")
            }
            req.url.contains("/mixed-selections") -> {
                seenCookies += req.header("Cookie")
                when {
                    mode == "hard_block" -> jsonResponse(
                        body = """{"url":"$hardBlockUrl"}""",
                        statusCode = 403,
                        extraHeaders = mapOf("x-datadome" to listOf("protected")),
                    )
                    req.header("Cookie") == "datadome=solved_dd_read" -> refreshedDiscoverPayload()
                    else -> jsonResponse(
                        body = """{"url":"$solvableUrl"}""",
                        statusCode = 403,
                        extraHeaders = mapOf("x-datadome" to listOf("protected")),
                    )
                }
            }
            else -> emptyCollectionResponse()
        }

        soundcloud.test(
            start = false,
            configure = {
                configureSoundCloud()
                account(
                    account = Account(id = "999", name = "Vump"),
                    secrets = mapOf(
                        SoundCloudTokenManager.AUTH_TOKEN_KEY to "valid-token",
                        "sc_datadome_999" to "initial_dd_read",
                    ),
                )
                http(::handleHttp)
                webView { task ->
                    webViewCalls++
                    WebViewResult(
                        finalUrl = task.url,
                        messages = listOf("""{"cookie":"datadome=solved_dd_read","userAgent":"Mozilla/5.0 Native/3.0"}"""),
                    )
                }
            },
        ) {
            extension.notifyAccountChanged(Account(id = "999", name = "Vump"), accounts.getSecrets("999"))
            val blocked = extension.homePage()
            assertTrue(blocked.items.isEmpty())
            assertEquals(0, webViewCalls, "t=bv hard block must not open interactive challenge WebView")
            assertEquals(0, homeScrapes, "DataDome 403 must not scrape soundcloud.com")
            assertEquals(0, probeCalls, "DataDome 403 must not probe client_id")
            assertEquals(listOf<String?>(null), seenCookies)

            mode = "solvable"
            val recovered = extension.homePage()
            assertEquals(1, webViewCalls)
            assertEquals(0, homeScrapes)
            assertEquals(0, probeCalls)
            assertEquals("Refreshed Discover", (recovered.items.first() as FeedItem.TrackList).title)
            assertEquals(
                listOf(null, null, "datadome=solved_dd_read"),
                seenCookies,
            )
        }
    }

    private companion object {
        const val FUTURE_JWT_1 =
            "eyJhbGciOiJSUzI1NiJ9.eyJjbGllbnRfaWQiOiJKd3RDbGllbnRJZDEyMzQ1Njc4OTBhYmNkIiwiZXhwIjo0MTAyNDQ0ODAwfQ.sig1"
        const val FUTURE_JWT_2 =
            "eyJhbGciOiJSUzI1NiJ9.eyJjbGllbnRfaWQiOiJKd3RDbGllbnRJZDEyMzQ1Njc4OTBhYmNkIiwiZXhwIjo0MTAyNDQ0ODAwfQ.sig2"
        const val EXPIRED_JWT =
            "eyJhbGciOiJSUzI1NiJ9.eyJjbGllbnRfaWQiOiJKd3RDbGllbnRJZDEyMzQ1Njc4OTBhYmNkIiwiZXhwIjoxNTc3ODM2ODAwfQ.sigExp"
    }
}
