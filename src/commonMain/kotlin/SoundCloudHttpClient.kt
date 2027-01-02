package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.dsl.EchoStorage
import dev.brahmkshatriya.echo.dsl.EchoWebView
import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.AuthResult
import dev.brahmkshatriya.echo.models.EchoError
import dev.brahmkshatriya.echo.models.EchoException
import dev.brahmkshatriya.echo.models.WebCookie
import dev.brahmkshatriya.echo.models.WebViewResult
import dev.brahmkshatriya.echo.models.asException
import dev.brahmkshatriya.echo.models.toImageSource
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

internal enum class AuthMode {
    None,
    AccountAware,
    Optional,
    Required,
}

internal class SoundCloudHttpClient(
    private val http: HttpClient,
    private val storage: EchoStorage,
    internal val log: EchoLogger,
    private val tokenManager: SoundCloudTokenManager,
    webView: EchoWebView? = null,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    internal var clientId: String = SoundCloudApi.DEFAULT_CLIENT_ID
        private set

    private var verifiedClientId: String? = null
    private var verifiedClientIdAtMs: Long = 0L

    internal var appVersion: String? = null
        private set

    private val dataDome = SoundCloudDataDome(
        storage = storage,
        log = log,
        webView = webView,
    )

    internal val currentAccount: Account?
        get() = tokenManager.currentAccount

    internal val oauthToken: String?
        get() = tokenManager.accessToken

    internal fun currentUserAgent(): String = dataDome.effectiveUserAgent(DESKTOP_USER_AGENT)

    private sealed interface RetryOutcome {
        data class Success(val body: String) : RetryOutcome
        data class Failed(val status: Int, val probedClientId: Boolean) : RetryOutcome
    }

    private sealed interface ReadDataDomeOutcome {
        data object NotDataDome : ReadDataDomeOutcome
        data class Recovered(val body: String) : ReadDataDomeOutcome
        data object Blocked : ReadDataDomeOutcome
    }

    private data class AuthenticatedActionOutcome(
        val response: HttpResponse,
        val cachedBody: String? = null,
    )

    private data class MediaResolveBodyResult(
        val body: String? = null,
        val authRejected: Boolean = false,
    )

    private data class MediaStreamResolveAttempt(
        val url: String? = null,
        val authRejected: Boolean = false,
    )

    suspend fun initialize() {
        dataDome.initialize()
        val savedClientId = storage.readPersistentTextOrNull(SoundCloudApi.CLIENT_ID_KEY)
        val validSaved = SoundCloudSession.clientId(savedClientId)
        if (validSaved != null) {
            clientId = validSaved
            return
        }
        if (probeClientId(clientId)) {
            markClientIdVerified(clientId)
            storage.writePersistentTextQuietly(SoundCloudApi.CLIENT_ID_KEY, clientId)
            return
        }
        refreshClientId()
    }

    suspend fun onAccountChanged(account: Account?, secrets: Map<String, String> = emptyMap()) {
        tokenManager.onAccountChanged(account, secrets)
        dataDome.onAccountChanged(account?.id)
    }

    suspend fun ensureFreshAccessTokenIfNeeded(): String? =
        tokenManager.ensureFreshAccessTokenIfNeeded()

    fun requireAuth(message: String) {
        if (oauthToken == null) {
            throw EchoError.LoginRequired.asException(message)
        }
    }

    fun requireAccountId(message: String): String {
        requireAuth(message)
        return currentAccount?.id
            ?: throw EchoError.LoginRequired.asException(message)
    }

    suspend fun completeWebLogin(result: WebViewResult): AuthResult {
        val orderedCookies = prioritizeWebViewCookies(result.cookies)
        val token = extractCookieValue(orderedCookies, "oauth_token", SoundCloudSession::normalize)
            ?: throw EchoError.LoginRequired.asException("SoundCloud login cookies did not include an OAuth token")
        val capturedRefreshToken = extractCookieValue(
            cookies = orderedCookies,
            cookieName = "oauth_refresh_token",
            transform = SoundCloudSession::normalize,
        )
        val capturedDatadome = extractCookieValue(orderedCookies, "datadome") { value ->
            value.trim().takeIf(String::isNotEmpty)
        }
        val loginMetadata = dataDome.parseWebLoginMetadata(
            cookieFromJar = capturedDatadome,
            jsResult = result.jsResult,
        )
        val cookieNames = orderedCookies.map { it.name }.distinct().sorted().joinToString(",")
        log.info("SoundCloud web login captured cookies=[$cookieNames] hasRefreshToken=${capturedRefreshToken != null}")
        val mobile = SoundCloudSession.extractUrlHost(result.finalUrl) == "m.soundcloud.com"
        return authenticate(
            token = token,
            refreshToken = capturedRefreshToken,
            mobile = mobile,
            userAgentOverride = loginMetadata.userAgent,
            datadomeCookieOverride = loginMetadata.cookie,
        )
    }

    suspend fun submitFormLogin(values: Map<String, String>): AuthResult {
        val rawInput = values["oauth_token"].orEmpty()
        val token = SoundCloudSession.inputToken(rawInput)
            ?: throw EchoError.LoginRequired.asException("A valid OAuth token is required")
        val explicitRefresh = SoundCloudSession.normalize(values["refresh_token"])
            ?: SoundCloudSession.refreshTokenFromCookies(rawInput)
        val capturedDatadome = SoundCloudSession.datadomeFromCookies(rawInput)
        return authenticate(
            token = token,
            refreshToken = explicitRefresh,
            datadomeCookieOverride = capturedDatadome,
        )
    }

    suspend fun authenticate(
        token: String,
        refreshToken: String? = null,
        mobile: Boolean = false,
        userAgentOverride: String? = null,
        datadomeCookieOverride: String? = null,
    ): AuthResult {
        val jwtClientId = SoundCloudSession.parseJwtClaims(token)?.clientId
        val effectiveClientId = jwtClientId ?: clientId
        val endpoints = buildList {
            if (mobile) add("https://api-mobi.soundcloud.com/me?client_id=$effectiveClientId")
            add("${SoundCloudApi.API_V2}/me?client_id=$effectiveClientId")
            add("https://api.soundcloud.com/me")
        }
        val effectiveDatadome = datadomeCookieOverride ?: dataDome.cookie
        val headers = buildMap {
            put("Authorization", "OAuth $token")
            put("Accept", "application/json")
            put("User-Agent", userAgentOverride ?: currentUserAgent())
            put("Origin", SoundCloudApi.WEB_HOME_URL)
            put("Referer", "${SoundCloudApi.WEB_HOME_URL}/")
            effectiveDatadome?.let { dd ->
                put(SoundCloudDataDome.HEADER_CLIENT_ID, dd)
                put("Cookie", "datadome=$dd")
            }
        }
        for (endpoint in endpoints) {
            val response = executeAuthenticateGet(endpoint, headers)
            val status = response.status.value
            if (status in AUTH_FALLBACK_STATUSES) continue
            if (status == 429) {
                throw rateLimitedException(response, "SoundCloud login rate limited")
            }
            if (!response.status.isSuccess()) {
                val message = "SoundCloud login verification failed (HTTP $status)"
                throw EchoError.Network(statusCode = status, message = message).asException(message)
            }
            val account = parseVerifiedAccount(response.readBodyTextOrEmpty()) ?: continue
            // Persist only after verification succeeds so rejected attempts preserve prior login state.
            val acceptedClientId = "client_id=" in endpoint
            if (acceptedClientId) {
                clientId = effectiveClientId
                markClientIdVerified(effectiveClientId)
                storage.writePersistentTextQuietly(SoundCloudApi.CLIENT_ID_KEY, effectiveClientId)
            }
            val sessionSecrets = tokenManager.saveAuthenticatedSession(
                account = account,
                accessToken = token,
                refreshToken = refreshToken,
                clientIdHint = if (acceptedClientId) effectiveClientId else jwtClientId,
            )
            dataDome.saveWebLoginMetadata(
                accountId = account.id,
                metadata = WebLoginMetadata(
                    userAgent = userAgentOverride,
                    cookie = datadomeCookieOverride,
                ),
            )
            dataDome.captureFromResponse(response, account.id)
            return AuthResult(account = account, secrets = sessionSecrets)
        }
        throw EchoError.LoginRequired.asException("SoundCloud login verification failed")
    }

    private suspend fun executeAuthenticateGet(
        endpoint: String,
        headers: Map<String, String>,
    ): HttpResponse = try {
        http.get(endpoint) { applyHeaders(headers) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: EchoException) {
        throw e
    } catch (t: Throwable) {
        val message = t.message ?: "SoundCloud login request failed"
        throw EchoError.Network(message = message).asException(message, cause = t)
    }

    private fun parseVerifiedAccount(body: String): Account? {
        val root = parseJsonObjectOrNull(body) ?: return null
        val id = root.longOrNull("id")?.takeIf { it > 0 }?.toString() ?: return null
        val name = root.nonBlankStringOrNull("username") ?: return null
        val subtitle = root.nonBlankStringOrNull("primary_email")
            ?: root.nonBlankStringOrNull("email")
            ?: root.nonBlankStringOrNull("permalink")?.let { "@$it" }
        val avatar = root.nonBlankStringOrNull("avatar_url")?.toImageSource()
        return Account(id = id, name = name, subtitle = subtitle, avatar = avatar)
    }

    suspend fun refreshClientId(): String? =
        try {
            val homeResponse = http.get(SoundCloudApi.WEB_HOME_URL) { applyHeaders(browserLikeHeaders()) }
            if (!homeResponse.status.isSuccess()) {
                log.warn("SoundCloud home page returned HTTP ${homeResponse.status.value} while refreshing client_id")
                null
            } else {
                val html = homeResponse.bodyAsText()
                extractAppVersion(html)?.let { appVersion = it }
                discoverClientIdFromScripts(extractScriptAssetUrls(html).reversed())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: EchoException) {
            throw e
        } catch (t: Throwable) {
            log.warn("Failed to refresh SoundCloud client_id: ${t.message}")
            null
        }

    private suspend fun discoverClientIdFromScripts(scriptUrls: List<String>): String? {
        for (scriptUrl in scriptUrls) {
            val scriptResponse = try {
                http.get(scriptUrl) { applyHeaders(browserLikeHeaders()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: EchoException) {
                throw e
            } catch (_: Throwable) {
                continue
            }
            if (!scriptResponse.status.isSuccess()) continue
            val discovered = extractClientIdFromScript(scriptResponse.readBodyTextOrEmpty())
                ?.let(SoundCloudSession::clientId)
                ?: continue
            clientId = discovered
            markClientIdVerified(discovered)
            storage.writePersistentTextQuietly(SoundCloudApi.CLIENT_ID_KEY, discovered)
            return discovered
        }
        return null
    }

    private suspend fun probeClientId(candidate: String): Boolean =
        try {
            val resp = http.get("${SoundCloudApi.API_V2}/tracks?ids=1&client_id=$candidate") {
                applyHeaders(authHeaders(includeAuth = false))
            }
            resp.status.isSuccess()
        } catch (e: CancellationException) {
            throw e
        } catch (e: EchoException) {
            throw e
        } catch (_: Throwable) {
            false
        }

    suspend fun getText(urlTemplate: String, includeAuth: Boolean): String? =
        getText(
            urlTemplate = urlTemplate,
            authMode = if (includeAuth) AuthMode.Optional else AuthMode.None,
        )

    suspend fun getText(
        urlTemplate: String,
        authMode: AuthMode,
        rethrowNetworkErrors: Boolean = false,
    ): String? = requestTextWithRetry(
        urlTemplate = urlTemplate,
        authMode = authMode,
        send = { url, withAuth ->
            executeGetSafe(url, withAuth, rethrowNetworkErrors)
        },
    )

    suspend fun getJsonObject(urlTemplate: String, includeAuth: Boolean): JsonObject? =
        getText(urlTemplate, includeAuth)?.let(::parseJsonObjectOrNull)

    suspend fun getJsonObject(
        urlTemplate: String,
        authMode: AuthMode,
        rethrowNetworkErrors: Boolean = false,
    ): JsonObject? = getText(urlTemplate, authMode, rethrowNetworkErrors)?.let(::parseJsonObjectOrNull)

    suspend fun getJsonArray(urlTemplate: String, includeAuth: Boolean): JsonArray? =
        getText(urlTemplate, includeAuth)?.let(::parseJsonArrayOrNull)

    suspend fun postJson(
        urlTemplate: String,
        jsonBody: String,
        includeAuth: Boolean,
    ): String? = requestTextWithRetry(
        urlTemplate = urlTemplate,
        authMode = if (includeAuth) AuthMode.Optional else AuthMode.None,
        send = { url, withAuth ->
            executePostJsonSafe(url, jsonBody, withAuth)
        },
    )

    suspend fun postJsonObject(
        urlTemplate: String,
        jsonBody: String,
        includeAuth: Boolean,
    ): JsonObject? = postJson(urlTemplate, jsonBody, includeAuth)?.let(::parseJsonObjectOrNull)

    suspend fun putOrDeleteAuthenticated(
        actionName: String,
        urlTemplate: String,
        isPut: Boolean,
    ) {
        val outcome = executeAuthenticatedAction(actionName = actionName, urlTemplate = urlTemplate) { url, tok ->
            if (isPut) {
                @Suppress("ReplacePutWithAssignment")
                http.put(url) {
                    applyAuthenticatedMutationHeaders(tok)
                    contentType(ContentType.Application.Json)
                    setBody("{}")
                }
            } else {
                http.delete(url) {
                    applyAuthenticatedMutationHeaders(tok)
                }
            }
        }
        requireMutationSuccess(outcome, actionName)
    }

    suspend fun postFollowAuthenticated(
        actionName: String,
        urlTemplate: String,
    ) {
        val outcome = executeAuthenticatedAction(actionName = actionName, urlTemplate = urlTemplate) { url, token ->
            @Suppress("ReplacePutWithAssignment")
            http.post(url) {
                applyAuthenticatedMutationHeaders(token)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
        }
        requireMutationSuccess(outcome, actionName)
    }

    suspend fun postEventGatewayBatch(buildBody: (authToken: String?) -> String): Boolean =
        postTelemetryWithRetry(label = "EventGateway", requireAuth = false) { token ->
            try {
                http.post("${SoundCloudApi.API_V2}/me?client_id=$clientId") {
                    applyHeaders(authHeaders(includeAuth = false))
                    contentType(ContentType.Application.Json)
                    setBody(buildBody(token))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: EchoException) {
                throw e
            } catch (t: Throwable) {
                log.warn("EventGateway HTTP POST failed: ${t.message}")
                null
            }
        }

    suspend fun postAuthenticatedPlayHistory(jsonBody: String): Boolean =
        postTelemetryWithRetry(label = "Play-history", requireAuth = true) { token ->
            val activeToken = token ?: return@postTelemetryWithRetry null
            try {
                http.post(applyClientId("${SoundCloudApi.API_V2}/me/play-history?client_id={client_id}")) {
                    applyHeaders(authHeaders(includeAuth = false))
                    header("Authorization", "OAuth $activeToken")
                    contentType(ContentType.Application.Json)
                    setBody(jsonBody)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: EchoException) {
                throw e
            } catch (t: Throwable) {
                log.warn("Play-history HTTP POST failed: ${t.message}")
                null
            }
        }

    suspend fun resolveMediaStreamUrl(
        targetUrl: String,
        trackAuth: String?,
        secretToken: String?,
    ): String? = resolveMediaStreamUrlDetailed(targetUrl, trackAuth, secretToken).url

    private suspend fun resolveMediaStreamUrlDetailed(
        targetUrl: String,
        trackAuth: String?,
        secretToken: String?,
    ): MediaStreamResolveAttempt {
        val fullUrl = buildMediaResolveUrl(targetUrl, trackAuth, secretToken)
        val usedToken = oauthToken
        var authRejected = false
        var body = if (usedToken != null) {
            val authed = resolveAuthenticatedMediaBody(fullUrl, usedToken)
            if (authed.authRejected) authRejected = true
            authed.body
        } else {
            null
        }
        if (body.isNullOrBlank()) {
            val publicResp = getMediaResolveResponse(fullUrl, includeAuth = false)
            if (publicResp != null) {
                val status = publicResp.status.value
                if (status == 429) throw rateLimitedException(publicResp)
                if (publicResp.status.isSuccess()) {
                    markClientIdVerified()
                    body = publicResp.readBodyTextOrEmpty()
                    authRejected = false
                } else if (status in AUTH_RETRY_STATUSES) {
                    authRejected = true
                }
            }
        }
        if (body.isNullOrBlank()) {
            return MediaStreamResolveAttempt(url = null, authRejected = authRejected)
        }
        val resolvedUrl = parseJsonObjectOrNull(body)?.stringOrNull("url")
        return MediaStreamResolveAttempt(url = resolvedUrl, authRejected = false)
    }

    suspend fun resolveMediaStreamUrlWithRetry(
        targetUrl: String,
        trackAuth: String?,
        secretToken: String?,
    ): String? {
        val first = resolveMediaStreamUrlDetailed(targetUrl, trackAuth, secretToken)
        first.url?.let { return it }
        // Only rotate client_id on auth failures (401/403) when the current client_id fails a
        // lightweight probe. Dead/unavailable transcodings return 404 and must never trigger a
        // multi-megabyte web JS scrape.
        if (!first.authRejected) return null
        if (!refreshClientIdIfProbeFails()) return null
        return resolveMediaStreamUrl(targetUrl, trackAuth, secretToken)
    }

    suspend fun followShortLink(shortUrl: String, allowedHosts: Set<String>): String =
        try {
            val resp = http.get(shortUrl) { applyHeaders(browserLikeHeaders()) }
            resolveShortLinkTarget(resp, shortUrl, allowedHosts) ?: shortUrl
        } catch (e: CancellationException) {
            throw e
        } catch (e: EchoException) {
            throw e
        } catch (_: Throwable) {
            shortUrl
        }

    fun applyClientId(template: String): String {
        val withClientId = when {
            "{client_id}" in template -> template.replace("{client_id}", clientId)
            "client_id=" in template -> template.replace(CLIENT_ID_PARAM_REGEX, "client_id=$clientId")
            else -> "$template${if ('?' in template) "&" else "?"}client_id=$clientId"
        }
        val version = appVersion ?: return withClientId
        if ("api-v2.soundcloud.com" !in withClientId || "app_version=" in withClientId) {
            return withClientId
        }
        val sep = if ('?' in withClientId) "&" else "?"
        return "$withClientId${sep}app_version=$version"
    }

    fun nextCursorUrl(root: JsonObject, currentUrl: String? = null): String? {
        if (root.arrayOrNull("collection").isNullOrEmpty()) return null
        val next = root.nonBlankStringOrNull("next_href") ?: return null
        val resolved = if ("client_id=" in next) {
            next
        } else {
            "$next${if ('?' in next) "&" else "?"}client_id=$clientId"
        }
        if (currentUrl != null && isSameCursorUrl(resolved, currentUrl)) {
            return null
        }
        return resolved
    }

    private fun isSameCursorUrl(candidate: String, currentUrl: String): Boolean =
        candidate == currentUrl || applyClientId(candidate) == applyClientId(currentUrl)

    private suspend fun resolveShortLinkTarget(
        resp: HttpResponse,
        shortUrl: String,
        allowedHosts: Set<String>,
    ): String? {
        if (resp.status.value in 300..399) {
            val location = resp.headers[HttpHeaders.Location]?.trim()
            val resolvedLocation = location?.let { resolveRedirectLocation(shortUrl, it) }
            if (resolvedLocation != null && isAllowedShortLinkHost(resolvedLocation, allowedHosts)) {
                return resolvedLocation
            }
        }
        val redirected = resp.call.request.url.toString()
        if (redirected != shortUrl && isAllowedShortLinkHost(redirected, allowedHosts)) {
            return redirected
        }
        val canonical = extractCanonicalUrlFromHtml(resp.readBodyTextOrEmpty()) ?: return null
        val canonicalHost = SoundCloudSession.extractUrlHost(canonical)
        val isResolved = canonicalHost != null &&
            canonicalHost in allowedHosts &&
            canonicalHost != "on.soundcloud.com"
        return if (isResolved) canonical else null
    }

    private fun resolveRedirectLocation(baseUrl: String, location: String): String? = when {
        location.startsWith("http://", ignoreCase = true) -> location
        location.startsWith("https://", ignoreCase = true) -> location
        location.startsWith("//") -> "https:$location"
        location.startsWith("/") -> {
            val host = SoundCloudSession.extractUrlHost(baseUrl) ?: return null
            "https://$host$location"
        }
        else -> null
    }

    private fun isAllowedShortLinkHost(url: String, allowedHosts: Set<String>): Boolean {
        val host = SoundCloudSession.extractUrlHost(url) ?: return false
        return host in allowedHosts
    }

    private fun extractCanonicalUrlFromHtml(html: String): String? {
        if (html.isBlank()) return null
        for (match in HTML_LINK_TAG_REGEX.findAll(html)) {
            val tag = match.value
            val rel = extractHtmlAttribute(tag, "rel") ?: continue
            if (!rel.equals("canonical", ignoreCase = true)) continue
            val href = extractHtmlAttribute(tag, "href")?.replace("&amp;", "&")
            if (isHttpUrl(href)) return href
        }
        for (match in HTML_META_TAG_REGEX.findAll(html)) {
            val tag = match.value
            val prop = extractHtmlAttribute(tag, "property") ?: extractHtmlAttribute(tag, "name") ?: continue
            if (!prop.equals("og:url", ignoreCase = true)) continue
            val content = extractHtmlAttribute(tag, "content")?.replace("&amp;", "&")
            if (isHttpUrl(content)) return content
        }
        return null
    }

    private fun extractHtmlAttribute(tag: String, attrName: String): String? {
        val regex = when (attrName) {
            "rel" -> HTML_ATTR_REL_REGEX
            "href" -> HTML_ATTR_HREF_REGEX
            "property" -> HTML_ATTR_PROPERTY_REGEX
            "name" -> HTML_ATTR_NAME_REGEX
            "content" -> HTML_ATTR_CONTENT_REGEX
            else -> return null
        }
        val match = regex.find(tag) ?: return null
        return match.groupValues[1].ifEmpty { match.groupValues[2] }.ifEmpty { match.groupValues[3] }
            .trim()
            .takeIf { it.isNotEmpty() }
    }

    private fun isHttpUrl(url: String?): Boolean =
        url != null && (url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true))

    private suspend fun resolveAuthenticatedMediaBody(fullUrl: String, usedToken: String): MediaResolveBodyResult {
        val authedResp = getMediaResolveResponse(fullUrl, includeAuth = true)
            ?: return MediaResolveBodyResult()
        val status = authedResp.status.value
        if (status == 429) throw rateLimitedException(authedResp)
        if (authedResp.status.isSuccess()) {
            markClientIdVerified()
            return MediaResolveBodyResult(body = authedResp.readBodyTextOrEmpty())
        }
        if (status != 401 || !tokenManager.refreshAccessToken(failedToken = usedToken)) {
            return MediaResolveBodyResult(authRejected = status in AUTH_RETRY_STATUSES)
        }
        val retryResp = getMediaResolveResponse(fullUrl, includeAuth = true)
            ?: return MediaResolveBodyResult()
        val retryStatus = retryResp.status.value
        if (retryStatus == 429) throw rateLimitedException(retryResp)
        return if (retryResp.status.isSuccess()) {
            markClientIdVerified()
            MediaResolveBodyResult(body = retryResp.readBodyTextOrEmpty())
        } else {
            MediaResolveBodyResult(authRejected = retryStatus in AUTH_RETRY_STATUSES)
        }
    }

    private suspend fun getMediaResolveResponse(url: String, includeAuth: Boolean): HttpResponse? =
        try {
            http.get(url) { applyHeaders(authHeaders(includeAuth = includeAuth)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: EchoException) {
            throw e
        } catch (t: Throwable) {
            log.warn("HTTP error resolving media stream $url: ${t.message}")
            null
        }

    private suspend fun executeGetSafe(
        url: String,
        withAuth: Boolean,
        rethrowNetworkErrors: Boolean,
    ): HttpResponse? = try {
        http.get(url) { applyHeaders(authHeaders(withAuth)) }.also { captureDatadomeCookie(it) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: EchoException) {
        throw e
    } catch (t: Throwable) {
        log.warn("HTTP error requesting $url: ${t.message}")
        if (rethrowNetworkErrors) {
            val msg = t.message ?: "SoundCloud request failed"
            throw EchoError.Network(message = msg).asException(msg, cause = t)
        }
        null
    }

    private suspend fun executePostJsonSafe(
        url: String,
        jsonBody: String,
        withAuth: Boolean,
    ): HttpResponse? = try {
        http.post(url) {
            applyHeaders(authHeaders(withAuth))
            contentType(ContentType.Application.Json)
            setBody(jsonBody)
        }.also { captureDatadomeCookie(it) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: EchoException) {
        throw e
    } catch (t: Throwable) {
        log.warn("HTTP POST error requesting $url: ${t.message}")
        null
    }

    private suspend fun requestTextWithRetry(
        urlTemplate: String,
        authMode: AuthMode,
        send: suspend (url: String, withAuth: Boolean) -> HttpResponse?,
    ): String? {
        if (authMode != AuthMode.None) {
            tokenManager.ensureFreshAccessTokenIfNeeded()
        }
        if (authMode == AuthMode.Required && oauthToken == null) {
            throw EchoError.LoginRequired.asException(SESSION_EXPIRED_MESSAGE)
        }
        if (authMode == AuthMode.AccountAware && currentAccount != null && oauthToken == null) {
            throw EchoError.LoginRequired.asException(SESSION_EXPIRED_MESSAGE)
        }

        val tokenUsed = if (authMode != AuthMode.None) oauthToken else null
        val useAuth = tokenUsed != null
        val enforceAuth = authMode == AuthMode.Required || (authMode == AuthMode.AccountAware && useAuth)
        val firstResp = send(applyClientId(urlTemplate), useAuth) ?: return null
        if (firstResp.status.value == 429) throw rateLimitedException(firstResp)
        if (firstResp.status.isSuccess()) {
            markClientIdVerified()
            return firstResp.bodyAsText()
        }
        if (firstResp.status.value == 403) {
            when (val ddOutcome = handleReadDataDome403(firstResp, urlTemplate, useAuth, send)) {
                ReadDataDomeOutcome.NotDataDome -> Unit
                is ReadDataDomeOutcome.Recovered -> return ddOutcome.body
                ReadDataDomeOutcome.Blocked -> return null
            }
        }
        if (firstResp.status.value !in AUTH_RETRY_STATUSES) return null

        val firstRetry = refreshAndRetryIfClientIdChanged(urlTemplate, useAuth, firstResp.status.value, send)
        val failedRetry = when (firstRetry) {
            is RetryOutcome.Success -> return firstRetry.body
            is RetryOutcome.Failed -> firstRetry
        }
        var lastStatus = failedRetry.status
        val clientIdProbed = failedRetry.probedClientId
        if (useAuth && lastStatus == 401 && tokenManager.refreshAccessToken(failedToken = tokenUsed)) {
            val refreshedResp = send(applyClientId(urlTemplate), true)
            if (refreshedResp != null) {
                if (refreshedResp.status.value == 429) throw rateLimitedException(refreshedResp)
                if (refreshedResp.status.isSuccess()) {
                    markClientIdVerified()
                    return refreshedResp.bodyAsText()
                }
                lastStatus = refreshedResp.status.value
            }
        }
        if (useAuth && lastStatus in AUTH_RETRY_STATUSES && !clientIdProbed) {
            when (val recovered = probeAndRetryRotatedClientId(urlTemplate, lastStatus, send)) {
                is RetryOutcome.Success -> return recovered.body
                is RetryOutcome.Failed -> lastStatus = recovered.status
            }
        }
        if (useAuth && lastStatus in AUTH_RETRY_STATUSES) {
            if (enforceAuth && lastStatus == 401) {
                throw EchoError.LoginRequired.asException(SESSION_EXPIRED_MESSAGE)
            }
            if (authMode == AuthMode.Optional) {
                val publicResp = send(applyClientId(urlTemplate), false) ?: return null
                if (publicResp.status.value == 429) throw rateLimitedException(publicResp)
                if (publicResp.status.isSuccess()) {
                    markClientIdVerified()
                    return publicResp.bodyAsText()
                }
            }
        }
        return null
    }

    private suspend fun handleReadDataDome403(
        resp: HttpResponse,
        urlTemplate: String,
        useAuth: Boolean,
        send: suspend (url: String, withAuth: Boolean) -> HttpResponse?,
    ): ReadDataDomeOutcome {
        val bodyText = resp.readBodyTextOrEmpty()
        if (!dataDome.isDataDomeResponse(resp, bodyText)) return ReadDataDomeOutcome.NotDataDome
        val challengeUrl = dataDome.extractChallengeUrl(resp, bodyText)
            ?: return ReadDataDomeOutcome.Blocked
        val solved = dataDome.resolveInteractiveChallenge(
            challengeUrl = challengeUrl,
            failedCookie = dataDome.cookie,
            accountId = currentAccount?.id,
        )
        if (!solved) return ReadDataDomeOutcome.Blocked
        val retried = send(applyClientId(urlTemplate), useAuth) ?: return ReadDataDomeOutcome.Blocked
        if (retried.status.value == 429) throw rateLimitedException(retried)
        if (!retried.status.isSuccess()) return ReadDataDomeOutcome.Blocked
        markClientIdVerified()
        return ReadDataDomeOutcome.Recovered(retried.bodyAsText())
    }

    private suspend fun refreshAndRetryIfClientIdChanged(
        urlTemplate: String,
        useAuth: Boolean,
        initialStatus: Int,
        send: suspend (url: String, withAuth: Boolean) -> HttpResponse?,
    ): RetryOutcome {
        var probed = false
        if (useAuth) {
            if (isClientIdRecentlyVerified()) {
                return RetryOutcome.Failed(initialStatus, probedClientId = false)
            }
            probed = true
            if (probeClientId(clientId)) {
                markClientIdVerified()
                return RetryOutcome.Failed(initialStatus, probedClientId = true)
            }
        }
        val previousClientId = clientId
        val refreshed = refreshClientId()
        if (useAuth && (refreshed == null || refreshed == previousClientId)) {
            return RetryOutcome.Failed(initialStatus, probedClientId = probed)
        }
        val retryResp = send(applyClientId(urlTemplate), useAuth)
            ?: return RetryOutcome.Failed(initialStatus, probedClientId = probed)
        if (retryResp.status.value == 429) throw rateLimitedException(retryResp)
        if (retryResp.status.isSuccess()) {
            markClientIdVerified()
            return RetryOutcome.Success(retryResp.bodyAsText())
        }
        return RetryOutcome.Failed(retryResp.status.value, probedClientId = probed)
    }

    private suspend fun probeAndRetryRotatedClientId(
        urlTemplate: String,
        initialStatus: Int,
        send: suspend (url: String, withAuth: Boolean) -> HttpResponse?,
    ): RetryOutcome {
        if (probeClientId(clientId)) {
            markClientIdVerified()
            return RetryOutcome.Failed(initialStatus, probedClientId = true)
        }
        verifiedClientId = null
        val previousClientId = clientId
        val refreshed = refreshClientId()
        if (refreshed == null || refreshed == previousClientId) {
            return RetryOutcome.Failed(initialStatus, probedClientId = true)
        }
        val retryResp = send(applyClientId(urlTemplate), true)
            ?: return RetryOutcome.Failed(initialStatus, probedClientId = true)
        if (retryResp.status.value == 429) throw rateLimitedException(retryResp)
        if (retryResp.status.isSuccess()) {
            markClientIdVerified()
            return RetryOutcome.Success(retryResp.bodyAsText())
        }
        return RetryOutcome.Failed(retryResp.status.value, probedClientId = true)
    }

    private suspend fun postTelemetryWithRetry(
        label: String,
        requireAuth: Boolean,
        send: suspend (token: String?) -> HttpResponse?,
    ): Boolean {
        tokenManager.ensureFreshAccessTokenIfNeeded()
        val initialToken = oauthToken
        if (requireAuth && initialToken == null) return false

        val firstResp = send(initialToken) ?: return false
        if (firstResp.status.isSuccess()) {
            markClientIdVerified()
            return true
        }
        val firstBodySnippet = firstResp.readBodySnippet(200)
        log.warn("$label HTTP ${firstResp.status.value}: $firstBodySnippet")
        var lastStatus = firstResp.status.value
        if (lastStatus == 403 && dataDome.isDataDomeResponse(firstResp, firstBodySnippet)) {
            return false
        }
        if (lastStatus !in AUTH_RETRY_STATUSES) return false

        var probedClientId = false
        if (!isClientIdRecentlyVerified()) {
            probedClientId = true
            if (refreshClientIdIfProbeFails()) {
                val activeToken = oauthToken
                if (requireAuth && activeToken == null) return false
                val retryResp = send(activeToken) ?: return false
                if (retryResp.status.isSuccess()) {
                    markClientIdVerified()
                    return true
                }
                lastStatus = retryResp.status.value
            }
        }
        if (initialToken != null && lastStatus == 401 && tokenManager.refreshAccessToken(failedToken = initialToken)) {
            val refreshedToken = oauthToken
            if (requireAuth && refreshedToken == null) return false
            val refreshedResp = send(refreshedToken) ?: return false
            if (refreshedResp.status.isSuccess()) {
                markClientIdVerified()
                return true
            }
            lastStatus = refreshedResp.status.value
        }
        if (lastStatus in AUTH_RETRY_STATUSES && !probedClientId && refreshClientIdIfProbeFails()) {
            val activeToken = oauthToken
            if (requireAuth && activeToken == null) return false
            val retryResp = send(activeToken) ?: return false
            if (retryResp.status.isSuccess()) {
                markClientIdVerified()
                return true
            }
        }
        return false
    }

    private suspend fun executeAuthenticatedAction(
        actionName: String,
        urlTemplate: String,
        send: suspend (url: String, token: String) -> HttpResponse,
    ): AuthenticatedActionOutcome {
        val token = tokenManager.ensureFreshAccessTokenIfNeeded()
            ?: throw EchoError.LoginRequired.asException("Sign in to SoundCloud to $actionName.")
        var resp = sendAuthenticatedAction(actionName, applyClientId(urlTemplate), token, send)
        if (resp.status.isSuccess()) {
            markClientIdVerified()
            return AuthenticatedActionOutcome(resp)
        }
        if (resp.status.value == 403) {
            val bodyText = resp.readBodyTextOrEmpty()
            if (dataDome.isDataDomeResponse(resp, bodyText)) {
                return recoverMutationDataDome(
                    actionName = actionName,
                    urlTemplate = urlTemplate,
                    token = token,
                    rejectedToken = dataDome.cookie,
                    firstResp = resp,
                    firstBody = bodyText,
                    send = send,
                )
            }
        }
        var probedClientId = false
        if (resp.status.value in AUTH_RETRY_STATUSES && !isClientIdRecentlyVerified()) {
            probedClientId = true
            if (refreshClientIdIfProbeFails()) {
                val activeToken = oauthToken ?: token
                resp = sendAuthenticatedAction(actionName, applyClientId(urlTemplate), activeToken, send)
                if (resp.status.isSuccess()) {
                    markClientIdVerified()
                    return AuthenticatedActionOutcome(resp)
                }
            }
        }
        if (resp.status.value == 401 && tokenManager.refreshAccessToken(failedToken = token)) {
            val refreshed = oauthToken ?: return AuthenticatedActionOutcome(resp)
            resp = sendAuthenticatedAction(actionName, applyClientId(urlTemplate), refreshed, send)
            if (resp.status.isSuccess()) {
                markClientIdVerified()
                return AuthenticatedActionOutcome(resp)
            }
            if (resp.status.value == 403) {
                return AuthenticatedActionOutcome(resp)
            }
        }
        if (resp.status.value in AUTH_RETRY_STATUSES && !probedClientId && refreshClientIdIfProbeFails()) {
            val activeToken = oauthToken ?: token
            resp = sendAuthenticatedAction(actionName, applyClientId(urlTemplate), activeToken, send)
            if (resp.status.isSuccess()) {
                markClientIdVerified()
                return AuthenticatedActionOutcome(resp)
            }
        }
        if (resp.status.value == 401) {
            throw EchoError.LoginRequired.asException(SESSION_EXPIRED_MESSAGE)
        }
        return AuthenticatedActionOutcome(resp)
    }

    private suspend fun recoverMutationDataDome(
        actionName: String,
        urlTemplate: String,
        token: String,
        rejectedToken: String?,
        firstResp: HttpResponse,
        firstBody: String,
        send: suspend (url: String, token: String) -> HttpResponse,
    ): AuthenticatedActionOutcome {
        dataDome.clearRejectedSession(currentAccount?.id, rejectedToken)
        val activeToken = oauthToken ?: token

        // 1) Single quick silent check in a hidden WebView.
        val silentDeadline = nowMs() + SILENT_ATTEMPT_DEADLINE_MS
        val silentOk = dataDome.renewVerifiedSession(
            accountId = currentAccount?.id,
            clientId = clientId,
            oauthToken = activeToken,
            rejectedToken = rejectedToken,
            forceFresh = false,
            allowInteractive = false,
            deadlineMs = silentDeadline,
            nowMs = nowMs,
        )
        log.warn("DataDome silent check: renewed=$silentOk")
        if (silentOk) {
            val retried = sendAuthenticatedAction(actionName, applyClientId(urlTemplate), oauthToken ?: activeToken, send)
            val retryBody = if (retried.status.value == 403) retried.readBodyTextOrEmpty() else null
            if (retried.status.isSuccess()) {
                markClientIdVerified()
                return AuthenticatedActionOutcome(retried)
            }
            dataDome.clearRejectedSession(currentAccount?.id, dataDome.cookie)
            if (retryBody != null) {
                log.warn("Silent DataDome token rejected on retry: $retryBody".take(160))
            }
            // Silent token was rejected too; fall through straight to the visible captcha.
            dataDome.clearRejectedSession(currentAccount?.id, dataDome.cookie)
        }

        // 2) Open the challenge on screen so the user can complete it. The token is persisted as soon
        // as it is solved, so even if this like call hits its 45s deadline, the next like uses it.
        val visibleDeadline = nowMs() + VISIBLE_CAPTCHA_DEADLINE_MS
        val solved = dataDome.renewVerifiedSession(
            accountId = currentAccount?.id,
            clientId = clientId,
            oauthToken = activeToken,
            rejectedToken = null,
            forceFresh = true,
            allowInteractive = true,
            directInteractive = true,
            deadlineMs = visibleDeadline,
            nowMs = nowMs,
        )
        log.warn("DataDome visible challenge: solved=$solved hasToken=${dataDome.cookie != null}")
        if (!solved) return AuthenticatedActionOutcome(firstResp, cachedBody = firstBody)

        val finalRetry = sendAuthenticatedAction(actionName, applyClientId(urlTemplate), oauthToken ?: activeToken, send)
        if (finalRetry.status.isSuccess()) markClientIdVerified()
        val finalBody = if (finalRetry.status.value == 403) finalRetry.readBodyTextOrEmpty() else null
        return AuthenticatedActionOutcome(finalRetry, cachedBody = finalBody)
    }

    private suspend fun sendAuthenticatedAction(
        actionName: String,
        url: String,
        token: String,
        send: suspend (url: String, token: String) -> HttpResponse,
    ): HttpResponse = try {
        send(url, token).also { captureDatadomeCookie(it) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: EchoException) {
        throw e
    } catch (t: Throwable) {
        val msg = t.message ?: "SoundCloud $actionName request failed"
        throw EchoError.Network(message = msg).asException(msg, cause = t)
    }

    private suspend fun refreshClientIdIfProbeFails(): Boolean {
        if (probeClientId(clientId)) {
            markClientIdVerified()
            return false
        }
        verifiedClientId = null
        val previous = clientId
        val refreshed = refreshClientId()
        return refreshed != null && refreshed != previous
    }

    private fun markClientIdVerified(id: String = clientId) {
        verifiedClientId = id
        verifiedClientIdAtMs = nowMs()
    }

    private fun isClientIdRecentlyVerified(): Boolean =
        verifiedClientId == clientId && (nowMs() - verifiedClientIdAtMs) < CLIENT_ID_VERIFY_TTL_MS

    private suspend fun requireMutationSuccess(outcome: AuthenticatedActionOutcome, actionName: String) {
        val resp = outcome.response
        if (resp.status.isSuccess()) return
        val status = resp.status.value
        val datadome = resp.headers["x-datadome"]
        val rawSnippet = outcome.cachedBody?.trim() ?: resp.readBodySnippet(900)
        val tParam = CHALLENGE_T_REGEX.find(rawSnippet)?.groupValues?.get(1)
        val bodySnippet = (if (tParam != null) "challenge_t=$tParam " else "") + rawSnippet.take(300)
        log.warn("SoundCloud $actionName failed: HTTP $status datadome=$datadome body=$bodySnippet")
        val isHardBlock = dataDome.isHardBlockResponse(resp, outcome.cachedBody ?: bodySnippet)
        val isDataDome = isHardBlock || !datadome.isNullOrBlank() || dataDome.isDataDomeResponse(resp, bodySnippet)
        val detail = when {
            isHardBlock -> " (HTTP $status, blocked by DataDome)"
            isDataDome -> " (HTTP $status, DataDome)"
            else -> " (HTTP $status)"
        }
        val message = "SoundCloud $actionName failed$detail"
        val error = when (status) {
            401 -> EchoError.LoginRequired
            403 -> if (isDataDome) {
                EchoError.Network(statusCode = status, message = message)
            } else {
                EchoError.Unauthorized
            }
            429 -> EchoError.RateLimited(retryAfterMs = parseRetryAfterMs(resp))
            else -> EchoError.Network(statusCode = status, message = message)
        }
        throw error.asException(message)
    }

    private fun parseRetryAfterMs(resp: HttpResponse): Long? {
        val raw = resp.headers[HttpHeaders.RetryAfter]?.trim() ?: return null
        val seconds = raw.toLongOrNull()?.takeIf { it > 0L } ?: return null
        return seconds * 1_000L
    }

    private fun rateLimitedException(resp: HttpResponse, message: String? = null): EchoException {
        val error = EchoError.RateLimited(retryAfterMs = parseRetryAfterMs(resp))
        return if (message != null) error.asException(message) else error.asException()
    }

    private suspend fun captureDatadomeCookie(resp: HttpResponse) {
        dataDome.captureFromResponse(resp, currentAccount?.id)
    }

    private fun prioritizeWebViewCookies(cookiesByUrl: Map<String, List<WebCookie>>): List<WebCookie> {
        val primary = mutableListOf<WebCookie>()
        val secondary = mutableListOf<WebCookie>()
        for ((key, value) in cookiesByUrl) {
            val host = SoundCloudSession.extractUrlHost(key)
            if (host == "soundcloud.com" || host == "www.soundcloud.com") {
                primary += value
            } else {
                secondary += value
            }
        }
        return primary + secondary
    }

    private fun extractCookieValue(
        cookies: List<WebCookie>,
        cookieName: String,
        transform: (String) -> String?,
    ): String? = cookies.firstNotNullOfOrNull { cookie ->
        if (cookie.name.trim() == cookieName) transform(cookie.value) else null
    }

    private fun buildMediaResolveUrl(
        targetUrl: String,
        trackAuth: String?,
        secretToken: String?,
    ): String {
        val existingParams = queryParamNames(targetUrl)
        var hasQuery = '?' in targetUrl
        return buildString(targetUrl.length + 64) {
            append(targetUrl)
            fun appendParam(name: String, value: String) {
                append(if (hasQuery) '&' else '?')
                hasQuery = true
                append(name).append('=').append(value)
            }
            if ("client_id" !in existingParams) {
                appendParam("client_id", clientId)
            }
            if (!trackAuth.isNullOrBlank() && "track_authorization" !in existingParams) {
                appendParam("track_authorization", SoundCloudSession.encodeUrlComponent(trackAuth))
            }
            if (!secretToken.isNullOrBlank() && "secret_token" !in existingParams) {
                appendParam("secret_token", SoundCloudSession.encodeUrlComponent(secretToken))
            }
        }
    }

    private fun queryParamNames(url: String): Set<String> {
        val query = url.substringAfter('?', "").substringBefore('#')
        if (query.isEmpty()) return emptySet()
        return query.split('&')
            .mapNotNull { part -> part.substringBefore('=').takeIf { it.isNotEmpty() } }
            .toSet()
    }

    private fun HttpRequestBuilder.applyAuthenticatedMutationHeaders(token: String) {
        applyHeaders(authHeaders(includeAuth = false))
        applyHeaders(mutationBrowserHeaders())
        header("Authorization", "OAuth $token")
    }

    private fun mutationBrowserHeaders(): Map<String, String> = dataDome.browserClientHeaders()

    private fun HttpRequestBuilder.applyHeaders(map: Map<String, String>) {
        map.forEach { (key, value) -> header(key, value) }
    }

    private fun authHeaders(includeAuth: Boolean): Map<String, String> = buildMap {
        this["Accept"] = "application/json"
        this["User-Agent"] = currentUserAgent()
        this["Origin"] = SoundCloudApi.WEB_HOME_URL
        this["Referer"] = "${SoundCloudApi.WEB_HOME_URL}/"
        if (includeAuth) {
            oauthToken?.let { this["Authorization"] = "OAuth $it" }
        }
        dataDome.cookie?.let { dd ->
            this[SoundCloudDataDome.HEADER_CLIENT_ID] = dd
            this["Cookie"] = "datadome=$dd"
        }
    }

    private fun browserLikeHeaders(): Map<String, String> = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/javascript,*/*;q=0.8",
        "User-Agent" to currentUserAgent(),
    )

    private fun extractAppVersion(html: String): String? =
        APP_VERSION_REGEX.find(html)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }

    private fun extractScriptAssetUrls(html: String): List<String> {
        val urls = mutableListOf<String>()
        var searchFrom = 0
        while (searchFrom < html.length) {
            val idx = html.indexOf(ASSET_PREFIX, searchFrom)
            if (idx < 0) break
            val end = html.indexOf('"', idx)
            if (end > idx) {
                val candidate = html.substring(idx, end)
                if (candidate.endsWith(".js")) {
                    urls += candidate
                }
                searchFrom = end + 1
            } else {
                searchFrom = idx + ASSET_PREFIX.length
            }
        }
        return urls
    }

    private fun extractClientIdFromScript(script: String): String? {
        var searchFrom = 0
        while (searchFrom < script.length) {
            val idx = script.indexOf(SoundCloudApi.CLIENT_ID_KEY, searchFrom)
            if (idx < 0) return null
            val afterKey = idx + SoundCloudApi.CLIENT_ID_KEY.length
            val sliceEnd = minOf(script.length, afterKey + 64)
            if (afterKey < sliceEnd) {
                val match = CLIENT_ID_SLICE_REGEX.find(script.substring(afterKey, sliceEnd))
                if (match != null) return match.groupValues[1]
            }
            searchFrom = afterKey
        }
        return null
    }

    internal companion object {
        const val GRAPHQL_URL: String = "https://graph.soundcloud.com/graphql"
        const val DESKTOP_USER_AGENT: String =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"

        private const val SESSION_EXPIRED_MESSAGE: String =
            "Your SoundCloud session has expired. Please sign in again."
        private const val ASSET_PREFIX: String = "https://a-v2.sndcdn.com/assets/"
        private const val CLIENT_ID_VERIFY_TTL_MS: Long = 20L * 60L * 1000L
        private const val SILENT_ATTEMPT_DEADLINE_MS: Long = 12_000L
        private const val VISIBLE_CAPTCHA_DEADLINE_MS: Long = 25_000L
        private val AUTH_FALLBACK_STATUSES = setOf(401, 403, 404, 405)
        private val AUTH_RETRY_STATUSES = setOf(401, 403)
        private val CLIENT_ID_PARAM_REGEX = Regex("client_id=[^&]+")
        private val CHALLENGE_T_REGEX = Regex("[?&]t=([a-zA-Z]+)")
        private val CLIENT_ID_SLICE_REGEX = Regex("""^[:=]\s*["']([a-zA-Z0-9]{30,34})["']""")
        private val APP_VERSION_REGEX = Regex("""(?:__sc_version\s*=\s*|"buildVersion"\s*:\s*)"?(\d+)"?""")
        private val HTML_LINK_TAG_REGEX = Regex("""<link\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val HTML_META_TAG_REGEX = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val HTML_ATTR_REL_REGEX = Regex("""\srel\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
        private val HTML_ATTR_HREF_REGEX = Regex("""\shref\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
        private val HTML_ATTR_PROPERTY_REGEX = Regex("""\sproperty\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
        private val HTML_ATTR_NAME_REGEX = Regex("""\sname\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
        private val HTML_ATTR_CONTENT_REGEX = Regex("""\scontent\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
    }
}
