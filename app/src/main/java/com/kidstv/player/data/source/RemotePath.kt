package com.kidstv.player.data.source

/**
 * 网盘条目在媒体库里的路径编码。
 *
 * 本地文件用绝对路径当 `filePath`（`/storage/xxx/a.mp4`），网盘文件没有本地路径，
 * 但数据库里只有 `filePath` 这一个唯一键，所以约定用前缀装服务端内的路径：
 *
 * ```
 * 服务端内路径   /夸克/儿童/动画/汪汪队/第1季/001.mp4
 * 入库后的路径   alist:///夸克/儿童/动画/汪汪队/第1季/001.mp4
 * ```
 *
 * 前缀**故意还是 `alist://`**，即使现在可能是 WebDAV 接进来的：
 *   - 数据库里已有几百条记录是这个格式，改前缀就得写 Room 迁移，
 *     在 1.5GB 的电视上迁移失败的代价太大；
 *   - 离线清理、在线状态刷新、刮削跳过这几条 SQL 全都用
 *     `filePath LIKE 'alist://%'` 判断「是不是网盘条目」，动一次要改四个地方。
 *
 * 所以把它理解为「远端条目的标记」，而不是「Alist 专用」。换协议不影响它。
 *
 * 反过来，凡是需要做路径字符串运算的地方（分类、季号解析），都要先用 [decode]
 * 剥掉前缀，喂给 [com.kidstv.player.scan.LibraryLayout] 的必须是 `/` 开头的裸路径。
 */
object RemotePath {

    /** 前缀。注意结尾是 `//` 的一半：拼接后正好是 `alist:///a/b` */
    const val SCHEME = "alist://"

    /** 服务端内路径 → 入库路径。入参必须以 `/` 开头 */
    fun encode(remotePath: String): String =
        SCHEME + if (remotePath.startsWith("/")) remotePath else "/$remotePath"

    /** 入库路径 → 服务端内路径。不是网盘条目时原样返回 */
    fun decode(filePath: String): String =
        if (filePath.startsWith(SCHEME)) filePath.removePrefix(SCHEME) else filePath

    fun isRemote(filePath: String?): Boolean =
        filePath != null && filePath.startsWith(SCHEME)

    /** 网盘条目的显示名：末级目录 / 文件名 */
    fun displayName(filePath: String): String =
        decode(filePath).trimEnd('/').substringAfterLast('/')
}
