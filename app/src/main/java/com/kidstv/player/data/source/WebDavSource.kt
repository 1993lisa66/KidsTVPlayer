package com.kidstv.player.data.source

import android.util.Log
import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * 标准 WebDAV（RFC 4918）实现。
 *
 * 覆盖 CloudDrive2、群晖 / 威联通、nginx dav、路由器插件、各类 NAS 的共享目录。
 * 只需要 PROPFIND 一个动词：`Depth: 1` 列一层目录，`Depth: 0` 也能用但没必要（多一次往返）。
 *
 * 和 [AlistSource] 的三个差异，都是协议决定的，不是实现偷懒：
 *  1. 没有「直链」概念，播放地址就是文件 URL 本身，鉴权靠 Basic Auth 头，
 *     所以 [authHeaders] 必须一路带到 ExoPlayer 的数据源上（见 PlayerActivity）；
 *  2. 文件大小 / 修改时间靠 `getcontentlength` / `getlastmodified`，
 *     集合目录通常没有 size，给 0 就行 —— 扫描器只要求视频文件大小不为 0；
 *  3. href 可能是绝对 URL、可能是 `/dav/xxx` 的相对路径、还可能被百分号编码
 *     （中文目录名必然是编码的），全部交给 OkHttp 的 URL 解析器反解，
 *     自己写 decode 一定会踩 `%2F` 和 `+` 的坑。
 */
class WebDavSource(private val config: SourceConfig) : StorageSource {

    override val kind: SourceKind get() = SourceKind.WEBDAV

    override val authHeaders: Map<String, String> by lazy {
        if (config.username.isBlank()) {
            emptyMap()
        } else {
            mapOf("Authorization" to Credentials.basic(config.username, config.password))
        }
    }
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            // 部分 NAS 的 WebDAV 会把 http 重定向到 https，默认不跟随非 GET 的重定向
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /** 服务端地址，例如 `http://192.168.5.18:19798/dav` */
    private val base: HttpUrl by lazy {
        config.normalizedBase.toHttpUrlOrNull()
            ?: throw SourceException("网盘地址格式不对：${config.normalizedBase}")
    }

    /** 结尾带斜杠的版本，只用于解析相对 href（`resolve` 的语义要求） */
    private val baseDir: HttpUrl by lazy { base.newBuilder().addPathSegment("").build() }

    /** base 自带的路径段，用于把 href 剥成服务端内路径。根部署时是空列表 */
    private val baseSegments: List<String> by lazy { base.pathSegments.filter { it.isNotEmpty() } }

    override suspend fun verify(): Int = list(config.normalizedRoot).size

    override suspend fun list(path: String): List<RemoteEntry> = withContext(Dispatchers.IO) {
        val url = urlFor(path, directory = true)
        val request = Request.Builder()
            .url(url)
            .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML_MEDIA))
            .header("Depth", "1")
            .header("User-Agent", USER_AGENT)
            .apply { authHeaders.forEach { (k, v) -> header(k, v) } }
            .build()

        val text = runCatching {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw SourceException(describe(response.code, path))
                response.body?.string().orEmpty()
            }
        }.getOrElse { error ->
            if (error is SourceException) throw error
            throw SourceException("连不上 ${config.normalizedBase}：${error.message}")
        }

        if (text.isBlank()) throw SourceException("服务端返回空内容（$url）")
        if (!text.contains("multistatus", ignoreCase = true)) {
            throw SourceException("返回的不是 WebDAV 目录（检查地址是否指向 /dav 这类路径）")
        }
        parseMultiStatus(text, path)
    }

    /**
     * 播放地址就是文件 URL 本身。
     *
     * 注意不要把账号密码拼进 URL：ExoPlayer 和 VLC 都支持带 header，
     * 拼进 URL 会在日志里裸奔（这个应用会打日志排查问题）。
     */
    override suspend fun playUrl(path: String): String = urlFor(path, directory = false).toString()

    /**
     * libVLC 兜底用的地址：账号密码进 URL 的 userinfo 段。
     *
     * 这条路径只在 Exo 放弃之后才走，且 VLC 不认 header（见 VlcEngine 的注释），
     * 只能这么传。注意这个 URL 带凭证，**不要写进日志**。
     */
    override fun playerUrl(url: String): String {
        if (config.username.isBlank()) return url
        val parsed = url.toHttpUrlOrNull() ?: return url
        return parsed.newBuilder()
            .username(config.username)
            .password(config.password)
            .build()
            .toString()
    }

    // ------------------------------------------------------------------

    /**
     * 服务端内路径 → 请求 URL。
     *
     * 逐段 `addPathSegment`，由 OkHttp 负责百分号编码，中文目录名不用自己处理。
     * 列目录时补一个空段凑出结尾斜杠：nginx dav 对没有斜杠的集合会回 301，
     * 有些服务端干脆不跟这个重定向。
     */
    private fun urlFor(path: String, directory: Boolean): HttpUrl {
        val builder = base.newBuilder()
        path.split('/').filter { it.isNotBlank() }.forEach { builder.addPathSegment(it) }
        if (directory) builder.addPathSegment("")
        return builder.build()
    }

    /**
     * 解析 207 Multi-Status。
     *
     * 用 Pull 解析而不是 DOM：一个目录几百项，DOM 在 1.5GB 的机器上没必要。
     * 用 `localName` 匹配，是因为各家前缀五花八门（`D:` `d:` `lp1:` 都见过）。
     */
    private fun parseMultiStatus(xml: String, requestPath: String): List<RemoteEntry> {
        val result = ArrayList<RemoteEntry>()
        val parser = Xml.newPullParser()
        runCatching { parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true) }
        parser.setInput(StringReader(xml))

        var inResponse = false
        var href: String? = null
        var displayName: String? = null
        var size = 0L
        var modified = 0L
        var isDir = false

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name.lowercase(Locale.US)) {
                    "response" -> {
                        inResponse = true
                        href = null
                        displayName = null
                        size = 0L
                        modified = 0L
                        isDir = false
                    }

                    "href" -> if (inResponse) href = readText(parser)
                    "displayname" -> if (inResponse) displayName = readText(parser)
                    "getcontentlength" -> if (inResponse) {
                        size = readText(parser)?.toLongOrNull() ?: 0L
                    }

                    "getlastmodified" -> if (inResponse) modified = parseHttpDate(readText(parser))
                    "collection" -> if (inResponse) isDir = true
                }

                XmlPullParser.END_TAG -> if (inResponse && parser.name.equals("response", true)) {
                    inResponse = false
                    val remote = href?.let { remotePathOf(it) }
                    // 第一条永远是请求的目录自己，跳过
                    if (remote != null && !samePath(remote, requestPath)) {
                        val name = displayName?.takeIf { it.isNotBlank() }
                            ?: remote.trimEnd('/').substringAfterLast('/')
                        if (name.isNotBlank()) {
                            result.add(RemoteEntry(name, remote, isDir, size, modified, null))
                        }
                    }
                }
            }
            event = parser.next()
        }
        return result
    }

    private fun readText(parser: XmlPullParser): String? =
        runCatching { parser.nextText().trim() }.getOrNull()

    /**
     * href → 服务端内路径（`/夸克/儿童`）。
     *
     * 三种形态都要吃：
     *  - 绝对 URL `http://host:19798/dav/%E5%A4%B8%E5%85%8B/`
     *  - 绝对路径 `/dav/%E5%A4%B8%E5%85%8B/`
     *  - 相对路径 `%E5%A4%B8%E5%85%8B/`（少数服务端这么干）
     *
     * 统一交给 OkHttp 解析后取 `pathSegments`（已经解码），再剥掉 base 自带的前缀。
     * 不在 base 之下的 href（有些服务端会把整个机房的卷都列出来）直接丢掉。
     */
    private fun remotePathOf(href: String): String? {
        val url = when {
            href.startsWith("http://", true) || href.startsWith("https://", true) ->
                href.toHttpUrlOrNull()

            else -> baseDir.resolve(href)
        } ?: run {
            Log.w(TAG, "解析不了的 href：$href")
            return null
        }

        val segments = url.pathSegments.dropLastWhile { it.isEmpty() }
        if (segments.size < baseSegments.size) return null
        if (segments.take(baseSegments.size) != baseSegments) return null

        val tail = segments.drop(baseSegments.size)
        return "/" + tail.joinToString("/")
    }

    private fun samePath(a: String, b: String): Boolean = normalize(a) == normalize(b)

    private fun normalize(path: String): String =
        path.trimEnd('/').ifEmpty { "/" }

    private fun describe(code: Int, path: String): String = when (code) {
        401 -> "账号或密码不对（HTTP 401）"
        403 -> "没有访问「$path」的权限（HTTP 403）"
        404 -> "路径不存在：$path（HTTP 404）"
        405 -> "服务端不支持 WebDAV（HTTP 405），确认地址指向的是 dav 入口"
        else -> "列目录失败：HTTP $code"
    }

    companion object {
        private const val TAG = "KidsTV"
        private const val USER_AGENT = "KidsTV/1.0 (Android)"
        private val XML_MEDIA = "application/xml; charset=utf-8".toMediaType()

        /** 只要四个属性，多余的（lockdiscovery 之类）会让老 NAS 返回一堆没用的 XML */
        private val PROPFIND_BODY = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:">
              <d:prop>
                <d:displayname/>
                <d:resourcetype/>
                <d:getcontentlength/>
                <d:getlastmodified/>
              </d:prop>
            </d:propfind>
        """.trimIndent()

        private val DATE_FORMATS = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd HH:mm:ss"
        )

        /** `getlastmodified` 是 RFC 1123，个别国产实现给 ISO8601，两种都试 */
        private fun parseHttpDate(raw: String?): Long {
            if (raw.isNullOrBlank()) return 0L
            for (pattern in DATE_FORMATS) {
                val parsed = runCatching {
                    SimpleDateFormat(pattern, Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("GMT")
                    }.parse(raw)
                }.getOrNull()
                if (parsed != null) return parsed.time / 1000
            }
            return 0L
        }
    }
}
