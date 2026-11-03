# 儿童影院（KidsTVPlayer）

面向小米电视 MiTV-ASTP0 的儿童本地媒体播放器：U 盘扫描、NFO/TMDB 刮削、海报墙合集、观看时长管控（黑屏遮罩 + 算术解锁）。

方案文档：`../docs/小米电视儿童媒体应用_技术方案文档.md`
开发计划：`../docs/开发计划.md`

---

## 一、环境要求

**不需要 Android Studio。** 本工程自带命令行工具链安装脚本，全部装进 `tools/` 目录（不写注册表、不改系统环境变量，删掉该目录即完全卸载）。

### 方式 A：命令行构建（推荐）

只要求本机有 **Git Bash** 和 **Python**（Windows 上通常已具备）。JDK、Android SDK、Gradle 由脚本自动下载安装。

```bash
cd KidsTVPlayer
bash scripts/setup-env.sh      # 一次性：装 JDK17 + Android SDK + Gradle，约 600MB
bash scripts/build.sh release  # 每次：出 APK
```

安装的组件与下载源：

| 组件 | 版本 | 下载源 |
|---|---|---|
| JDK | 17.0.20.1 (Temurin) | 清华 Adoptium 镜像（备用：华为云 openjdk 17.0.2） |
| Android cmdline-tools | 11076708 | dl.google.com |
| SDK 组件 | platform-tools / platforms;android-34 / build-tools;34.0.0 | Google |
| Gradle | 8.4 | 腾讯云镜像（官方源国内实测超时） |

### 方式 B：Android Studio（可选）

若你已经有 Studio，直接 Open 该目录即可，`tools/` 会被忽略。版本约束：

| 项 | 版本 |
|---|---|
| AGP | 8.2.2 |
| Kotlin | 1.9.24 |
| KSP | 1.9.24-1.0.20 |
| compileSdk / minSdk / targetSdk | 34 / 26 / **28** |
| ABI | 仅 `armeabi-v7a` |

> targetSdk 锁 28 是刻意选择：目标机 Android 9，这样可直接用 `File` 路径读 U 盘，不需要 SAF，也避开 Android 12+ 的 exported / 前台服务类型等限制。

## 二、构建

### 命令行（方式 A）

```bash
bash scripts/build.sh              # release（自动生成签名密钥，可直接装机）
bash scripts/build.sh debug        # debug（体积大、不混淆，排障用）
bash scripts/build.sh release clean # 先 clean 再构建
```

产物：`app/build/outputs/apk/release/app-release.apk`，约 8MB。

几个必须知道的点：

- **release 必须签名**，未签名的 apk 装不上电视。`build.sh` 首次运行会自动用 `keytool` 生成 `keystore/kidstv.jks`（有效期 30 年）并写入 `keystore.properties`，两者都已在 `.gitignore` 中排除。**这个密钥要备份**，换密钥后无法覆盖安装（只能先卸载）。
- 首次构建要下载依赖（阿里云镜像优先，失败回退 google()/mavenCentral()），约 3–10 分钟；后续增量约 30 秒。
- 本仓库不含 `gradlew` 与 `gradle-wrapper.jar`。脚本直接调用 `tools/gradle-8.4/bin/gradle`，绕开 wrapper 对 jar 的依赖。若你希望恢复 `./gradlew`：`bash scripts/setup-env.sh` 成功后执行一次 `tools/gradle-8.4/bin/gradle wrapper --gradle-version 8.4`。

### Android Studio（方式 B）

Build → Build Bundle(s)/APK(s) → Build APK(s)。Studio 会自动生成 `local.properties` 和 `gradle-wrapper.jar`，无需手动处理。

## 三、安装到电视（adb 网络调试）

### 电视端一次性设置

1. 设置 → 关于 → 产品型号，连续按「确认」键 5~8 次 → 提示"已进入开发者模式"
2. 设置 → 更多设置 → **开发者选项**：打开「USB 调试」和「ADB 网络调试」（部分机型叫「网络调试」/「ADB over network」）
3. 设置 → 账号与安全 → 允许安装未知来源应用
4. 记下电视 IP：设置 → 关于 → 状态信息 → IP 地址

### 电脑端

```bash
bash scripts/adb-install.sh 192.168.1.50            # 连接 + 安装 release + 启动
bash scripts/adb-install.sh 192.168.1.50 debug      # 装 debug 包
bash scripts/adb-install.sh 192.168.1.50 --logcat   # 实时日志（排障主力）
bash scripts/adb-install.sh 192.168.1.50 --uninstall
```

脚本会自动 `adb connect`、校验设备状态、打印机型/Android 版本/ABI（可确认是不是 armeabi-v7a 目标机）。

### 连不上时的排查顺序

| 现象 | 原因 | 处理 |
|---|---|---|
| `failed to connect` | 不同网段 / 电视休眠 | 先 `ping <IP>`；电视唤醒后再连 |
| `unauthorized` | 电视端未确认弹窗 | 看电视屏幕，遥控器点「允许」（可勾选"一律允许"） |
| 端口不通 | 部分固件不用 5555 | 电视开发者选项里看实际端口，`adb connect IP:端口` |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | 签名变了（换过密钥） | `bash scripts/adb-install.sh <IP> --uninstall` 后重装 |
| `INSTALL_FAILED_NO_MATCHING_ABIS` | 装了 64 位包 | 本工程只出 `armeabi-v7a`，重新构建即可 |

也可把 APK 拷到 U 盘，用电视自带的「高清播放器 / 文件管理」点击安装（这种装法看不到 logcat，出问题只能靠屏幕现象判断）。

## 四、首次使用

```
插 U 盘 → 打开「儿童影院」→ 允许读取存储
→ 遥控器按「上」到标题栏，右移到「家长设置」，OK 进入
→ 用数字键输入 PIN（默认 0000，建议立即修改）
→ 点「检测 U 盘目录」自动填入 /storage/XXXX-XXXX
→ 保存设置 → 点「重新扫描全部媒体」
→ 回海报墙，等封面生成完成（底部状态栏实时显示 进度/总数）
```

### 遥控器操作总览

| 界面 | 按键 | 行为 |
|---|---|---|
| 海报墙 | 方向键 | 移动焦点；在第一行按「上」进入标题栏 |
| 海报墙 | 右上角两个按钮 | 「刷新媒体库」重新扫描；「家长设置」进 PIN 界面 |
| 合集页 | 上 / 下 | 在按钮行与列表之间切换 |
| 合集页 | 「切换为卡片视图 / 列表视图」 | 两种样式互切，选择会被记住 |
| 合集页 | 长按 OK | 设置本集封面 / 用本集封面覆盖合集封面 / 重新刮削本合集 |
| 合集页 | 「设置合集封面」 | 从视频画面里挑一帧，或用同目录图片 |
| 播放页 | ← / → | 快退 / 快进 10 秒（连按加长到 30 秒、1 分钟） |
| 播放页 | ↑ / ↓ | 加速 / 慢放：0.5x → 0.75x → 1.0x → 1.25x → 1.5x → 2.0x |
| 播放页 | OK | 播放 / 暂停（倍速会常驻显示在右上角） |
| 播放页 | MENU | 显示当前进度与按键说明 |

### 内容组织建议

- **一部剧一个目录**，目录名即合集名：
  ```
  /storage/1A2B-3C4D/儿童动画/小猪佩奇/小猪佩奇.S01E01.mkv
  /storage/1A2B-3C4D/儿童动画/小猪佩奇/小猪佩奇.S01E02.mkv
  ```
- 支持的文件名格式：`S01E02`、`第3季 第12集`、`(2013)` 年份、`1080p` 等标签会被自动清洗。
- 想完全离线刮削：把 `tvshow.nfo` / `movie.nfo` + `poster.jpg` 放在视频同目录（TinyMediaManager 可直接生成）。
- TMDB：Key 可后补。两种填法：
  1. 设置页手动输入（需要电视支持输入法 / 外接键盘）；
  2. **把 `tmdb_key.txt` 放到 U 盘根目录**（第一行 Key，第二行可选代理地址），点「从 U 盘导入 Key」即可 —— 电视上没有键盘时推荐这种。
- Key 为空时封面用视频第 1/3 处画面截图，功能不受影响。刮削按合集查询 TMDB，一个合集只发一次网络请求。

## 五、家长控制规则

| 配置 | 默认 | 行为 |
|---|---|---|
| 单次观看时长 | 30 分钟 | 累计播放满 30 分钟 → 停播 + 全屏黑屏遮罩 |
| 答对后续看 | 同单次时长 | 答对一题 → `accumulated` 归零 → **再获得完整 30 分钟** |
| 每日总时长上限 | 90 分钟 | 达到后**当日锁定**，不再出题，次日 0 点自动解除 |
| 出题冷却 | 0 秒 | 熄屏后多久才显示题目 |
| 算术难度 | 2（中等） | 1 简单（10 以内加减）/ 2 中等（百以内加减、乘法表）/ 3 困难（两位数、乘除） |
| 家长密码 | 0000 | 4 位数字，用遥控器数字键输入 |

**所有数值都点开变遥控器数字面板**（电视没有软键盘，`EditText` 在这种场景等于改不了）：点一下数值 → 数字键输入 → OK 确认，改完立即生效并落盘，不需要再点保存。

设置页还提供：今日/本轮已看用量、「重置今日计时」、「刮削未完成条目」、「清空封面并重新刮削」、「校验 TMDB Key」、「从 U 盘导入 Key」。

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
│   ├── CoverHelper.kt           截帧 / 本地图片导入 / 统一压缩到 320 宽
│   └── ScrapeEngine.kt          NFO → TMDB → 截帧 三级降级（低优先级线程 + 合集级缓存）
├── watch/
│   ├── WatchController.kt       双闸门状态机
│   ├── WatchTimerService.kt     前台计时 + Watchdog
│   ├── MathChallengeGenerator.kt算算术题
│   └── RestReason.kt
├── ui/
│   ├── MainActivity.kt          海报墙 + 标题栏入口
│   ├── EpisodesActivity.kt      合集详情 + 列表/卡片双样式 + 封面设置
│   ├── EpisodeAdapter.kt        列表样式
│   ├── EpisodeCardAdapter.kt    卡片样式（16:9 缩略图）
│   ├── CollectionAdapter.kt     海报墙卡片
│   ├── PlayerActivity.kt        Media3 播放 + 快进快退 + 倍速 + 进度记忆
│   ├── RestOverlayActivity.kt   黑屏遮罩 + 算术解锁
│   ├── ParentSettingsActivity.kt家长设置（PIN 门禁）
│   ├── PinDialog.kt             遥控器数字键 PIN 面板
│   └── NumberInputDialog.kt     遥控器数字键数值面板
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
| 数值配置用 EditText | **改为点开遥控器数字面板** | 电视没有软键盘，EditText 等于改不了配置；这是"设置不了观看时间"的真实原因 |
| 合集内只有列表 | **列表 + 卡片双样式，可切换** | 卡片刻浏览、列表看进度；样式选择持久化到 DataStore |
| 家长菜单靠长按 MENU | **首页右上角常驻「家长设置」按钮** | 部分小米固件取不到 `isLongPress`，入口太隐蔽等于没有 |

## 八、已知限制

- **遥控器 Home 键无法拦截**，只能靠 Watchdog 秒级重拉遮罩。
- 应用层无法关闭电视背光，"熄屏"是纯黑遮罩 + 窗口亮度 0，屏幕仍有微弱背光。
- HEVC 1080p 视固件而定，4K / AV1 / 10bit / RMVB 仅识别不保证播放（列表会提示）。
- 单机型的挂载路径若不在 `/storage/XXXX-XXXX`，请在设置页手动填写实际路径。
- **U 盘上部分文件系统层读不到**：exFAT 走 sdcardfs 时，名字过长或含特殊字符（`！`、`｜`、emoji 组合符等）的条目 `readdir` 能列出、但 `stat` 直接返回 `ENOENT`，`File.exists()` / `open()` / 解码 / 播放全部失败。扫描阶段已做可读性校验并**跳过**这些条目（首页状态栏显示"跳过 N 个无法读取的文件"），所以合集集数可能少于电脑上看到的数量。**解决办法：在电脑上把这些文件/目录改成短名字（如 `S01E08.mp4`）再插回电视。**
- **封面刮削是后台任务**：无 TMDB Key 时走视频截帧，每条约 3–4 秒（这台机器 1080p 软解 + U 盘随机读的实际速度），300 个条目约 20 分钟。期间卡片显示深色占位，进度显示在首页状态栏。刮削跑在独立最低优先级线程，不影响遥控器操作；**已生成的封面有缓存，重启、重扫都不会重做**。
- **截帧取的是 0 秒关键帧**：优先读容器开头，比 seek 到 1/3 处快约一倍；只有画面接近纯黑（平均亮度 < 22）才退到 1/3 处重取。代价是少数视频封面会是片头 logo，可长按 OK 手动设置封面。
- **未配置 TMDB Key 时**，封面只有视频截图，没有正式海报与简介；Key 建议用 U 盘的 `tmdb_key.txt` 导入。
- **TMDB API Key / 代理地址两栏仍是文本输入**，电视上需要输入法或外接键盘；建议直接用「从 U 盘导入 Key」。
- adb 无法模拟 `KEYCODE_MENU` 长按（`input keyevent --longpress` 不置 `isLongPress`），但家长设置已有可见按钮，不受影响。

## 九、验收清单（真机）

已在 MiTV-ASTP0 上通过（2026-11-03）：

- [x] 插 U 盘 → 自动扫描 → 海报墙出现合集（783 个可读文件 / 4.96 秒，跳过 133 个系统层不可读条目）
- [x] 点击合集 → 集数列表 → 播放 1080p MP4 流畅（`avc1.640028` 硬解）
- [x] 播放进度记忆（列表显示 `00:33 / 20:34`，退出重进续播）
- [x] 播满时长 → 停播 + 全黑遮罩 + 大字号算术题
- [x] 遥控器数字键直输答案，答对 → 解锁并从 `58.169s` 断点续播
- [x] 按 Back 无效（遮罩内拦截）
- [x] 播放页 ← / → 快进快退（日志 pos 从 16.3s 跳到 27.7s），↑ / ↓ 倍速 1.5x / 0.5x 并显示 OSD
- [x] 合集页「切换为卡片视图」→ 4 列 16:9 缩略图卡片，一屏 2 行 8 张，再切回列表
- [x] 卡片封面随刮削陆续出现（视频截帧成功）
- [x] 设置封面：选中画面时间点 → 合集海报立即替换
- [x] 首页「家长设置」→ 遥控器数字键输入 0000 → 进入设置页
- [x] 单次观看时长改 45 分钟 → 用量行立即变为"本轮已看 2 / 45 分钟"

待真机补测（需人工操作遥控器）：

- [ ] 拔 U 盘 → 合集消失；重插 → 恢复
- [ ] 按 Home 回桌面 → Watchdog 3 秒内重拉遮罩
- [ ] 答错 → 冷却 10/30/60 秒递增后重出题
- [ ] 每日上限用完后不再出题，只显示"今天看完了"
- [ ] 重启电视 → 当日锁定仍在（`BOOT_COMPLETED`）
- [ ] 长按 MENU 进入家长设置、改配置后立即生效

## 十、真机实测记录（2026-11-03）

| 项 | 实测值 |
|---|---|
| 设备 | MiTV-ASTP0 / Android 9 / API 28 / `armeabi-v7a`（无 arm64） / MemTotal 1537832 kB |
| 工具链 | JDK 17.0.20.1 + cmdline-tools + platform-34 + build-tools 34.0.0 + Gradle 8.4 |
| 产物 | `app-release.apk` 2.2MB（R8 压缩后），无 native 库 |
| 扫描 | 913 个视频 / **6391 ms** |
| 播放 | 1920×1080 / `avc1.640028` / 时长 1234002 ms / 起播约 2 秒 |
| 计时触发 | 播满 60 秒（测试配置）→ 自动停播 + `RestOverlayActivity` |
| 解锁 | 输入 133（89+44）→ 遮罩关闭 → 从 58169 ms 续播 |

构建与开发过程中发现并修复的 5 个真实缺陷：

1. **扫描慢 60 倍**：原实现每个文件一次事务 + 一次 `MediaExtractor` 探测，783 文件 4 分钟才扫 260 个。改为 50 条批处理入库 + 目录级合集缓存 + 探测延后到扫描完成后异步补，降到 6.4 秒。
2. **合集名全部相同**：素材是 YouTube 导出命名 `【频道】标题__描述`，整串当标题后卡片全部显示成同一前缀。增加 `__` 截断 + `【】` 剥离 + 长度限制。
3. **剧集名带频道标签**：`01 标题☆主题 ｜ 卡通 ｜ 動畫 ｜ 寶寶巴士` 原样显示。增加开头集号提取、`｜/|` 分段截断、`★NEW★` 标记清理。
4. **改名不生效**：`ensureCollection` 命中已有目录时直接返回 id，不更新标题，导致规则升级后历史记录沿用旧名。改为标题变化时回写。
5. **`java.util.Properties` 在 Kotlin DSL 里编译不过**：`java` 被解析为 Gradle 的 Java 扩展，需显式 `import java.util.Properties`。另外 `lintVitalRelease` 会因 `ExpiredTargetSdkVersion` 阻断 release 构建（targetSdk 28 是刻意选择），已定向 disable 该条检查。

### 第二轮迭代（播放操作 / 双视图 / 刮削与封面 / 观看时间）

本轮又修掉 5 个只有真机跑才会暴露的问题：

1. **焦点被数据库更新抢回**：集数列表每次收到 Flow 更新就无条件把焦点设回第一集。刮削持续写库时按上键永远离不开列表。改为只在首次加载时定位。
2. **切换视图误触发播放**：点「切换为卡片视图」后焦点立刻交给列表项，同一次按键的 ACTION_UP 落到卡片上，直接打开了播放器。改为切换后把焦点留在按钮上。
3. **遥控器上/下键在 RecyclerView 边界失效**：这台固件的 FocusFinder 找不到列表上方的按钮，按键被直接丢弃。改为在 `dispatchKeyEvent` 里显式接管边界方向键。
4. **家长设置进不去**：入口只有长按 MENU（固件取不到 `isLongPress`），且 PIN 用 `EditText`——电视没有软键盘，根本输不进去。改为首页常驻按钮 + 遥控器数字键 PIN 面板。
5. **刮削抢占 CPU 导致遥控器卡顿**：913 个文件截帧时进程占到 211% CPU。改为专用最低优先级单线程 + 每条间隔 60ms，UI 恢复流畅。

同时改进：刮削改为**按合集查 TMDB**（913 次请求降到十几次）、文件不存在的条目直接标记已处理（否则每次启动都重扫）、封面统一取视频 1/3 处（避开片头黑场）。

### 第三轮迭代（扫描覆盖封面 / 坏文件 / 截帧速度）

这一轮挖出的是"刮削看起来完全没工作"的真正原因，一共三个叠加问题：

1. **重扫把封面抹掉**：`UsbScanner` 每次重扫用 `OnConflictStrategy.REPLACE` 整行覆盖，把自己刚读到的旧 `posterPath`、播放进度、`scraped` 标记一起写回，刮削成果当场清零（电视上表现为"正在生成封面"的总数越跑越大：569 → 658 → 749）。改为 `insertIgnore`（新行插入）+ 专用 `updateScannedFields`（只更新合集归属/标题/季集/大小/时间），并用 `@Transaction` 把一批 50 条的写入合成一次提交。**封面、进度、刮削标记从此由刮削流程独占写入。**
2. **坏文件混进刮削队列**：`walk()` 只按扩展名判断是不是视频，不管 `stat` 成不成功。exFAT 上名字过长/含特殊字符的条目其实打不开，却被当成视频入库，刮削时全部走"源文件不可达"分支——这才是 `5/75` 成功率、`探测补全 0/130` 的真相。改为扫描阶段做 `exists()` 校验，跳过并计数（本例 783 可读 / 133 跳过，与 `find` 的 783 / 130 完全吻合），坏条目也不再打断刮削。修完整条链路 **25/25 全部成功**。
3. **截帧太慢**：`getFrameAtTime` 取 1/3 处需要 seek 到文件中段，U 盘走 sdcardfs 随机读很慢，实测 6–9 秒/条。改为先取 0 秒关键帧（只读容器头部，3.2–6.4 秒），再用平均亮度判断是不是黑场、黑了才退到 1/3 处。另外用 `getScaledFrameAtTime` 直接按 320 宽解码（横屏才用，竖屏带 rotation 元数据会算错比例），并补上原实现漏掉的 `frame.recycle()`。

排查过程用到的命令（照抄即可复现）：`find /storage/XXXX-XXXX -name "*.mp4" | wc -l` 得到真正可读数量，`find ... 2>&1 >/dev/null | wc -l` 得到 `stat` 失败的条目数——两者相加才是 `readdir` 看到的总数。
