package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.dsl.EchoCredentials
import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.dsl.EchoStorage
import dev.brahmkshatriya.echo.dsl.EchoWebView
import dev.brahmkshatriya.echo.models.WebCookie
import dev.brahmkshatriya.echo.models.WebProfile
import dev.brahmkshatriya.echo.models.WebViewResult
import dev.brahmkshatriya.echo.models.WebViewTask
import io.ktor.client.statement.HttpResponse
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class WebLoginMetadata(
    val userAgent: String?,
    val cookie: String?,
)

internal class SoundCloudDataDome(
    private val storage: EchoStorage,
    private val credentials: EchoCredentials,
    private val log: EchoLogger,
    private val webView: EchoWebView?,
) {
    var cookie: String? = null
        private set

    var userAgent: String? = null
        private set

    var acceptLanguage: String = "en-GB,en-US;q=0.9,en;q=0.8"
        private set

    private var capturedHints: Map<String, String> = emptyMap()

    private val challengeMutex = Mutex()
    private val bootstrapMutex = Mutex()

    suspend fun initialize() {
        userAgent = sanitizeHeaderValue(storage.readPersistentTextOrNull(WEB_USER_AGENT_KEY))
        capturedHints = loadHints()
        acceptLanguage = storage.readPersistentTextOrNull(ACCEPT_LANGUAGE_KEY)?.trim()
            ?.takeIf { it.isNotBlank() && '\n' !in it && '\r' !in it }
            ?: acceptLanguage
    }

    suspend fun onAccountChanged(accountId: String?) {
        cookie = accountId?.let { id -> readStoredToken(id) }
    }

    fun effectiveUserAgent(fallback: String): String =
        userAgent?.takeIf { it.isNotBlank() } ?: fallback

    /**
     * Browser client-hint and language headers matching the browser that minted the DataDome token.
     * Uses the WebView's own `navigator.userAgentData` when captured, otherwise derives consistent
     * values from the User-Agent string (so Android never claims `Linux` / non-mobile).
     */
    fun browserClientHeaders(): Map<String, String> = buildMap {
        val hints = capturedHints.takeIf { it.isNotEmpty() }
            ?: deriveClientHintsFromUserAgent(effectiveUserAgent(""))
        putAll(hints)
        put("Sec-Fetch-Site", "same-site")
        put("Sec-Fetch-Mode", "cors")
        put("Sec-Fetch-Dest", "empty")
        put("Accept-Language", acceptLanguage)
    }

    private suspend fun loadHints(): Map<String, String> {
        val raw = storage.readPersistentTextOrNull(CLIENT_HINTS_KEY) ?: return emptyMap()
        val obj = parseJsonObjectOrNull(raw) ?: return emptyMap()
        return HINT_KEYS.mapNotNull { key -> obj.nonBlankStringOrNull(key)?.let { key to it } }.toMap()
    }

    private suspend fun saveHintsFromPayload(payload: JsonObject) {
        val ua = sanitizeHeaderValue(payload.nonBlankStringOrNull("ua"))
        val hintsJson = payload.nonBlankStringOrNull("hints")?.let { parseJsonObjectOrNull(it) }
        val hints = if (hintsJson != null) {
            HINT_KEYS.mapNotNull { key ->
                sanitizeHeaderValue(hintsJson.nonBlankStringOrNull(key))?.let { key to it }
            }.toMap().takeIf { it.containsKey("sec-ch-ua") }
        } else {
            null
        }
        val effectiveUa = ua ?: userAgent
        val resolved = hints ?: effectiveUa?.let { deriveClientHintsFromUserAgent(it) }
        if (resolved != null) {
            capturedHints = resolved
            val encoded = buildString {
                append('{')
                append(resolved.entries.joinToString(",") { (k, v) -> "\"$k\":\"$v\"" })
                append('}')
            }
            storage.writePersistentTextQuietly(CLIENT_HINTS_KEY, encoded)
        }
        val lang = sanitizeHeaderValue(payload.nonBlankStringOrNull("lang"))
        if (lang != null && ',' in lang || lang != null && ';' in lang) {
            acceptLanguage = lang
            storage.writePersistentTextQuietly(ACCEPT_LANGUAGE_KEY, lang)
        }
    }

    suspend fun saveCookie(accountId: String?, value: String?) {
        val cleaned = sanitizeCookieToken(value) ?: return
        cookie = cleaned
        accountId?.let { id ->
            storage.writePersistentTextQuietly(tokenKey(id), cleaned)
            credentials.removeQuietly(datadomeKey(id))
        }
    }

    suspend fun clearRejectedSession(accountId: String?, rejectedToken: String?) {
        if (rejectedToken == null || cookie == rejectedToken) {
            cookie = null
            if (accountId != null) deletePersistentToken(accountId)
        }
    }

    private suspend fun deletePersistentToken(accountId: String) {
        try {
            storage.delete(EchoStorage.StorageArea.Persistent, tokenKey(accountId))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }

    private suspend fun readStoredToken(accountId: String): String? {
        // Legacy keyring tokens were often captured from 403 responses, so drop them and only
        // trust tokens that this extension minted from a successful response.
        credentials.removeQuietly(datadomeKey(accountId))
        return storage.readPersistentTextOrNull(tokenKey(accountId))
            ?.let { sanitizeCookieToken(it) }
    }

    private fun tokenKey(accountId: String): String = "sc_dd_verified_$accountId"

    suspend fun renewVerifiedSession(
        accountId: String?,
        clientId: String,
        oauthToken: String?,
        rejectedToken: String?,
        forceFresh: Boolean = false,
        allowInteractive: Boolean = true,
        directInteractive: Boolean = false,
        deadlineMs: Long,
        nowMs: () -> Long,
    ): Boolean {
        val runner = webView ?: return false
        return bootstrapMutex.withLock {
            val existing = cookie
            if (!forceFresh && existing != null && (rejectedToken == null || existing != rejectedToken)) {
                return@withLock true
            }
            cookie = null
            if (accountId != null) deletePersistentToken(accountId)
            val remainingMs = deadlineMs - nowMs()
            val hiddenBudget = minOf(HIDDEN_SESSION_BUDGET_MS, (remainingMs - 3_000L).coerceAtLeast(0L))
            if (!directInteractive && hiddenBudget >= 5_000L) {
                val hidden = runSessionWebView(
                    runner = runner,
                    clientId = clientId,
                    oauthToken = oauthToken.orEmpty(),
                    interactive = false,
                    budgetMs = hiddenBudget,
                )
                if (hidden != null && applySessionResult(hidden, accountId) == SessionResult.Ok) {
                    return@withLock true
                }
            }
            if (!allowInteractive) return@withLock false
            val interactiveBudget = (deadlineMs - nowMs() - 3_000L).coerceAtLeast(0L)
            if (interactiveBudget < 6_000L) return@withLock false
            val shown = runSessionWebView(
                runner = runner,
                clientId = clientId,
                oauthToken = oauthToken.orEmpty(),
                interactive = true,
                budgetMs = interactiveBudget,
                            )
            shown != null && applySessionResult(shown, accountId) == SessionResult.Ok
        }
    }

    private suspend fun runSessionWebView(
        runner: EchoWebView,
        clientId: String,
        oauthToken: String,
        interactive: Boolean,
        budgetMs: Long,
    ): WebViewResult? = try {
        runner.run(
            WebViewTask(
                url = SoundCloudApi.WEB_HOME_URL + "/discover?echo_dd_boot=1",
                headers = mapOf("Referer" to "${SoundCloudApi.WEB_HOME_URL}/"),
                profile = WebProfile.Ephemeral,
                interactive = interactive,
                captureCookieUrls = listOf(SoundCloudApi.WEB_HOME_URL, SoundCloudApi.API_V2),
                userScripts = listOf(
                    buildSessionCaptureScript(clientId, oauthToken, budgetMs),
                ),
                awaitPostMessage = true,
                evaluateJsOnStop = SESSION_RESULT_READ_JS,
            ),
        )
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("SoundCloud DataDome session bootstrap WebView failed: ${t.message}")
        null
    }

    private enum class SessionResult { Ok, NeedsManual, Failed }

    private suspend fun applySessionResult(result: WebViewResult, accountId: String?): SessionResult {
        val jsPayload = result.jsResult?.let { parseJsPayload(it) }
        var token: String? = sanitizeCookieToken(jsPayload?.nonBlankStringOrNull("dd"))
            ?.takeIf { jsPayload?.nonBlankStringOrNull("verified") == "1" }
        var capturedUa: String? = sanitizeHeaderValue(jsPayload?.nonBlankStringOrNull("ua"))
        val hintsPayload: JsonObject? = jsPayload?.takeIf { it.nonBlankStringOrNull("hints") != null }
        var manualNeeded = jsPayload?.nonBlankStringOrNull("probes").orEmpty().endsWith("captcha")
        log.warn("Session WebView event result: hasToken=${token != null} manual=$manualNeeded messages=${result.messages.size}")
        if (token == null) return if (manualNeeded) SessionResult.NeedsManual else SessionResult.Failed
        if (capturedUa != null) {
            userAgent = capturedUa
            storage.writePersistentTextQuietly(WEB_USER_AGENT_KEY, capturedUa)
        }
        if (hintsPayload != null) saveHintsFromPayload(hintsPayload)
        saveCookie(accountId, token)
        return SessionResult.Ok
    }

    var lastLoginHintsPayload: JsonObject? = null
        private set

    fun parseWebLoginMetadata(cookieFromJar: String?, jsResult: String?): WebLoginMetadata {
        val payload = parseJsPayload(jsResult)
        lastLoginHintsPayload = payload
        val capturedUa = sanitizeHeaderValue(payload?.nonBlankStringOrNull("ua"))
        val effectiveCookie = sanitizeCookieToken(cookieFromJar)
            ?: sanitizeCookieToken(payload?.nonBlankStringOrNull("dd"))
        return WebLoginMetadata(userAgent = capturedUa, cookie = effectiveCookie)
    }

    suspend fun saveWebLoginMetadata(accountId: String?, metadata: WebLoginMetadata) {
        if (metadata.userAgent != null) {
            userAgent = metadata.userAgent
            storage.writePersistentTextQuietly(WEB_USER_AGENT_KEY, metadata.userAgent)
        }
        lastLoginHintsPayload?.let { saveHintsFromPayload(it) }
        lastLoginHintsPayload = null
        // Login's datadome cookie was never verified for write endpoints; do not reuse it as a
        // verified token. Also clear any old stored token so the first like refreshes cleanly.
        cookie = null
        if (accountId != null) deletePersistentToken(accountId)
    }

    suspend fun captureFromResponse(resp: HttpResponse, accountId: String?) {
        // Only rotate onto tokens that came from a successful response; 403 responses carry blocked tokens.
        if (!resp.status.value.toString().startsWith("2")) return
        val rawHeaders = buildList {
            addAll(resp.headers.getAll(HEADER_X_SET_COOKIE).orEmpty())
            addAll(resp.headers.getAll(HEADER_X_SF_CC_SET_COOKIE).orEmpty())
            addAll(resp.headers.getAll("Set-Cookie").orEmpty())
        }
        if (rawHeaders.isEmpty()) return
        val updated = SoundCloudSession.parseSetCookieHeaders(rawHeaders)["datadome"]
        saveCookie(accountId, updated)
    }

    fun isDataDomeResponse(resp: HttpResponse, bodyText: String?): Boolean {
        if (resp.status.value != 403) return false
        if (!resp.headers["x-datadome"].isNullOrBlank()) return true
        if (!resp.headers["x-dd-b"].isNullOrBlank()) return true
        if (bodyText.isNullOrBlank()) return false
        val url = parseJsonObjectOrNull(bodyText)?.nonBlankStringOrNull("url") ?: return false
        return isTrustedChallengeUrl(url)
    }

    fun isHardBlockResponse(resp: HttpResponse, bodyText: String?): Boolean {
        if (resp.status.value != 403 || bodyText.isNullOrBlank()) return false
        val url = parseJsonObjectOrNull(bodyText)?.nonBlankStringOrNull("url") ?: return false
        return isTrustedChallengeUrl(url) && isHardBlockChallengeUrl(url)
    }

    suspend fun extractChallengeUrl(resp: HttpResponse, bodyText: String?): String? {
        if (resp.status.value != 403 || bodyText.isNullOrBlank()) return null
        val url = parseJsonObjectOrNull(bodyText)?.nonBlankStringOrNull("url") ?: return null
        if (!isTrustedChallengeUrl(url)) return null
        if (isHardBlockChallengeUrl(url)) {
            log.warn("SoundCloud DataDome returned a hard block (t=bv); skipping interactive challenge WebView")
            return null
        }
        return url
    }

    suspend fun resolveInteractiveChallenge(
        challengeUrl: String,
        failedCookie: String?,
        accountId: String?,
    ): Boolean {
        val runner = webView ?: return false
        if (!isTrustedChallengeUrl(challengeUrl)) return false
        return challengeMutex.withLock {
            if (cookie != null && cookie != failedCookie) {
                return@withLock true
            }
            val result = runChallengeWebView(runner, challengeUrl, failedCookie) ?: return@withLock false
            applyChallengeResult(result, accountId)
        }
    }

    private suspend fun runChallengeWebView(
        runner: EchoWebView,
        challengeUrl: String,
        failedCookie: String?,
    ): WebViewResult? = try {
        runner.run(
            WebViewTask(
                url = challengeUrl,
                headers = mapOf("Referer" to "${SoundCloudApi.WEB_HOME_URL}/"),
                profile = WebProfile.Persistent(DATADOME_WEB_PROFILE),
                interactive = true,
                captureCookieUrls = listOf(
                    SoundCloudApi.WEB_HOME_URL,
                    SoundCloudApi.API_V2,
                    challengeUrl,
                ),
                userScripts = listOf(buildChallengeUserScript(failedCookie)),
                awaitPostMessage = true,
            ),
        )
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log.warn("SoundCloud DataDome verification WebView did not complete: ${t.message}")
        null
    }

    private suspend fun applyChallengeResult(result: WebViewResult, accountId: String?): Boolean {
        var resolvedToken: String? = null
        var resolvedUa: String? = null
        for (rawMessage in result.messages.asReversed()) {
            val payload = parseJsPayload(rawMessage)
            if (payload != null) {
                if (resolvedUa == null) {
                    resolvedUa = sanitizeHeaderValue(payload.nonBlankStringOrNull("userAgent"))
                        ?: sanitizeHeaderValue(payload.nonBlankStringOrNull("ua"))
                }
                if (resolvedToken == null) {
                    resolvedToken = extractTokenFromRawCookie(payload.nonBlankStringOrNull("cookie"))
                        ?: sanitizeCookieToken(payload.nonBlankStringOrNull("ddSession"))
                }
            } else if (resolvedToken == null) {
                resolvedToken = extractTokenFromRawCookie(rawMessage)
            }
        }
        if (resolvedToken == null) {
            resolvedToken = extractCookieFromWebViewResult(result.cookies)
        }
        if (resolvedUa != null) {
            userAgent = resolvedUa
            storage.writePersistentTextQuietly(WEB_USER_AGENT_KEY, resolvedUa)
        }
        if (resolvedToken == null) return false
        saveCookie(accountId, resolvedToken)
        return true
    }

    private fun extractCookieFromWebViewResult(cookiesByUrl: Map<String, List<WebCookie>>): String? {
        for ((_, cookies) in cookiesByUrl) {
            for (entry in cookies) {
                if (entry.name.trim().equals("datadome", ignoreCase = true)) {
                    sanitizeCookieToken(entry.value)?.let { return it }
                }
            }
        }
        return null
    }

    private fun extractTokenFromRawCookie(raw: String?): String? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val fromHeader = SoundCloudSession.datadomeFromCookies(text)
        if (fromHeader != null) return sanitizeCookieToken(fromHeader)
        return if ('=' !in text) sanitizeCookieToken(text) else null
    }

    private fun parseJsPayload(raw: String?): JsonObject? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        parseJsonObjectOrNull(trimmed)?.let { return it }
        val unwrapped = try {
            (SoundCloudJson.parseToJsonElement(trimmed) as? JsonPrimitive)?.content
        } catch (_: Throwable) {
            null
        } ?: return null
        return parseJsonObjectOrNull(unwrapped)
    }

    private fun sanitizeCookieToken(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val value = trimmed.substringBefore(';').trim()
        if (value.isEmpty()) return null
        return value.takeIf { token ->
            token.none { ch -> ch.isWhitespace() || ch.code < 0x20 || ch.code == 0x7F || ch == ';' }
        }
    }

    private fun sanitizeHeaderValue(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return trimmed.takeIf { v ->
            v.none { ch -> ch == '\r' || ch == '\n' || ch.code < 0x20 || ch.code == 0x7F }
        }
    }

    private fun datadomeKey(accountId: String): String = "sc_datadome_$accountId"

    companion object {
        const val HEADER_CLIENT_ID: String = "x-datadome-clientid"
        private const val HEADER_X_SET_COOKIE: String = "x-set-cookie"
        private const val HEADER_X_SF_CC_SET_COOKIE: String = "x-sf-cc-x-set-cookie"
        private const val WEB_USER_AGENT_KEY: String = "sc_web_user_agent"
        private const val CLIENT_HINTS_KEY: String = "sc_client_hints"
        private const val ACCEPT_LANGUAGE_KEY: String = "sc_accept_language"
        private val HINT_KEYS = listOf("sec-ch-ua", "sec-ch-ua-mobile", "sec-ch-ua-platform")

        internal fun deriveClientHintsFromUserAgent(ua: String): Map<String, String> {
            val isAndroid = "Android" in ua || "Mobile" in ua
            val isMobile = isAndroid || "Mobile" in ua
            val version = Regex("""Chrome/(\d+)""").find(ua)?.groupValues?.get(1) ?: "159"
            val brand = when {
                "EdgA/" in ua || "Edg/" in ua -> "Microsoft Edge"
                isAndroid && "; wv)" in ua -> "Android WebView"
                else -> "Google Chrome"
            }
            return mapOf(
                "sec-ch-ua" to "\"$brand\";v=\"$version\", \"Not/A)Brand\";v=\"8\", \"Chromium\";v=\"$version\"",
                "sec-ch-ua-mobile" to if (isMobile) "?1" else "?0",
                "sec-ch-ua-platform" to if (isAndroid) "\"Android\"" else "\"Linux\"",
            )
        }
        internal const val DATADOME_WEB_PROFILE: String = "soundcloud_datadome"
        private const val HIDDEN_SESSION_BUDGET_MS: Long = 22_000L

        internal val CLIENT_HINTS_CAPTURE_JS: String = """
            (function(){
              var dd='';
              try{dd=localStorage.getItem('ddSession_datadome')||'';}catch(_){}
              var hints=null;
              try{
                var u=navigator.userAgentData;
                if(u&&u.brands){
                  var parts=[];
                  for(var i=0;i<u.brands.length;i++){
                    var maj=String(u.brands[i].version).split('.')[0];
                    parts.push(JSON.stringify(String(u.brands[i].brand))+';v='+JSON.stringify(maj));
                  }
                  hints=JSON.stringify({
                    'sec-ch-ua':parts.join(', '),
                    'sec-ch-ua-mobile':u.mobile?'?1':'?0',
                    'sec-ch-ua-platform':JSON.stringify(String(u.platform||''))
                  });
                }
              }catch(_){}
              var l=[];
              try{
                var nl=navigator.languages||[];
                for(var j=0;j<nl.length;j++){
                  l.push(String(nl[j])+(j===0?'':';q='+Math.max(0.1,(1-j*0.1)).toFixed(1)));
                }
              }catch(_){}
              var savedDd='';
              try{savedDd=localStorage.getItem('echoScDdToken')||'';}catch(_){}
              if(!dd){try{var m2=/(?:^|;\s*)datadome=([^;]+)/i.exec(document.cookie||'');if(m2)dd=m2[1];}catch(_){}}
              return JSON.stringify({
                ua:navigator.userAgent||'',
                dd:savedDd||dd,
                hints:hints,
                lang:l.join(',')||navigator.language||'',
                probes:(function(){try{return localStorage.getItem('echoScProbes')||'none';}catch(_){return 'err';}})(),
                verified:(function(){try{return localStorage.getItem('echoScVerified')||'0';}catch(_){return '0';}})()
              });
            })()
        """.trimIndent()

        /**
         * Runs inside a normal SoundCloud page where DataDome's own tag script is loaded. It drops any
         * stale/poisoned token, performs a read-only probe on a DataDome-protected path so the tag can
         * run any automatic interstitial, and navigates to the stop marker once verified.
         */
        internal fun buildSessionCaptureScript(
            clientId: String,
            oauthToken: String,
            budgetMs: Long,
            ): String {
            val safeId = clientId.filter { it.isLetterOrDigit() }
            val safeToken = oauthToken.filter { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' || it == '~' }
            val safeBudget = budgetMs.coerceIn(5_000L, 60_000L)
            val captureJs = CLIENT_HINTS_CAPTURE_JS
            return """
            (function(){
              if(window.__echoScDdBoot)return;
              window.__echoScDdBoot=true;
              var done=false;
              var timer=null;
              var lastProbeAt=0;
              var lastToken='';
              var probeLog=(function(){try{return sessionStorage.getItem('echoScLog')||'';}catch(_){return '';}})();
              function appendLog(s){
                probeLog=(probeLog+' '+s).trim().slice(0,160);
                try{sessionStorage.setItem('echoScLog',probeLog);}catch(_){}
              }
              var bootStart=(function(){try{var t=Number(sessionStorage.getItem('echoScStart')||0);if(t>0)return t;}catch(_){} var n=Date.now();try{sessionStorage.setItem('echoScStart',String(n));}catch(_){} return n;})();

              // Only wipe cookies/localStorage on the FIRST load of this verification run. DataDome's
              // script reloads the page after it passes, so on that reload we must KEEP its new token.
              var alreadyCleared=(function(){try{return sessionStorage.getItem('echoScCleared')==='1';}catch(_){return false;}})();
              if(!alreadyCleared){
                try{
                  sessionStorage.setItem('echoScCleared','1');
                  localStorage.removeItem('ddSession_datadome');
                  sessionStorage.removeItem('echoScLog');
                  localStorage.removeItem('echoScResult');
                  probeLog='';
                  sessionStorage.setItem('echoScStart',String(bootStart));
                  var names=['datadome','sc_anonymous_id','sc_tracking_anonymous_id'];
                  for(var d=0;d<names.length;d++){
                    for(var h=0;h<3;h++){
                      var dom=h===0?'':(h===1?';domain=.soundcloud.com':';domain=soundcloud.com');
                      document.cookie=names[d]+'=; Max-Age=0; path=/'+dom;
                    }
                  }
                }catch(_){}
              }

              var captureJsText=$captureJs;
              function buildResult(tok){
                var obj=null;
                try{obj=JSON.parse(captureJsText);}catch(_){}
                if(!obj||typeof obj!=='object'){obj={ua:navigator.userAgent||''};}
                if(tok)obj.dd=tok;
                else if(!obj.dd){
                  try{obj.dd=localStorage.getItem('ddSession_datadome')||'';}catch(_){}
                }
                if(!obj.dd){try{var m=/(?:^|;\s*)datadome=([^;]+)/i.exec(document.cookie||'');if(m)obj.dd=m[1];}catch(_){}}
                obj.probes=probeLog;
                return obj;
              }
              function saveResult(obj){
                try{localStorage.setItem('echoScResult',JSON.stringify(obj));}catch(_){}
              }
              function signalDone(){
                try{if(timer)clearTimeout(timer);}catch(_){}
                done=true;
                try{
                  if(window.webviewKmp&&typeof window.webviewKmp.postMessage==='function'){
                    window.webviewKmp.postMessage('done');
                  }
                }catch(_){}
              }
              function postOk(tok){
                if(done)return;
                var obj=buildResult(tok);
                if(!obj.dd){
                  // Token not visible yet (event fired before storage write settled); retry shortly.
                  setTimeout(function(){if(!done)postOk('');},200);
                  return;
                }
                obj.verified='1';
                saveResult(obj);
                signalDone();
              }
              function postFail(reason){
                if(done)return;
                var obj=buildResult('');
                // Cookies/storage were wiped at start of this run, so a token present now was just
                // earned during this run; keep it (e.g. user solved a captcha just before timeout).
                var hasTok=false;
                try{hasTok=!!(obj.dd&&obj.dd.length>20);}catch(_){}
                obj.verified=hasTok?'1':'0';
                obj.probes=(probeLog+' '+reason).trim();
                saveResult(obj);
                signalDone();
              }

              function hasVisibleChallenge(){
                try{
                  var frames=document.querySelectorAll('iframe[src*="captcha-delivery"]');
                  for(var i=0;i<frames.length;i++){
                    if(frames[i].offsetParent!==null&&frames[i].getBoundingClientRect().height>0)return true;
                  }
                }catch(_){}
                return false;
              }

              // DataDome tag dispatches these the instant verification passes and writes the new
              // token into localStorage before firing them, so close immediately without navigating.
              window.addEventListener('dd_response_passed',function(){setTimeout(function(){probe(true);},250);});
              window.addEventListener('dd_captcha_passed',function(){setTimeout(function(){probe(true);},250);});

              var probeUrl='https://api-v2.soundcloud.com/users/0/track_likes/0?client_id=$safeId';
              var probing=false;
              function probe(fromEvent){
                if(done||probing)return;
                probing=true;
                lastProbeAt=Date.now();
                fetch(probeUrl,{method:'PUT',credentials:'include',headers:{'Authorization':'OAuth $safeToken','Content-Type':'application/json'},body:'{}'})
                  .then(function(r){
                    return r.text().then(function(t){
                      probing=false;
                      var m=/[?&]t=([a-z]+)/.exec(t||'');
                      appendLog(r.status+(m?'('+m[1]+')':''));
                      if(r.status!==403){postOk('');}
                    });
                  },function(e){probing=false;appendLog('neterr');});
              }

              function tick(){
                if(done)return;
                var now=Date.now();
                if(now-bootStart>$safeBudget){postFail('timeout');return;}
                // When no challenge overlay is active, probe periodically until one passes.
                if(!hasVisibleChallenge()&&!probing&&now-lastProbeAt>2000){probe(false);}
                timer=setTimeout(tick,500);
              }
              timer=setTimeout(function(){
                if(done)return;
                try{
                  var prev=localStorage.getItem('echoScResult');
                  if(prev){var po=JSON.parse(prev);if(po&&po.verified==='1'&&po.dd){signalDone();return;}}
                }catch(_){}
                if(sessionStorage.getItem('echoScCleared')==='1'&&!hasVisibleChallenge()){
                  // A reload may have happened; check immediately whether we already have a good token.
                  var hasLs='';try{hasLs=localStorage.getItem('ddSession_datadome')||'';}catch(_){}
                  if(hasLs){probe(true);}else{probe(false);}
                }else{
                  probe(false);
                }
                timer=setTimeout(tick,500);
              },300);
              window.addEventListener('pagehide',function(){if(timer)clearTimeout(timer);});
            })();
        """.trimIndent()
        }

        internal val SESSION_RESULT_READ_JS: String = """
            (function(){
              var saved=null;
              try{saved=localStorage.getItem('echoScResult');}catch(_){}
              if(saved){try{return JSON.parse(saved);}catch(_){}}
              return {verified:'0',probes:'no-result-saved'};
            })()
        """.trimIndent()

        internal fun isHardBlockChallengeUrl(url: String): Boolean {
            val query = url.substringAfter('?', "").substringBefore('#')
            if (query.isEmpty()) return false
            for (part in query.split('&')) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val key = part.substring(0, eq).trim()
                if (!key.equals("t", ignoreCase = true)) continue
                val value = part.substring(eq + 1).trim()
                if (value.equals("bv", ignoreCase = true)) return true
            }
            return false
        }

        internal fun isTrustedChallengeUrl(url: String): Boolean {
            if (!url.startsWith("https://", ignoreCase = true)) return false
            if (url.any { ch -> ch.isWhitespace() || ch.code < 0x20 || ch.code == 0x7F }) return false
            val host = SoundCloudSession.extractUrlHost(url) ?: return false
            return host == "captcha-delivery.com" ||
                host.endsWith(".captcha-delivery.com") ||
                host == "datado.me" ||
                host.endsWith(".datado.me") ||
                host == "soundcloud.com" ||
                host.endsWith(".soundcloud.com")
        }

        internal fun buildChallengeUserScript(previousCookie: String?): String {
            val safePrev = previousCookie.orEmpty().filter { ch ->
                ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.' || ch == '~'
            }
            return """
                (function(){
                  if(window.__echoScDdInstalled)return;
                  window.__echoScDdInstalled=true;
                  var prev="$safePrev";
                  var sent=false;
                  var pendingPayload=null;
                  function extractToken(raw){
                    if(!raw||typeof raw!=='string')return '';
                    var m=raw.match(/(?:^|[;\s])datadome=([^;\s]+)/i);
                    if(m&&m[1])return m[1].trim();
                    if(raw.indexOf('=')===-1&&raw.length>=20)return raw.trim();
                    return '';
                  }
                  function postPayload(payload){
                    if(sent)return;
                    if(window.webviewKmp&&typeof window.webviewKmp.postMessage==='function'){
                      sent=true;
                      pendingPayload=null;
                      clearTimers();
                      window.webviewKmp.postMessage(JSON.stringify(payload));
                    }else{
                      pendingPayload=payload;
                    }
                  }
                  function finish(rawCookie,force){
                    if(sent)return;
                    var tok=extractToken(rawCookie);
                    if(!tok)return;
                    if(!force&&prev&&tok===prev)return;
                    postPayload({cookie:'datadome='+tok,userAgent:navigator.userAgent||''});
                  }
                  function checkReadableToken(){
                    if(sent)return;
                    var dd='';
                    try{dd=window.localStorage.getItem('ddSession_datadome')||'';}catch(_){}
                    finish(dd,false);
                    try{finish(document.cookie||'',false);}catch(_){}
                  }
                  var retryTimer=setInterval(function(){
                    if(sent){clearTimers();return;}
                    if(pendingPayload){postPayload(pendingPayload);}
                  },100);
                  var cookiePollTimer=setInterval(function(){
                    if(sent){clearTimers();return;}
                    checkReadableToken();
                  },500);
                  function clearTimers(){
                    if(retryTimer){clearInterval(retryTimer);retryTimer=0;}
                    if(cookiePollTimer){clearInterval(cookiePollTimer);cookiePollTimer=0;}
                  }
                  window.addEventListener('pagehide',clearTimers);
                  window.addEventListener('message',function(e){
                    try{
                      var d=typeof e.data==='string'?JSON.parse(e.data):e.data;
                      if(d&&d.eventType==='passed'&&d.cookie){finish(String(d.cookie),true);}
                    }catch(_){}
                  });
                  try{
                    var host=(window.location&&window.location.hostname||'').toLowerCase();
                    if(host==='soundcloud.com'||host==='www.soundcloud.com'||host==='m.soundcloud.com'){
                      var dd='';
                      try{dd=window.localStorage.getItem('ddSession_datadome')||'';}catch(_){}
                      var tok=extractToken(dd||document.cookie||'');
                      postPayload({cookie:tok?('datadome='+tok):'',redirected:true,userAgent:navigator.userAgent||''});
                    }
                  }catch(_){}
                })();
            """.trimIndent()
        }
    }
}
