package com.kidstv.player.scan

import com.kidstv.player.scrape.CoverHelper
import java.io.File

/**
 * 媒体库目录约定（家长按这个规范整理 U 盘 / 目录即可，无需刮削）：
 *
 * ```
 * <扫描根>/
 *   科普认知/                     ← 一级目录 = 分类
 *     宝宝巴士 恐龙儿歌/           ← 二级目录 = 合集（合集名直接用目录名）
 *       poster.jpg                ← 目录里的图片 = 合集封面（poster/cover/folder 优先）
 *       01_恐龙猜猜猜.mp4          ← 视频 = 分集（文件名开头的序号 = 集号）
 *       02_霸王龍蛀牙了.mp4
 * ```
 *
 * 分类不再靠关键词猜：目录结构本身就是分类表，
 * 只有「合集直接放在扫描根下」时才回落到 [com.kidstv.player.scrape.CategoryClassifier]。
 */
object LibraryLayout {

    /** 分类名超过这个长度基本是剧名而不是分类，用于无根目录参照时的兜底判断 */
    private const val MAX_CATEGORY_LEN = 12

    /** `1234-ABCD` 这种是 U 盘卷 ID，不是分类 */
    private val VOLUME_ID = Regex("^[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}$")

    private val SYSTEM_DIRS = setOf(
        "storage", "mnt", "media_rw", "usb", "usb_storage", "udisk", "udisk0",
        "sdcard", "sdcard0", "emulated", "self", "secure", "asec", "sdcard1", "0"
    )

    /**
     * 不该出现在分类条上的目录。
     *
     * U 盘插过 Windows 就会带出 `$RECYCLE.BIN`（部分机器还会生成 `$RVYPB7U.xxx` 这种回收站别名），
     * 里面是删过的视频，按目录结构读就会冒出「$RVYPB7U.Xeon晚生」这样的分类。
     */
    private val JUNK_NAMES = setOf(
        "system volume information", "lost+found", "lost.dir", "recycler",
        "android", "indexerVolumeGuid"
    )

    /** `$` / `@` 开头的是 Windows 回收站、群晖缩略图这类系统目录 */
    fun isJunkDir(name: String): Boolean =
        name.startsWith("\$") || name.startsWith("@") ||
            name.startsWith(".") || name.lowercase() in JUNK_NAMES

    /**
     * 由「视频所在目录」反推分类名。
     *
     * @param dirPath 视频所在的合集目录
     * @param rootPath 本次扫描的根目录；传 null 时只能靠路径形态猜（网页端重新分类用）
     * @return 分类名；null 表示这不是「分类/合集」两级结构，交给关键词分类器
     */
    fun categoryOf(dirPath: String?, rootPath: String?): String? {
        if (dirPath.isNullOrBlank()) return null
        val dir = File(dirPath).absoluteFile
        if (dir.absolutePath.trimEnd('/').length <= 1) return null
        val parent = dir.parentFile?.absoluteFile ?: return null
        if (parent.absolutePath.trimEnd('/').length <= 1) return null

        val root = rootPath?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        if (root != null) {
            val parentPath = parent.absolutePath.trimEnd('/')
            // 合集直接挂在扫描根下：没有分类层
            if (parentPath == root || dir.absolutePath.trimEnd('/') == root) return null
        } else if (!looksLikeCategory(parent)) {
            return null
        }

        val name = parent.name.trim()
        if (name.isEmpty() || isJunkDir(name)) return null
        if (name.length > MAX_CATEGORY_LEN && root == null) return null
        if (VOLUME_ID.matches(name) || name.lowercase() in SYSTEM_DIRS) return null
        return name
    }

    /** 多根目录场景：第一个能作为根前缀的直接用它的相对层级判断 */
    fun categoryOf(dirPath: String?, roots: List<String>): String? {
        val dir = dirPath ?: return null
        val root = roots
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotEmpty() }
            .firstOrNull { dir == it || dir.startsWith("$it/") }
        return categoryOf(dir, root)
    }

    /**
     * 目录里的封面候选（poster.jpg / cover.png / folder.jpg …）。
     * 挑哪一个由 [com.kidstv.player.scrape.CoverHelper.preferredImage] 决定。
     */
    fun coverCandidates(dir: File?): List<File> = CoverHelper.localImages(dir)

    private fun looksLikeCategory(parent: File): Boolean {
        val name = parent.name.trim()
        if (name.isEmpty() || isJunkDir(name)) return false
        if (name.length > MAX_CATEGORY_LEN) return false
        if (VOLUME_ID.matches(name)) return false
        return name.lowercase() !in SYSTEM_DIRS
    }
}
