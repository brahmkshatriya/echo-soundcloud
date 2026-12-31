package dev.brahmkshatriya.echo.extension.soundcloud

import dev.brahmkshatriya.echo.dsl.EchoAccounts
import dev.brahmkshatriya.echo.dsl.EchoLogger
import dev.brahmkshatriya.echo.dsl.EchoStorage
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

internal val SoundCloudJson: Json = Json { ignoreUnknownKeys = true }

internal fun parseJsonObjectOrNull(raw: String): JsonObject? {
    if (raw.isBlank()) return null
    return try {
        SoundCloudJson.parseToJsonElement(raw).jsonObject
    } catch (_: Throwable) {
        null
    }
}

internal fun parseJsonArrayOrNull(raw: String): JsonArray? {
    if (raw.isBlank()) return null
    return try {
        SoundCloudJson.parseToJsonElement(raw).jsonArray
    } catch (_: Throwable) {
        null
    }
}

internal fun JsonElement.asJsonObjectOrNull(): JsonObject? =
    this as? JsonObject

internal fun JsonElement.asJsonArrayOrNull(): JsonArray? =
    this as? JsonArray

internal fun JsonElement.asJsonPrimitiveOrNull(): JsonPrimitive? =
    this as? JsonPrimitive

internal fun JsonObject.objectOrNull(key: String): JsonObject? =
    this[key]?.asJsonObjectOrNull()

internal fun JsonObject.arrayOrNull(key: String): JsonArray? =
    this[key]?.asJsonArrayOrNull()

internal fun JsonObject.stringOrNull(key: String): String? =
    this[key]?.asJsonPrimitiveOrNull()?.contentOrNull

internal fun JsonObject.nonBlankStringOrNull(key: String): String? =
    stringOrNull(key)?.takeIf { it.isNotBlank() }

internal fun JsonObject.longOrNull(key: String): Long? =
    this[key]?.asJsonPrimitiveOrNull()?.longOrNull

internal fun JsonObject.intOrNull(key: String): Int? =
    this[key]?.asJsonPrimitiveOrNull()?.intOrNull

internal fun JsonObject.boolOrNull(key: String): Boolean? =
    this[key]?.asJsonPrimitiveOrNull()?.booleanOrNull

internal suspend fun HttpResponse.readBodySnippet(maxChars: Int = 200): String =
    try {
        bodyAsText().take(maxChars)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        ""
    }

internal suspend fun HttpResponse.readBodyTextOrEmpty(): String =
    try {
        bodyAsText()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        ""
    }

internal suspend fun EchoStorage.readPersistentTextOrNull(key: String): String? =
    try {
        readText(EchoStorage.StorageArea.Persistent, key)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

internal suspend fun EchoStorage.writePersistentTextQuietly(key: String, value: String) {
    try {
        writeText(EchoStorage.StorageArea.Persistent, key, value)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
    }
}

internal suspend fun EchoAccounts.getSecretsQuietly(accountId: String): Map<String, String> =
    try {
        getSecrets(accountId)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        emptyMap()
    }

internal suspend fun EchoAccounts.putSecretsQuietly(
    secrets: Map<String, String>,
    accountId: String,
    log: EchoLogger? = null,
) {
    if (secrets.isEmpty()) return
    try {
        putSecrets(secrets, accountId)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        log?.warn("Failed to persist account secrets: ${t.message}")
    }
}

internal suspend fun EchoAccounts.removeSecretQuietly(key: String, accountId: String) {
    try {
        removeSecret(key, accountId)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
    }
}
