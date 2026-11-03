package com.kidstv.player.data

import com.kidstv.player.data.db.CollectionDao
import com.kidstv.player.data.db.CollectionEntity
import com.kidstv.player.data.db.CollectionWithCount
import com.kidstv.player.data.db.MediaDao
import com.kidstv.player.data.db.MediaItemEntity
import kotlinx.coroutines.flow.Flow

/**
 * 媒体库仓库：UI / 扫描 / 刮削三方共用的唯一数据入口。
 */
class MediaRepository(
    private val collectionDao: CollectionDao,
    private val mediaDao: MediaDao,
    private val settings: SettingsStore
) {

    fun observeCollections(): Flow<List<CollectionWithCount>> = collectionDao.observeAllWithCount()

    fun observeEpisodes(collectionId: Long): Flow<List<MediaItemEntity>> =
        mediaDao.observeByCollection(collectionId)

    suspend fun collection(id: Long): CollectionEntity? = collectionDao.byId(id)

    suspend fun media(id: Long): MediaItemEntity? = mediaDao.byId(id)

    suspend fun mediaByPath(path: String): MediaItemEntity? = mediaDao.byPath(path)

    suspend fun allMedia(): List<MediaItemEntity> = mediaDao.all()

    suspend fun onlineMedia(): List<MediaItemEntity> = mediaDao.allOnline()

    suspend fun needScrape(): List<MediaItemEntity> = mediaDao.needScrape()

    /** 时长/编码还没探测过的条目（扫描阶段跳过探测，由后台补） */
    suspend fun needProbe(): List<MediaItemEntity> = mediaDao.needProbe()

    suspend fun countOnline(): Int = mediaDao.countOnline()

    suspend fun markAllOffline() = mediaDao.markAllOffline()

    /** 扫描结果批量入库 */
    suspend fun saveScanned(items: List<MediaItemEntity>) {
        if (items.isEmpty()) return
        mediaDao.upsertAll(items)
    }

    /**
     * 取或建合集：优先按目录归组，目录为空时按标题（电影系列 / NFO set）。
     */
    suspend fun ensureCollection(dirPath: String?, title: String): Long {
        val existing = if (!dirPath.isNullOrBlank()) collectionDao.byDir(dirPath) else null
        if (existing != null) {
            // 命名规则升级后要回写旧记录，否则历史数据会一直沿用老名字
            if (existing.title != title) collectionDao.updateTitle(existing.id, title)
            return existing.id
        }

        val byTitle = collectionDao.byTitle(title)
        if (dirPath.isNullOrBlank() && byTitle != null) return byTitle.id

        return collectionDao.upsert(
            CollectionEntity(
                title = title,
                dirPath = dirPath?.takeIf { it.isNotBlank() },
                sortOrder = 0
            )
        )
    }

    suspend fun itemCount(collectionId: Long): Int = collectionDao.itemCount(collectionId)

    suspend fun updateCollectionPoster(id: Long, posterPath: String?) =
        collectionDao.updatePoster(id, posterPath)

    suspend fun fillCollectionOverview(id: Long, overview: String?) =
        collectionDao.fillOverview(id, overview)

    suspend fun saveProgress(id: Long, positionMs: Long) =
        mediaDao.updatePosition(id, positionMs)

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
}
