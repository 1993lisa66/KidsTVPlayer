# 保留 Room 生成的实现类
-keep class * extends androidx.room.RoomDatabase
-dontwarn androidx.room.paging.**

# Glide
-keep public class * implements com.bumptech.glide.module.GlideModule
-keep class * extends com.bumptech.glide.module.AppGlideModule

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**

# libVLC：JNI 通过反射找解码器/输出模块，类名被混淆会直接黑屏或崩在 native 层
-keep class org.videolan.libvlc.** { *; }
-keep class org.videolan.libvlc.interfaces.** { *; }
-keep class org.videolan.medialibrary.** { *; }
-dontwarn org.videolan.**

# 本项目模型（JSON 反射不涉及，但保留实体以便 Room 反射）
-keep class com.kidstv.player.data.db.** { *; }
