package com.kidstv.player.data.alist

/**
 * 网盘条目在媒体库里的路径编码。
 *
 * 本地文件用绝对路径当 `filePath`（`/storage/xxx/a.mp4`），网盘文件没有本地路径，
 * 但数据库里只有 `filePath` 这一个唯一键，所以约定用 `alist://` 前缀装 Alist 内的路径：
 *
 * ```
 * Alist 内路径   /夸克/儿童/动画/汪汪队/第1季/001.mp4
 * 入库后的路径   alist:///夸克/儿童/动画/汪汪队/第1季/001.mp4
 * ```
 *
 * 用前缀而不是加表字段，是因为**已经有现成约定**：旧版本清理网盘条目用的就是
 * `DELETE FROM media_item WHERE filePath LIKE 'alist://%'`，沿用同一套标记不用改表结构，
 * 也就不需要 Room 迁移（1.5GB 电视上迁移失败的代价太大）。
 *
 * 反过来，凡是需要做路径字符串运算的地方（分类、季号解析），都要先用 [decode]
 * 剥掉前缀，喂给 [com.kidstv.player.scan.LibraryLayout] 的必须是 `/` 开头的裸路径。
 */
object AlistPath {

    /** 前缀。注意结尾是 `//` 的一半：拼接后正好是 `alist:///a/b` */
    private const val SCHEME = "alist://"

    /** Alist 内路径 → 入库路径。入参必须以 `/` 开头 */
    fun encode(remotePath: String): String =
        SCHEME + if (remotePath.startsWith("/")) remotePath else "/$remotePath"

    /** 入库路径 → Alist 内路径。不是网盘条目时原样返回 */
    fun decode(filePath: String): String =
        if (filePath.startsWith(SCHEME)) filePath.removePrefix(SCHEME) else filePath

    fun isRemote(filePath: String?): Boolean =
        filePath != null && filePath.startsWith(SCHEME)

    /** 网盘条目的显示名：末级目录 / 文件名 */
    fun displayName(filePath: String): String =
        decode(filePath).trimEnd('/').substringAfterLast('/')
}
