package com.kidstv.player.data.alist

import com.kidstv.player.data.AlistConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Alist 目录里的一项 */
data class AlistEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    /** 秒级时间戳；解析失败为 0 */
    val modifiedSec: Long,
    /** Alist 的缩略图地址（相对路径），部分存储才有 */
    val thumb: String?
)

class AlistException(message: String) : Exception(message)

/**
 * Alist v3 REST 客户端。
 *
 * 只做三件事：登录取 token、列目录、取带签名的播放直链。
 * 刻意不用 WebDAV —— 直链 `/d/` 能 302 到上游真实地址，带宽明显好于 WebDAV 转发，
 * 而且列目录是 JSON，不用写 XML 解析。
 *
 * 直链带 sign 且会过期，**不要缓存 raw_url**，每次起播现取。
 */
class AlistClient(private val config: AlistConfig) {

    @Volatile
    private var token: String? = null

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** 网页端「测试连接」用：能登录且能列出根目录才算通 */
    suspend fun verify(): Int {
        ensureToken()
        return list(config.normalizedRoot).size
    }

    /** 登录并缓存 token；已登录则直接返回 */
    suspend fun ensureToken(): String = withContext(Dispatchers.IO) {
        token ?: loginBlocking()
    }

    fun forgetToken() {
        token = null
    }

    /** 强制重新登录（签名过期 / token 失效时由播放页调用） */
    suspend fun relogin(): String = withContext(Dispatchers.IO) {
        token = null
        loginBlocking()
    }

    /**
     * 列目录。Alist 的 per_page=0 理论上返回全部，但不同版本行为不一致，
     * 这里统一按 200 条翻页，避免大目录漏条目。
     */
    suspend fun list(path: String): List<AlistEntry> = withContext(Dispatchers.IO) {
        val result = ArrayList<AlistEntry>()
        var page = 1
        while (page <= MAX_PAGES) {
            val data = call(
                "/api/fs/list",
                JSONObject()
                    .put("path", path)
                    .put("password", "")
                    .put("page", page)
                    .put("per_page", PAGE_SIZE)
                    .put("refresh", false)
                    .put("order_by", "name")
                    .put("order_direction", "asc")
            ) ?: break

            val content = data.optJSONArray("content") ?: break
            for (i in 0 until content.length()) {
                val o = content.optJSONObject(i) ?: continue
                val name = o.optString("name")
                if (name.isBlank()) continue
                result.add(
                    AlistEntry(
                        name = name,
                        path = joinPath(path, name),
                        isDir = o.optBoolean("is_dir"),
                        size = o.optLong("size"),
                        modifiedSec = parseTime(o.optString("modified")),
                        thumb = o.optString("thumb").takeIf { it.isNotBlank() }
                    )
                )
            }
            if (content.length() < PAGE_SIZE) break
            page++
        }
        result
    }

    /**
     * 取播放直链。返回的是带 sign 的完整 URL，可能 302 到上游 CDN。
     * @param path Alist 内的绝对路径，不带 alist:// 前缀
     */
    suspend fun rawUrl(path: String): String = withContext(Dispatchers.IO) {
        val data = call(
            "/api/fs/get",
            JSONObject().put("path", path).put("password", "")
        ) ?: throw AlistException("取直链失败：返回为空")

        var url = data.optString("raw_url").ifBlank { data.optString("url") }
        if (url.isBlank()) {
            // 老版本 Alist 只给 sign，需要自己拼 /d/ 路径
            val sign = data.optString("sign")
            if (sign.isNotBlank()) url = "${config.normalizedBase}/d$path?sign=$sign"
        }
        if (url.isBlank()) throw AlistException("这个文件没有可播放的直链")

        // 部分部署没配 site_url，raw_url 会是相对路径
        if (!url.startsWith("http", ignoreCase = true)) {
            url = config.normalizedBase + if (url.startsWith("/")) url else "/$url"
        }
        url
    }

    /** 图片（封面）直链，逻辑同 rawUrl，单独列出便于调用方表达意图 */
    suspend fun imageUrl(path: String): String = rawUrl(path)

    // ------------------------------------------------------------------

    private fun loginBlocking(): String {
        val resp = execute(
            "/api/auth/login",
            JSONObject()
                .put("username", config.username)
                .put("password", config.password),
            token = null
        ) ?: throw AlistException("连不上 Alist：${config.normalizedBase}")

        val code = resp.optInt("code", -1)
        if (code != CODE_OK) {
            throw AlistException(resp.optString("message").ifBlank { "登录失败（code=$code）" })
        }
        val tk = resp.optJSONObject("data")?.optString("token").orEmpty()
        if (tk.isBlank()) throw AlistException("登录返回里没有 token")
        token = tk
        return tk
    }

    /**
     * 统一请求入口：token 失效（code=401）时自动重登一次再重试，
     * 避免 Alist 重启后应用必须手动重进设置。
     */
    private fun call(path: String, body: JSONObject): JSONObject? {
        var resp = execute(path, body, token)
        if (resp != null && resp.optInt("code", -1) == CODE_UNAUTHORIZED) {
            token = null
            loginBlocking()
            resp = execute(path, body, token)
        }
        if (resp == null) throw AlistException("请求 $path 无响应")

        val code = resp.optInt("code", -1)
        if (code != CODE_OK) {
            val message = resp.optString("message").ifBlank { "code=$code" }
            throw AlistException("$path → $message")
        }
        return resp.optJSONObject("data")
    }

    private fun execute(path: String, body: JSONObject, token: String?): JSONObject? {
        val request = Request.Builder()
            .url(config.normalizedBase + path)
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .apply { token?.takeIf { it.isNotBlank() }?.let { header("Authorization", it) } }
            .build()

        return runCatching {
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (text.isBlank()) {
                    throw AlistException("$path 返回空内容（HTTP ${response.code}）")
                }
                JSONObject(text)
            }
        }.getOrElse { throw AlistException("$path 失败：${it.message}") }
    }

    companion object {
        private const val CODE_OK = 200
        private const val CODE_UNAUTHORIZED = 401
        private const val PAGE_SIZE = 200
        private const val MAX_PAGES = 200

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        private val TIME_FORMATS = listOf(
            "yyyy-MM-dd'T'HH:mm:ss",
            "yyyy-MM-dd HH:mm:ss"
        )

        /** Alist 的 modified 是 RFC3339，带纳秒与 +08:00 时区，SimpleDateFormat 吃不下，截断到秒 */
        private fun parseTime(raw: String): Long {
            if (raw.isBlank()) return 0L
            val trimmed = raw.replace('Z', ' ').trim().take(19)
            for (pattern in TIME_FORMATS) {
                val parsed = runCatching {
                    SimpleDateFormat(pattern, Locale.US).parse(trimmed)
                }.getOrNull()
                if (parsed != null) return parsed.time / 1000
            }
            return 0L
        }

        fun joinPath(parent: String, name: String): String =
            if (parent.endsWith("/")) parent + name else "$parent/$name"

        /** 客户端侧的视频扩展名白名单，与本地扫描保持一致 */
        val VIDEO_EXTENSIONS = setOf(
            "mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "ts", "m4v", "mpg", "mpeg", "rmvb"
        )

        val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp")

        fun isVideo(name: String): Boolean =
            name.substringAfterLast('.', "").lowercase() in VIDEO_EXTENSIONS

        fun isImage(name: String): Boolean =
            name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

        /**
         * 能不能进媒体库。
         *
         * 实测网盘里的素材目录常混着 macOS 资源叉（`._xxx.mp4`，0 字节）和隐藏文件，
         * 不过滤的话海报墙会被几十个打不开的空文件占满。
         */
        fun isUsableVideo(name: String, size: Long): Boolean =
            isVideo(name) && size > 0L && !name.startsWith("._") && !name.startsWith(".")
    }
}
