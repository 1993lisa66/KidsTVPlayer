package com.kidstv.player.data.source

/**
 * 网盘协议类型。
 *
 * 只描述「用什么协议说话」，不描述「是谁提供的」：
 *
 *  - [ALIST]  Alist / OpenList 的 v3 REST 接口（`/api/fs/list`、`/api/fs/get`）。
 *             直链带 sign 且能 302 到上游真实地址，带宽比 WebDAV 转发好，
 *             也是这台电视上已经在用的那套。
 *  - [WEBDAV] 标准 RFC 4918。CloudDrive2、群晖、nginx dav、路由器插件、
 *             各家 NAS 的共享盘都是这个协议，覆盖面最广。
 *
 * 夸克网盘本身没有官方 WebDAV，谁来把夸克翻译成这两种协议是服务端的事。
 * 客户端只认协议，所以「换掉 Alist」不用改这里一行代码。
 */
enum class SourceKind(val key: String, val label: String) {
    ALIST("alist", "Alist"),
    WEBDAV("webdav", "WebDAV");

    companion object {
        /** 未知 / 空值一律回落到 ALIST：升级上来的老配置里没有 kind 这个字段 */
        fun of(raw: String?): SourceKind {
            val trimmed = raw?.trim().orEmpty()
            return values().firstOrNull { it.key.equals(trimmed, ignoreCase = true) } ?: ALIST
        }
    }
}

/**
 * 网盘服务端配置。
 *
 * @param baseUrl  Alist 填 `http://ip:5244`；WebDAV 要把路径一起填进来，
 *                 例如 CloudDrive2 是 `http://ip:19798/dav`，群里是
 *                 `https://ip:5006/video`。多余的结尾斜杠会被去掉。
 * @param rootPath 只同步这个目录以下的视频。它同时是「网盘」浏览入口的起点，
 *                 指到内容根（例如 `/动画`）分类才会是「动画 / 科普」而不是「夸克」。
 */
data class SourceConfig(
    val kind: SourceKind = SourceKind.ALIST,
    val baseUrl: String = "",
    val username: String = "",
    val password: String = "",
    val rootPath: String = "/",
    val enabled: Boolean = false
) {
    /** 地址填了、开关开了才算可用；两种协议都允许匿名访问，所以不校验账号 */
    val usable: Boolean get() = enabled && baseUrl.isNotBlank()

    val normalizedBase: String
        get() = baseUrl.trim().trimEnd('/').let {
            if (it.isEmpty()) it else if (it.startsWith("http")) it else "http://$it"
        }

    val normalizedRoot: String
        get() = "/" + rootPath.trim().trim('/')
}
