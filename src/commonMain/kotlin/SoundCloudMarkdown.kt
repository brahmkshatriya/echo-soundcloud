package dev.brahmkshatriya.echo.extension.soundcloud

private const val MARKDOWN_SPECIAL_CHARS = """\*_~`[]<>"""

private val UnambiguousTlds = setOf(
    "com", "net", "org", "io", "gg", "tv", "fm", "dj", "be", "fi", "ee",
    "world", "music", "link", "live", "app", "dev", "info", "xyz",
    "site", "club", "store", "shop", "band", "ly", "gov", "edu",
)

private val PathRequiredTlds = setOf(
    "co", "me", "to", "uk", "de", "fr", "jp", "nl", "ca", "au", "in",
    "eu", "cc", "sh", "so", "it", "us", "nz", "es", "br", "pl", "ru",
    "se", "ch", "at", "kr", "tw", "biz",
)

private val SoundCloudMentionHosts = listOf(
    "soundcloud.com/",
    "www.soundcloud.com/",
    "m.soundcloud.com/",
    "on.soundcloud.com/",
)

/**
 * Converts a plain-text SoundCloud description/bio into Markdown, linking:
 * - HTTP/HTTPS URLs, `www.` URLs, and bare domain URLs (including `soundcloud.com/...`)
 * - `@soundcloud.com/...` shorthand links
 * - Email addresses (`mailto:`)
 * - SoundCloud `@username` mentions (`https://soundcloud.com/<username>`)
 *
 * Plain-text Markdown metacharacters outside generated links are escaped so literal SoundCloud
 * text (such as `*` markers, `snake_case`, and `[brackets]`) renders faithfully.
 */
internal fun formatSoundCloudDescription(raw: String?): String? {
    val normalized = raw?.replace("\r\n", "\n")?.replace('\r', '\n')?.trim()
    if (normalized.isNullOrEmpty()) return null

    val lines = normalized.split('\n')
    val out = StringBuilder(normalized.length + 32)
    var blankRun = 0
    var hasEmitted = false

    for (rawLine in lines) {
        val trimmedEnd = rawLine.trimEnd()
        if (trimmedEnd.isBlank()) {
            blankRun++
            if (hasEmitted && blankRun == 1) {
                out.append('\n')
            }
            continue
        }
        if (hasEmitted) out.append('\n')
        hasEmitted = true
        blankRun = 0
        appendFormattedLine(out, trimmedEnd)
    }
    return out.toString().trim().takeIf { it.isNotEmpty() }
}

private fun appendFormattedLine(out: StringBuilder, line: String) {
    val firstNonIndent = line.indexOfFirst { it != ' ' && it != '\t' }
    val hasCodeBlockIndent = firstNonIndent >= 4 ||
        (firstNonIndent > 0 && '\t' in line.substring(0, firstNonIndent))
    val normalizedLine = if (hasCodeBlockIndent) line.trimStart(' ', '\t') else line
    var i = 0
    val len = normalizedLine.length

    val firstNonSpace = normalizedLine.indexOfFirst { it != ' ' }
    if (firstNonSpace in 0..3 && needsLineStartEscape(normalizedLine, firstNonSpace)) {
        out.append(normalizedLine, 0, firstNonSpace)
        out.append('\\').append(normalizedLine[firstNonSpace])
        i = firstNonSpace + 1
    }

    while (i < len) {
        val advanced = tryAppendEntity(out, normalizedLine, i)
        if (advanced > i) {
            i = advanced
            continue
        }
        val ch = normalizedLine[i]
        if (ch in MARKDOWN_SPECIAL_CHARS) {
            out.append('\\')
        }
        out.append(ch)
        i++
    }
}

private fun needsLineStartEscape(line: String, firstNonSpace: Int): Boolean {
    val first = line[firstNonSpace]
    if (first == '#' || first == '>') return true
    return isSetextOrRuleLine(line, firstNonSpace)
}

private fun isSetextOrRuleLine(line: String, firstNonSpace: Int): Boolean {
    val marker = line[firstNonSpace]
    if (marker != '-' && marker != '=') return false
    var markerCount = 0
    for (idx in firstNonSpace until line.length) {
        when (line[idx]) {
            marker -> markerCount++
            ' ', '\t' -> if (marker == '=') return false
            else -> return false
        }
    }
    return markerCount >= 1
}

private fun tryAppendEntity(out: StringBuilder, line: String, start: Int): Int {
    val httpEnd = tryAppendFullUrl(out, line, start)
    if (httpEnd > start) return httpEnd

    val scAtEnd = tryAppendAtSoundCloudUrl(out, line, start)
    if (scAtEnd > start) return scAtEnd

    val emailEnd = tryAppendEmail(out, line, start)
    if (emailEnd > start) return emailEnd

    val mentionEnd = tryAppendMention(out, line, start)
    if (mentionEnd > start) return mentionEnd

    return tryAppendBareDomainUrl(out, line, start)
}

private fun tryAppendFullUrl(out: StringBuilder, line: String, start: Int): Int {
    if (start > 0 && line[start - 1].isLetterOrDigit()) return start
    val isHttps = line.startsWith("https://", start, ignoreCase = true)
    val isHttp = !isHttps && line.startsWith("http://", start, ignoreCase = true)
    if (!isHttps && !isHttp) return start

    val raw = readUrlToken(line, start)
    val trimmed = trimTrailingUrlPunctuation(raw)
    val schemeLen = if (isHttps) 8 else 7
    if (trimmed.length <= schemeLen) return start
    val hostPart = trimmed.substring(schemeLen).substringBefore('/').substringBefore('?').substringBefore('#')
    if ('.' !in hostPart) return start

    appendMarkdownLink(out, trimmed, trimmed)
    return start + trimmed.length
}

private fun tryAppendAtSoundCloudUrl(out: StringBuilder, line: String, start: Int): Int {
    if (line[start] != '@') return start
    if (start > 0 && isEmailLocalChar(line[start - 1])) return start
    val matchesScHost = SoundCloudMentionHosts.any { host ->
        line.startsWith(host, start + 1, ignoreCase = true)
    }
    if (!matchesScHost) return start

    val raw = readUrlToken(line, start)
    val trimmed = trimTrailingUrlPunctuation(raw)
    val withoutAt = trimmed.substring(1)
    if (withoutAt.substringAfter('/').isEmpty()) return start

    appendMarkdownLink(out, trimmed, "https://$withoutAt")
    return start + trimmed.length
}

private fun tryAppendEmail(out: StringBuilder, line: String, start: Int): Int {
    if (start > 0 && isEmailLocalChar(line[start - 1])) return start
    if (!line[start].isLetterOrDigit()) return start

    var i = start
    while (i < line.length && isEmailLocalChar(line[i])) i++
    if (i == start || i >= line.length || line[i] != '@') return start
    val atIdx = i
    i++
    val domainStart = i
    while (i < line.length && (line[i].isLetterOrDigit() || line[i] == '.' || line[i] == '-')) i++
    val rawDomain = line.substring(domainStart, i).trimEnd('.')
    if (!isValidHost(rawDomain, requireKnownTld = false)) return start

    val email = line.substring(start, atIdx + 1 + rawDomain.length)
    appendMarkdownLink(out, email, "mailto:$email")
    return start + email.length
}

private fun tryAppendMention(out: StringBuilder, line: String, start: Int): Int {
    if (line[start] != '@') return start
    if (start > 0 && isEmailLocalChar(line[start - 1])) return start
    if (start + 1 >= line.length || !line[start + 1].isLetterOrDigit()) return start

    var i = start + 1
    while (i < line.length && (line[i].isLetterOrDigit() || line[i] == '_' || line[i] == '-')) {
        i++
    }
    val username = line.substring(start + 1, i)
    if (username.length !in 2..255) return start
    if (i + 1 < line.length && line[i] == '.' && line[i + 1].isLetter()) return start

    appendMarkdownLink(out, "@$username", "https://soundcloud.com/$username")
    return i
}

private fun tryAppendBareDomainUrl(out: StringBuilder, line: String, start: Int): Int {
    if (start > 0 && isBareUrlBlockedBefore(line[start - 1])) return start
    if (!line[start].isLetterOrDigit()) return start

    val raw = readUrlToken(line, start)
    val trimmed = trimTrailingUrlPunctuation(raw)
    if (trimmed.length < 4 || '.' !in trimmed) return start
    if (':' in trimmed.substringBefore('/')) return start

    val slashIdx = trimmed.indexOf('/')
    val host = if (slashIdx >= 0) trimmed.substring(0, slashIdx) else trimmed
    val hasPath = slashIdx >= 0 && slashIdx + 1 < trimmed.length
    val isWww = host.startsWith("www.", ignoreCase = true)
    if (!isValidHost(host, requireKnownTld = !isWww, hasPath = hasPath)) return start

    appendMarkdownLink(out, trimmed, "https://$trimmed")
    return start + trimmed.length
}

private fun isValidHost(
    host: String,
    requireKnownTld: Boolean,
    hasPath: Boolean = false,
): Boolean {
    if (host.length < 4 || '.' !in host) return false
    val labels = host.split('.')
    if (labels.size < 2) return false
    var hasLetter = false
    for (label in labels) {
        if (label.isEmpty() || label.first() == '-' || label.last() == '-') return false
        for (c in label) {
            if (!c.isLetterOrDigit() && c != '-') return false
            if (c.isLetter()) hasLetter = true
        }
    }
    if (!hasLetter) return false
    val tld = labels.last().lowercase()
    return tld.length >= 2 &&
        tld.all { it.isLetter() } &&
        (!requireKnownTld || tld in UnambiguousTlds || (hasPath && tld in PathRequiredTlds))
}

private fun readUrlToken(line: String, start: Int): String {
    var end = start
    while (end < line.length) {
        val c = line[end]
        if (c.isWhitespace() || c == '<' || c == '>' || c == '"' || c == '\'') break
        end++
    }
    return line.substring(start, end)
}

private fun trimTrailingUrlPunctuation(token: String): String {
    var end = token.length
    while (end > 0) {
        val last = token[end - 1]
        val strip = when (last) {
            '.', ',', ';', ':', '!', '?' -> true
            ')' -> token.substring(0, end).count { it == ')' } > token.substring(0, end).count { it == '(' }
            ']' -> token.substring(0, end).count { it == ']' } > token.substring(0, end).count { it == '[' }
            '}' -> token.substring(0, end).count { it == '}' } > token.substring(0, end).count { it == '{' }
            else -> false
        }
        if (!strip) break
        end--
    }
    return token.substring(0, end)
}

private fun appendMarkdownLink(out: StringBuilder, label: String, url: String) {
    out.append('[')
    for (c in label) {
        if (c in MARKDOWN_SPECIAL_CHARS) out.append('\\')
        out.append(c)
    }
    out.append("](")
    for (c in url) {
        when (c) {
            '(' -> out.append("%28")
            ')' -> out.append("%29")
            else -> out.append(c)
        }
    }
    out.append(')')
}

private fun isEmailLocalChar(c: Char): Boolean =
    c.isLetterOrDigit() || c == '.' || c == '_' || c == '%' || c == '+' || c == '-'

private fun isBareUrlBlockedBefore(c: Char): Boolean =
    c.isLetterOrDigit() || c == '@' || c == '.' || c == '_' || c == '%' || c == '+' || c == '-' || c == '/'
