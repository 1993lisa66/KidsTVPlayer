# KidsTVPlayer 死代码扫描报告

- 扫描时间：2026-11-09
- 代码基线：v1.20.5 (versionCode 45)
- 扫描范围：64 个 Kotlin 文件 / 13,652 行、18 个 layout、47 个 drawable、`AndroidManifest.xml`、`assets/web`
- 方法：自建交叉引用分析（声明 → 全项目引用计数）+ 逐条人工核验（排除正则误判）

---

## 0. 总体结论

**项目整体比较干净**，没有发现成片的历史遗留模块、无引用的 Activity、或被替代后未删除的整套页面。

共发现 **79 处可清理项**，全部为"增量残留"级别（功能迭代后留下的孤儿代码与资源），不影响运行，但会持续增加维护噪音：

| 类别 | 数量 | 风险 | 说明 |
|---|---|---|---|
| 整文件死代码 | 1 个文件 | 无 | 一个未被任何布局使用的自定义 View |
| 死方法（无任何调用点） | 15 个 | 低 | 含 2 个 Room 查询、1 个被取代的旧实现 |
| 死资源 | 59 个 | 无 | 43 字符串 / 8 颜色 / 6 drawable / 2 style |
| 无用 import | 2 个 | 无 | 编译期无影响 |
| 布局中无用 id | 2 个 | 无 | 仅多一个 id 声明 |
| 代码异味（非死代码） | 2 处 | 无 | 空实现的日志回调 |

---

## 1. P0 · 整文件死代码（建议立即删除）

### 1.1 `ui/widget/RatioFrameLayout.kt` — 整个类未被使用

```
java/com/kidstv/player/ui/widget/RatioFrameLayout.kt   (13 行起)
```

- 全项目引用数：**1**（仅自身声明，没有任何布局通过全限定名引用，也没有 Kotlin 代码实例化）
- 该类的职责（按固定宽高比布局）已被 `bg_poster` + 图片库自身缩放取代
- **处理**：直接删除整个文件，零影响

---

## 2. P1 · 无调用点的方法（15 个）

判定标准：非 override、非框架回调、全项目调用点 ≤ 1（即只有声明本身）、无方法引用（`::name`）。

### 2.1 数据层薄封装（5 个）

| 文件 | 行 | 方法 | 说明 |
|---|---|---|---|
| `data/MediaRepository.kt` | 62 | `allMedia()` | 仅转发 `mediaDao.all()`，无调用方 |
| `data/MediaRepository.kt` | 64 | `onlineMedia()` | 仅转发 `mediaDao.allOnline()`，无调用方 |
| `data/MediaRepository.kt` | 239 | `allCollections()` | 仅转发 `collectionDao.all()`；注：`MainActivity` 有一个同名**属性**，不是这个方法 |
| `data/SettingsStore.kt` | 132 | `liveFavorites()` | 读一次收藏集合，实际都用 Flow 版本 |
| `data/SettingsStore.kt` | 219 | `addRoot()` | 添加媒体根目录的便捷封装，无调用方（`setRoots` 才是实际入口） |

### 2.2 Room 查询（2 个，SQL 永远不执行）

| 文件 | 行 | 方法 | SQL |
|---|---|---|---|
| `data/db/Daos.kt` | 346 | `markOnline(path)` | `UPDATE media_item SET offline = 0 WHERE filePath = :path` |
| `data/db/Daos.kt` | 349 | `updatePosition(id, positionMs)` | `UPDATE media_item SET positionMs = :positionMs WHERE id = :id` |

> `updatePosition` 已被带 `lastPlayedAt` 的版本取代（首页「继续观看」需要时间戳），这是**旧实现的残留**。
> `markOnline` 已被批量版 `markOnlineByIds` 取代。

### 2.3 被取代的旧实现（2 个）

| 文件 | 行 | 方法 | 说明 |
|---|---|---|---|
| `data/SettingsStore.kt` | 314 | `resetSession()` | 只清 `accumulatedSec`；家长页「重置计时」用的是 `resetToday()`（同时清 daily + dayKey），此为旧版 |
| `util/SeriesNaming.kt` | 76 | `cleanTitle(raw)` | 一行转发 `clean(raw)` 的别名，无调用方 |

### 2.4 工具函数（4 个）

| 文件 | 行 | 方法 | 说明 |
|---|---|---|---|
| `data/source/RemotePath.kt` | 42 | `displayName(filePath)` | 取路径末段；实际各页面都自己 `substringAfterLast('/')` |
| `scan/LibraryLayout.kt` | 216 | `coverCandidates(dir)` | 转发 `CoverHelper.localImages(dir)`，无调用方 |
| `scrape/NfoParser.kt` | 94 | `findLocalPoster(videoFile)` | 查找本地海报文件的完整实现（14 行逻辑），当前刮削流程不调用 |
| `watch/WatchController.kt` | 95 | `snapshot()` | 直接返回 `_state.value`；调用方都直接用 `state.value` 或 Flow |

### 2.5 调试残留（2 个）

| 文件 | 行 | 方法 | 说明 |
|---|---|---|---|
| `watch/WatchController.kt` | 109 | `resetForTest()` | 测试辅助，但项目**没有 test 源集**（`app/src/` 下只有 `main`） |
| `data/SettingsStore.kt` | 255 | `setLanEnabled(enabled)` | 见 §5 功能缺口说明 |

---

## 3. P2 · 死资源（59 个）

### 3.1 drawable（6 个）

| 资源 | 推测来源 |
|---|---|
| `bg_circle` | 早期角标/头像底 |
| `bg_header_scrim` | 顶栏渐隐（已改为 `header_solid` 纯色底） |
| `bg_live_preview` | 直播预览卡（已改为全屏+悬浮列表） |
| `bg_logo` | 文字 Logo 底（顶栏已改纯文字） |
| `bg_rest_panel` | 休息面板旧底（已改用 `bg_dialog`） |
| `ic_refresh` | 顶栏刷新按钮图标（1.20.0 已移除该按钮） |

### 3.2 字符串（43 个）

多为三轮改版中"旧 UI 文案 → 新 UI 文案"的替换残留：

- **顶栏旧入口**：`main_refresh`、`main_alist`、`main_live`、`main_subtitle`、`live_pin_title`
- **旧家长 PIN / Key 面板**（已改为页内行式布局 + 入口 PIN）：`parent_pin_hint`、`parent_pin_wrong`、`parent_pin_locked`、`parent_pin_invalid`、`parent_pin`、`parent_tmdb_key`、`parent_tmdb_proxy`、`parent_media_root`、`parent_detect`、`parent_verify_key`、`parent_key_empty`、`parent_key_checking`、`parent_key_ok`、`parent_key_bad`、`parent_save`、`parent_tmdb_empty`、`parent_daily`、`parent_today_usage`
- **旧档位控件**：`num_session`、`num_daily`、`num_cooldown`、`num_difficulty`、`num_extra`、`num_pin`、`number_hint`
- **旧列表/空态**：`status_empty`、`status_ready`、`empty_title_scanning`、`remote_badge_dir`、`remote_badge_video`、`episode_label`、`season_episode`、`resume_kicker_with`、`history_watched_all`
- **直播旧 OSD**：`live_hint`、`live_osd_no_speed`、`live_switch_channel`
- **休息页**：`rest_title`

> 完整 43 条：`status_empty, status_ready, main_subtitle, main_refresh, main_alist, main_live, live_hint, live_pin_title, live_osd_no_speed, live_switch_channel, resume_kicker_with, history_watched_all, empty_title_scanning, remote_badge_dir, remote_badge_video, episode_label, season_episode, rest_title, parent_pin_hint, parent_pin_wrong, parent_pin_locked, parent_pin_invalid, parent_daily, parent_today_usage, parent_pin, parent_tmdb_key, parent_tmdb_proxy, parent_media_root, parent_detect, parent_verify_key, parent_key_empty, parent_key_checking, parent_key_ok, parent_key_bad, parent_save, parent_tmdb_empty, number_hint, num_session, num_daily, num_cooldown, num_difficulty, num_extra, num_pin`

### 3.3 颜色（8 个）

`bg_root_deep`、`bg_surface`、`accent_deep`、`accent_2`、`overlay_text`、`overlay_text_soft`、`scrim_top`、`scrim_image_bottom`

> 注意：这批是**新设计规范（ui-redesign-spec.md §3.2）要重新启用的位置**。清理时应保留还是重命名，取决于是否采纳新色板 —— **建议暂不删**，等色板定稿一并处理。

### 3.4 style（2 个）

`TextSectionLabel`、`WidgetEditFocus`（对应控件已改为自定义行布局）

---

## 4. P3 · 零成本清理项

### 4.1 无用 import（2 个）

| 文件 | 行 | import |
|---|---|---|
| `ui/LiveChannelAdapter.kt` | 6 | `android.widget.ImageView` |
| `ui/MainActivity.kt` | 27 | `com.kidstv.player.watch.RestReason` |

### 4.2 布局中定义但代码从未引用的 id（2 个）

| 布局 | id | 说明 |
|---|---|---|
| `activity_main.xml` | `top_bar` | 容器本身不需要 id，可删 |
| `dialog_math.xml` | `math_title` | 标题只做展示，代码不操作，可删（对应字符串 `math_title` 在用） |

### 4.3 代码异味（不是死代码，但可精简）

`ui/PlayerActivity.kt:1030 / 1034` —— `onIsPlayingChanged`、`onVideoSizeChanged` 是接口 `override`，必留；但内部只有一行 `Log.i`，属于调试残留，可改为不覆写（若接口非强制）。

---

## 5. 顺带发现的功能缺口（不是死代码，但需要你决策）

两个"setter 存在但没人调用"的方法，说明**功能入口丢了**：

1. **`setLanEnabled()`** —— `lanEnabled()` 被 `KidsTvApp` 读取（默认 `true`），但界面上**没有任何开关**能改它。即：局域网 Web 服务目前是硬编码常开，家长无法关闭。
2. **`addRoot()`** —— 添加媒体根目录只有 `setRoots()` 在使用（来自 Web 端），电视端没有"添加目录"的入口。

这两条是"该调用的地方没调用"，删了会更掩盖问题，建议**补 UI 入口**而不是删方法。

---

## 6. 建议的清理顺序与影响评估

| 批次 | 内容 | 影响面 | 验证方式 |
|---|---|---|---|
| 第 1 批 | 删 `RatioFrameLayout.kt` + 6 个 drawable + 2 个 import + 2 个 id | 零 | 编译通过即可 |
| 第 2 批 | 删 15 个死方法（含 2 个 Room 查询） | 零（无调用点） | 编译通过 + Room schema 无变化 |
| 第 3 批 | 删 43 字符串 + 2 style | 零 | 编译通过；建议先做一次全流程回归（首页/家长/PIN/直播/网盘） |
| 暂缓 | 8 个颜色 | — | 等新色板定稿再统一处理 |
| 单独处理 | `setLanEnabled` / `addRoot` | 功能 | 补 UI 入口，不删 |

**风险提示**：
- 删除字符串前建议保留一次 git 提交点，便于回滚
- `markOnline` / `updatePosition` 属 Room DAO，删除后需重新编译生成实现；不影响数据库 schema（无字段变更）
- 不建议一次性删除全部三类，建议按上表分批，每批编译通过再进下一批

---

## 7. 扫描覆盖范围与盲区

**已覆盖**：Kotlin 类 / 顶层函数 / 私有函数 / 成员函数调用点、Room DAO 方法、DataStore 读写、layout / drawable / string / color / dimen / style 引用、Manifest Activity 启动引用、布局 id 引用、assets HTML、未使用 import、实体字段引用。

**盲区（需人工确认）**：
- 通过反射 / 字符串拼名调用的逻辑（本项目未发现）
- Web 端 `LanServer` 路由处理器的覆盖情况（属运行时行为，静态分析不可达）
- 第三方库回调的参数是否使用（不属死代码范畴）

---

## 8. 清理执行记录（2026-11-09 已执行）

### 第 1 批 · commit `c90ab7c`（109 行删除）
- 删除 `ui/widget/RatioFrameLayout.kt`
- 删除 6 个 drawable：`bg_circle` / `bg_header_scrim` / `bg_live_preview` / `bg_logo` / `bg_rest_panel` / `ic_refresh`
- 移除无用 import：`LiveChannelAdapter`(ImageView)、`MainActivity`(RestReason)
- 移除无用 id：`activity_main.top_bar`、`dialog_math.math_title`
- 验证：`assembleDebug` 通过

### 第 2 批 · commit `2047200`（68 行删除，8 个文件）
- 数据层：`MediaRepository.allMedia / onlineMedia / allCollections`、`MediaDao.all / allOnline / markOnline / updatePosition`、`SettingsStore.liveFavorites / addRoot / setLanEnabled / resetSession`
- 工具层：`RemotePath.displayName`、`LibraryLayout.coverCandidates`、`NfoParser.findLocalPoster`、`SeriesNaming.cleanTitle`、`WatchController.snapshot / resetForTest`
- 连带清理：`LibraryLayout` 悬空的 `CoverHelper` import
- 删除后复查又发现两个"二次孤儿"（`MediaDao.all` / `allOnline` 失去唯一调用方），一并清除
- 验证：`assembleDebug` + `assembleRelease`（含 lintVital）均通过

### 第 3 批 · commit `7a16d5e`（59 行删除）
- 删除 43 个全项目零引用的字符串（`strings.xml` 191 → 148 条）：
  - 旧顶栏入口：`main_refresh` / `main_alist` / `main_live` / `main_subtitle` / `live_pin_title`
  - 旧家长 PIN / Key 面板：`parent_pin_*` / `parent_tmdb_*` / `parent_key_*` / `parent_save` / `parent_daily` / `parent_today_usage`
  - 旧档位控件：`num_session` / `num_daily` / `num_cooldown` / `num_difficulty` / `num_extra` / `num_pin` / `number_hint`
  - 旧列表与徽标：`status_empty` / `status_ready` / `empty_title_scanning` / `remote_badge_*` / `episode_label` / `season_episode`
  - 旧直播 OSD：`live_hint` / `live_osd_no_speed` / `live_switch_channel`
  - 其它：`resume_kicker_with` / `history_watched_all` / `rest_title`
- 删除 2 个未引用 style：`TextSectionLabel`、`WidgetEditFocus`
- 验证：`assembleRelease`（含 lintVital）通过，无悬空 `@string` 引用

### 第 3 批补充 · commit `3f7bf01`（8 行删除）
- 删除 8 个零引用颜色：`bg_root_deep` / `bg_surface` / `accent_deep` / `accent_2` / `overlay_text` / `overlay_text_soft` / `scrim_top` / `scrim_image_bottom`（`colors.xml` 21 → 13 条）
- 理由：这些色值将被新设计规范的 Token 整体替换，先清场避免新旧色名并存
- 验证：`assembleRelease`（含 lintVital）通过

### 复查结果
重新扫描后全部归零：未引用类型 0、未使用私有函数 0、未使用 import 0、
未使用 layout / drawable / string / color / dimen / style 均为 0、无启动引用的 Activity 0、无用布局 id 0。

仅剩 2 处 `override` 空日志回调（`PlayerActivity.onIsPlayingChanged` / `onVideoSizeChanged`），属调试残留而非死代码，未处理。

### 遗留事项
- **功能缺口**：`setLanEnabled` 已随第 2 批删除，局域网服务当前硬编码常开。若需要家长可关闭，需重新加 3 行 setter + 家长页一行开关 UI。
- 电视上运行版本仍为 1.20.5；本次四批均为纯清理、无行为变化，如需装机验证需先把 versionCode 升到 46。
