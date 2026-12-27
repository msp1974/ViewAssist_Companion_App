package com.msp1974.vacompanion.ui.screensaver

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import timber.log.Timber

/**
 * What the app reads from an Immich server (https://immich.app) for the photo screen saver: the ids
 * of some photos, and a screen-sized copy of one. Only the parts of Immich's API that are needed.
 *
 * The API key is sent as the x-api-key header and is never logged.
 */
class ImmichApi(baseUrl: String, private val apiKey: String) {
    private val base = baseUrl.trim().trimEnd('/')

    /** Ids of up to [count] photos: from the album with this name, or at random from everything if it is blank. Null if the server can't be used. */
    suspend fun photoIds(album: String, count: Int = DEFAULT_COUNT): List<String>? {
        return try {
            if (album.isBlank()) {
                val body = """{"size":$count,"type":"IMAGE"}"""
                val response = client.post("$base/api/search/random") {
                    header("x-api-key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                if (!response.status.isSuccess()) return fail("random photos", response.status.value)
                parseRandom(response.bodyAsText())
            } else {
                val albums = client.get("$base/api/albums") { header("x-api-key", apiKey) }
                if (!albums.status.isSuccess()) return fail("albums", albums.status.value)
                val id = findAlbumId(albums.bodyAsText(), album)
                if (id == null) {
                    Timber.w("Immich: no album called '$album'")
                    return null
                }
                val detail = client.get("$base/api/albums/$id") { header("x-api-key", apiKey) }
                if (!detail.status.isSuccess()) return fail("album", detail.status.value)
                parseAlbumPhotos(detail.bodyAsText()).shuffled().take(count)
            }
        } catch (e: Exception) {
            Timber.w("Immich: could not get photos: ${e.javaClass.simpleName}")
            null
        }
    }

    /** A screen-sized JPEG of a photo, or null. */
    suspend fun preview(id: String): ByteArray? {
        return try {
            val response = client.get("$base/api/assets/$id/thumbnail?size=preview") { header("x-api-key", apiKey) }
            if (!response.status.isSuccess()) {
                fail<Unit>("photo", response.status.value)
                null
            } else {
                response.bodyAsBytes()
            }
        } catch (e: Exception) {
            Timber.w("Immich: could not get a photo: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun <T> fail(what: String, status: Int): T? {
        Timber.w("Immich: the server refused the request for $what (HTTP $status)")
        return null
    }

    companion object {
        const val DEFAULT_COUNT = 30
        private val json = Json { ignoreUnknownKeys = true }
        private val client by lazy { HttpClient(OkHttp) }

        /** `/api/search/random` returns a JSON array of assets. */
        fun parseRandom(text: String): List<String> =
            parsePhotos(json.parseToJsonElement(text).jsonArray)

        /** `/api/albums` returns an array of albums; the match on the name ignores case and spaces at the ends. */
        fun findAlbumId(text: String, name: String): String? =
            json.parseToJsonElement(text).jsonArray.map { it.jsonObject }.firstOrNull {
                it["albumName"]?.jsonPrimitive?.contentOrNull?.trim().equals(name.trim(), ignoreCase = true)
            }?.get("id")?.jsonPrimitive?.contentOrNull

        /** `/api/albums/{id}` has the album's assets in `assets`. */
        fun parseAlbumPhotos(text: String): List<String> =
            parsePhotos(json.parseToJsonElement(text).jsonObject["assets"]?.jsonArray ?: JsonArray(emptyList()))

        // Photos only: an asset with no type is taken as a photo.
        private fun parsePhotos(assets: JsonArray): List<String> = assets.mapNotNull { element ->
            val asset = element as? JsonObject ?: return@mapNotNull null
            val type = asset["type"]?.jsonPrimitive?.contentOrNull
            if (type != null && !type.equals("IMAGE", ignoreCase = true)) null
            else asset["id"]?.jsonPrimitive?.contentOrNull
        }
    }
}
