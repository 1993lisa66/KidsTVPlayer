# 变更记录

> 从 1.0 到 1.12.3 的开发过程：每轮改了什么、为什么改、真机上踩到什么坑。日常使用看 [README](../README.md)，实现细节看 [ARCHITECTURE](ARCHITECTURE.md)。

## 真机实测与迭代记录（2026-11）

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

### 第四轮迭代（16:9 封面 / 自动分类 / 局域网网页设置 / 猫咪素材）

1. **重装怎么都不生效**：连续几次 `adb install -r` 都返回 `Success`，但电视上跑的一直是旧代码。原因有两个叠加——debug 变体带 `applicationIdSuffix = ".debug"`，装的是另一个包；而且这台电视的「不合规应用」检查会把 debug 包删掉，`pm install` 照样回 `Success`。改用 `assembleRelease` 后 `lastUpdateTime` 才真的变。**教训：先确认装的是哪个包名，再谈"改动没效果"。**
2. **首卡焦点总是落在第 3 行**：`focusFirstCard()` 在数据回来那一刻 `post` 出去找 position 0 的 ViewHolder，DiffUtil 是异步的，三次重试都拿不到就放弃，随后系统默认寻焦随手挑一张卡并把列表滚过去。改为「adapter 在 position 0 真正 attach 的瞬间接管一次」+「用户还没按遥控器之前，每次数据变化都重新校正焦点，按过键就彻底放手」。
3. **每次扫盘整个媒体库消失 5~6 秒**：`UsbScanner` 一开始就 `markAllOffline()`，而首页只统计 `offline = 0` 的合集——于是分类 chip 只剩「全部」、卡片全空、焦点被打散。改为扫描期间不动离线标记，扫完在**一个事务**里 `markAllOffline` + 把本次扫到的批量置回在线（每 900 个一批，避开 SQLite 999 变量上限）。
4. **分类把恐龙儿歌判成睡前故事**：原实现把「标题 + 12 条分集标题 + TMDB 简介」拼成一个字符串统一计分，一条错配的简介或重复十几遍的副歌就能翻盘。改为三路分开加权：标题 ×3、分集封顶 4 次、简介封顶 2 次，并补上「乘法 / 九九 / 除法 / 口訣」等数学词。
5. **8899 端口起不来**：`EADDRINUSE`，`/proc/net/tcp` 显示 8899 已被系统服务常驻占用，端口改为 8900–8906 自动占位。
6. **每日上限遮罩多一行字**：插画本身已写了「发会呆 / 小睡一会」，再叠「今天看完了，明天再来」会压掉一块画面，已删除该 `TextView`；同时给右上角「家长」入口加了深色底衬（原来 40% 白字压在米白插画上基本看不见）。

### 第五轮迭代（Alist 网盘浏览点播）

首页「刷新媒体库」右侧新增 **「Alist 网盘」**：进目录树、选视频、按 OK 直接播。**不做整库同步**——网盘目录上千个文件，扫描 + 截帧在这台 1.5GB 内存的电视上要跑很久，而孩子实际只需要"今天看哪一集"。

实现要点：

1. **不落库**：`PlayerActivity` 新增 `EXTRA_REMOTE_PATH` 入口，直接拿 Alist 内部路径起播，不写 `media_item`，海报墙不会被网盘内容塞满。观看计时与熄屏遮罩照常（挂在 `WatchController` 上，与 mediaId 无关），只有播放进度不跨次记忆。
2. **直链必须现取**：`/api/fs/get` 返回的 `raw_url` 带 `sign` 且会过期，不能入库缓存。播放中途 403（Alist 重启 / token 失效）会自动重登、重取地址并从当前位置续播一次。
3. **UA 与重定向**：`DefaultHttpDataSource` 固定桌面浏览器 UA（部分网盘 302 到上游后校验 UA，用 ExoPlayer 默认 UA 直接 403），并开启 `setAllowCrossProtocolRedirects`。
4. **目录过滤**：`.` 开头目录（`.Trash` / `.sync`）、macOS 资源叉 `._xxx.mp4`（0 字节）、0 字节文件、非视频扩展名一律隐藏。实测网盘里这类垃圾文件能有几十个，不过滤会把列表占满。
5. **清理旧同步数据**：1.4.x 的同步功能已移除，升级后首次启动会 `DELETE FROM media_item WHERE filePath LIKE 'alist://%'`，并清掉因此变空的合集。

真机验证（MiTV-ASTP0，真实 Alist + 本地 mock 双通道）：

- 根目录 11 个目录正常列出；`/ict/.../【精翻中配】ICT MMXM 01….mp4` 起播成功，`1920x1080 avc1.640033`，时长 1542 秒，缓冲 61 秒
- 播放中按 →：`pos 17s → 27s`，`BUFFERING → READY` 恢复播放（说明 Alist 的 Range 可用）
- 返回键逐层回退（`/动画/小猪佩奇 → /动画 → /`），MENU 一键回起始目录
- 播放网盘视频后 `collections` 仍为 0 —— 确认没有写库

> 联调时踩到的坑：我这台开发机走的是沙箱 HTTP 代理，`curl 192.168.x.x` 会被代理拦成 502，别据此判断"服务挂了"；电视端要验证连通性，直接用电视自己的 `/api/alist/test`。

### 第六轮迭代（目录驱动分类 / 目录封面 / 卡片圆角）

素材从「一个目录一堆视频」改成按目录整理后，分类和封面不再需要猜：

1. **分类 = 一级目录名**（`LibraryLayout.categoryOf`）。扫描时按 `<根>/<分类>/<合集>/` 反推，建合集的同时就把 category 写进去；重扫、网页端「重新分类」都以目录为准，只有「合集直接放在媒体目录下」时才回落到关键词打分。
2. **封面 = 目录里的图片**。扫描阶段就把 `poster.jpg` 拷到 `filesDir/posters/c<合集id>.jpg`，扫完首页立刻有图；小于 1600 宽 / 600KB 的 jpg 直接原样拷贝，不解码不重编码。目录里的图换了（mtime 更新）下次扫描自动重导，家长手动设过的封面不动。
3. **刮削从「逐集截帧」改成「合集封面复用」**。原来 900 个文件要 900 次 `MediaMetadataRetriever` 截帧（实测占用 211% CPU、几十分钟）；现在一个合集只解一次封面，分集直接指向 `c<id>.jpg`，整库刮削从"几十分钟"降到"几秒"。
4. **合集卡上半部分像被遮挡**（用户反馈）。根因：封面 ImageView 是子 View，整块画在卡片背景之上，把 `bg_card` 的圆角和**聚焦描边顶边**全盖住了，卡片看起来是"方图上贴了一张圆角卡"。改法：描边拆到 `bg_card_frame` 用 `foreground` 画在最上层；封面换成 `RoundedTopImageView`，在 `onDraw` 里 `clipPath` 只圆上面两个角。**注意 `Outline.setPath()` 到 API 30 才公开，Android 9 上直接 `NoSuchMethodError`，`clipToOutline` 对 selector 背景又返回空 outline（等于不裁），只能用 clipPath。**
5. **圆角从 16dp 收到 8dp**，`bg_poster` 占位底同步改 8dp；网格顶部间距 8dp → 14dp，聚焦放大 7% 时上沿不再顶到顶栏。

真机验证（把 F:/mv 的目录结构复制成 3 个分类 / 4 个合集 / 6 个文件推到电视）：

- 扫描后分类条 = `全部 / 儿歌童谣 / 科普认知 / 睡前故事 / 益智`，`益智` 是目录里的自定义分类，自动排在固定分类后面
- 4 张合集卡全部显示目录里的 poster.jpg，集数正确（3 集 / 1 集）
- 合集页第 1/2/3 集顺序正确（按文件名开头序号），卡片样式每集共用合集封面 + 「第 N 集」角标
- 聚焦卡片橙色描边四面完整，海报左上/右上角跟着圆角，无直角缺口

### 第七轮迭代（封面闪烁 / 合集页压按钮 / 垃圾目录）

1. **首页第一张卡在生成封面时闪动**（用户反馈）。三个原因叠在一起：
   - `observeResume()` 每次 Room 发射都 `notifyItemChanged(0)`，而媒体表在刮削时几乎每秒都在写，等于让第一张卡不停重建；改成按「媒体 id + 进度 + 封面」指纹判断，变了才刷。
   - 卡片封面用了 `placeholder`，重绑时先把已显示的图换回占位底色、解码完再贴回去 → 一帧灰块。现在走 `CollectionAdapter.loadPoster()`：同一「路径 + mtime」直接跳过请求，不再用 placeholder（空态由布局里的 `bg_poster` 背景兜底），`dontAnimate()`。
   - `DefaultItemAnimator` 的 change 动画会给差异项做淡出淡入。首页与合集页都改成 `itemAnimator = null`（焦点/滚动本来就是自己接管的）。
   实测：重扫（触发 3 张封面重新导入）+ 刮削进行中，首卡区域连续 12 帧像素完全一致。
2. **合集页上翻列表时内容压住按钮**（用户反馈）。`RecyclerView` 原来 `clipToPadding="false"` + `clipChildren="false"`，滚出上边界的行会直接画到按钮行上。**关键坑：这台 Android 9 固件上只把 `clipChildren` 改成 true 并不生效，必须 `clipToPadding="true"`（裁剪边界回到 padding 盒）才真正裁住**；同时去掉 14dp 外边距、改成 12dp 内边距，留出聚焦放大余量。
3. **`$RECYCLE.BIN` 被当成分类**。U 盘插过 Windows 会带出 `$RVYPB7U.xxx` 这类回收站目录，里面的视频会生成一个 `$RVYPB7U.Xeon晚生` 分类。`LibraryLayout.isJunkDir()` 统一过滤 `$` / `@` / `.` 开头与 `System Volume Information`、`lost+found`、`LOST.DIR`、`Recycler` 等系统目录，扫描和重新分类两处都生效。

真机验证（U 盘 1674 个视频 / 89 个合集 / 8 个分类）：分类条不再出现 `$` 开头的垃圾分类；合集页列表上下滚动时按钮行始终完整可读，列表被整齐裁在按钮行下方；刮削进行中首页无闪烁。

### 第八轮迭代（网页端文件管理 / 方案 A）

原本讨论过把 alist 塞进 APK 做文件管理，最后否掉了：官方 `alist-android-arm` 会让 APK 胖 25MB+、常驻 40~80MB 内存，还得自己写子进程守护和开机自启；而电视上真正需要的只是「往媒体目录塞片子、整理下目录名」。所以按方案 A 在现有 `:8900` 面板里加了一个「文件管理」卡片，进程内实现，APK 体积不变。

**接口**（都在 `/api/file/*`，沿用 `X-Code` 鉴权）

| 接口 | 说明 |
|---|---|
| `GET /api/file/roots` | 可浏览的根：内部存储 + 家长配置的媒体目录 + 系统挂载点，带 `writable` 探测结果 |
| `GET /api/file/list?path=` | 列目录，目录在前、文件名按自然序（第2集排在第10集前） |
| `POST /api/file/mkdir` | `dir` + `name` |
| `POST /api/file/rename` | `path` + `name` |
| `POST /api/file/move` | `path` + `to`（目标目录） |
| `POST /api/file/delete` | `path`，目录递归删，返回删除项数 |
| `PUT /api/file/upload?dir=&name=` | 请求体 = 文件原始字节 |

**几个实现取舍**

1. **上传不用 multipart**。`LanServer` 本来就是手写的极简 HTTP，加 multipart 解析要处理 boundary、字段顺序、编码，纯属自找麻烦。改成前端 `xhr.send(file)` 发 PUT，服务端拿 `Content-Length` 边读边写。为此 `readRequest` 改成「超过 64KB 的 body 不解析成表单、原样留在 socket 里」，上传接口自己流式消费。同时把这类请求的 `soTimeout` 从 15s 放宽到 300s（大文件慢速上传时读阻塞会超过 15 秒）。
2. **同名不覆盖**，自动 `xxx (1).mp4`。批量传分集时很容易有两个同名文件，覆盖是不可逆的。
3. **可写性用探针判断**。`File.canWrite()` 在 scoped storage 下经常返回 true 但实际写失败，所以真在目录里建一个临时文件试一次，失败就在网页端把写操作按钮整个不渲染，只留浏览。
4. **跨分区移动**：`renameTo` 跨文件系统必失败，退化成复制+删源并回写 `copied: true`；但**目录不做这个退化**——递归复制几千个文件中途失败会留下一个残缺目录，比直接报错更糟。
5. **沙箱**：所有路径 `canonicalFile` 后必须落在某个允许的根之下。`/sdcard` 是符号链接、`/storage/emulated/0` 才是实体，不统一 canonical 会让同一条路径因写法不同绕过校验。
6. `WRITE_EXTERNAL_STORAGE` 补进 Manifest（targetSdk 28 = legacy storage，这一个权限就够），`MainActivity` 的权限请求从 `RequestPermission` 改成 `RequestMultiplePermissions`，读写一起申请；写权限被拒不影响扫描，只是网页端变成只读。

**真机验证（MiTV，`/storage/6AE0-989D` 与 `/storage/emulated/0`）**

- 根探测：内部存储 `writable=true`；**U 盘也 `writable=true`**（这台固件的 sdcardfs 放开了二次挂载卷的写权限，不用 WRITE_MEDIA_STORAGE）
- 上传 5MB → 电视端 `md5sum` 与本地完全一致；20MB 走 adb forward 用时 2.7s（约 7.4MB/s）
- 中文文件名（`07_测试上传.mp4`）正确落盘、正确回显
- 改名、跨目录移动、递归删除目录（3~4 项）全部正常，删完 `ls` 确认已消失
- 越界与非法输入逐条拒绝：`/data/data/com.kidstv.player` → 「目录不在允许范围内」；`/storage/6AE0-989D/../../data` → 同样拒绝；删应用私有目录 → 「文件不在允许范围内」；`../evil` 建目录 → 「文件夹名不合法」；重名 → 「已存在」；删根 → 「不能删除根目录」
- 前端用 Chrome headless + CDP 实跑：注入访问码后登录层自动消失，根下拉 `内部存储 / U 盘 6AE0-989D`，列表 22 行，点文件夹进子目录，`DOM.setFileInputFiles` 注入文件后 XHR 上传成功并提示「点重扫媒体库」，无 console 错误

### 第九轮迭代（独立文件管理页 / 一键重扫）

第八轮把文件管理塞进了控制台卡片里，实际用起来两个问题：手机屏幕上一张卡片里挤着「根下拉 + 上一级 + 刷新 + 上传 + 新建 + 整表」，滚动时还要和 4 秒轮询抢位置；电脑上拖拽上传也没地方放。这一轮把它拆成独立页面。

**新增 `assets/web/files.html`**（无任何第三方依赖，约 47KB）

- 顶部固定栏：标题 + 存储位置数 + 可写徽标 + 刷新 + **重扫媒体库**；第二行：`↑` + 存储下拉 + 面包屑
- 工具栏：上传视频 / 新建文件夹 / 当前目录筛选 / 排序（名称·时间·大小）
- 列表：图标（文件夹蓝、视频紫、图片绿、其他灰）+ 名称 + 大小 + 修改时间 + 三个操作图标；目录在前，同列按 `Intl.Collator(numeric)` 自然序
- 移动弹层做成目录选择器，逐层点进去，避免让家长手打 `/storage/emulated/0/...`
- 上传队列悬浮在底部：单个文件进度、取消、完成后 6 秒自动收起；拖拽时整页显示「松手即可上传到当前目录」
- 深浅色都只用一套深色皮肤，配色与 `index.html` 对齐；<=700px 时自动变成「名称 + 副标题（体积·时间）+ 图标按钮」的移动端布局

**服务端只加了两个小改动**

1. `LanServer` 增加 `/files` 与 `/files.html` 静态路由，把 `loadConsole()` 抽成 `loadAsset(name, fallback)`。
2. **修一个潜在 bug**：`readRequest` 原来只要 `Content-Length <= 64KB` 就把 body 当表单读掉。上传接口是 `PUT`，如果传的是几十 KB 的小封面，body 会被当成表单消费掉，`saveUpload` 只能读到 0 字节并报「传输中断（0/30720 字节）」。现在 `method == PUT || path == /api/file/upload` 一律不解析 body，原样留在 socket 里给上传接口流式读。

**真机验证（MiTV，Chrome headless + CDP 驱动真实点击）**

- 控制台点「浏览目录 ↗」→ 标签页数 1→2，新页 URL 已是 `/files.html?path=/storage/emulated/0`（访问码已从地址栏抹掉），无 console 异常
- `/storage/6AE0-989D/mv` 下 7 个分类目录、某个合集里 44 个视频 + 字幕 + poster，图标分类、长名截断、大小/时间列均正常
- 新建目录 → 进目录 → 上传 2MB 视频 + **30KB 封面**（专门验证上面那个 bug）→ 改名 → 「移动」弹层选父目录移动 → 删除文件 → 递归删除目录，全部成功，列表同步刷新
- U 盘目录同样可写：连续两次上传同名 `同名.mp4`，落盘为 `同名.mp4` 与 `同名 (1).mp4`
- 移动弹层快速连点「上一级」时，先发出后返回的请求会盖掉当前目录，已用序号丢弃过期响应
- 媒体库未受影响：1674 个视频 / 89 个合集 / 8 个分类；测试目录全部清理

### 第十轮迭代（播放进度归零 + 长按 OK 验证）

**一、看过的视频再也打不开**

现象：某一集播完之后，再点它，界面一闪就退回列表，等于「打不开」。

日志里的直接证据：

```
09:28:34  起播 01_生病受伤不着急.mp4  from=1028918ms
09:28:36  播放状态=READY  pos=1027485 dur=1027483   ← 起播位置就已经是片尾
09:28:37  播放状态=ENDED                            ← 1.7 秒后自己结束退出
09:28:42  起播 同一集  from=1028874ms               ← 再点一次，还是片尾
09:28:44  播放状态=ENDED
```

根因：`STATE_ENDED` 里 `savePosition()` 把 `currentPosition` 原样存了库，而那一刻它等于 `duration`。下次 `setMediaItem(item, startPosition=duration)`，ExoPlayer 直接落到结尾并立刻回调 `STATE_ENDED` → `finish()`。

修法（三层，缺一层都会复发）：

1. **写库前归一**：`normalizePosition()` —— `STATE_ENDED` 或「距结尾不足 5 秒」一律记 0。
2. **起播前归一**：`resumePositionOf()` —— 库里的进度落在片尾就从 0 播（兜住历史脏数据）。
3. **拿到真实时长后再兜一道**：老数据可能没探测过 `durationMs`，`STATE_READY` 里发现 `currentPosition >= duration - 5s` 就 `seekTo(0)`，只做一次。

另外加了启动时的一次性修复 `repairTailProgress()`：`UPDATE media_item SET positionMs = 0 WHERE durationMs > 0 AND positionMs >= durationMs - 5000`。升级后第一次启动打印「已修正 4 条片尾进度」。

配套：列表里的「已看完」不再是 `已看到 24:10 / 24:10` 这种诡异文案，改用 `MediaItemEntity.finished`（`positionMs = 0 且 lastPlayedAt > 0`）显示「已看完」；合集页「已看 N 集」也把这个状态算进去，否则进度归零后会凭空变少。

**二、熄屏改成「长按 OK」验证**

原来的行为：冷却一结束就把算术题贴到屏幕上等孩子答。问题是这台电视的遥控器根本没有数字键，题永远答不出来，孩子只会看到一块挡屏。

- 休息页现在**只有猫咪插画**：不显示题目、不显示任何提示文字，右上角「家长」按钮也一并去掉
- **长按 OK**（短按无反应）→ 弹出「家长验证」：一道算术题 + 3×4 屏幕数字键盘，方向键移动、OK 确认，和 PIN 面板同一套操作
- 答对 → 解锁 → 关掉面板，播放页从停下的位置续播
- 答错 → 换一道同难度的新题，3 次用完自动关面板，按 10 / 30 / 60 秒递增冷却
- 冷却中长按静默忽略（屏幕上不写字）
- **长按 MENU** → 家长设置（原来长按 OK 进设置，现在让位给验证）

顺带修了播放页长按 OK 会疯狂暂停/播放的问题：`dispatchKeyEvent` 只看 `repeatCount == 0` 的那一次。

**真机验证（MiTV）**

- 播完第 1 集 → 首页「继续观看」卡消失（进度确实归零）→ 再点同一集：`起播 from=0ms` / `READY isPlaying=true`（修复前是 `from=1028918ms` 后立刻 ENDED）
- 合集页 95 集里 3 集显示「已看完」，与日志里播完的 3 条一一对应
- 休息页截图：整屏只有插画，无任何文字
- `input keyevent --longpress 23` → 弹出「家长验证 / 77 − 22 = ?」→ 方向键输入 55 → 确定 → 面板关闭并回到 `PlayerActivity`，`起播 from=119451ms` 续播成功

### 第十一轮迭代（自动连播）

**问题**：合集里一集播完就退回合集页，得自己再找下一集。孩子看的全是连续剧集，每集结束都要重新点一次，体验很差。

**改法**

- `PlayerActivity` 新增 `EXTRA_COLLECTION_ID`，`STATE_ENDED` 不再无条件 `finish()`：有合集就查列表、找当前集的下一条接着播，末集 / 单集 / Alist 网盘点播才退回。
- 两条入口都带上合集 id：合集页 `openPlayer()` 显式传；首页「继续观看」卡没有这个 extra，就回落到 `media.collectionId`，同样能连播。
- 下一集若在盘上已不存在（`File.exists()` 为 false）自动跳过，不会停在错误页。
- 切集时先 `savePosition()` 把上一集标记为看完，再重建播放器；`switching` 标志防止重建期间 `STATE_ENDED` 重复触发。
- 正在休息（遮罩已弹出）时不接力，直接退出——解锁后从列表点进去。

**顺带发现并修掉的排序问题**

第一次实测连播时，第 2 集播完直接跳到了第 46 集。根因：合集列表 / 连播都用 `ORDER BY season ASC, episode ASC, title ASC`，而集号是从文件名猜的，刮削（TMDB / NFO）改写或清空 `episode` 之后，顺序就散了。

新增 `util/NaturalOrder.kt`：按**文件名**做自然序（`02_x` 排在 `10_y` 前，数字段按数值比而不是字符串比）。合集页列表与自动连播共用同一个比较器，保证「看到的顺序」就是「播的顺序」，也让列表恢复成 01 → 02 → … → 56。

**另一个小瑕疵**

刚切到下一集、一两秒内又退出时，`savePosition()` 会把 `positionMs = 0` 写进库，配合 `finished` 判定（`positionMs = 0 且播过`）就会把这一集错标成「已看完」。现在不足 5 秒且不是正常播放结束时**不写库**（与列表「已看完」的 5 秒阈值一致）。

**真机验证（MiTV）**

- 首页续播卡进第 46 集 → 快进到片尾 → `自动连播「YOYOMAN小学堂」`，`起播 ... 47_【碰碰狐PINKFONG X YOYOMAN】 YOYOMAN小学堂.mp4 from=0ms`
- 合集页进第 3 集 → 播完 → `自动连播「Fun with Phonics」`（04_…mp4）
- 再验证一次：04 播完 → `自动连播「Sing Phonics songs !」`（05_…mp4）
- 合集页排序恢复：第 1 集 `A`、第 2 集 `ABC體操兒歌合集`、第 3 集 `鯊魚家族的英文字母躲貓貓`、第 4 集 `Fun with Phonics`（此前 02 之后会跳到 46）
- 媒体库未受影响：89 个合集 / 1674 个视频

### 第十二轮迭代（分季剧：剧名 / 第N季）

**需求**：汪汪队立大功是 10 季，原来一季一个目录、一季一张卡，海报墙上 10 张几乎一样的封面；进合集也看不出这是第几季、一共几季。

**目录结构调整（已在这台电视上完成）**

```
动画卡通/汪汪队立大功 第1季 4K/   →   动画卡通/汪汪队立大功/第1季/
…（10 季）                              动画卡通/汪汪队立大功/第10季/
科普认知/宝宝巴士 奇妙汉字 第1季/  →   科普认知/宝宝巴士 奇妙汉字/第1季/
科普认知/宝宝巴士 奇妙汉字 第2季/  →   科普认知/宝宝巴士 奇妙汉字/第2季/
```

同分区 `mv`，1327 个文件瞬间完成，没动一个字节的内容。

**改法**

- 新增 `util/SeriesNaming.kt`：从目录名拆分「剧名 + 季号」，认 `第N季` / `第一季` / `Season 3` / `S03`，并清掉 `4K`、`国语` 之类尾巴
- `LibraryLayout.seasonOf()`：平铺与嵌套两种结构都能定位剧名——优先用父目录（父目录不是分类层、且自己没直接放视频），否则用「自身目录名去掉季号」
- `collection` 表加 `seriesTitle` / `season` 两列（DB v3→v4，增量迁移，不清库）
- 首页 `applyFilter()` 按 `seriesTitle` 折叠：同系列 ≥2 季合成一张卡，副标题「10 季 · 274 集」
- 合集页（`EpisodesActivity`）加季标签条：`bg_season_chip` 选中态是**琥珀实心 + 深色字**（比首页分类胶囊更重，一眼能看出在第几季），聚焦再加白描边；左右键显式接管（这台固件的 FocusFinder 会往上跳按钮行）；左右移动即换季，默认停在「最近看过的那一季」
- 自动连播跨季：本季没有下一集时按季号找下一季第一集，并把 `collectionId` 一起切过去
- `LibraryLayout.categoryOf()` 改取「相对根的第一级目录」：三级结构下直接父目录是剧名，旧逻辑会把整部汪汪队打上「汪汪队立大功」分类、从「动画卡通」里消失

**目录搬家不丢进度**

media id 是「路径 + 大小 + 修改时间」的哈希，目录一挪 id 全变。扫描时若按路径查不到，就用「大小 + 修改时间 + 文件名」在库里找回原记录，且要求原路径的文件确实已不存在，复用它的 id；合集同理按「剧名 + 季号」认回旧行，只更新 `dirPath`。

第一次实测踩了个顺序坑：`movedCandidates` 只查 `offline = 1`，但扫描结束前旧行还标记在线，结果一条都没认回，370 条记录被重新插入（进度、封面全丢）。去掉 `offline` 条件、改在 Kotlin 侧判断「旧路径文件是否已消失」后修复；同时补了 `healMovedDuplicates()`，把已经产生的「离线旧行 + 在线新行」按指纹合并、进度并回去。

**真机验证（MiTV）**

- 首页「动画卡通」：从 12 张卡收敛成 3 张，汪汪队显示「10 季 · 274 集」
- 合集页：标题「汪汪队立大功」，meta「第 10 季 · 21 集 · 已看 1 集 | 全剧 10 季 274 集 · 已看 2 集」，季条 1–10 全部可左右切换，列表随之变 S01E01 → S10E01
- 跨季连播：第 1 季 026 快进到片尾 → 日志 `本季播完，接下一季「汪汪队立大功 第2季 4K」` + `起播 .../第2季/001_第001集.mp4 from=0ms`
- 迁移后重扫：`扫描完成：共 1674 个视频，新增 0 个` / `合并目录移动产生的重复记录 370 条`，合集总数仍是 89
- 「科普认知」下「宝宝巴士 奇妙汉字」折叠为「2 季 · 96 集」，「奇妙汉字世界」16 集保持独立

**已知问题（素材，不是代码）**

第 2 季整季的 4K 文件 ExoPlayer 打不开（`ERROR_CODE_IO_UNSPECIFIED`），MediaExtractor 也探测不出时长（`探测补全：0/47` 的那批）。`dd` 顺序读、尾部 `moov`、文件头 `ftyp` 都正常，判断是压制参数问题，需要换片源或重新转码；第 1 季、第 10 季的 4K 文件播放正常。

### 第十三轮迭代（上传文件夹）

**需求**：往电视里灌一整季素材时，只能一张一张选视频；二十几集加封面，还得先在网页端手工建目录再上传。

**做法**

- 后端 `FileManager.saveUpload()` 多一个 `relDir` 参数（`剧名/第1季`），内部 `ensureSubDir()` 逐段 `mkdir` 后再写文件。每一段都过 `sanitizeName()`，`../`、绝对路径、隐藏名一律挡在沙箱外
- 新增 `/api/file/mkdirs`（`dir` + `rel`，幂等），给空文件夹用；`mkdir` 保持「已存在就报错」的旧语义，两者不混
- 上传接口顺手放开 0 字节：原来 `length <= 0` 直接拒，文件夹里带一个空的 `.nomedia` 就会失败；现在只有 `length < 0`（没带 `Content-Length`）才算错
- 前端两个入口：工具栏「上传文件夹」（`<input webkitdirectory>`）、整页拖拽文件夹。拖拽走 `webkitGetAsEntry()` 递归，`readEntries()` 循环读到空数组（一次最多 100 条），空目录也收集下来先建
- 队列行显示相对路径；改成**增量渲染**（只补新行、就地 `paint()`），一次拖几百个文件不再整棵 DOM 重建；取消按钮、失败原因、成功配色都收进 `paint()`，否则复用的行不会跟着状态变
- 前端先滤 `.DS_Store` / `Thumbs.db` / `__MACOSX` / 点开头文件，避免服务端逐条返回「文件名不合法」把队列刷成红色

**配合分季目录**：在 `动画卡通` 下上传一个 `汪汪队立大功` 文件夹，里面是 `第1季/…` `第2季/…`，落地就是第十二轮约定的三级结构，扫完直接折叠成一张卡，不用再手工搬目录。

**状态**：代码完成并编译通过（`1.10.0 / versionCode 22`），按要求本轮未做真机验证。

### 第十四轮迭代（双内核播放器 / 字幕 / 计时简化 / 播放历史）

**背景**：三个问题一起提的 —— 有些片子播不了、没有字幕；每天总限时想改成"每次打开重新计时"；播放历史只记得一条。三条都做了。

#### 1. 双内核：ExoPlayer 主 + libVLC 兜底

先分清「播不了」的三类原因，才知道该补哪一层：

| 现象 | 根因 | 谁能解 |
|---|---|---|
| 有画面没声音 / AudioSink 报错 | 音轨是 AC3 / EAC3 / DTS，电视 MediaCodec 不支持 | 音频软解 |
| 黑屏 / `DECODER_INIT_FAILED` | RMVB、WMV、VP6、HEVC 10bit、AV1 —— 硬解不支持，而 ExoPlayer **没有视频软解** | 只有软解内核 |
| `IO_UNSPECIFIED`、探测不出时长 | 压制参数异常，ExoPlayer 容器解析太严格 | 软解内核容错更强 |

选型对比（供以后换方案时参考）：

| 方案 | 体积增量 | 结论 |
|---|---|---|
| Media3 + FFmpeg 音频扩展 | +7MB | 能解 AC3/DTS 与字幕，**但视频仍无软解**；官方 `media3-decoder-ffmpeg` 从未发布到 Maven，必须自己用 NDK 编 FFmpeg，或者依赖第三方的 `nextlib-media3ext`（要求 media3 ≥ 1.7.1） |
| libVLC 全换 | +22MB | 全格式，但连 1080p 也可能走软解，功耗与流畅度都不如硬解 |
| **Exo + libVLC 兜底（本轮选的）** | +22MB | 能硬解的一律硬解；Exo 报错才切 VLC 同位置重播 |
| GSYVideoPlayer | +20MB | 内核是停更的 ijkplayer，本质同 libVLC 但维护更差，不选 |

实现：

- `player/VlcEngine.kt`：LibVLC + `VLCVideoLayout`，`attachViews(layout, null, false, false)`（第三个参数是"要不要额外挂字幕 surface"，1.12.1 移除字幕后改为 false）；`--no-drop-late-frames --no-skip-frames` 保证软解时不跳时间轴；`--audio-time-stretch` 让倍速不变调
- 起播位置在 `Playing` 事件里 seek：VLC 在首帧之前 `setTime` 常被丢弃
- `PlayerActivity`：`onPlayerError` 里若文件存在且本集还没兜过底 → `startVlc(lastUri, 当前进度)`，OSD 提示「已切换到兼容播放」；**换集时重置 `fellBack`**（上一集播不了不代表这一集也不行）；文件不存在（`ERROR_CODE_IO_FILE_NOT_FOUND`）不浪费一次尝试
- 两套内核统一成 `positionNow() / durationNow() / isPlayingNow() / isEndedNow()`，进度保存、连播、休息联动、倍速、快进全部只认这四个方法
- `AndroidManifest` 加 `extractNativeLibs="true"`：libvlc.so 必须解压后才能被 dlopen

体积：APK 4.1MB → **24MB**（libvlc.so 未压缩 39.9MB / 压缩后 19.4MB），安装后额外占约 40MB。1.5GB 内存的机器上软解 1080p 可用，**4K 走 VLC 会卡**（这也是不让它当主力的原因）。

#### 2. 字幕（1.12.1 已整体移除，这里留档）

> 实机验证时字幕渲染效果太差：ExoPlayer 的 SRT 默认样式在 55 寸电视上字号偏小、描边发虚，ASS 的排版样式 Exo 完全不解析（退化成纯文本）。宁可不显示，也不让孩子看这种半成品，所以 1.12.1 把整套字幕实现删干净了：`SubtitleFinder` 删文件、外挂不再挂载、内嵌 TEXT 轨一律 `setTrackTypeDisabled(true)`、VLC 侧 `attachViews` 第三参改 false 并加 `:no-spu`。下面是当时的实现，供以后重做参考。

- `util/SubtitleFinder.kt`：按文件名找同目录字幕，认 `srt / ass / ssa / vtt / smi / sub`，也翻 `Subs/`、`字幕/` 子目录；排序 = 同名优先 → 含 zh/chs/中字/简中 → ASS/SSA 优先于 SRT
- Exo：`MediaItem.SubtitleConfiguration` 显式挂外挂字幕（`setSelectionFlags(SELECTION_FLAG_DEFAULT)` 默认选中），同时 `setPreferredTextLanguage("zh") + setSelectUndeterminedTextLanguage(true)` 让内嵌中字自动选中
- VLC：`addSlave(IMedia.Slave.Type.Subtitle, uri, true)`（`media.addOption(":sub-file=")` 对远端 uri 无效，所以统一用 addSlave）
- 遥控器：长按 MENU 切字幕开关（短按 MENU 是按键说明）

#### 3. 计时：取消每日总限时 + 冷启动重置

- `WatchController` 从「双闸门」降级为**单闸门**：只保留本轮 `accumulatedSec >= sessionSec`，触发后长按 OK 答题，答对再给一整轮
- `dailyTotalSec` 仍在累加，但只做统计（家长页与网页端显示「今日已看 X 分钟」），不触发任何锁定
- `RestReason` 删掉 `DAILY_LIMIT`；`BootReceiver` 不再开机拉遮罩，只做跨天滚动 + 清零
- 家长设置与网页端删掉「每日上限」输入与「启用每日上限」开关，`WatchConfig` / `Counters` 里的 `dailyMinutes` / `dailyEnabled` / `dailyBonusMinutes` 一并删除（DataStore 旧 key 不再读取，留着自己过期，不需要迁移）
- **冷启动重置**在 `KidsTvApp.onCreate` 里同步执行：`runBlocking { rolloverIfNeeded(); resetSessionOnLaunch() }`。必须同步 —— 播放页一起来就拉起 `WatchTimerService`，服务会立刻读计数器，异步清会读到上次的累计（表现为"刚打开就只剩几分钟"）

#### 4. 播放历史页

- `media_item` 已有 `lastPlayedAt`，新增 `observeHistory(limit)`（**不过滤已看完**，与 `observeResume` 的差别就在这里）和 `clearHistory(id)`
- `HistoryActivity` + `HistoryAdapter` + `item_history.xml`：最近 40 条，封面带进度条、`剧名 · S01E05`、`12:34 / 24:10`、`今天 19:20 / 昨天 / 3 天前`；已看完的盖「已看完」角标
- 首页顶栏新增「历史」按钮（刷新 / 历史 / 网盘 / 家长），焦点上沿判定一并补上
- OK 续播、**长按 OK 删除单条**（确认弹层写清"只清记录，不删文件"）

#### 待真机验证（电视 ADB 网络调试未开启，本轮未装机）

- [ ] 之前必然报错的汪汪队第 2 季 4K → 是否自动切 VLC 并出画面
- [ ] 外挂 `001_第001集.srt` 是否自动加载；长按 MENU 能否开关
- [ ] 冷启动后本轮计时是否为 0；按 Home 再回来是否保持不变
- [ ] 满一轮 → 遮罩 → 长按 OK 答题 → 是否再给一轮且从原位置续播
- [ ] 历史页列出的条数、进度、相对时间是否正确；长按删除后是否立刻消失

---

### 第十五轮迭代（网盘进媒体库 / 夸克挂载）

**需求**：参考 [Ghosten-Player](https://github.com/GhostenEditor/Ghosten-Player) 能不能挂夸克网盘。

#### 1. 先摸清别人怎么做的

Ghosten 是 Flutter 项目，网盘 API 在独立的 Dart 包 `Ghosten-Player-flutter-packages` 的 `api` 里，本质是同一套非官方接口，分三层：

| 层 | 接口 | 关键点 |
|---|---|---|
| 认证 | 网页登录后抓 Cookie（`__pus` / `__puus`） | 只有 Chrome 抓的有效；夸克 TV 驱动可扫码，不用手抄 |
| 列目录 | `GET drive-pc.quark.cn/1/clouddrive/file/sort?pr=ucpro&fr=pc&pdir_fid=` | 返回 `fid / file_name / size / dir` |
| 取直链 | `POST /1/clouddrive/file/download {fids:[…]}` | 有效期只有 **5 分钟**，拉流必须带 `Referer: https://pan.quark.cn` + 桌面 UA |

结论：**协议能抄，代码抄不了**（Dart → Kotlin），而且这条路要自己扛 Cookie 过期、Referer 校验、5 分钟签名、账号风控四件事。Ghosten 自己的 README 就写着「你应了解并承担相应的风险，包括但不限于账号被 ban、下载限速」。

#### 2. 为什么最后没写夸克协议

项目里已经有 `AlistClient`（登录 / 列目录 / 取带 sign 直链），而 Alist 官方就支持夸克驱动（普通版要 Cookie，**QuarkTV 版能扫码**，且 ≥3.58.0 支持转码地址 302）。既然 Alist 跑在局域网 NAS 上、带宽不是瓶颈，那就没必要在电视上再实现一遍夸克：

- 绕开全部四个坑（Cookie 只存在 Alist 上，签名和 Referer 由 Alist 处理）
- 顺带支持阿里云盘 / 115 / 天翼……Alist 里加什么，媒体库就多什么
- 接口变了改 Alist 就行，不用重新发版

所以这一轮做的是「**把 Alist 目录扫进媒体库**」，而不是「App 内置夸克客户端」。

#### 3. 实现要点

- **`data/alist/AlistPath.kt`**：`alist://` 前缀编解码。沿用旧版本 `LIKE 'alist://%'` 的约定，**不改表结构、不做 Room 迁移**
- **`data/alist/AlistScanner.kt`**：BFS 递归列目录 → 复用 `FilenameParser` / `LibraryLayout` 归组 → `saveScanned` 批量入库。上限 500 目录 / 3000 文件 / 深度 6，`Mutex` 防重入。目录里的 `poster.jpg` 顺手下载成合集封面
- **`LibraryLayout.seasoningOf(segments)` / `categoryOfSegments(segments)`**：新增的路径段版本。原实现用 `File(dirPath)` 做父目录判断、用 `listFiles()` 判断「父目录里有没有直接放视频」，这两件事对网盘条目全部失效（`File("alist:///…").listFiles()` 永远是 null），会平铺/嵌套判断反掉
- **在线状态按来源隔离**：`markAllOffline` 只刷本地、新增 `markRemoteOffline` 只刷网盘，U 盘拔了不会把网盘内容一起判成不可播
- **`needProbe` 排除网盘条目**：探测要开 `MediaExtractor` 读本地文件头，远端做不到，留着只会每次启动重试一批注定失败的
- **`needScrape` 收紧成 `scraped = 0`**：原来是 `scraped = 0 OR posterPath IS NULL`，配上网盘库之后代价不对等 —— 没配 TMDB 时每条远端条目都永远刮不到封面，于是每次启动都要把几千条重跑一遍（每条还带 delay）
- **`ScrapeEngine`**：网盘条目不提前 `return`，跳过 NFO 和截帧，但**继续走 TMDB 海报**（原来 `!video.exists()` 会直接标记已刮削，网盘条目就永远没封面）
- **`PlayerActivity`**：新增 `remotePathOf()` 把「浏览点播的 `directPath`」和「媒体库条目的 `alist://` 前缀」合并成一个入口；`available()` 取代连播里的 `File(...).exists()`。有 `item` 就有 `id`，进度保存、续播、历史全部自动生效
- **`ensureCollection` 加同源判定**：U 盘上的「汪汪队 第1季」和网盘里的同名季是两套文件，不能互相认领（否则封面和进度会串）
- **同步触发**：家长设置页「同步网盘」按钮（实时状态：目录数 / 视频数 / 新增 / 封面数）+ 冷启动后台自动同步（节流 30 分钟，失败静默）

**APK 体积不变（24MB），versionCode 24 / versionName 1.12.0。**

#### 4. 待真机验证

- [ ] Alist 起始目录填 `/夸克/儿童`，同步后海报墙是否按「动画 / 科普」分类，而不是一坨「夸克」
- [ ] 网盘合集是否有封面（目录里有 `poster.jpg` 时）；没有 TMDB Key 时是否安静地不显示封面而不是反复重刮
- [ ] 网盘条目点进去能否正常起播、退出再进是否从原位续播
- [ ] 「继续观看」和播放历史里能否看到网盘条目
- [ ] 一集播完是否自动连播下一集（`File(...).exists()` 已换成 `available()`）
- [ ] 拔掉 U 盘（只留网盘）后重新扫描，网盘合集是否还在
- [ ] 冷启动自动同步是否真的被 30 分钟节流挡住（看 logcat `冷启动触发的网盘同步`）

---

### 第十六轮迭代（移除字幕 / 真机首轮验收）

**背景**：15 轮攒的改动第一次上真机。验收过程中字幕先是被确认"能加载"（`xxx.zh-Hans.srt` 能被 `SubtitleFinder` 正确选中，中文优先于 `.en`），但实际观感太差 —— ExoPlayer 渲染 SRT 时字号偏小、描边发虚，ASS 的排版样式又完全不解析。用户直接要求：**字幕功能整体移除**。

#### 1. 移除清单

| 位置 | 改动 |
|---|---|
| `util/SubtitleFinder.kt` | 整文件删除 |
| `PlayerActivity` | 删 `subtitleFile` / `subtitleOn` 字段、删 `SubtitleFinder.find` 调用、删 `setSubtitleConfigurations`、删 `toggleSubtitle()` |
| `PlayerActivity` 起播 | `trackSelectionParameters` 改为**恒禁 TEXT 轨**：`.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)` |
| `VlcEngine.play` | 签名去掉 `subtitle` 参数；删 `addSlave`、`toggleSubtitle()`、`hasSubtitleTracks` |
| `VlcEngine` 起播 | `attachViews(view, null, false, false)`（不再挂字幕 surface）+ `media.addOption(":no-spu")`（连内嵌轨一起禁） |
| 遥控器 | MENU 长短按都只显示按键说明，`player_osd_help` 去掉"长按 MENU 字幕" |
| `strings.xml` | 删 `player_subtitle_on / off / none` |

保留 `C.TRACK_TYPE_TEXT` 的 import 是刻意的：禁用字幕就是靠它。

#### 2. 本轮真机验收结果（小米电视 MiTV-ASTP0 / Android 9 / armv7）

| 项 | 结果 | 依据 |
|---|---|---|
| 冷启动重计时 | ✅ | `/api/state` 里 `sessionMin=0`，`dailyMin` 仍保留今日统计 |
| 播放历史多条目 | ✅ | 历史页正常列出 9 集，带 `S01E13` 集号、`12:12 / 23:11` 进度、「今天 11:57」相对时间 |
| 进度记忆 / 续播 | ✅ | 点历史第一条，日志 `起播 ... 013_第013集.mp4 from=732877ms`，正好接上次的 12:12 |
| 进度回写 | ✅ | 退出后卡片从 `12:12` 变成 `12:56` |
| 4K HEVC 直解 | ✅ | 该片实测 `3840x2160 codec=hvc1.1.6.L150.90`，ExoPlayer `READY isPlaying=true`，**没有触发 VLC 兜底** |
| 单轮闸门 | ✅ | 网页端把 `sessionMinutes` 改 1，一分钟内 `RestOverlayActivity` 正常拉起，休息插画显示正常 |
| 自动连播 | ✅ | 只点了第 6 集，历史里连续出现 6→7→8→9 四条记录 |
| 字幕移除 | ✅ | 同一集（原本有 `.zh-Hans.srt`）起播日志里已经没有 `发现字幕`，播放正常 |

**踩坑：截屏全是黑的。** 这台电视的播放页走硬件叠加层，`adb exec-out screencap` 抓不到视频层也抓不到 UI，只能靠 `logcat` 判断起播/尺寸/编解码器。字幕这类"画面上有没有"的问题在 ADB 下无法验证，只能肉眼 —— 也正因为看不见，才更要一次做到位。

#### 3. 顺手修掉的问题

- **`alistSync` 动作是过期死代码**：上一轮把 Alist 改成「浏览点播」时，这个网页端动作被改成返回「已改为浏览播放」；本轮又改回「同步进媒体库」，但这里没跟着改回去。现在恢复成真正触发 `alistScanner.scanAsync()`
- **`/api/state` 的 `alist` 节点补 `sync`**：手机网页端能看到同步状态（`idle / scanning / done / failed` + 目录数 / 视频数 / 新增 / 错误文案），不用跑到电视跟前看家长设置页
- **踩坑记录**：`UsbScanner` 会把以 `_` 开头的目录当垃圾目录跳过（第 262 行），造测试片时用了 `_compat`，扫了两遍都是"新增 0 个"

#### 4. 兜底链路验证（造片实测）

用 ffmpeg 造了个 ExoPlayer 一定解不了的片子（ASF 容器 + WMV2）：

```bash
ffmpeg -f lavfi -i testsrc=size=1280x720:rate=25:duration=15 \
       -f lavfi -i sine=frequency=440:duration=15 \
       -c:v wmv2 -b:v 2000k -c:a wmav2 test.wmv
```

结果链路完全按设计走：

```
E/KidsTV: None of the available extractors (…) could read the stream
W/KidsTV: 硬解失败（ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED），切换 libVLC 兜底 from=0ms
I/KidsTV: libVLC 起播 uri=file:///…/01_compat.wmv from=0ms
```

15 秒播完后自动回到合集页，该集状态变成「已看完」—— 说明 VLC 的 `EndReached` 正常触发，解码链路是通的。日志里 `libvlc window: request N not implemented` 是 VLCVideoLayout 的正常噪音，`GetStaticFieldID(AudioFormat.ENCODING_PCM_32BIT) failed` 是 libvlc 3.6.0 在 Android 9（API 28）上找 API 31 才有的常量导致的，会自动退化，不影响出声出画。

#### 5. 仍待在电视上确认

- [ ] 长按 OK 答题，答对后是否从原位继续播（本轮只验证到遮罩弹出）
- [ ] Alist 配好并「同步网盘」后，海报墙分类 / 续播 / 连播是否与本地一致（当前 `baseUrl` 为空，只验证到"未配置→提示还没有配置 Alist"）
- [ ] 播放页画面里确认无字幕残影

**versionCode 25 / versionName 1.12.1，APK 仍为 24MB。**

---

### 第十七轮迭代（播放历史只保留 7 天）

**背景**：用户问「历史记录是不是永远存在」。答案确实是 —— 历史不是独立表，就是 `media_item` 上的 `positionMs` / `lastPlayedAt`，只要条目还在库里、进度没被手动删，记录就一直躺着。界面只显示 40 条，所以看不出积累，但数据库里从装 App 那天起的所有进度都在。要求改成：**只保留最近一周，每次启动前检查并清掉过期的**。

#### 1. 为什么是「清字段」不是「删行」

历史寄生在媒体条目上。删行等于把这一集从海报墙拿掉，孩子会发现「上周看的动画少了一集」。所以过期的处理是把 `positionMs` 与 `lastPlayedAt` 一起清零 —— 条目还在，只是回到「没看过」的状态。

两个字段一起清而不是只清时间：只清 `lastPlayedAt` 会留下「历史里没有、卡片却显示看到一半」的矛盾，而且合集页「已看 N 集」是由这两列推出来的统计，只清一半会算错。

#### 2. 改动清单

| 位置 | 改动 |
|---|---|
| `MediaItemDao` | 新增 `expireHistory(before: Long): Int`，一条 UPDATE 清过期两列，返回行数 |
| `MediaRepository` | `HISTORY_RETENTION_DAYS = 7`、`DAY_MS`、时钟合理区间常量；`expireHistory(now)` 带时钟校验 |
| `KidsTvApp.onCreate` | IO 协程调一次，日志「已清理 N 条超过 7 天的观看记录」 |
| `HistoryActivity.onCreate` | 进页面前再清一次（盒子常年待机，进程可能几天不退出） |
| `strings.xml` | `history_count` 改成「最近 %1$d 天 · %2$d 条」，天数来自常量 |

**时钟保护**：`now` 不在 `[2025-01-01, 2100-01-01)` 区间时直接跳过并打日志。电视开机没同步到网络时间时 RTC 可能停在 1970 或乱跳的未来值，未来值会让 `cutoff` 覆盖全部记录，一次清光整库历史。

#### 3. 真机验证

先把 `HISTORY_RETENTION_DAYS` 临时改成 `0`（等于「所有记录都过期」）打包安装，冷启动：

```
I/KidsTV: 已清理 51 条超过 0 天的观看记录
```

→ 首页「继续观看」卡消失、历史页变成「还没有播放记录」空状态、合集页「已看 0 集」。说明 UPDATE 真的命中、清完各处的派生状态同步变化。

再改回 `7` 打包安装，冷启动日志**没有**「已清理」（当前无过期记录，正确），播一集「什么是昆虫」后：

```
播放历史   最近 7 天 · 2 条
三个和尚 · 第 1 集    00:07 / 19:38   今天 12:54
什么是昆虫（1 斑马百科-昆虫 · 第 1 集） 00:23 / 09:00  今天 12:53
```

今天的记录原样保留，顶部文案与常量一致。

#### 4. 行为变化（写给家长）

- 一周前播过的动画，卡片不再挂着「12:34 / 24:10」，点开从头播
- 合集页的「已看 N 集」会随历史过期而减少 —— 它统计的就是「一周内看过多少集」
- 手动长按删除单条的行为不变

**versionCode 26 / versionName 1.12.2。**

#### 5. 历史页改成卡片网格（1.12.3）

**背景**：历史页原本是单列横条——一整行宽 1000dp 只有左边 176dp 封面和几行字，右侧大片空白，和首页那面海报墙像两个 App。用户反馈"样式有点丑，能不能改成卡片"。

**改法**：直接照抄首页海报墙的网格参数，把横条换成竖卡。

| 项 | 原来 | 现在 |
|---|---|---|
| 布局 | `LinearLayoutManager` 单列 | `GridLayoutManager` 4 列 |
| 卡片 | match_parent 宽 × 120dp 高，176×99 封面 | 200×112 封面（与首页同尺寸） |
| 间距 | 无（靠 padding 堆） | `GridSpacingItemDecoration` 12dp + 40dp 边距 |
| 正文 | 标题 / 副标题 / meta 三行独立 + 右侧时间 | 标题（1 行）/ 剧名·集号（1 行）/ 进度 + 时间（同一行左右分布） |
| 聚焦 | 放大 1.02 | 放大 1.07 + elevation 16（与首页同一套） |
| 一屏条数 | 6 | 12 |

**两个布局坑**：

1. **标题用 `minLines="2"` 会让只有一行时撑出一块空白**，把副标题推得很远，看着更丑。历史里的标题是「集名」不是「合集名」，本来就短，改回单行 + `ellipsize` 更紧凑，卡片高度也一致。
2. **`clipChildren` 必须关掉**：卡片聚焦放大 7% 会超出自己那一格的边界，RecyclerView 默认 `clipChildren=true` 会把放大后的边裁掉，第一行/最后一列看起来像被咬了一口。改 `clipChildren=false` + `clipToPadding=true`（后者保留，否则滚动内容会画到表头上），再给列表加 `paddingTop=10dp` 放放大量。

**删除后的焦点**：原来固定交给 `getChildAt(0)`，删中间一条会直接弹回左上角。改成记住被删的 adapter position，删完 `scrollToPosition` 后把焦点还给同一格（列表变短就落到最后一格）。

**真机验证**：4 张卡整齐排列、封面/进度条/集号/时间全部正常；长按 OK 出确认层，删掉「位值」后统计从 4 条变 3 条、焦点落在原位置的第一格（原第二张"太阳系"顶上来刚好在焦点下）。

> 顺带说明：`input keyevent --longpress` 在这台固件上触发不了 View 的 `onLongClick`（会被当成普通点击，直接进播放页）。要模拟长按得用 `input swipe x y x y 900` 走触摸事件。

**versionCode 27 / versionName 1.12.3。**
