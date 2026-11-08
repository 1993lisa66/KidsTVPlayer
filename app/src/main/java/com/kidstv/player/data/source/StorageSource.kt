package com.kidstv.player.data.source

/**
 * 网盘目录里的一项。
 *
 * 字段刻意保持和协议无关：Alist 的 JSON 和 WebDAV 的 XML 都归一到这里，
 * 上层的扫描器 / 播放器 / 目录浏览器就再也不用关心底下是什么协议。
 */
data class RemoteEntry(
    val name: String,
    /** 服务端内的绝对路径，以 `/` 开头，例如 `/动画/汪汪队/第1季/001.mp4` */
    val path: String,
    val isDir: Boolean,
    /** 字节数；服务端没给（WebDAV 常见于集合目录）就是 0 */
    val size: Long,
    /** 秒级时间戳；解析失败为 0 */
    val modifiedSec: Long,
    /** 缩略图相对路径，只有部分 Alist 存储会给 */
    val thumb: String? = null
)

/** 取目录 / 取直链失败。message 直接进 OSD 和家长页，所以要写成人话 */
class SourceException(message: String) : Exception(message)

/**
 * 网盘抽象。
 *
 * 上层只要四件事：**能不能连**、**列目录**、**取播放直链**、**取封面图**。
 * 协议差异全部收在实现里：
 *
 *  - [AlistSource] 走 v3 REST，直链带 sign、会过期，每次起播现取；
 *  - [WebDavSource] 走 PROPFIND + Basic Auth，直链就是文件 URL 本身，
 *    鉴权信息得跟着播放器走（见 [authHeaders] / [vlcCredentials]）。
 *
 * 约定：所有 `path` 参数都是**服务端内的绝对路径**（`/` 开头），
 * 不带 `alist://` 前缀 —— 入库编码由 [RemotePath] 负责，两层不要混。
 */
interface StorageSource {

    val kind: SourceKind

    /**
     * 播放器和封面下载必须带上的 HTTP 头。
     *
     * Alist 的直链自带签名，不需要额外头，返回空 Map；
     * WebDAV 要把 `Authorization: Basic xxx` 一路带到 ExoPlayer 的数据源上，
     * 否则起播就是 401。
     */
    val authHeaders: Map<String, String>
        get() = emptyMap()

    /** 连得上并列出根目录时返回条目数 */
    suspend fun verify(): Int

    /** 列目录。path 为服务端内绝对路径 */
    suspend fun list(path: String): List<RemoteEntry>

    /**
     * 取播放地址。可能在内部做一次网络往返（Alist 的签名直链）
     */
    suspend fun playUrl(path: String): String

    /**
     * 给 libVLC 兜底用的地址。
     *
     * ExoPlayer 能读到 [authHeaders]，VLC 读不到（它走自己的网络层，
     * 而这台机器的 libVLC 构建连 `:http-user` / `--http-user` 都不认），
     * 所以需要鉴权的协议在这里把凭证换成「URL 里带 userinfo」的形式。
     * 默认原样返回：本地文件、Alist 签名直链都不需要。
     */
    fun playerUrl(url: String): String = url

    /** 取图片地址（封面）。默认与 [playUrl] 同一条路 */
    suspend fun imageUrl(path: String): String = playUrl(path)

    /** 凭证失效后强制重新认证。WebDAV 是无状态的，空实现 */
    suspend fun relogin() {}

    companion object {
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
