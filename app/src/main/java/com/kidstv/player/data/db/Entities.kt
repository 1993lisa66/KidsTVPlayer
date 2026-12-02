package com.kidstv.player.data.db

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 合集：一个目录 / 一个剧集 / 一个电影系列。
 */
@Entity(
    tableName = "collection",
    indices = [Index(value = ["dirPath"], unique = false)]
)
data class CollectionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val title: String,
    val posterPath: String? = null,
    val overview: String? = null,
    /** 同目录归组依据；电影系列可为空 */
    val dirPath: String? = null,
    val sortOrder: Int = 0,
    /**
     * 分类标签。为空表示还没分类（刮削结束后自动打标）；
     * 家长在网页端手工选过之后就不再被自动覆盖。
     */
    val category: String? = null,
    /**
     * 同属一部剧的统一名字，只在分季剧上有值：
     * `汪汪队立大功` 的十季共用它，首页据此把十张卡折成一张。
     *
     * 合集本身仍然是「一个季」，播放进度、封面、分类都挂在季上，
     * 所以下面 [season] 一定要和它成对出现。
     */
    val seriesTitle: String? = null,
    /** 季号（1 起）。非分季剧为空 */
    val season: Int? = null,
    /**
     * 收藏标记：挂在**季**上（和封面、分类、进度同一层级）。
     *
     * 分季剧的每一季是独立合集，所以收藏「汪汪队 第 3 季」而不是整部剧；
     * 想看整部剧的收藏，后续可以在首页按 seriesTitle 归并，不必改这一列。
     */
    @ColumnInfo(defaultValue = "0")
    val favorite: Boolean = false
) {
    /** 季标题：「第 3 季」；非分季剧为空串 */
    val seasonLabel: String
        get() = season?.let { "第 $it 季" } ?: ""

    /**
     * 卡片 / 播放条上真正能给人看的名字。
     *
     * 分季剧的 [title] 是季目录名（`第1季`），单独出现时家长根本认不出是哪部剧，
     * 所以展示层统一走这里：有 [seriesTitle] 就用剧名，季由 [seasonLabel] 另行表达。
     */
    val displayTitle: String
        get() = seriesTitle?.takeIf { it.isNotBlank() } ?: title
}

/**
 * 单个媒体文件（一集或一部电影）。
 * id 由「路径 + 大小 + 修改时间」哈希得到，U 盘重插后可命中同一记录。
 */
@Entity(
    tableName = "media_item",
    indices = [
        Index(value = ["collectionId"]),
        Index(value = ["filePath"], unique = true)
    ]
)
data class MediaItemEntity(
    @PrimaryKey val id: Long,
    val collectionId: Long?,
    val title: String,
    val year: String? = null,
    val overview: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val filePath: String,
    val fileSize: Long = 0L,
    val fileModified: Long = 0L,
    /** 本地海报文件绝对路径（NFO 同目录图片 / TMDB 下载 / 首帧截图） */
    val posterPath: String? = null,
    val codec: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    /** 最后一次播放的时间戳；首页「继续观看」按它倒序取最近一条 */
    @ColumnInfo(defaultValue = "0")
    val lastPlayedAt: Long = 0L,
    val offline: Boolean = false,
    val scraped: Boolean = false,
    val tmdbId: Long? = null
) {
    /** 列表里显示的名字：优先 TMDB/NFO 标题 */
    val displayTitle: String
        get() = title.ifBlank { filePath.substringAfterLast('/') }

    /**
     * 已经看完了。
     *
     * 播到片尾时进度会被归一成 0（见 PlayerActivity.normalizePosition）——不这么做的话
     * 下次点开会直接落在结尾、瞬间退出。所以「positionMs = 0 但确实播过」就是看完的标记，
     * 列表据此显示「已看完」而不是一行 0:00。
     */
    val finished: Boolean
        get() = positionMs <= 0L && lastPlayedAt > 0L && durationMs > 0L
}

/** 合集 + 条目数，供海报墙使用 */
data class CollectionWithCount(
    @Embedded val collection: CollectionEntity,
    val itemCount: Int
)

/**
 * 首页「继续观看」：最近播放且没看完的那一条，
 * 顺带带上所属合集的标题与封面，省得卡片再去查一次。
 */
data class ResumeItem(
    @Embedded val media: MediaItemEntity,
    val collectionTitle: String? = null,
    val collectionPoster: String? = null
)
