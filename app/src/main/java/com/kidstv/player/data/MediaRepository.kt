package com.kidstv.player.data

import android.util.Log
import com.kidstv.player.data.source.RemotePath
import com.kidstv.player.data.db.CollectionDao
import com.kidstv.player.data.db.CollectionEntity
import com.kidstv.player.data.db.CollectionWithCount
import com.kidstv.player.data.db.MediaDao
import com.kidstv.player.data.db.MediaItemEntity
import com.kidstv.player.data.db.ResumeItem
import com.kidstv.player.scan.CategoryClassifier
import com.kidstv.player.scan.LibraryLayout
import com.kidstv.player.scan.StorageLocator
import kotlinx.coroutines.flow.Flow
import java.io.File

/**
 * 媒体库仓库：UI / 扫描 / 封面生成三方共用的唯一数据入口。
 */
class MediaRepository(
    private val collectionDao: CollectionDao,
    private val mediaDao: MediaDao,
    private val settings: SettingsStore
) {

    /** 首页合集流：只含本地视频；网盘内容只在家长页的网盘入口出现 */
    fun observeCollections(): Flow<List<CollectionWithCount>> = collectionDao.observeHomeWithCount()

    /** 首页「继续观看」整排：按合集去重的最近 N 部 */
    fun observeResumeList(limit: Int = CONTINUE_LIMIT): Flow<List<ResumeItem>> =
        mediaDao.observeResumeList(limit)

    /** 播放历史页：最近 N 条，含已看完的 */
    fun observeHistory(limit: Int = HISTORY_LIMIT): Flow<List<ResumeItem>> =
        mediaDao.observeHistory(limit)

    /** 从历史里删一条（只清这条的进度与播放时间，不动文件） */
    suspend fun clearHistory(id: Long) = mediaDao.clearHistory(id)

    /** 清空全部历史（只清进度字段，海报墙上的条目一条不少） */
    suspend fun clearAllHistory(): Int = mediaDao.clearAllHistory()

    /** 收藏 / 取消收藏某一季 */
    suspend fun setFavorite(id: Long, favorite: Boolean) = collectionDao.setFavorite(id, favorite)

    /** 收藏的合集流 */
    fun observeFavorites(): Flow<List<CollectionEntity>> = collectionDao.observeFavorites()

    /**
     * 清理超过保留期的观看记录，返回清掉的条数。
     *
     * 时间基准取 [System.currentTimeMillis]。电视开机时如果还没同步到网络时间，
     * 系统时钟可能停在 1970 或一个错乱的未来值 —— 未来值会把整库历史一次清光，
     * 所以先卡一个合理区间，不合理就跳过，等下次冷启动再试。
     */
    suspend fun expireHistory(now: Long = System.currentTimeMillis()): Int {
        if (now < EARLIEST_SANE_NOW_MS || now > LATEST_SANE_NOW_MS) {
            Log.w(TAG, "系统时间异常（$now），本次跳过历史清理")
            return 0
        }
        val cutoff = now - HISTORY_RETENTION_DAYS * DAY_MS
        return mediaDao.expireHistory(cutoff)
    }

    fun observeEpisodes(collectionId: Long): Flow<List<MediaItemEntity>> =
        mediaDao.observeByCollection(collectionId)

    suspend fun collection(id: Long): CollectionEntity? = collectionDao.byId(id)

    suspend fun media(id: Long): MediaItemEntity? = mediaDao.byId(id)

    suspend fun mediaByPath(path: String): MediaItemEntity? = mediaDao.byPath(path)

    suspend fun collectionMedia(collectionId: Long): List<MediaItemEntity> =
        mediaDao.byCollection(collectionId)

    suspend fun setMediaPoster(id: Long, posterPath: String?) =
        mediaDao.updatePoster(id, posterPath)

    /** 全部合集（封面生成 / 分类用） */
    suspend fun allCollections(): List<CollectionEntity> = collectionDao.all()

    /** 时长/编码还没探测过的条目（扫描阶段跳过探测，由后台补） */
    suspend fun needProbe(): List<MediaItemEntity> = mediaDao.needProbe()

    suspend fun countOnline(): Int = mediaDao.countOnline()

    /** 已同步进媒体库的网盘视频条数 */
    suspend fun countRemote(): Int = mediaDao.countRemote()

    suspend fun markAllOffline() = mediaDao.markAllOffline()

    /** 扫描结束后统一刷新：本次扫到的置在线，其余（拔盘/删掉的）置离线 */
    suspend fun refreshOnlineState(seenIds: List<Long>) = mediaDao.refreshOnlineState(seenIds)

    /** 网盘同步结束后统一刷新，只影响 `alist://` 条目 */
    suspend fun refreshRemoteOnlineState(seenIds: List<Long>) =
        mediaDao.refreshRemoteOnlineState(seenIds)

    /**
     * 清空网盘条目（家长关掉网盘 / 换账号时用）。
     * 下次同步会重新建，代价是网盘那条链路的播放进度一起清掉。
     */
    suspend fun purgeRemoteMedia() {
        mediaDao.deleteRemoteMedia()
        collectionDao.deleteEmpty()
    }

    /**
     * 扫描结果入库：新文件插入，老文件只更新文件自身字段（合集归属 / 标题 / 季集 / 大小 / 时间）。
     * 封面、播放进度、简介一律由封面生成 / nfo 导入流程独占写入，扫描不碰——否则重扫会把刚做好的封面抹掉。
     * 返回新增条数。
     */
    suspend fun saveScanned(items: List<MediaItemEntity>): Int = mediaDao.saveScanned(items)

    /**
     * 取或建合集：优先按目录归组，目录为空时按标题（电影系列 / NFO set）。
     *
     * @param category 目录结构给出的分类（一级目录名）。非空时以目录为准回写，
     *                因为「分类 = 目录」是家长定的规则，重扫后必须保持一致；
     *                为空则保持原值不变，留给关键词分类器兜底。
     * @param seriesTitle 分季剧的统一剧名；非分季剧传 null
     * @param season 季号；与 [seriesTitle] 成对出现
     */
    suspend fun ensureCollection(
        dirPath: String?,
        title: String,
        category: String? = null,
        seriesTitle: String? = null,
        season: Int? = null
    ): Long {
        val existing = if (!dirPath.isNullOrBlank()) collectionDao.byDir(dirPath) else null
        if (existing != null) {
            // 命名规则升级后要回写旧记录，否则历史数据会一直沿用老名字
            if (existing.title != title) collectionDao.updateTitle(existing.id, title)
            if (existing.seriesTitle != seriesTitle || existing.season != season) {
                collectionDao.updateSeries(existing.id, seriesTitle, season)
            }
            if (!category.isNullOrBlank() && existing.category != category) {
                collectionDao.updateCategory(existing.id, category)
            }
            return existing.id
        }

        /*
         * 目录被家长整理过：`汪汪队立大功 第3季 4K/` → `汪汪队立大功/第3季/`。
         * 路径变了，byDir 查不到；如果这时新建合集，封面、分类、播放进度会全部断掉
         * （旧合集随后被当成空合集清掉）。按「剧名 + 季号」认回旧记录，只更新路径。
         *
         * 只有旧路径确实已经不存在时才认，避免两部同名剧互相抢记录。
         */
        if (seriesTitle != null && season != null) {
            val remote = RemotePath.isRemote(dirPath)
            val relocated = collectionDao.bySeriesSeason(seriesTitle, season)
                ?.takeIf { candidate ->
                    // 只在同一个来源内部认回：U 盘上的「汪汪队 第1季」和网盘里的
                    // 「汪汪队 第1季」是两套文件，互相抢记录会把对方的封面和进度串掉
                    RemotePath.isRemote(candidate.dirPath) == remote &&
                        (candidate.dirPath.isNullOrBlank() || !File(candidate.dirPath).exists())
                }
            if (relocated != null) {
                collectionDao.updateDir(relocated.id, dirPath.orEmpty(), title)
                if (!category.isNullOrBlank()) collectionDao.updateCategory(relocated.id, category)
                return relocated.id
            }
        }

        val byTitle = collectionDao.byTitle(title)
        if (dirPath.isNullOrBlank() && byTitle != null) return byTitle.id

        return collectionDao.upsert(
            CollectionEntity(
                title = title,
                dirPath = dirPath?.takeIf { it.isNotBlank() },
                category = category?.takeIf { it.isNotBlank() },
                seriesTitle = seriesTitle?.takeIf { it.isNotBlank() },
                season = season,
                sortOrder = 0
            )
        )
    }

    /** 同一部剧的所有季，按季号升序 */
    suspend fun seriesCollections(seriesTitle: String): List<CollectionEntity> =
        collectionDao.bySeries(seriesTitle)

    /** 系列里最近看过的那一季，进详情页时默认停在这里 */
    suspend fun lastPlayedSeason(collectionIds: List<Long>): Long? =
        if (collectionIds.isEmpty()) null else mediaDao.lastPlayedCollection(collectionIds)

    /** 整个系列的集数 / 已看集数 */
    suspend fun seriesCounts(collectionIds: List<Long>): Pair<Int, Int> {
        if (collectionIds.isEmpty()) return 0 to 0
        return mediaDao.countOnlineIn(collectionIds) to mediaDao.countWatchedIn(collectionIds)
    }

    /**
     * 找「同一个文件挪了位置」的旧记录，用来复用 id 保住播放进度。
     *
     * 认领条件：文件名相同、旧路径对应的文件已经不存在（说明这个文件确实被移走了）、
     * 且这条旧记录本次扫描还没被别的文件认领过（[excludeIds] 由调用方维护）。
     */
    suspend fun movedMedia(file: File, excludeIds: Set<Long>): MediaItemEntity? {
        if (file.length() <= 0L) return null
        return mediaDao.movedCandidates(file.length(), file.lastModified())
            .firstOrNull {
                it.id !in excludeIds &&
                    File(it.filePath).name == file.name &&
                    !File(it.filePath).exists()
            }
    }

    /**
     * 合并「同一个文件在库里存了两条」的历史记录。
     *
     * 目录整理（`第1季 4K/` → `汪队/第1季/`）时路径一变，id 就变，如果升级前那次扫描
     * 没认回旧行，库里会留下一条离线的旧记录和一条在线的新记录。旧记录里可能有家长
     * 陪看时留下的进度和封面，直接删掉太可惜，这里先并到新记录上再删旧行。
     *
     * 只在扫描结束后跑一次，且只处理「离线 + 在线指纹完全相同」的组合，
     * 正常的拔盘离线不会命中（在线列表里找不到同名同大小的那一行）。
     */
    suspend fun healMovedDuplicates(): Int {
        val offline = mediaDao.offlineItems()
        if (offline.isEmpty()) return 0
        var healed = 0
        offline.forEach { old ->
            val live = mediaDao.onlineByFingerprint(old.fileSize, old.fileModified)
                .firstOrNull { File(it.filePath).name == File(old.filePath).name }
                ?: return@forEach
            if (old.positionMs > 0 || old.lastPlayedAt > 0) {
                mediaDao.adoptProgress(live.id, old.positionMs, old.lastPlayedAt, old.posterPath)
            }
            mediaDao.delete(old.id)
            healed++
        }
        return healed
    }

    suspend fun itemCount(collectionId: Long): Int = collectionDao.itemCount(collectionId)

    suspend fun updateCollectionPoster(id: Long, posterPath: String?) =
        collectionDao.updatePoster(id, posterPath)

    /** 带条目数的合集列表，网页端分类表用 */
    suspend fun collectionsWithCount(): List<CollectionWithCount> = collectionDao.allWithCount()

    suspend fun setCategory(id: Long, category: String?) =
        collectionDao.updateCategory(id, category)

    /**
     * 给合集打分类标签。
     *
     * 优先用目录结构（`<根>/<分类>/<合集>` 的父目录名）：这是家长定的规则，
     * 重扫 / 重新分类都必须以它为准。只有目录里看不出分类（合集直接放在扫描根下）
     * 时才回落到关键词打分；家长手工改过的分类不在自动流程里被覆盖。
     *
     * @param force true 时清空重算（网页端的"重新分类"）
     * @return 本次改动条数
     */
    suspend fun classifyCollections(force: Boolean = false): Int {
        if (force) collectionDao.clearCategories()
        // 和扫描保持同一套根：配置里现在填的是「存储根」，要拼上 KidsTV 才是媒体库目录，
        // 否则这里会把 KidsTV 这一层误认成分类（全库被标成 KidsTV）。
        val roots = StorageLocator.resolveScanRoots(settings.roots()).map { it.absolutePath }
        var changed = 0
        collectionDao.all().forEach { collection ->
            val fromDir = LibraryLayout.categoryOf(collection.dirPath, roots)
            if (fromDir != null) {
                if (collection.category != fromDir) {
                    collectionDao.updateCategory(collection.id, fromDir)
                    changed++
                }
                return@forEach
            }
            if (!force && !collection.category.isNullOrBlank()) return@forEach
            // 取十几条样本就够判断，全量读进来在 63 集的合集上没必要
            val samples = mediaDao.byCollection(collection.id).take(12).map { it.title }
            val category = CategoryClassifier.classify(
                title = collection.title,
                samples = samples,
                overview = collection.overview
            )
            collectionDao.updateCategory(collection.id, category)
            changed++
        }
        return changed
    }

    suspend fun fillCollectionOverview(id: Long, overview: String?) =
        collectionDao.fillOverview(id, overview)

    suspend fun saveProgress(id: Long, positionMs: Long, at: Long = System.currentTimeMillis()) =
        mediaDao.updatePositionAt(id, positionMs, at)

    /**
     * 启动时校正一次：旧版本把「播完」的位置（= 片尾）存进了 positionMs，
     * 这些条目再点开会瞬间退出。折回 0 即可从头重看。返回修正条数。
     */
    suspend fun repairTailProgress(): Int = mediaDao.resetTailProgress()

    suspend fun saveDuration(id: Long, durationMs: Long) =
        mediaDao.updateDuration(id, durationMs)

    suspend fun saveProbe(id: Long, codec: String?, width: Int, height: Int, durationMs: Long) =
        mediaDao.updateProbe(id, codec, width, height, durationMs)

    suspend fun saveScrape(
        id: Long,
        posterPath: String?,
        overview: String?,
        year: String?,
        tmdbId: Long?
    ) = mediaDao.updateScrape(id, posterPath, overview, year, tmdbId)

    suspend fun saveMeta(id: Long, title: String, season: Int?, episode: Int?) =
        mediaDao.updateMeta(id, title, season, episode)

    suspend fun cleanupEmptyCollections() {
        collectionDao.deleteEmpty()
    }

    suspend fun config(): WatchConfig = settings.config()

    companion object {
        /** 历史页最多显示多少条：够孩子回顾一周，又不至于让列表滚到天边 */
        const val HISTORY_LIMIT = 40

        /** 首页「继续观看」一排 5 部，正好铺满 1920 画布（5×320 + 4×24 + 左右 48） */
        const val CONTINUE_LIMIT = 5

        /**
         * 观看记录只保留最近几天。
         *
         * 与 [HISTORY_LIMIT] 不同的是，这个是「数据真的被清掉」：超过 7 天的条目
         * 在冷启动时清空进度与播放时间，回到「没看过」的状态。
         * 孩子一周没看的动画，卡片上不该继续挂着「12:34 / 24:10」。
         */
        const val HISTORY_RETENTION_DAYS = 7

        private const val DAY_MS = 24 * 60 * 60 * 1000L

        /** 系统时钟的合理区间：早于 2025 或晚于 2100 都当成没同步，跳过清理 */
        private const val EARLIEST_SANE_NOW_MS = 1_735_689_600_000L
        private const val LATEST_SANE_NOW_MS = 4_102_444_800_000L

        private const val TAG = "MediaRepository"
    }
}
