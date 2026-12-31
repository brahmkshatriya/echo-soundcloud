package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.dsl.EchoAccounts
import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.models.Account
import dev.brahmkshatriya.echo.models.EchoException
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class SoundCloudTokenManager(
    private val http: HttpClient,
    private val accounts: EchoAccounts,
    private val log: EchoLogger,
    private val currentWebClientId: () -> String,
    private val userAgent: () -> String,
    private val nowEpochSeconds: () -> Long = { Clock.System.now().epochSeconds },
) {
    var currentAccount: Account? = null
        private set

    var accessToken: String? = null
        private set

    var refreshToken: String? = null
        private set

    var tokenClientId: String? = null
        private set

    private var accessTokenExpiresAtEpochSeconds: Long? = null
    private val refreshMutex = Mutex()

    private data class RefreshedTokens(
        val accessToken: String,
        val refreshToken: String?,
    )

    private sealed interface DirectRefreshOutcome {
        data class Refreshed(val tokens: RefreshedTokens) : DirectRefreshOutcome
        data object InvalidGrant : DirectRefreshOutcome
        data object Failed : DirectRefreshOutcome
    }

    suspend fun onAccountChanged(account: Account?, secrets: Map<String, String> = emptyMap()) {
        currentAccount = account
        clearInMemoryTokens()
        if (account == null) return

        val effectiveSecrets = secrets.ifEmpty { accounts.getSecretsQuietly(account.id) }
        if (currentAccount?.id != account.id) return

        val storedAccess = effectiveSecrets[AUTH_TOKEN_KEY]?.takeIf(String::isNotBlank)
        val storedRefresh = effectiveSecrets[REFRESH_TOKEN_KEY]?.takeIf(String::isNotBlank)
        val storedClientId = effectiveSecrets[TOKEN_CLIENT_ID_KEY]
            ?.takeIf(String::isNotBlank)
            ?.let(SoundCloudSession::clientId)

        val normalizedAccess = SoundCloudSession.normalize(storedAccess)
        val claims = SoundCloudSession.parseJwtClaims(normalizedAccess)
        accessToken = normalizedAccess
        refreshToken = SoundCloudSession.normalize(storedRefresh)
        tokenClientId = storedClientId ?: claims?.clientId
        accessTokenExpiresAtEpochSeconds = claims?.expiresAtEpochSeconds
    }

    fun saveAuthenticatedSession(
        account: Account,
        accessToken: String,
        refreshToken: String?,
        clientIdHint: String? = null,
    ): Map<String, String> {
        val claims = SoundCloudSession.parseJwtClaims(accessToken)
        val resolvedClientId = claims?.clientId
            ?: SoundCloudSession.clientId(clientIdHint)
            ?: tokenClientId
        currentAccount = account
        this.accessToken = accessToken
        this.refreshToken = refreshToken
        this.tokenClientId = resolvedClientId
        this.accessTokenExpiresAtEpochSeconds = claims?.expiresAtEpochSeconds
        return buildSessionSecrets(
            access = accessToken,
            refresh = refreshToken,
            clientId = resolvedClientId,
        )
    }

    suspend fun ensureFreshAccessTokenIfNeeded(): String? {
        val current = accessToken ?: return null
        val exp = accessTokenExpiresAtEpochSeconds
        if (exp != null && refreshToken != null && nowEpochSeconds() + PROACTIVE_REFRESH_BUFFER_SECONDS >= exp) {
            refreshAccessToken(failedToken = current)
        }
        return accessToken
    }

    /**
     * Rotates the active SoundCloud access token using the stored refresh token.
     *
     * Serialized via [refreshMutex] so concurrent 401 responses coalesce into a single refresh
     * request and reuse an already-rotated token if [failedToken] is stale.
     */
    suspend fun refreshAccessToken(failedToken: String?): Boolean = refreshMutex.withLock {
        val accountId = currentAccount?.id
        val current = accessToken
        if (failedToken != null && current != null && current != failedToken) {
            return@withLock true
        }
        val activeRefresh = refreshToken ?: return@withLock false
        val refreshed = performRefresh(
            accountId = accountId,
            currentAccess = current,
            currentRefresh = activeRefresh,
        ) ?: return@withLock false
        if (currentAccount?.id != accountId) {
            return@withLock false
        }
        val claims = SoundCloudSession.parseJwtClaims(refreshed.accessToken)
        val rotatedRefresh = refreshed.refreshToken ?: activeRefresh
        val updatedClientId = claims?.clientId ?: tokenClientId

        accessToken = refreshed.accessToken
        refreshToken = rotatedRefresh
        tokenClientId = updatedClientId
        accessTokenExpiresAtEpochSeconds = claims?.expiresAtEpochSeconds

        accountId?.let { id ->
            persistTokens(
                accountId = id,
                access = refreshed.accessToken,
                refresh = rotatedRefresh,
                clientId = updatedClientId,
            )
        }
        true
    }

    private suspend fun performRefresh(
        accountId: String?,
        currentAccess: String?,
        currentRefresh: String,
    ): RefreshedTokens? {
        val candidateClientIds = buildList {
            SoundCloudSession.parseJwtClaims(currentAccess)?.clientId?.let(::add)
            tokenClientId?.let(::add)
            SoundCloudSession.clientId(currentWebClientId())?.let(::add)
        }.distinct()

        for (candidateClientId in candidateClientIds) {
            when (val outcome = tryDirectOAuthRefresh(candidateClientId, currentRefresh)) {
                is DirectRefreshOutcome.Refreshed -> return outcome.tokens
                DirectRefreshOutcome.InvalidGrant -> {
                    log.warn("SoundCloud refresh token rejected (invalid_grant); re-authentication required")
                    revokeRefreshToken(accountId, currentRefresh)
                    return null
                }
                DirectRefreshOutcome.Failed -> continue
            }
        }

        return tryWebProxyRefresh(accountId, currentAccess, currentRefresh)
    }

    private suspend fun tryDirectOAuthRefresh(
        clientId: String,
        currentRefresh: String,
    ): DirectRefreshOutcome {
        val formBody = buildString {
            append("client_id=").append(SoundCloudSession.encodeUrlComponent(clientId))
            append("&grant_type=refresh_token")
            append("&refresh_token=").append(SoundCloudSession.encodeUrlComponent(currentRefresh))
        }
        val response = try {
            http.post(OAUTH_TOKEN_URL) {
                header("Accept", "application/json; charset=utf-8")
                header("User-Agent", userAgent())
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(formBody)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: EchoException) {
            throw e
        } catch (t: Throwable) {
            log.warn("SoundCloud direct OAuth refresh request failed: ${t.message}")
            return DirectRefreshOutcome.Failed
        }

        val bodyText = response.readBodyTextOrEmpty()

        if (!response.status.isSuccess()) {
            val errorCode = parseJsonObjectOrNull(bodyText)?.stringOrNull("error")?.lowercase()
            if (errorCode == "invalid_grant") {
                return DirectRefreshOutcome.InvalidGrant
            }
            log.warn("SoundCloud OAuth refresh returned HTTP ${response.status.value} (error=${errorCode ?: "unknown"})")
            return DirectRefreshOutcome.Failed
        }

        val root = parseJsonObjectOrNull(bodyText) ?: return DirectRefreshOutcome.Failed
        val newAccess = SoundCloudSession.normalize(root.stringOrNull("access_token"))
            ?: return DirectRefreshOutcome.Failed
        val newRefresh = SoundCloudSession.normalize(root.stringOrNull("refresh_token"))
        return DirectRefreshOutcome.Refreshed(RefreshedTokens(accessToken = newAccess, refreshToken = newRefresh))
    }

    private suspend fun tryWebProxyRefresh(
        accountId: String?,
        currentAccess: String?,
        currentRefresh: String,
    ): RefreshedTokens? {
        val cookieHeader = buildString {
            if (!currentAccess.isNullOrBlank()) {
                append("oauth_token=").append(currentAccess).append("; ")
            }
            append("oauth_refresh_token=").append(currentRefresh)
        }
        val response = try {
            http.post(WEB_PROXY_REFRESH_URL) {
                header("Accept", "application/json")
                header("User-Agent", userAgent())
                header("Origin", WEB_ORIGIN)
                header("Referer", "$WEB_ORIGIN/")
                header("Cookie", cookieHeader)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: EchoException) {
            throw e
        } catch (t: Throwable) {
            log.warn("SoundCloud web proxy refresh request failed: ${t.message}")
            return null
        }

        if (response.status.value == 401) {
            revokeRefreshToken(accountId, currentRefresh)
            return null
        }
        if (!response.status.isSuccess()) return null

        val cookies = SoundCloudSession.parseSetCookieHeaders(response.headers.getAll("Set-Cookie").orEmpty())
        val newAccess = SoundCloudSession.normalize(cookies["oauth_token"]) ?: return null
        val newRefresh = SoundCloudSession.normalize(cookies["oauth_refresh_token"])
        return RefreshedTokens(accessToken = newAccess, refreshToken = newRefresh)
    }

    private suspend fun revokeRefreshToken(accountId: String?, attemptedRefresh: String) {
        if (currentAccount?.id != accountId || refreshToken != attemptedRefresh) return
        refreshToken = null
        accountId?.let { id -> accounts.removeSecretQuietly(REFRESH_TOKEN_KEY, id) }
    }

    private suspend fun persistTokens(
        accountId: String,
        access: String,
        refresh: String?,
        clientId: String?,
    ) {
        accounts.putSecretsQuietly(
            secrets = buildSessionSecrets(access = access, refresh = refresh, clientId = clientId),
            accountId = accountId,
            log = log,
        )
        if (refresh == null) {
            accounts.removeSecretQuietly(REFRESH_TOKEN_KEY, accountId)
        }
    }

    private fun buildSessionSecrets(
        access: String,
        refresh: String?,
        clientId: String?,
    ): Map<String, String> = buildMap {
        put(AUTH_TOKEN_KEY, access)
        if (refresh != null) put(REFRESH_TOKEN_KEY, refresh)
        if (clientId != null) put(TOKEN_CLIENT_ID_KEY, clientId)
    }

    private fun clearInMemoryTokens() {
        accessToken = null
        refreshToken = null
        tokenClientId = null
        accessTokenExpiresAtEpochSeconds = null
    }

    companion object {
        const val OAUTH_TOKEN_URL: String = "https://secure.soundcloud.com/oauth/token"
        const val WEB_PROXY_REFRESH_URL: String = "https://soundcloud.com/n/api/refresh-token"
        const val WEB_ORIGIN: String = "https://soundcloud.com"
        const val AUTH_TOKEN_KEY: String = "auth_token"
        const val REFRESH_TOKEN_KEY: String = "refresh_token"
        const val TOKEN_CLIENT_ID_KEY: String = "token_client_id"
        private const val PROACTIVE_REFRESH_BUFFER_SECONDS: Long = 180L
    }
}
