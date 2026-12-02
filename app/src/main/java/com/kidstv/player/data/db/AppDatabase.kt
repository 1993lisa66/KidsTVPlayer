package com.kidstv.player.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [CollectionEntity::class, MediaItemEntity::class],
    version = 5,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun collectionDao(): CollectionDao
    abstract fun mediaDao(): MediaDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        /**
         * v1 → v2：合集加分类标签。
         *
         * 注意不能靠 fallbackToDestructiveMigration 蒙混过关——封面是逐帧解码生成的，
         * 几百条要跑二十分钟，一次迁移把库清掉等于让家长重等一遍。
         */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE collection ADD COLUMN category TEXT")
            }
        }

        /**
         * v2 → v3：条目加「最后播放时间」，首页据此取「继续观看」。
         * 老库里的进度还在，只是没有时间戳，升级后要重新播一次才会出现在卡片上。
         */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE media_item ADD COLUMN lastPlayedAt INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        /**
         * v3 → v4：合集加「系列 + 季号」。
         *
         * 老库里的合集都是平铺的独立季目录，这两列为空，扫描会按目录名补上；
         * 不能用破坏式迁移，否则 89 个合集的封面和播放进度全没。
         */
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE collection ADD COLUMN seriesTitle TEXT")
                db.execSQL("ALTER TABLE collection ADD COLUMN season INTEGER")
            }
        }

        /**
         * v4 → v5：合集加「收藏」。
         *
         * 纯追加列，老库默认 0 = 未收藏。仍然不能放开破坏式迁移：
         * 89 个合集的封面是逐帧解码出来的，清库等于让家长重跑二十分钟。
         */
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE collection ADD COLUMN favorite INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        fun build(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "kids_tv.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
    }
}
