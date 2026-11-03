package com.kidstv.player.scrape

import com.kidstv.player.data.TmdbConfig
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class TmdbMatch(
    val id: Long,
    val title: String,
    val overview: String?,
    val year: String?,
    val posterPath: String?
)

/**
 * 极简 TMDB v3 客户端（只用 OkHttp + org.json，不引入 Retrofit/序列化库，省包体）。
 * 支持自定义代理：proxyBase 为空时直连 api.themoviedb.org。
 */
class TmdbClient(private val config: TmdbConfig) {

    private val proxyRoot = config.proxyBase.trim().trimEnd('/').removeSuffix("/3")
    private val apiBase =
        if (proxyRoot.isBlank()) "https://api.themoviedb.org/3" else "$proxyRoot/3"
    private val imageBase =
        if (proxyRoot.isBlank()) "https://image.tmdb.org/t/p/w342" else "$proxyRoot/t/p/w342"

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    val enabled: Boolean get() = config.enabled

    fun searchTv(query: String): TmdbMatch? = search("tv", query, null)

    fun searchMovie(query: String, year: String?): TmdbMatch? = search("movie", query, year)

    /** 保存 Key 时探活；返回 false 说明 Key 无效或网络不可达 */
    fun verifyKey(): Boolean {
        if (!enabled) return false
        val url = "$apiBase/configuration".toHttpUrl().newBuilder()
            .addQueryParameter("api_key", config.apiKey)
            .build()
        return runCatching { get(url.toString()) != null }.getOrDefault(false)
    }

    private fun search(kind: String, query: String, year: String?): TmdbMatch? {
        if (!enabled || query.isBlank()) return null

        val url = "$apiBase/search/$kind".toHttpUrl().newBuilder()
            .addQueryParameter("api_key", config.apiKey)
            .addQueryParameter("language", "zh-CN")
            .addQueryParameter("query", query)
            .apply { if (!year.isNullOrBlank()) addQueryParameter("year", year) }
            .build()

        // 两次尝试：网络抖动 / 代理偶发超时
        repeat(2) {
            val body = get(url.toString()) ?: return@repeat
            val results = runCatching { JSONObject(body).optJSONArray("results") }.getOrNull()
                ?: return@repeat
            val matches = (0 until results.length()).mapNotNull { index ->
                results.optJSONObject(index)?.let { parseMatch(it, kind) }
            }
            if (matches.isNotEmpty()) return pickBest(matches, query)
        }
        return null
    }

    private fun parseMatch(json: JSONObject, kind: String): TmdbMatch? {
        val id = json.optLong("id", 0L)
        if (id <= 0L) return null
        val title = if (kind == "tv") {
            json.optString("name").ifBlank { json.optString("original_name") }
        } else {
            json.optString("title").ifBlank { json.optString("original_title") }
        }
        val date = if (kind == "tv") {
            json.optString("first_air_date")
        } else {
            json.optString("release_date")
        }
        return TmdbMatch(
            id = id,
            title = title,
            overview = json.optString("overview").takeIf { it.isNotBlank() },
            year = date.take(4).takeIf { it.length == 4 },
            posterPath = json.optString("poster_path").takeIf { it.isNotBlank() }
        )
    }

    /** 标题完全相同优先，其次取第一条 */
    private fun pickBest(matches: List<TmdbMatch>, query: String): TmdbMatch {
        val normalizedQuery = normalize(query)
        return matches.firstOrNull { normalize(it.title) == normalizedQuery } ?: matches.first()
    }

    fun downloadPoster(posterPath: String, dest: File): Boolean {
        if (posterPath.isBlank()) return false
        return runCatching {
            val url = imageBase + if (posterPath.startsWith("/")) posterPath else "/$posterPath"
            val request = Request.Builder().url(url).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use false
                val body = response.body ?: return@use false
                dest.parentFile?.mkdirs()
                dest.outputStream().use { out -> body.byteStream().copyTo(out) }
                true
            }
        }.getOrDefault(false)
    }

    private fun get(url: String): String? = runCatching {
        val request = Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            response.body?.string()
        }
    }.getOrNull()

    private fun normalize(text: String): String =
        text.lowercase().replace(Regex("""[\s:：·\-–—_.,，。'"]"""), "")
}
