package dev.brahmkshatriya.echo.extension.soundcloud

import io.ktor.http.decodeURLQueryComponent

internal data class SoundCloudJwtClaims(
    val clientId: String?,
    val expiresAtEpochSeconds: Long?,
)

internal object SoundCloudSession {
    private val TOKEN_PREFIX_REGEX = Regex("^(?:OAuth|Bearer)\\s+", RegexOption.IGNORE_CASE)
    private val CLIENT_ID_REGEX = Regex("[A-Za-z0-9_-]{16,128}")

    fun normalize(raw: String?): String? {
        var value = raw?.trim()?.removeSurrounding("\"") ?: return null
        if ('%' in value) {
            value = try {
                value.decodeURLQueryComponent(plusIsSpace = false)
            } catch (_: Throwable) {
                value
            }
        }
        value = value.removeSurrounding("\"")
        value = value.replace(TOKEN_PREFIX_REGEX, "").trim()
        if (value.equals("OAuth", ignoreCase = true) || value.equals("Bearer", ignoreCase = true)) {
            return null
        }
        return value.takeIf { token ->
            token.isNotBlank() && token.none { ch ->
                ch.isWhitespace() || ch in ";{}\"" || ch.isControlChar()
            }
        }
    }

    fun cookieToken(cookie: String): String? =
        normalize(parseCookieHeader(cookie)["oauth_token"])

    fun refreshTokenFromCookies(cookie: String): String? =
        normalize(parseCookieHeader(cookie)["oauth_refresh_token"])

    fun datadomeFromCookies(cookie: String): String? =
        parseCookieHeader(cookie)["datadome"]?.trim()?.takeIf { it.isNotEmpty() }

    fun parseSetCookieHeaders(headers: List<String>): Map<String, String> = buildMap {
        for (raw in headers) {
            val pair = raw.substringBefore(';').trim()
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) continue
            val name = pair.substring(0, eqIdx).trim()
            val value = pair.substring(eqIdx + 1).trim()
            if (name.isNotEmpty() && value.isNotEmpty()) {
                this[name] = value
            }
        }
    }

    fun parseJwtClaims(token: String?): SoundCloudJwtClaims? {
        val normalized = normalize(token) ?: return null
        val firstDot = normalized.indexOf('.')
        if (firstDot <= 0) return null
        val secondDot = normalized.indexOf('.', firstDot + 1)
        if (secondDot <= firstDot + 1 || normalized.indexOf('.', secondDot + 1) >= 0) return null
        val payloadBytes = decodeBase64Url(normalized.substring(firstDot + 1, secondDot)) ?: return null
        val payloadObj = parseJsonObjectOrNull(payloadBytes.decodeToString()) ?: return null
        val cid = clientId(payloadObj.stringOrNull("client_id"))
        val exp = payloadObj.longOrNull("exp")
        if (cid == null && exp == null) return null
        return SoundCloudJwtClaims(clientId = cid, expiresAtEpochSeconds = exp)
    }

    private fun parseCookieHeader(cookie: String): Map<String, String> = buildMap {
        for (part in cookie.split(';')) {
            val entry = part.trim().split('=', limit = 2)
            if (entry.size != 2) continue
            val name = entry[0].trim()
            val value = entry[1].trim()
            if (name.isNotEmpty() && value.isNotEmpty() && name !in this) {
                this[name] = value
            }
        }
    }

    private fun decodeBase64Url(input: String): ByteArray? {
        val clean = input.trim().trimEnd('=')
        if (clean.isEmpty()) return null
        val out = ByteArray((clean.length * 3) / 4)
        var outPos = 0
        var buffer = 0
        var bits = 0
        for (ch in clean) {
            val v = base64UrlValue(ch)
            if (v < 0) return null
            buffer = (buffer shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                if (outPos < out.size) {
                    out[outPos++] = ((buffer ushr bits) and 0xFF).toByte()
                }
            }
        }
        return if (outPos == out.size) out else out.copyOfRange(0, outPos)
    }

    private fun base64UrlValue(ch: Char): Int = when (ch) {
        in 'A'..'Z' -> ch - 'A'
        in 'a'..'z' -> ch - 'a' + 26
        in '0'..'9' -> ch - '0' + 52
        '-', '+' -> 62
        '_', '/' -> 63
        else -> -1
    }

    fun inputToken(raw: String): String? =
        cookieToken(raw) ?: normalize(raw)

    fun clientId(raw: String?): String? =
        raw?.trim()?.takeIf { CLIENT_ID_REGEX.matches(it) }

    fun encodeUrlComponent(value: String): String {
        val bytes = value.encodeToByteArray()
        val sb = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val code = byte.toInt() and 0xFF
            if (isUnreserved(code)) {
                sb.append(code.toChar())
            } else {
                sb.append('%')
                sb.append(HEX_DIGITS[code ushr 4])
                sb.append(HEX_DIGITS[code and 0x0F])
            }
        }
        return sb.toString()
    }

    fun extractUrlHost(url: String): String? {
        val schemeIdx = url.indexOf("://")
        val afterScheme = if (schemeIdx >= 0) url.substring(schemeIdx + 3) else return null
        val authority = afterScheme
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('@')
        val host = authority.substringBefore(':').lowercase()
        return host.takeIf { it.isNotBlank() }
    }

    private fun Char.isControlChar(): Boolean =
        this <= '\u001F' || this in '\u007F'..'\u009F'

    private fun isUnreserved(code: Int): Boolean =
        code in 'A'.code..'Z'.code ||
            code in 'a'.code..'z'.code ||
            code in '0'.code..'9'.code ||
            code == '-'.code ||
            code == '_'.code ||
            code == '.'.code ||
            code == '~'.code

    private val HEX_DIGITS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'A', 'B', 'C', 'D', 'E', 'F',
    )

    private const val FOLLOW_SIGNATURE_SECRET = "5Dpr3ubBw8LFtbvQcd4Hx6hU"

    /**
     * Computes SoundCloud web's `signature` query parameter required by `POST /me/followings/:id`
     * (derived from SoundCloud's own web client signing routine; without it the endpoint 404s).
     */
    fun followSignature(myUserId: String, artistId: String, clientId: String, userAgent: String): String {
        val parts = userAgent.split(' ', '/')
        val firstLen = parts.firstOrNull()?.length ?: 0
        val index = firstLen % parts.size
        val chosen = parts.getOrElse(index) { "" }
        val raw = "1$FOLLOW_SIGNATURE_SECRET${clientId}${FOLLOW_SIGNATURE_SECRET}${artistId}${myUserId}$chosen"
        // Equivalent to JS unescape(encodeURIComponent(raw)): bytes of UTF-8 encoding interpreted as Latin-1.
        var hash = 7996111
        for (byte in raw.encodeToByteArray()) {
            val unsigned = byte.toInt() and 0xFF
            hash = ((hash ushr 1) + ((hash and 1) shl 23)) and 0xFFFFFF
            hash = (hash + unsigned) and 0xFFFFFF
        }
        return "1:" + hash.toString(16)
    }
}
