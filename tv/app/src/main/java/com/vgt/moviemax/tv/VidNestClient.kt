package com.vgt.moviemax.tv

import android.util.Base64
import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * VidNest (vidnest.pro) fallback resolver for Android TV.
 * The page embeds a short-lived `vp` play pass; the stream API returns an
 * AES-256-GCM sealed HLS URL and its subtitle catalog is fetched separately.
 */
object VidNestClient {
    private const val TAG = "VidNestClient"
    const val BASE_URL = "https://vidnest.pro"
    const val SITE_ORIGIN = BASE_URL
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000

    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private const val PLAYER_KEY =
        "3a67e8866ae1d2bb9e81fe7f73315a56eb3bdf5e3e755c7554c8be6910aa6b13"
    private const val DECRYPT_KEY_HEX =
        "79f8dd4e6917a0b9de2574f99db9d06ccbc18d2b7dc1bf1f3ca91c056987b4cf"

    private val SOURCE_CANDIDATES = listOf(
        "vidly", "r6kd", "j5wq", "m2vt", "f3xr", "n8qa", "w3ly", "k9fe", "q7mv",
    )

    data class Playlist(
        val playlistUrl: String,
        val referer: String,
        val variants: List<VixSrcClient.StreamVariant>,
        val captions: List<VixSrcClient.StreamCaption>,
    )

    fun playbackHeaders(): HashMap<String, String> = hashMapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to "$SITE_ORIGIN/",
        "Origin" to SITE_ORIGIN,
        "Accept" to "*/*",
    )

    fun fetchPlaylist(tmdbId: Int, tv: Boolean, season: Int, episode: Int): Playlist? {
        if (tmdbId <= 0) return null
        val s = season.coerceAtLeast(1)
        val e = episode.coerceAtLeast(1)
        val pageUrl = if (tv) {
            "$BASE_URL/tv/$tmdbId/$s/$e"
        } else {
            "$BASE_URL/movie/$tmdbId"
        }
        val captionsExecutor = Executors.newSingleThreadExecutor()
        val captionsFuture = captionsExecutor.submit<List<VixSrcClient.StreamCaption>> {
            fetchCaptions(tmdbId, tv, s, e, pageUrl)
        }
        try {
            var playPass = fetchPlayPass(pageUrl) ?: return null
            var refreshedPass = false
            val apiPath = if (tv) {
                "/api/stream/v1/tv/$tmdbId/$s/$e"
            } else {
                "/api/stream/v1/movie/$tmdbId"
            }
            for (source in SOURCE_CANDIDATES) {
                val apiUrl = BASE_URL + apiPath + if (source == "vidly") "" else "?source=$source"
                for (attempt in 0..1) {
                    val (status, body) = request(
                        apiUrl,
                        mapOf(
                            "User-Agent" to USER_AGENT,
                            "Accept" to "application/json",
                            "Referer" to pageUrl,
                            "x-player-key" to PLAYER_KEY,
                            "x-play-pass" to playPass,
                        ),
                    )
                    if ((status == 401 || status == 403) && attempt == 0 && !refreshedPass) {
                        val newPass = fetchPlayPass(pageUrl)
                        if (newPass != null) {
                            playPass = newPass
                            refreshedPass = true
                            continue
                        }
                    }
                    if (status != 200) break
                    val link = extractLink(body) ?: break
                    val resolvedUrl = decryptLink(link) ?: break
                    val master = httpGet(resolvedUrl, playbackHeaders()) ?: break
                    if (!master.contains("#EXTM3U")) break
                    val parsed = VixSrcClient.parseMasterPlaylist(master, resolvedUrl)
                    val captions = runCatching {
                        captionsFuture.get(4_000L, TimeUnit.MILLISECONDS)
                    }.getOrDefault(emptyList())
                    val mergedCaptions = dedupe(parsed.captions + captions)
                    Log.i(
                        TAG,
                        "VidNest ok tmdb=$tmdbId tv=$tv source=$source " +
                            "variants=${parsed.variants.size} captions=${mergedCaptions.size}",
                    )
                    return Playlist(
                        playlistUrl = resolvedUrl,
                        referer = "$SITE_ORIGIN/",
                        variants = parsed.variants,
                        captions = mergedCaptions,
                    )
                }
            }
            return null
        } catch (error: Exception) {
            Log.w(TAG, "VidNest failed tmdb=$tmdbId tv=$tv", error)
            return null
        } finally {
            captionsExecutor.shutdownNow()
        }
    }

    private fun fetchPlayPass(pageUrl: String): String? {
        val (status, body) = request(
            pageUrl,
            mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "text/html,application/xhtml+xml",
                "Referer" to "$SITE_ORIGIN/",
            ),
        )
        if (status != 200 || body == null) return null
        val forward = Regex(
            """<meta[^>]*name=["']vp["'][^>]*content=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE,
        )
        val reverse = Regex(
            """<meta[^>]*content=["']([^"']+)["'][^>]*name=["']vp["']""",
            RegexOption.IGNORE_CASE,
        )
        return forward.find(body)?.groupValues?.getOrNull(1)
            ?: reverse.find(body)?.groupValues?.getOrNull(1)
    }

    private fun fetchCaptions(
        tmdbId: Int,
        tv: Boolean,
        season: Int,
        episode: Int,
        pageUrl: String,
    ): List<VixSrcClient.StreamCaption> {
        val path = if (tv) {
            "/api/stream/v1/subtitles/tv/$tmdbId/$season/$episode"
        } else {
            "/api/stream/v1/subtitles/movie/$tmdbId"
        }
        val baseHeaders = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "application/json",
            "Referer" to pageUrl,
            "x-player-key" to PLAYER_KEY,
        )
        return try {
            var tracks = fetchCaptionTracks(BASE_URL + path, baseHeaders)

            if (tracks.isEmpty()) {
                // Episodes often have no embedded tracks; VidNest falls back to its
                // community subtitle catalog (`/subtitles/alt`) for a matched track.
                val altPath = if (tv) {
                    "/api/stream/v1/subtitles/alt/tv/$tmdbId/$season/$episode"
                } else {
                    "/api/stream/v1/subtitles/alt/movie/$tmdbId"
                }
                tracks = fetchCaptionTracks(BASE_URL + altPath, baseHeaders)
            }

            val mapped = tracks.mapNotNull { track ->
                val src = track.get("src")?.takeIf { !it.isJsonNull }?.asString
                    ?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val url = if (src.startsWith("http://", ignoreCase = true) ||
                    src.startsWith("https://", ignoreCase = true)
                ) {
                    src
                } else {
                    "$BASE_URL/api/stream/${src.trimStart('/')}"
                }
                val language = track.get("language")?.takeIf { !it.isJsonNull }?.asString ?: ""
                val display = track.get("languageName")?.takeIf { !it.isJsonNull }?.asString
                    ?: track.get("label")?.takeIf { !it.isJsonNull }?.asString
                    ?: language
                VixSrcClient.StreamCaption(
                    url = url,
                    language = language,
                    languageName = display.ifBlank { "Subtitle" },
                )
            }
            val english = mapped.filter { it.language.lowercase().startsWith("en") }
            val others = mapped.filter { !it.language.lowercase().startsWith("en") }
            (english + others).take(12)
        } catch (error: Exception) {
            Log.w(TAG, "VidNest captions failed tmdb=$tmdbId tv=$tv", error)
            emptyList()
        }
    }

    private fun fetchCaptionTracks(url: String, headers: Map<String, String>): List<JsonObject> {
        val (status, body) = request(url, headers)
        if (status != 200 || body == null) return emptyList()
        return try {
            val root = JsonParser.parseString(body).asJsonObject
            root.getAsJsonArray("tracks")?.mapNotNull { element ->
                element.takeIf { it.isJsonObject }?.asJsonObject
            } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun extractLink(body: String?): String? {
        if (body == null) return null
        return try {
            val root = JsonParser.parseString(body).asJsonObject
            if (root.get("result")?.takeIf { !it.isJsonNull }?.asBoolean != true) return null
            val sources = root.getAsJsonArray("sources") ?: return null
            sources.firstOrNull()?.asJsonObject
                ?.get("link")?.takeIf { !it.isJsonNull }?.asString
        } catch (_: Exception) {
            null
        }
    }

    private fun decryptLink(link: String): String? {
        return try {
            var base64 = link.replace('-', '+').replace('_', '/')
            while (base64.length % 4 != 0) base64 += "="
            val blob = Base64.decode(base64, Base64.NO_WRAP)
            if (blob.size <= 28) return null
            val keyBytes = DECRYPT_KEY_HEX.chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(keyBytes, "AES"),
                GCMParameterSpec(128, blob.copyOfRange(0, 12)),
            )
            val plain = cipher.doFinal(blob, 12, blob.size - 12)
            String(plain, StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun dedupe(captions: List<VixSrcClient.StreamCaption>): List<VixSrcClient.StreamCaption> {
        val seen = HashSet<String>()
        return captions.filter { seen.add(it.url) }
    }

    private fun httpGet(url: String, headers: Map<String, String>): String? {
        val (status, body) = request(url, headers)
        return if (status in 200..299) body else null
    }

    private fun request(url: String, headers: Map<String, String>): Pair<Int, String?> {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                headers.forEach { (key, value) -> setRequestProperty(key, value) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }
            status to body
        } catch (_: Exception) {
            0 to null
        } finally {
            connection?.disconnect()
        }
    }
}
