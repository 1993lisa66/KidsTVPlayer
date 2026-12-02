# 架构与实现说明

> README 只保留「怎么用」，这里放实现细节与取舍。历史改动见 [CHANGELOG](CHANGELOG.md)，界面逐屏审计见 [../design/UI-GAP-AUDIT.md](../design/UI-GAP-AUDIT.md)。


## 1. 代码结构

```
app/src/main/java/com/kidstv/player/
├── KidsTvApp.kt                应用入口：冷启动清历史 / 重置本轮、通知渠道
├── core/ServiceLocator.kt      轻量依赖容器（懒加载，省内存）
├── data/
│   ├── MediaRepository.kt      媒体库唯一入口（合集 / 条目 / 历史 / 续播）
│   ├── SettingsStore.kt        DataStore：观看规则 / PIN / TMDB / 网盘 / 直播 / 计数器
│   ├── db/                     Room：Entities / Daos / AppDatabase
│   ├── source/                 网盘抽象层
│   │   ├── StorageSource.kt    接口：连通性 / 列目录 / 取播放地址 / 取封面
│   │   ├── AlistSource.kt      Alist v3 REST
│   │   ├── WebDavSource.kt     PROPFIND + Basic Auth
│   │   ├── SourceFactory.kt    整个应用唯一一处 when，加协议只加分支
│   │   └── RemoteScanner.kt    递归扫描入库（同步已下线，仅保留工具）
│   └── live/                   直播
│       ├── M3uParser.kt        #EXTINF 解析（UTF-8→GBK 回退、镜像合并）
│       ├── LiveSourceProbe.kt  并发探活 + 读 HLS 主列表 RESOLUTION 选最高
│       ├── LiveRepository.kt   订阅 / 分组 / 收藏
│       ├── LiveFileStore.kt    订阅文件 + assets 内置回退
│       └── LogoCache.kt        台标落盘缓存
├── scan/                       本地扫描与封面
│   ├── StorageLocator.kt       挂载点探测
│   ├── LibraryLayout.kt        目录规范：一级=分类、二级=合集、季号解析
│   ├── FilenameParser.kt       片名 / 年份 / SxxExx
│   ├── UsbScanner.kt           扫描 + 目录封面导入 + 编码探测 + 批量入库
│   ├── CoverGenerator.kt       截帧 / 目录图 / TMDB 海报
│   ├── CategoryClassifier.kt   关键词兜底分类
│   ├── NfoParser.kt            Kodi NFO + 本地封面
│   └── MountReceiver.kt / BootReceiver.kt
├── watch/                      观看时长
│   ├── WatchController.kt      两道闸门：本轮（答题可续）+ 每日（答题不解锁）
│   ├── WatchTimerService.kt    前台计时 + Watchdog
│   ├── MathChallengeGenerator.kt
│   └── RestReason.kt
├── player/VlcEngine.kt         libVLC 兜底内核
├── web/
│   ├── LanServer.kt            手写 HTTP/1.1 控制台（端口 8900 起自动占位）
│   └── FileManager.kt          沙箱文件管理：列目录 / 上传 / 改名 / 移动 / 删除
├── ui/
│   ├── MainActivity.kt         首页：继续观看 + 为你推荐 + 分类
│   ├── EpisodesActivity.kt     合集：季标签 + 卡片/列表双样式
│   ├── PlayerActivity.kt       播放页：Exo 主 + VLC 兜底、切集、倍速、连播
│   ├── LiveActivity.kt         直播：分组 + 频道墙 + 预览窗
│   ├── RemoteBrowserActivity.kt 网盘浏览点播
│   ├── HistoryActivity.kt      观看历史（7 天，按今天/昨天/更早分组）
│   ├── ParentSettingsActivity.kt 家长设置（PIN 门禁 + 左右键档位）
│   ├── RestOverlayActivity.kt  休息插画 + 家长验证
│   ├── ScreensaverActivity.kt / IdleScreensaver.kt 待机屏（5 分钟无操作）
│   ├── PinDialog.kt / MathChallengeDialog.kt / ConfirmDialog.kt / SelectRow.kt
│   └── HomeAdapters.kt / EpisodeAdapter.kt / EpisodeCardAdapter.kt
│       / HistoryAdapter.kt / LiveGroupAdapter.kt / LiveChannelAdapter.kt
│       / RemoteEntryAdapter.kt / widget/RoundedTopImageView.kt
└── util/                       NaturalOrder / SeriesNaming / Formats / TtsController
app/src/main/assets/web/index.html    局域网控制台（单文件）
app/src/main/assets/web/files.html    独立文件管理页
app/src/main/assets/live/live.m3u     内置直播订阅（982 台）
app/src/main/res/raw/                 tts_*.mp3 预录语音（这台固件没有 TTS 引擎）
```



## 2. 电视直播

电视上多了一个「直播」入口，数据来自任意 M3U/M3U8 播放列表 —— 例如自建的
[iptv](https://github.com/akiralereal/iptv)（`http://ip:1905/interface.m3u`）、
OpenList 的列表、或运营商给的源。项目本身不提供频道内容。

**两种来路，网页端「直播」卡片里选**：

| 来路 | 适合 | 备注 |
|---|---|---|
| M3U 订阅地址 | 自家局域网、能直连的地址 | 电视端自己去拉，缓存 5 分钟 |
| 导入 m3u 文件 | GitHub raw / 境外 CDN 拉不动的成品列表 | 网页端选文件 → 直传到电视沙箱，**之后完全不依赖外网** |

> GitHub 的 `raw.githubusercontent.com` 在国内基本拉不动（实测 PC 端 40 秒只下到 160KB/845KB）。
> 想继续用地址，可换成 jsDelivr 或 ghfast 前缀；想一劳永逸，就用「导入文件」。

| 项 | 说明 |
|---|---|
| 配置位置 | 网页端「直播」卡片：源类型（地址 / 文件）+ 地址或文件 + 启用开关 + 「打开应用直接看直播」；「预览频道」先看台数与分组 |
| 准入 | **进直播页要先输家长 PIN**（开了「开机即看」时绕过，开关在家长手里）。这是唯一一道闸门：进去了就是源里的全部频道 |
| 形态 | **全屏视频打底，分组栏 + 频道列表半透明悬浮在画面左侧**。进来就在放画面，上下键换台画面实时跟着换；按 OK 进全屏播放页。台标 · 台名 · 收藏在列表行里，底部浮条显示台名 / 序号 / 操作提示 |
| 分组 | 「全部」「我的收藏」固定在前，后面按订阅里出现的顺序排；分组名空白的归到「未分组」；聚合源拿「更新时间」分组标记列表日期的假频道会整组过滤掉 |
| 过滤 | **不做任何过滤**，源里有多少台就展示多少台 |
| 收藏 | 长按 OK 收藏当前台。存的是「分组/台名」而不是播放地址 —— 聚合源的镜像几天换一批，存地址收藏一次就再也对不上 |
| 台标缓存 | 台标落盘到 `filesDir/logos`（按 URL 的 SHA-1 命名）。同一张图只下一次，之后换分组、重启应用都是本地读盘；并发压到 3、同一主机连续失败 3 次就跳过整段，不会让列表卡在「十几个域名挨个超时」上 |
| 合并镜像 | 聚合源里同一个台常写十几遍（每遍一个地址）。解析时按「分组 + 台名」合并成一张卡，地址收进 `sources`，最多留 20 个；不合并就是一面重复的墙，且第一个镜像挂了就再也点不开 |
| 解析 | 认 `#EXTINF` 的 `group-title` / `tvg-logo` / `tvg-name`，兼容 `#EXTGRP`；属性值里带逗号（`group-title="体育,赛事"`）或空格（`logo/2026 07:10.png`）都不会切错；`x-tvg-url`（EPG）忽略；只收 http(s) 地址 |
| 编码 | 文件按「严格 UTF-8 → GBK」解码，老 Windows 编辑器存的 GBK 列表不会变成乱码台名 |
| 播放 | 显式走 HLS（很多源地址没有 `.m3u8` 后缀，靠后缀猜类型会「解析失败」）；`flv` / `mp4` 才走渐进式 |
| 换源 | 一个源放不出来就换下一个镜像：有备选时每个源只重试 1 次，换源不等 3 秒 |
| 起播探测 | 起播/换台前先并发探测前 4 路地址（GET + Range，总预算 0.9 秒），谁先活用谁，不在死 IP 上干等看门狗 |
| **换台预加载** | 画面稳住 1.5 秒后，后台用第二个播放器（静音、垫在主画面底下渲染）把「下一个台」的切片拉好、解码器焐热；频道浮层里高亮扫过的台也会顺手备上。换台时若备好了就直接交接输出表面——**画面立刻接上，不再等拉流**。连续 3 次预加载失败（机器扛不住双实例）自动关闭，退回按需起播 |
| 卡流看门狗 | 免费源常见的坏法不是报错而是「连上了永远转圈」。起播 10 秒没画面就判这个源不行，直接换源；解码器已经吐过画面就撤掉看门狗，不误杀 |
| 断流 | 直播被 CDN 掐断是常态：自动重连，最多 3 次，仍不通就换源，全部试完才切 libVLC。「进度落到直播窗口后面」（免费源切片时间戳乱）不重连，直接拽回直播边缘，几百毫秒恢复 |
| 全屏操作 | ↑ / ↓ 换台；OK / ENTER 呼出**半透明频道浮层**（悬浮在画面上，选完接着看），返回收起；浮层里长按 OK 收藏 |
| 画质 | 直播强制最高码率变体、上限 1080p（电视输出上限），不让 HLS 在 Wi-Fi 抖动后掉到 360p 不回来 |
| 缓存 | 内存缓存 5 分钟，文件修改时间变了立刻失效；按 MENU 强制刷新 |
| 计时 | 观看计时、熄屏遮罩、答题解锁照常生效（直播也计入额度） |



## 3. 网盘（Alist / OpenList / WebDAV）


网盘只做**只读浏览**：首页顶栏「网盘」进目录树，选到视频按 OK 就播 —— 不写媒体库、不等扫描，播过的片子不会上海报墙，也不记进度。原来的「同步进媒体库」已经下线（`/api/action` 里的 `alistSync` / `sourceSync` 现在只回一句「已停用」），因为 1.5GB 内存的机器上整库扫描 + 截帧的代价远大于收益。

支持两种协议，网页端「网盘」卡片里选：

| 协议 | 适合 | 说明 |
|---|---|---|
| Alist / OpenList | 国内各家网盘（夸克、阿里、115、百度…） | 走 v3 REST 接口。直链带 `sign` 且会 302 到上游 CDN，**带宽最好**。已有配置升级后默认还是这个 |
| WebDAV | CloudDrive2、群晖 / 威联通、路由器插件、任意 NAS 共享 | 标准 RFC 4918，只要服务端能列目录就能接。**夸克本身没有官方 WebDAV**，得靠服务端先转一层（OpenList 或 CloudDrive2 都可以） |

| 项 | 说明 |
|---|---|
| 配置位置 | 网页端「网盘」卡片：协议类型、服务地址、用户名、密码、起始目录、启用开关（电视端不提供任何文本输入） |
| 地址怎么填 | Alist 填 `http://ip:5244`；WebDAV 要把路径一起带上，例如 CloudDrive2 是 `http://ip:19798/dav`，群晖是 `https://ip:5006/视频` |
| 目录界面 | 目录在上、视频在下；右侧显示大小；顶部显示当前路径与「N 个目录 · N 个视频」 |
| 过滤规则 | `.` 开头目录、macOS 资源叉 `._xxx.mp4`、0 字节文件、非视频扩展名一律不显示 |
| 播放 | 起播前现取地址（Alist 的签名直链不缓存，签名会过期；WebDAV 就是文件 URL 本身）；UA 固定为桌面浏览器、允许跨协议重定向；播放中途 403 会自动重登并从头位置续播一次 |
| 鉴权 | ExoPlayer 走 `Authorization: Basic`；libVLC 不认 header，兜底时把账号密码放进 URL（日志里会抹成 `***`） |
| 计时 | 观看计时、熄屏遮罩、算术解锁全部照常生效 |

#### 协议层：为什么换服务端不用改代码

网盘接入收在一个接口上（`data/source/StorageSource`）：连得上吗、列目录、取播放地址、取封面。协议差异全在实现里：

- `AlistSource` —— v3 REST（`/api/auth/login`、`/api/fs/list`、`/api/fs/get`）
- `WebDavSource` —— PROPFIND `Depth: 1` + Basic Auth，href 交给 OkHttp 反解（中文目录必然是百分号编码的）
- `SourceFactory` —— 整个应用只有这一处 `when`，再加 SMB / NFS 只需加一个分支

扫描器、播放页、目录浏览器都只认接口，所以「把 Alist 换成 WebDAV」是改配置，不是改代码。

#### 网盘条目的实现方式

数据库里没有「来源」字段，网盘条目靠 `filePath` 前缀区分：

```
Alist 内路径   /夸克/儿童/动画/汪汪队/第1季/001.mp4
入库后的路径   alist:///夸克/儿童/动画/汪汪队/第1季/001.mp4
```

沿用旧版本就有的 `LIKE 'alist://%'` 约定，**不用改表结构、不用 Room 迁移**（1.5GB 的电视上迁移失败的代价太大）。本地 / 网盘两条链路的在线状态也靠这个前缀隔离 —— U 盘拔了不会把网盘内容一起判成不可播。

#### 网盘条目比本地差的地方（有意为之）

- **没有时长/编码**：探测要开 `MediaExtractor` 读本地文件头，远端做不到。列表先显示 `--:--`，播过一次后由播放器回写
- **不能逐集截帧**：封面只有「目录图片」和「TMDB」两档，没配 TMDB Key 就没封面



## 4. 局域网网页端

### 控制台（手机 / 电脑）

| 项 | 说明 |
|---|---|
| 地址 | 家长设置页顶部直接显示 `http://<电视IP>:8900`，端口从 8900 起自动占位 |
| 访问码 | 首次启动生成 4~6 位数字，显示在电视设置页；网页端首次输入后记住 |
| 可改 | 单轮时长 / 冷却 / 难度 / 答对奖励、TMDB Key 与代理、家长 PIN、媒体目录、每个合集的分类、网盘协议与账号、直播源类型（地址 / 导入文件） |
| 可点 | 重新扫描、刮削未完成、清空封面重刮、重新分类、重置今日计时、更换访问码、校验 TMDB Key、浏览网盘目录、清空网盘条目、预览直播频道、导入 m3u 文件 |
| 文件管理 | 卡片里只有入口；点「浏览目录 ↗」新开一个标签页，进入独立的文件管理页（见下节） |
| 状态 | 扫描进度、刮削进度、今日/本轮用量、全部合集与集数 |

网页端每 4 秒轮询一次状态；正在输入的输入框不会被轮询覆盖。访问码只对 `/api/*` 生效（页面本身是登录页）。

#### 文件管理（不用拔 U 盘）

电视的遥控器改不了文件名、也没法新建目录，所以整理素材这件事搬到了网页端。控制台里的「文件管理」卡片只做入口，点 **浏览目录 ↗** 会在新标签页打开独立页面 `/files.html`：

| 操作 | 说明 |
|---|---|
| 打开方式 | 用 `<a target="_blank">` 而不是 `window.open()`：不会被弹窗拦截，也能中键/复制链接；访问码通过 `?code=` 带过去，页面拿到后立刻 `history.replaceState` 从地址栏抹掉（浏览器历史里也不留） |
| 浏览 | 顶部固定：存储下拉（内部存储 + 家长配置的媒体目录 + 系统挂载点）＋ 面包屑（可逐级点回）＋ `↑`；下面是当前目录的可写/只读徽标 |
| 上传 | 多选上传、拖拽上传（整页松手即传到当前目录）、逐个进度条 + 单个取消 + 收起队列。走 `PUT` 原始字节流（不是 multipart），服务端按 `Content-Length` 边读边写盘，几百 MB 不进内存；同名不覆盖，自动变成 `xxx (1).mp4` 并在队列里标注「另存为」 |
| 上传文件夹 | 工具栏「上传文件夹」用 `webkitdirectory` 选整棵子树，或直接把文件夹拖进页面。浏览器给的文件名带 `webkitRelativePath`（`剧名/第1季/001.mp4`），前端拆出相对目录随请求带给服务端（`&rel=`），`FileManager.ensureSubDir()` 逐级 `mkdir` 后再写文件，**电脑上的目录结构原样落到电视上**；空目录另走 `/api/file/mkdirs` 建出来。队列行显示完整相对路径，几百个同名 `001.mp4` 也分得清；`.DS_Store`、`Thumbs.db`、`__MACOSX`、点开头的一律在前端滤掉（服务端本来就会拒），不会刷一屏失败 |
| 新建 / 改名 / 移动 / 删除 | 全部走弹层（不用浏览器 `prompt/confirm`）。移动是**目录选择器**：点文件夹逐层进入，底部「移动到这里」，不用手打绝对路径；跨分区移动会退化复制+删源，目录跨分区明确拒绝 |
| 找文件 | 当前目录名筛选 + 按名称/时间/大小排序；底部实时统计「N 项 / 文件夹 / 视频 / 合计体积」 |
| 重扫 | 右上角「重扫媒体库」一键触发；上传完成的提示条里也带同样的按钮 |

安全边界：所有路径都过 `FileManager.resolve()` 的沙箱校验，只能落在上面那几类根目录之下。`../` 穿越、`/data/data`、删根目录、`../evil` 这类文件名都会被拒绝（已在真机逐条验证）。

> **Android 9 的坑**：`/sdcard` 是符号链接，`/storage/emulated/0` 才是实体，所有路径统一走 `canonicalFile` 再比较，否则同一条路径会因为写法不同绕过校验。另一点是不要用 `File.canWrite()` 判断可写——scoped storage 下它经常返回 true 但写失败，这里是真的在目录里建一个临时文件来探测。



## 5. 与方案文档的偏差（有意为之）

| 文档 | 实现 | 原因 |
|---|---|---|
| Leanback | RecyclerView + 自定义焦点缩放 | Leanback 的 BrowseSupportFragment 额外引入 1–2MB 且内存占用更高；1.5GB 机型上 RecyclerView 更可控，视觉与交互一致 |
| Retrofit + Kotlinx Serialization | OkHttp + `org.json` | 只调 2 个 TMDB 接口，省掉两个依赖与序列化反射 |
| Glide（保留） | Glide 4.15.1，固定 `override(376,564)` | 控制解码内存 |
| Room（保留） | Room 2.6.1 + KSP | 与文档一致 |
| 软解 / FFmpeg | 不引入 | 内容基线 1080p H.264，硬解足够 |
| 数值配置用 EditText | **电视端左右键选档位 + 网页端任意输入** | 电视没有输入法，EditText 等于改不了配置；也不需要自己搭软键盘 |
| 合集内只有列表 | **列表 + 卡片双样式，可切换** | 卡片刻浏览、列表看进度；样式选择持久化到 DataStore |
| 家长菜单靠长按 MENU | **首页右上角常驻「家长设置」按钮** | 部分小米固件取不到 `isLongPress`，入口太隐蔽等于没有 |
| 网页配置要引 Web 框架 | **纯 `ServerSocket` 手写 HTTP/1.1 + 单文件 HTML** | 目标机只有 1.5GB 内存，NanoHTTPD/Ktor 这类依赖换不来收益；表单解析 + 路由 380 行足够 |

