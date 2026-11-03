package com.kidstv.player.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface CollectionDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(collection: CollectionEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(collections: List<CollectionEntity>)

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
    fun observeAllWithCount(): Flow<List<CollectionWithCount>>

    @Query("SELECT * FROM collection WHERE id = :id")
    suspend fun byId(id: Long): CollectionEntity?

    @Query("SELECT * FROM collection WHERE dirPath = :dir LIMIT 1")
    suspend fun byDir(dir: String): CollectionEntity?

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

    /** 清掉没有任何条目的空合集 */
    @Query(
        """
        DELETE FROM collection
        WHERE id NOT IN (SELECT DISTINCT collectionId FROM media_item WHERE collectionId IS NOT NULL)
        """
    )
    suspend fun deleteEmpty()
}

@Dao
interface MediaDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<MediaItemEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: MediaItemEntity)

    @Query("SELECT * FROM media_item WHERE collectionId = :collectionId AND offline = 0 ORDER BY season ASC, episode ASC, title ASC")
    fun observeByCollection(collectionId: Long): Flow<List<MediaItemEntity>>

    @Query("SELECT * FROM media_item WHERE id = :id")
    suspend fun byId(id: Long): MediaItemEntity?

    @Query("SELECT * FROM media_item")
    suspend fun all(): List<MediaItemEntity>

    @Query("SELECT * FROM media_item WHERE offline = 0")
    suspend fun allOnline(): List<MediaItemEntity>

    @Query("SELECT * FROM media_item WHERE scraped = 0 OR posterPath IS NULL")
    suspend fun needScrape(): List<MediaItemEntity>

    /** 扫描阶段不探测编码/时长，扫描结束后由后台补齐 */
    @Query("SELECT * FROM media_item WHERE durationMs <= 0 AND offline = 0")
    suspend fun needProbe(): List<MediaItemEntity>

    @Query("SELECT COUNT(*) FROM media_item WHERE offline = 0")
    suspend fun countOnline(): Int

    @Query("UPDATE media_item SET offline = 1")
    suspend fun markAllOffline()

    @Query("UPDATE media_item SET offline = 0 WHERE filePath = :path")
    suspend fun markOnline(path: String)

    @Query("UPDATE media_item SET positionMs = :positionMs WHERE id = :id")
    suspend fun updatePosition(id: Long, positionMs: Long)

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
