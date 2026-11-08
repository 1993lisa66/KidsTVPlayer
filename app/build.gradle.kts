import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.kidstv.player"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.kidstv.player"
        minSdk = 26
        targetSdk = 28          // 关键：规避 scoped storage / 前台服务类型等限制
        versionCode = 32
        versionName = "1.16.0"

        // 目标机 MiTV-ASTP0 为 32 位四核，只打 armeabi-v7a
        ndk { abiFilters += listOf("armeabi-v7a") }

        vectorDrawables { useSupportLibrary = true }
    }

    // 本地签名配置：keystore.properties 由 scripts/build.sh 自动生成，不入库。
    // 未签名的 release apk 无法安装到电视，因此 release 必须有签名。
    val keystorePropsFile = rootProject.file("keystore.properties")
    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                val props = Properties().apply {
                    keystorePropsFile.inputStream().use { load(it) }
                }
                storeFile = rootProject.file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module")
    }

    lint {
        // 本应用为电视侧载（adb / U 盘安装），不上架 Google Play，
        // 因此 targetSdk 28 这条 Play 上架规则不适用；其余 lint 检查保持启用。
        disable += "ExpiredTargetSdkVersion"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.7.0")

    // Room
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // 配置存储
    implementation("androidx.datastore:datastore-preferences:1.0.0")

    // 播放：ExoPlayer 负责硬解（省电、4K 流畅），libVLC 只做兜底
    implementation("androidx.media3:media3-exoplayer:1.2.1")
    // 直播源几乎都是 HLS，HLS 解析在单独模块里，不加这个连 m3u8 都放不了
    implementation("androidx.media3:media3-exoplayer-hls:1.2.1")
    implementation("androidx.media3:media3-ui:1.2.1")

    // 兜底内核：ExoPlayer 硬解不了（RMVB / WMV / HEVC 10bit / 压制异常）时同位置重播。
    // 82MB 的 aar 里只有 armeabi-v7a 会被打进包（见上面的 abiFilters），实际增量约 22MB。
    implementation("org.videolan.android:libvlc-all:3.6.0")

    // 网络与图片
    implementation("com.squareup.okhttp3:okhttp:4.11.0")
    implementation("com.github.bumptech.glide:glide:4.15.1")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}
