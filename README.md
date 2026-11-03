# 儿童影院（KidsTVPlayer）

面向小米电视 MiTV-ASTP0 的儿童本地媒体播放器：U 盘扫描、NFO/TMDB 刮削、海报墙合集、观看时长管控（黑屏遮罩 + 算术解锁）。

方案文档：`../docs/小米电视儿童媒体应用_技术方案文档.md`
开发计划：`../docs/开发计划.md`

---

## 一、环境要求

| 项 | 版本 |
|---|---|
| Android Studio | Hedgehog 2023.1.1 或更新 |
| JDK | **17**（AGP 8.x 强制） |
| Gradle | 8.4 |
| AGP | 8.2.2 |
| Kotlin | 1.9.24 |
| KSP | 1.9.24-1.0.20 |
| compileSdk / minSdk / targetSdk | 34 / 26 / **28** |
| ABI | 仅 `armeabi-v7a` |

> targetSdk 锁 28 是刻意选择：目标机 Android 9，这样可直接用 `File` 路径读 U 盘，不需要 SAF，也避开 Android 12+ 的 exported / 前台服务类型等限制。

## 二、构建

1. Android Studio → Open → 选择 `KidsTVPlayer` 目录。
2. 首次 Sync 会自动下载依赖（需要能访问 google() / mavenCentral()）。
3. Build → Build Bundle(s)/APK(s) → Build APK(s)，产物：
   `app/build/outputs/apk/release/app-armeabi-v7a-release.apk`（约 8MB）

**关于 gradle wrapper**：本仓库只带 `gradle/wrapper/gradle-wrapper.properties`，`gradle-wrapper.jar` 需要本机生成（生成它必须有 JDK，本项目代码是在无 JDK 环境下编写的）。两种办法任选：

- Android Studio 打开后按提示让 IDE 使用本地 Gradle 8.4（Settings → Build, Execution, Deployment → Build Tools → Gradle → Gradle distribution 选 Local installation）；
- 或本机装了 Gradle 后执行：`gradle wrapper --gradle-version 8.4`，之后即可用 `./gradlew assembleRelease`。

## 三、安装到电视

1. 电视：设置 → 关于 → 连续点击"版本号"7 次开启开发者选项；
2. 设置 → 账号与安全 → 允许安装未知来源应用；
3. 开启 ADB 调试（网络调试），电视与电脑同一局域网；
4. 安装：

```bash
adb connect 192.168.x.x:5555
adb install -r app-armeabi-v7a-release.apk
```

也可把 APK 拷到 U 盘，用电视自带的"高清播放器/文件管理"点击安装。

## 四、首次使用

```
插 U 盘 → 打开「儿童影院」→ 允许读取存储
→ 长按遥控器 MENU 键进入家长设置（默认密码 0000，建议立即修改）
→ 点「检测 U 盘目录」自动填入 /storage/XXXX-XXXX
   （或手动把媒体目录写进"U 盘媒体目录"）
→ 保存设置 → 点「重新扫描全部媒体」
→ 回海报墙，等刮削完成（状态栏会显示进度）
```

### 内容组织建议

- **一部剧一个目录**，目录名即合集名：
  ```
  /storage/1A2B-3C4D/儿童动画/小猪佩奇/小猪佩奇.S01E01.mkv
  /storage/1A2B-3C4D/儿童动画/小猪佩奇/小猪佩奇.S01E02.mkv
  ```
- 支持的文件名格式：`S01E02`、`第3季 第12集`、`(2013)` 年份、`1080p` 等标签会被自动清洗。
- 想完全离线刮削：把 `tvshow.nfo` / `movie.nfo` + `poster.jpg` 放在视频同目录（TinyMediaManager 可直接生成）。
- TMDB：设置页填 API Key（可后补）。Key 为空时海报用视频首帧缩略图，功能不受影响。

## 五、家长控制规则

| 配置 | 默认 | 行为 |
|---|---|---|
| 单次观看时长 | 30 分钟 | 累计播放满 30 分钟 → 停播 + 全屏黑屏遮罩 |
| 答对后续看 | 同单次时长 | 答对一题 → `accumulated` 归零 → **再获得完整 30 分钟** |
| 每日总时长上限 | 90 分钟 | 达到后**当日锁定**，不再出题，次日 0 点自动解除 |
| 出题冷却 | 0 秒 | 熄屏后多久才显示题目 |
| 算术难度 | 2（中等） | 1 简单（10 以内加减）/ 2 中等（百以内加减、乘法表）/ 3 困难（两位数、乘除） |
| 家长密码 | 0000 | 4 位数字；长按遮罩右下角"家长"或长按 MENU 进入设置 |

**防绕过**：只统计真正播放的时间（暂停/遮罩/后台不计）；计数每 15 秒落盘，杀进程、拔电重启都不会白拿时长；改系统时间无效（墙钟回拨不增加时长）；当日锁定时重启电视也会在开机广播里重新拉起遮罩；Home 键逃逸后 2 秒内被 Watchdog 顶回黑屏。

## 六、代码结构

```
app/src/main/java/com/kidstv/player/
├── KidsTvApp.kt                 应用入口 + 通知渠道
├── core/ServiceLocator.kt       轻量依赖容器（懒加载，省内存）
├── data/
│   ├── db/                      Room：collection / media_item + DAO
│   ├── MediaRepository.kt       媒体库唯一入口
│   └── SettingsStore.kt         DataStore：时长配置 / PIN / TMDB / 计数器
├── scan/
│   ├── StorageLocator.kt        挂载点探测（/storage、/mnt/media_rw…）
│   ├── FilenameParser.kt        片名 / 年份 / SxxExx 解析
│   ├── UsbScanner.kt            扫描 + MediaExtractor 探测编码 + 入库
│   ├── MountReceiver.kt         插拔监听
│   └── BootReceiver.kt          开机自启（当日锁定则直接黑屏）
├── scrape/
│   ├── NfoParser.kt             Kodi NFO + 本地封面
│   ├── TmdbClient.kt            OkHttp + JSON，支持代理
│   └── ScrapeEngine.kt          NFO → TMDB → 首帧 三级降级
├── watch/
│   ├── WatchController.kt       双闸门状态机
│   ├── WatchTimerService.kt     前台计时 + Watchdog
│   ├── MathChallengeGenerator.kt算算术题
│   └── RestReason.kt
├── ui/
│   ├── MainActivity.kt          海报墙
│   ├── EpisodesActivity.kt      合集详情 + 集数
│   ├── PlayerActivity.kt        Media3 播放 + 进度记忆
│   ├── RestOverlayActivity.kt   黑屏遮罩 + 算术解锁
│   └── ParentSettingsActivity.kt家长设置（PIN 门禁）
└── util/                        时间格式化、网格间距
```

## 七、与方案文档的偏差（有意为之）

| 文档 | 实现 | 原因 |
|---|---|---|
| Leanback | RecyclerView + 自定义焦点缩放 | Leanback 的 BrowseSupportFragment 额外引入 1–2MB 且内存占用更高；1.5GB 机型上 RecyclerView 更可控，视觉与交互一致 |
| Retrofit + Kotlinx Serialization | OkHttp + `org.json` | 只调 2 个 TMDB 接口，省掉两个依赖与序列化反射 |
| Glide（保留） | Glide 4.15.1，固定 `override(376,564)` | 控制解码内存 |
| Room（保留） | Room 2.6.1 + KSP | 与文档一致 |
| 软解 / FFmpeg | 不引入 | 内容基线 1080p H.264，硬解足够 |

## 八、已知限制

- 代码在**无 JDK / 无 Android SDK** 的环境下编写，尚未做过编译与真机验证，首次 Sync 可能需要修个别依赖版本。
- 应用层无法关闭电视背光，"熄屏"是纯黑遮罩 + 窗口亮度 0，屏幕仍有微弱背光。
- 遥控器 Home 键无法拦截，只能靠 Watchdog 秒级重拉遮罩。
- HEVC 1080p 视固件而定，4K / AV1 / 10bit / RMVB 仅识别不保证播放（列表会提示）。
- 单机型的挂载路径若不在 `/storage/XXXX-XXXX`，请在设置页手动填写实际路径。

## 九、验收清单（真机）

- [ ] 插 U 盘 → 自动扫描 → 海报墙出现合集
- [ ] 拔 U 盘 → 合集消失（记录保留）；重插 → 恢复
- [ ] 点击合集 → 集数列表 → 播放 1080p MP4 流畅
- [ ] 退出重进 → 从上次位置续播
- [ ] 改"单次观看时长"为 1 分钟 → 播满 1 分钟 → 停播 + 全黑
- [ ] 按 Back 无效；按 Home 回桌面 3 秒内自动回黑屏
- [ ] 答对算题 → 恢复播放，重新计 1 分钟
- [ ] 答错 → 冷却 10 秒后重新出题
- [ ] 把"每日上限"改为 3 分钟 → 用完后不再出题，只显示"今天看完了"
- [ ] 重启电视 → 当日锁定仍在
