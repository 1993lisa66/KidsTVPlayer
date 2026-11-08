package com.kidstv.player.scan

import com.kidstv.player.scrape.CoverHelper
import com.kidstv.player.util.SeriesNaming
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
 * 分季剧支持两种摆法，效果完全一样（谁都不用为了升级去搬文件）：
 *
 * ```
 * 动画卡通/汪汪队立大功 第1季 4K/   ← 平铺：季号写在目录名里
 * 动画卡通/汪汪队立大功/第1季/      ← 嵌套：剧名一层、季一层（推荐，久了不易乱）
 * ```
 *
 * 分类不再靠关键词猜：目录结构本身就是分类表，
 * 只有「合集直接放在扫描根下」时才回落到 [com.kidstv.player.scrape.CategoryClassifier]。
 */
object LibraryLayout {

    /**
     * 一个目录对「剧 / 季」的归属。
     *
     * @property seriesTitle 同系列统一的名字（首页据此把多季折成一张卡）；null = 不是分季剧
     * @property season 季号
     */
    data class Seasoning(val seriesTitle: String?, val season: Int?) {
        val isSeason: Boolean get() = seriesTitle != null && season != null
    }

    private val NO_SEASONING = Seasoning(null, null)

    /**
     * 判断「视频所在目录」是不是某一季，以及它属于哪部剧。
     *
     * 两种结构靠同一套规则区分，不需要家长声明：
     *   1. 目录名里解析出季号（`第3季` / `S03` / `Season 3`）才算分季；
     *   2. 剧名优先取父目录——前提是父目录既不是扫描根、也不是一级分类目录，
     *      并且父目录里没有直接放视频（放了就说明父目录自己才是合集）；
     *   3. 平铺结构下父目录是分类，退回用「自身目录名去掉季号」当剧名。
     */
    fun seasonOf(dirPath: String?, rootPath: String?): Seasoning {
        if (dirPath.isNullOrBlank()) return NO_SEASONING
        val dir = File(dirPath).absoluteFile
        val ref = SeriesNaming.parse(dir.name)
        val season = ref.season ?: return NO_SEASONING

        val parent = dir.parentFile
        val root = rootPath?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        val parentPath = parent?.absolutePath?.trimEnd('/')

        val parentIsSeriesDir = parent != null && parentPath != null &&
            parentPath != root &&
            // 父目录如果是一级目录（分类层），它就是分类不是剧名
            (root == null || parent.parentFile?.absolutePath?.trimEnd('/') != root) &&
            !isJunkDir(parent.name) &&
            SeriesNaming.parse(parent.name).season == null &&
            !hasDirectVideo(parent)

        val series = if (parentIsSeriesDir) {
            parent!!.name.trim()
        } else {
            // 平铺：「汪汪队立大功 第1季 4K」去掉季号和 4K；只有「第1季」时退回父目录名
            ref.title.ifBlank { parent?.name?.trim().orEmpty() }
        }

        if (series.isBlank()) return Seasoning(null, season)
        return Seasoning(series, season)
    }

    /**
     * [seasonOf] 的路径段版本，给网盘用。
     *
     * 网盘条目在本地没有真实文件，`File(dirPath)` 拿不到父目录、`listFiles()` 永远为空，
     * 上面那套「父目录里有没有直接放视频」的判断会全部失效。远端扫描时目录层级本来
     * 就在手上，直接按段判更准：
     *
     * ```
     * [动画卡通, 汪汪队立大功, 第1季]  → 剧名 汪汪队立大功 / 第 1 季   （嵌套）
     * [动画卡通, 汪汪队立大功 第1季]   → 剧名 汪汪队立大功 / 第 1 季   （平铺）
     * ```
     *
     * @param segments 目录相对扫描根切出来的路径段，不含根
     */
    fun seasoningOf(segments: List<String>): Seasoning {
        if (segments.isEmpty()) return NO_SEASONING
        val ref = SeriesNaming.parse(segments.last())
        val season = ref.season ?: return NO_SEASONING

        // 至少三层（分类 / 剧名 / 季）才可能是嵌套结构；两层说明父目录是分类，走平铺分支
        val parentIsSeriesDir = segments.size >= 3 &&
            SeriesNaming.parse(segments[segments.size - 2]).season == null

        val series = if (parentIsSeriesDir) {
            segments[segments.size - 2].trim()
        } else {
            // 平铺：「汪汪队立大功 第1季 4K」去掉季号和 4K；只有「第1季」时退回父目录名
            ref.title.ifBlank { segments.getOrNull(segments.size - 2)?.trim().orEmpty() }
        }

        if (series.isBlank()) return Seasoning(null, season)
        return Seasoning(series, season)
    }

    /**
     * [categoryOf] 的路径段版本：分类永远是相对扫描根的第一级目录。
     * 只有一层说明合集直接放在根下，没有分类。
     */
    fun categoryOfSegments(segments: List<String>): String? {
        if (segments.size < 2) return null
        val name = segments.first().trim()
        if (name.isEmpty() || isJunkDir(name)) return null
        if (VOLUME_ID.matches(name) || name.lowercase() in SYSTEM_DIRS) return null
        return name
    }

    /** 目录里直接放了视频 → 这个目录是合集，不是「剧名层」 */
    private fun hasDirectVideo(dir: File): Boolean =
        dir.listFiles()?.any { it.isFile && StorageLocator.containsVideo(it) } == true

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
     * 分类永远是**相对扫描根的第一级目录**，和合集隔了几层无关：
     *
     * ```
     * <根>/科普认知/宝宝巴士 恐龙儿歌/01.mp4        → 科普认知
     * <根>/动画卡通/汪汪队立大功/第1季/001.mp4      → 动画卡通   ← 多了「剧」这一层
     * <根>/宝宝巴士 恐龙儿歌/01.mp4                 → 无（合集直接放在根下）
     * ```
     *
     * 早期实现取的是「直接父目录名」，分季剧改成 `剧名/第N季` 之后父目录是剧名，
     * 整部汪汪队会被打上「汪汪队立大功」这个分类，从「动画卡通」里消失。
     *
     * @param dirPath 视频所在的合集目录
     * @param rootPath 本次扫描的根目录；传 null 时只能靠路径形态猜（网页端重新分类用）
     * @return 分类名；null 表示这不是「分类/合集」两级以上结构，交给关键词分类器
     */
    fun categoryOf(dirPath: String?, rootPath: String?): String? {
        if (dirPath.isNullOrBlank()) return null
        val dir = File(dirPath).absoluteFile
        if (dir.absolutePath.trimEnd('/').length <= 1) return null

        val root = rootPath?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        if (root == null) {
            // 没有根参照（网页端重新分类）：仍然只能看直接父目录
            val parent = dir.parentFile?.absoluteFile ?: return null
            if (parent.absolutePath.trimEnd('/').length <= 1) return null
            if (!looksLikeCategory(parent)) return null
            return parent.name.trim().takeIf { it.isNotEmpty() && !isJunkDir(it) }
        }

        val path = dir.absolutePath.trimEnd('/')
        if (!path.startsWith("$root/")) return null
        val segments = path.removePrefix("$root/").split('/')
        // 只有一层说明合集直接放在扫描根下，没有分类
        if (segments.size < 2) return null

        val name = segments.first().trim()
        if (name.isEmpty() || isJunkDir(name)) return null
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
