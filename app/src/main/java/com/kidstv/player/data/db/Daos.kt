package com.kidstv.player.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface CollectionDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(collection: CollectionEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(collections: List<CollectionEntity>)

    /**
     * 首页专用：只给本地视频的合集。
     *
     * 网盘同步进来的条目路径是 `alist://...`，家长从「家长 → 网盘」里进，
     * 不参与首页分类 tab / 推荐 / 续播，连连接目录名也不在 tab 上露面。
     */
    @Query(
        """
        SELECT c.*, (
            SELECT COUNT(*) FROM media_item m
            WHERE m.collectionId = c.id AND m.offline = 0
              AND m.filePath NOT LIKE 'alist://%'
        ) AS itemCount
        FROM collection c
        WHERE (
            SELECT COUNT(*) FROM media_item m2
            WHERE m2.collectionId = c.id AND m2.offline = 0
              AND m2.filePath NOT LIKE 'alist://%'
        ) > 0
        ORDER BY c.sortOrder ASC, c.title ASC
        """
    )
    fun observeHomeWithCount(): Flow<List<CollectionWithCount>>

    /** 网页端一次性拉取用（不需要 Flow） */
    @Query(
        """
        SELECT c.*, (
            SELECT COUNT(*) FROM media_item m
            WHERE m.collectionId = c.id AND m.offline = 0
        ) AS itemCount
        FROM collection c
        WHERE (
            SELECT COUNT(*) FROM media_item m2
            WHERE m2.collectionId = c.id AND m2.offline = 0
        ) > 0
        ORDER BY c.sortOrder ASC, c.title ASC
        """
    )
    suspend fun allWithCount(): List<CollectionWithCount>

    @Query("SELECT * FROM collection WHERE id = :id")
    suspend fun byId(id: Long): CollectionEntity?

    @Query("SELECT * FROM collection WHERE dirPath = :dir LIMIT 1")
    suspend fun byDir(dir: String): CollectionEntity?

    /** 同一部剧的所有季，按季号升序（自动连播按这个顺序往下接） */
    @Query("SELECT * FROM collection WHERE seriesTitle = :series ORDER BY season ASC, title ASC")
    suspend fun bySeries(series: String): List<CollectionEntity>

    /**
     * 按「系列 + 季号」认回合集。
     *
     * 家长把 `汪汪队立大功 第3季 4K/` 整理成 `汪汪队立大功/第3季/` 之后，
     * 目录路径变了、`byDir` 查不到，如果直接建新合集，封面、分类、播放进度全断。
     * 扫描时用这条查询把旧记录接回来，只改路径和标题。
     */
    @Query("SELECT * FROM collection WHERE seriesTitle = :series AND season = :season LIMIT 1")
    suspend fun bySeriesSeason(series: String, season: Int): CollectionEntity?

    @Query("UPDATE collection SET seriesTitle = :series, season = :season WHERE id = :id")
    suspend fun updateSeries(id: Long, series: String?, season: Int?)

    /** 目录被改名 / 挪位置后同步新路径，其余字段（封面、分类、简介）保持不动 */
    @Query("UPDATE collection SET dirPath = :dir, title = :title WHERE id = :id")
    suspend fun updateDir(id: Long, dir: String, title: String)

    @Query("SELECT * FROM collection WHERE title = :title LIMIT 1")
    suspend fun byTitle(title: String): CollectionEntity?

    @Query("SELECT COUNT(*) FROM media_item WHERE collectionId = :id AND offline = 0")
    suspend fun itemCount(id: Long): Int

    @Query("UPDATE collection SET posterPath = :poster WHERE id = :id")
    suspend fun updatePoster(id: Long, poster: String?)

    @Query("UPDATE collection SET overview = :overview WHERE id = :id AND (overview IS NULL OR overview = '')")
    suspend fun fillOverview(id: Long, overview: String?)

    @Query("UPDATE collection SET title = :title WHERE id = :id")
    suspend fun updateTitle(id: Long, title: String)

    @Query("SELECT * FROM collection ORDER BY sortOrder ASC, title ASC")
    suspend fun all(): List<CollectionEntity>

    @Query("UPDATE collection SET category = :category WHERE id = :id")
    suspend fun updateCategory(id: Long, category: String?)

    /** 重新分类：清空后由分类器重新打标 */
    @Query("UPDATE collection SET category = NULL")
    suspend fun clearCategories()

    /** 清掉没有任何条目的空合集 */
    @Query(
        """
        DELETE FROM collection
        WHERE id NOT IN (SELECT DISTINCT collectionId FROM media_item WHERE collectionId IS NOT NULL)
        """
    )
    suspend fun deleteEmpty()

    /** 收藏 / 取消收藏某一季（收藏挂在合集上，与封面、进度同一层级） */
    @Query("UPDATE collection SET favorite = :favorite WHERE id = :id")
    suspend fun setFavorite(id: Long, favorite: Boolean)

    /** 收藏的合集，供首页「收藏」分组使用 */
    @Query("SELECT * FROM collection WHERE favorite = 1 ORDER BY sortOrder ASC, title ASC")
    fun observeFavorites(): Flow<List<CollectionEntity>>
}

@Dao
interface MediaDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<MediaItemEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: MediaItemEntity)

    /**
     * 扫描专用：只插入不存在的行，已存在的返回 -1（被忽略）。
     *
     * 不能用 REPLACE 整行覆盖——扫描读到的 posterPath 可能是刮削写库之前的旧值，
     * 整行写回会把刚生成的封面、播放进度、刮削状态一起抹掉。
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(items: List<MediaItemEntity>): List<Long>

    /** 扫描专用：只刷新文件自身相关字段，不碰封面 / 进度 / 刮削标记 */
    @Query(
        """
        UPDATE media_item
        SET collectionId = :collectionId, title = :title, season = :season, episode = :episode,
            filePath = :filePath, fileSize = :fileSize, fileModified = :fileModified, offline = 0
        WHERE id = :id
        """
    )
    suspend fun updateScannedFields(
        id: Long,
        collectionId: Long?,
        title: String,
        season: Int?,
        episode: Int?,
        filePath: String,
        fileSize: Long,
        fileModified: Long
    )

    /**
     * 扫描入库的完整动作：新行插入 + 老行只刷新文件字段。
     * 包在一个事务里，否则 900 个文件就是 900 次独立提交，eMMC 上会明显拖慢扫描。
     * 返回新增条数（Room 对被 IGNORE 的行返回 -1）。
     */
    @Transaction
    suspend fun saveScanned(items: List<MediaItemEntity>): Int {
        if (items.isEmpty()) return 0
        val rowIds = insertIgnore(items)
        items.forEach { item ->
            updateScannedFields(
                id = item.id,
                collectionId = item.collectionId,
                title = item.title,
                season = item.season,
                episode = item.episode,
                filePath = item.filePath,
                fileSize = item.fileSize,
                fileModified = item.fileModified
            )
        }
        return rowIds.count { it != -1L }
    }

    /**
     * 找「同一个文件换了位置」的旧记录。
     *
     * 媒体 id 是「路径 + 大小 + 修改时间」的哈希，家长在 U 盘上把一季目录挪个地方，
     * 所有 id 都会变，播放进度和「已看完」标记就跟着没了。扫描时按大小 + 修改时间
     * 找回只可能来自同一个文件的旧行，复用它的 id，进度就跟着文件走。
     *
     * 这里**不能**只查 offline = 1：扫描结束前旧行还是「在线」状态，
     * 靠 offline 过滤会一条都查不到（目录一挪，整季进度就白丢）。是否有资格被认领
     * 由调用方判断——旧路径对应的文件已经不存在了才算。
     */
    @Query("SELECT * FROM media_item WHERE fileSize = :size AND fileModified = :modified")
    suspend fun movedCandidates(size: Long, modified: Long): List<MediaItemEntity>

    /** 按指纹找在线记录：合并「同一文件被扫描成两条」时用 */
    @Query(
        """
        SELECT * FROM media_item
        WHERE fileSize = :size AND fileModified = :modified AND offline = 0
        """
    )
    suspend fun onlineByFingerprint(size: Long, modified: Long): List<MediaItemEntity>

    /** 离线条目，只用于「同一个文件被挪位置」的进度合并，网盘条目没有这个场景 */
    @Query("SELECT * FROM media_item WHERE offline = 1 AND filePath NOT LIKE 'alist://%'")
    suspend fun offlineItems(): List<MediaItemEntity>

    /** 把旧记录的观看进度 / 封面并到新记录上；只在新记录还没进度时才写 */
    @Query(
        """
        UPDATE media_item
        SET positionMs = :positionMs, lastPlayedAt = :lastPlayedAt,
            posterPath = COALESCE(posterPath, :posterPath)
        WHERE id = :id AND positionMs <= 0
        """
    )
    suspend fun adoptProgress(id: Long, positionMs: Long, lastPlayedAt: Long, posterPath: String?)

    @Query("DELETE FROM media_item WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("SELECT * FROM media_item WHERE collectionId = :collectionId AND offline = 0 ORDER BY season ASC, episode ASC, title ASC")
    fun observeByCollection(collectionId: Long): Flow<List<MediaItemEntity>>

    @Query("SELECT * FROM media_item WHERE id = :id")
    suspend fun byId(id: Long): MediaItemEntity?

    @Query("SELECT * FROM media_item WHERE collectionId = :collectionId AND offline = 0")
    suspend fun byCollection(collectionId: Long): List<MediaItemEntity>

    /** 系列里最近看过的那一季：进详情页时默认停在这一季，而不是每次都回第一季 */
    @Query(
        """
        SELECT collectionId FROM media_item
        WHERE collectionId IN (:ids) AND lastPlayedAt > 0 AND collectionId IS NOT NULL
        GROUP BY collectionId
        ORDER BY MAX(lastPlayedAt) DESC
        LIMIT 1
        """
    )
    suspend fun lastPlayedCollection(ids: List<Long>): Long?

    /** 系列总集数（含已看完的，只要还在盘上） */
    @Query("SELECT COUNT(*) FROM media_item WHERE collectionId IN (:ids) AND offline = 0")
    suspend fun countOnlineIn(ids: List<Long>): Int

    /** 系列已看集数。判定和 [MediaItemEntity.finished] 保持一致：看完的进度被归一成 0 */
    @Query(
        """
        SELECT COUNT(*) FROM media_item
        WHERE collectionId IN (:ids) AND offline = 0
          AND (positionMs > 5000 OR (positionMs <= 0 AND lastPlayedAt > 0 AND durationMs > 0))
        """
    )
    suspend fun countWatchedIn(ids: List<Long>): Int

    @Query("UPDATE media_item SET posterPath = :posterPath WHERE id = :id")
    suspend fun updatePoster(id: Long, posterPath: String?)

    /**
     * 扫描阶段不探测编码/时长，扫描结束后由后台补齐。
     *
     * 网盘条目排除在外：探测要开 MediaExtractor 读本地文件头，远端没有本地文件，
     * 留在队列里只会每次启动都重试一批注定失败的条目。
     */
    @Query(
        """
        SELECT * FROM media_item
        WHERE durationMs <= 0 AND offline = 0 AND filePath NOT LIKE 'alist://%'
        """
    )
    suspend fun needProbe(): List<MediaItemEntity>

    @Query("SELECT COUNT(*) FROM media_item WHERE offline = 0")
    suspend fun countOnline(): Int

    /** 已同步进媒体库的网盘视频条数，设置页用来判断上一次同步是不是空的 */
    @Query("SELECT COUNT(*) FROM media_item WHERE filePath LIKE 'alist://%' AND offline = 0")
    suspend fun countRemote(): Int

    /**
     * 全量置离线（**只作用于本地条目**）。
     *
     * 媒体库现在有两个来源：U 盘和网盘。U 盘拔了不该把网盘内容一起判成不可播，
     * 所以两条链路各扫各的、各刷各的在线状态，靠 `alist://` 前缀区分。
     */
    @Query("UPDATE media_item SET offline = 1 WHERE filePath NOT LIKE 'alist://%'")
    suspend fun markAllOffline()

    /** 全量置离线（只作用于网盘条目），网盘同步开始前/后各刷一次 */
    @Query("UPDATE media_item SET offline = 1 WHERE filePath LIKE 'alist://%'")
    suspend fun markRemoteOffline()

    @Query("UPDATE media_item SET offline = 0 WHERE id IN (:ids)")
    suspend fun markOnlineByIds(ids: List<Long>)

    /**
     * 清空网盘条目。
     *
     * 家长关掉网盘或换账号时用，把海报墙上的网盘内容一次性撤掉；
     * 下次同步会重新建。**不在启动时调用**——那样会把同步进来的库全删了。
     */
    @Query("DELETE FROM media_item WHERE filePath LIKE 'alist://%'")
    suspend fun deleteRemoteMedia()

    /**
     * 扫描结束后的离线状态刷新：本次扫到的置在线，其余（拔盘/删掉的）置离线。
     *
     * 必须在同一个事务里做完。以前是在扫描「开始」时 markAllOffline()，而首页只统计
     * offline = 0 的条目，于是每次重扫整库都会瞬间消失几秒（分类 chip 只剩「全部」、
     * 卡片全空、焦点被打散），体验非常糟。改成扫完统一刷新后，扫描期间库一直可见。
     *
     * 只刷本地条目：网盘库由 [refreshRemoteOnlineState] 单独维护。
     */
    @Transaction
    suspend fun refreshOnlineState(seenIds: List<Long>) {
        markAllOffline()
        // SQLite 单条语句的绑定变量上限是 999，按 900 一批切开
        seenIds.chunked(900).forEach { markOnlineByIds(it) }
    }

    /** 网盘同步结束后的状态刷新，与本地那套互不影响 */
    @Transaction
    suspend fun refreshRemoteOnlineState(seenIds: List<Long>) {
        markRemoteOffline()
        seenIds.chunked(900).forEach { markOnlineByIds(it) }
    }

    /**
     * 存进度的同时记下播放时间：首页「继续观看」靠 lastPlayedAt 找最近一条。
     * 播放中每 10 秒会刷一次，所以它天然等于「最近这次播放的时间」。
     */
    @Query("UPDATE media_item SET positionMs = :positionMs, lastPlayedAt = :at WHERE id = :id")
    suspend fun updatePositionAt(id: Long, positionMs: Long, at: Long)

    /**
     * 修复历史脏数据。
     *
     * 老版本在 STATE_ENDED 里把 `currentPosition`（那一刻就等于 duration）原样写进了
     * positionMs，于是这些条目下次点开会直接落在片尾、立刻 ENDED 退出——表现为
     * 「看过的视频再也打不开」。这里把落在片尾的进度折回 0（= 从头重看）。
     * 返回受影响行数。
     */
    @Query(
        """
        UPDATE media_item SET positionMs = 0
        WHERE durationMs > 0 AND positionMs >= durationMs - 5000
        """
    )
    suspend fun resetTailProgress(): Int

    /**
     * 首页「继续观看」整排：每个合集只留最近看的那一集，按时间倒序，最多 [limit] 部。
     *
     * 稿面写的是「5 部 · 按上次观看时间排序」。直接用 [observeHistory] 取 5 条会
     * 变成「同一部剧的第 3、4、5、6、7 集」——五张一模一样的封面，家长以为卡了。
     * 这里按 collectionId 取 MAX(lastPlayedAt) 的那一行来去重（`IS` 而非 `=`，
     * 才不会漏掉 collectionId 为 NULL 的散片）。
     */
    @Query(
        """
        SELECT m.*, COALESCE(NULLIF(c.seriesTitle, ''), c.title) AS collectionTitle,
               c.posterPath AS collectionPoster
        FROM media_item m
        LEFT JOIN collection c ON c.id = m.collectionId
        WHERE m.offline = 0
          AND m.filePath NOT LIKE 'alist://%'
          AND m.lastPlayedAt > 0
          AND m.positionMs > 5000
          AND (m.durationMs <= 0 OR m.positionMs < m.durationMs * 95 / 100)
          AND m.lastPlayedAt = (
              SELECT MAX(x.lastPlayedAt) FROM media_item x
              WHERE x.collectionId IS m.collectionId AND x.offline = 0 AND x.lastPlayedAt > 0
          )
        ORDER BY m.lastPlayedAt DESC
        LIMIT :limit
        """
    )
    fun observeResumeList(limit: Int): Flow<List<ResumeItem>>

    /**
     * 播放历史：最近播过的 N 条。
     *
     * 与「继续观看」刻意不同：**不排除看完的**。历史页要回答的是「我看过什么」，
     * 一集看完了也应该留在列表里，否则连着看完几集之后历史就空了。
     */
    @Query(
        """
        SELECT m.*, COALESCE(NULLIF(c.seriesTitle, ''), c.title) AS collectionTitle,
               c.posterPath AS collectionPoster
        FROM media_item m
        LEFT JOIN collection c ON c.id = m.collectionId
        WHERE m.offline = 0
          AND m.filePath NOT LIKE 'alist://%'
          AND m.lastPlayedAt > 0
        ORDER BY m.lastPlayedAt DESC
        LIMIT :limit
        """
    )
    fun observeHistory(limit: Int): Flow<List<ResumeItem>>

    /** 删一条历史：进度和时间一起清，这条回到「没看过」的状态 */
    @Query("UPDATE media_item SET positionMs = 0, lastPlayedAt = 0 WHERE id = :id")
    suspend fun clearHistory(id: Long)

    /**
     * 清空全部历史：只清进度字段，不删条目。
     *
     * 与 [clearHistory] 同一套语义 —— 海报墙上的内容不能因为「清历史」而消失，
     * 否则合集里会缺集。返回受影响行数，给界面回一句「清掉了 N 条」。
     */
    @Query("UPDATE media_item SET positionMs = 0, lastPlayedAt = 0 WHERE lastPlayedAt > 0")
    suspend fun clearAllHistory(): Int

    /**
     * 清掉过期的观看记录。
     *
     * 历史没有独立表，就是 media_item 上的 positionMs + lastPlayedAt 两个字段，
     * 所以「删历史」只能是清字段，不能删行 —— 条目本身是海报墙的内容，删了会缺集。
     *
     * 两个字段一起清（与 clearHistory 一致）：过期的那一集回到「没看过」，下次从头播。
     * 只清 lastPlayedAt 的话，卡片会显示「看到一半」但历史页里没有这条，前后矛盾；
     * 而且「已看 N 集」的统计是由这两列推出来的，只清一半会算错。
     *
     * @param before 早于这个毫秒时间戳的记录视为过期
     * @return 受影响的行数，0 表示没有需要清的
     */
    @Query(
        """
        UPDATE media_item SET positionMs = 0, lastPlayedAt = 0
        WHERE lastPlayedAt > 0 AND lastPlayedAt < :before
        """
    )
    suspend fun expireHistory(before: Long): Int

    @Query("UPDATE media_item SET durationMs = :durationMs WHERE id = :id")
    suspend fun updateDuration(id: Long, durationMs: Long)

    @Query("UPDATE media_item SET codec = :codec, width = :width, height = :height, durationMs = :durationMs WHERE id = :id")
    suspend fun updateProbe(id: Long, codec: String?, width: Int, height: Int, durationMs: Long)

    @Query(
        """
        UPDATE media_item
        SET posterPath = :posterPath, overview = :overview, year = :year,
            scraped = 1, tmdbId = :tmdbId
        WHERE id = :id
        """
    )
    suspend fun updateScrape(
        id: Long,
        posterPath: String?,
        overview: String?,
        year: String?,
        tmdbId: Long?
    )

    @Query("UPDATE media_item SET title = :title, season = :season, episode = :episode WHERE id = :id")
    suspend fun updateMeta(id: Long, title: String, season: Int?, episode: Int?)

    @Query("SELECT * FROM media_item WHERE filePath = :path LIMIT 1")
    suspend fun byPath(path: String): MediaItemEntity?
}
