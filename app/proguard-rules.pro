# 保留 Room 生成的实现类
-keep class * extends androidx.room.RoomDatabase
-dontwarn androidx.room.paging.**

# Glide
-keep public class * implements com.bumptech.glide.module.GlideModule
-keep class * extends com.bumptech.glide.module.AppGlideModule

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**

# 本项目模型（JSON 反射不涉及，但保留实体以便 Room 反射）
-keep class com.kidstv.player.data.db.** { *; }
