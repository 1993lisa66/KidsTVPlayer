# 封面规格书 · Cover Spec

> 适用：KidsTVPlayer（儿童影院）媒体库的**合集封面**与**视频封面**。
> 依据：`scan/CoverHelper.kt`、`scan/UsbScanner.kt`、`scan/CoverGenerator.kt`、`res/layout/item_*.xml`、`res/values/dimens.xml`、`res/values/colors.xml`。
> 关联文档：`design/UI-SPEC.md`（视觉令牌与页面规格）、`design/UI-GAP-AUDIT.md`（走查记录）。
>
> 目标：**拿到本文就能直接产图**，不需要回来问「多大、什么比例、什么风格、叫什么名字」。

---

## 0. 一句话结论

| 类型 | 文件名 | 出图尺寸 | 比例 | 格式 | 单个体积 |
|---|---|---|---|---|---|
| 合集封面 | `poster.jpg` | **600 × 900** | **2:3 竖版** | JPG（品质 85） | ≤ 300 KB（硬上限 600 KB） |
| 视频封面 | `<视频名>-thumb.jpg` | **320 × 180** | **16:9 横版** | JPG（品质 85） | ≤ 60 KB |

风格：**延续 `design/assets/covers/` 的原创 3D 圆润插画**——暖调、柔光、主体居中偏上、画面内**不放任何文字**。

---

## 1. 先读这一节：管线约束决定了尺寸

尺寸不是「越大越好」，而是由代码里两条写死的规则决定的。**违反这两条，图会变糊**。

### 1.1 合集封面：走「直拷」才保清晰

`CoverHelper.importCover()` 的判断（`CoverHelper.kt:228`）：

```
宽 ≤ 1600px  且  体积 ≤ 600KB  且  扩展名 ∈ {jpg, jpeg}
  → 原样拷贝，画质无损
否则
  → importImage() 重编码，强制压到 320px 宽（JPEG 80）
```

推论，**三条都要满足**：

1. **必须是 `.jpg` / `.jpeg`** —— PNG / WebP 一律走压缩分支，被压到 320 宽。
   （`poster.png` 也能被扫到，但会被压；这是最容易踩的坑。）
2. **宽 ≤ 1600px** —— 宽度超了就压到 320。
3. **体积 ≤ 600KB** —— 超了同样压到 320。

> 600×900 的 JPG q85 通常 80–200 KB，三条自然满足。

### 1.2 视频封面：无论给多大都会被压到 320 宽

`CoverGenerator.kt:194` 走的是 `importImage()`，**没有直拷分支**，`TARGET_WIDTH = 320` 写死。
所以：

- 给 1280×720 = 白白多一次解码，最终仍是 320 宽；
- **给 320×180 是最优解**，避免「高分辨率 → 压 320」的二次有损；
- 想让封面更清晰，只能改 `CoverHelper.TARGET_WIDTH` 后重新扫描（当前不做，1.5GB 内存 + Mali-G31 的解码/显存预算就是按 320 定的）。

### 1.3 目录与命名（唯一合法写法）

```
<存储根>/KidsTV/
├── 儿歌童谣/                                  ← 一级目录 = 分类
│   └── 宝宝巴士 职业扮演儿歌/                   ← 二级目录 = 合集
│       ├── poster.jpg                         ← 合集封面（本目录唯一的海报）
│       ├── 01_小小飞行员.mp4
│       ├── 01_小小飞行员-thumb.jpg              ← 视频封面：同名 + "-thumb"
│       ├── 02_消防员.mp4
│       └── 02_消防员-thumb.jpg
└── 斑马百科/
    └── 天文/
        └── poster.jpg
```

命名细则（`CoverHelper.thumbName()`）：

- 视频封面 = **视频文件去掉扩展名** + `-thumb.jpg`。`01_小小飞行员.mp4` → `01_小小飞行员-thumb.jpg`。
- 合集封面优先识别前缀 `poster` / `folder` / `cover` / `fanart` / `thumb`，扩展名接受 jpg / jpeg / png / webp（但**只有 jpg 保清晰**，见 1.1）。
- **合集封面不能叫 `xxx-thumb.jpg`** —— 带 `-thumb` 的会被判定为「某个视频的封面」而被跳过（`isVideoThumb`）。
- **分季结构**：海报放**剧名层**即可，代码会向上找最多 4 层（`findPosterUpward`），季目录里只放 `-thumb.jpg` 也不会误把第一集当剧集海报。
- 应用会**回写** `-thumb.jpg` 到媒体文件夹（截帧结果）。所以目录需可写；家长手放的 `-thumb.jpg` 只要修改时间比缓存新，就会被采用。

---

## 2. 显示位清单（决定要出几种图）

设备基准：1920×1080，应用把 `densityDpi` 折回 **1dp = 1px**（`BaseActivity.withDesignDensity`），因此下面的 dp 值就是屏幕像素。

### 2.1 合集封面 `poster.jpg` 的四处用法

| 位置 | 显示框 | 比例 | 填充 | 说明 |
|---|---|---|---|---|
| 首页「为你推荐」横滚 | 280 × 420 | 2:3 | centerCrop | **主展示位**，底部有标题遮罩 |
| 首页「为你推荐」网格（分类页，7 列） | 280 × 420 | 2:3 | centerCrop | 与横滚同一张卡 |
| 合集详情页 hero 海报 | 300 × 450 | 2:3 | centerCrop | 左侧竖版，4dp 圆角裁切 |
| 分类页合集卡（预留） | 200 × 112 | 16:9 | centerCrop | `CollectionAdapter` 当前**未被实例化**，属预留槽位 |

→ **一张图要同时喂 2:3 和 16:9**，靠 centerCrop 裁切。裁切规则见 §3。

### 2.2 视频封面 `<视频名>-thumb.jpg` 的三处用法

| 位置 | 显示框 | 比例 | 填充 | 说明 |
|---|---|---|---|---|
| 首页「继续观看」 | 320 × 180 | 16:9 | centerCrop | 全库最大的一格，正好等于 320 宽上限 |
| 剧集卡片（详情页网格） | 272 × 153 | 16:9 | centerCrop | 底部压标题 + 进度条 |
| 历史页缩略图 | 140 × 68 | ≈ 2.06:1 | centerCrop | 更扁，上下再裁一点 |

→ 三个槽位全是横版，**统一出 16:9** 即可，比例本身不冲突。

### 2.3 覆盖物（图里不要重复画）

| 覆盖物 | 规格 | 影响 |
|---|---|---|
| 圆角 | 4dp（`radius_poster` / `radius_card`） | 图内**不要自带圆角/白边/描边** |
| 底部标题遮罩（2:3 卡 280×420） | 约 112px（≈27%），渐变 96% → 0% | 底部 1/4 不放主体 |
| 底部标题遮罩（剧集卡 272×153） | 62px（≈40%，`ep_card` 常量） | 底部 2/5 被压 |
| 底部标题遮罩（继续观看 320×180） | 96px（≈53%，`hcard_scrim_h`） | **最严的槽位**，下半部不要放关键信息 |
| 标题文字 | 23sp / `text_1` 白 / 最多 2 行 | 压在遮罩上 |
| 焦点框 | 2dp `brand #FFB03A` + 外发光 30% | 由 `foreground` 绘制，不占图 |

---

## 3. 安全区与裁切（出图必看）

### 3.1 2:3 母版被裁成 16:9 时

centerCrop 先等比放到铺满，再裁掉溢出部分。2:3（0.667）→ 16:9（1.778）时**保留中间 37.5% 的高度带**，左右不裁。

以 600×900 母版计算：

```
600 × 900 母版
┌──────────────────────┐  y=0
│                      │
│      可裁掉区域        │  y=0 – 281
│  （放背景/天空/装饰）   │
├──────────────────────┤  y=281   ← 16:9 裁切上边界
│                      │
│   ★ 主体必须落在      │  可见带高 337px
│      这一条里          │  y=281 – 618（占 37.5%）
│                      │
├──────────────────────┤  y=618   ← 16:9 裁切下边界
│                      │
│   底部标题遮罩区       │  y≈656 – 900（≈27%）
│   （不放主体/关键信息） │
└──────────────────────┘  y=900
```

三条硬规则：

1. **主体（角色、主体物、能认出是哪部片的元素）必须完整落在中间 37.5% 高度带**（600×900 母版：y 281–618）。这样才能在 16:9 槽位幸存。
2. **底部 ~27%（y 656–900）留给标题遮罩**，不要放主体脸部/关键道具。
3. **水平方向安全边 ≥ 8%**（左右各 48px），避免 4dp 圆角切到内容。

### 3.2 视频封面 320×180

- 主体居中，水平安全边 ≥ 16px（5%）。
- 底部压盖按槽位不同，**取最严的一条**：

| 槽位 | 底部被压 | 占比 |
|---|---|---|
| 首页「继续观看」320×180 | 96px | 53% |
| 剧集卡片 272×153 | 62px | 40% |
| 历史缩略图 140×68 | 42px（等比） | ≈40% |

→ **结论：下半部 50% 不要放关键信息**（尤其「继续观看」卡，底部 96px 是 96% 不透明到透明的渐变）。
主体重心放在**画面中上 40%**，底边只放地面/桌面/虚化背景。
- 题材要能一眼区分（同一合集 20 集，若 20 张都是「同一角色站中间」，列表扫视会失效）；建议每集换**场景 + 动作**，角色保持同一造型。

---

## 4. 风格规范

### 4.1 调性

| 维度 | 要求 |
|---|---|
| 画风 | 圆润 3D 插画 / 软质粘土感，与 `design/assets/covers/v1–v8`、`h1–h8` 同一世界观 |
| 气质 | 温暖、安心、好奇；面向 0–8 岁 |
| 光照 | 左上主光 + 柔和边缘光，无硬阴影、无强烈逆光剪影 |
| 材质 | 哑光为主，金属/玻璃仅作点缀（≤ 10% 面积） |
| 饱和度 | 中高饱和（主体 60–80%），背景降到 30–45% 拉开层次 |
| 对比 | 主体与背景明度差 ≥ 2 级，缩到 40×60 缩略图仍能认出 |
| 纹理 | 允许细颗粒/纸感；禁止锐利高反差噪点 |

### 4.2 色板（必须落在这些 Token 的邻域里）

| 用途 | 色值 | 令牌 |
|---|---|---|
| 页面底色（图片外框所在） | `#0A0E1A` | `layer_base` |
| 卡片底色 | `#141A2B` | `layer_surface` |
| 品牌暖金（点缀/暖光） | `#FFB03A` | `brand` |
| 品牌深金（渐变端点） | `#E8890C` | `brand_deep` |
| 标题白 | `#FFFFFF` | `text_1` |
| 次级文字 | `#B9C2D6` | `text_2` |

**可读性判据（很重要）**：卡片底是 `#141A2B` 深蓝黑。封面若整体过暗，卡片的边界会「消失」在背景里。
出图后自检：缩到 40×60 计算平均亮度，**≥ 55/255**；且四角有明显的明度差或色相差（不是一片纯深色）。

### 4.3 构图

- 主体占画面 **55–65%**，不顶天立地；四周留呼吸空间。
- 视角以平视/微仰为主，避免极端俯视。
- 竖版（2:3）用**纵向构图**：上 1/3 天空/氛围，中 1/3 主体，下 1/3 场景；避免把横构图的电影画面直接裁成竖版。
- 允许一个明确的「视觉钩子」（发光物、动物眼神、动作瞬间），位置在中间带内。

### 4.4 禁止项

| 禁止 | 原因 |
|---|---|
| 画面内任何文字/数字/水印/Logo | UI 会在底部叠标题，重复且互相打架 |
| 自带圆角、白边、描边、投影边框 | UI 统一画 4dp 圆角 + 焦点描边 |
| 真实人物、明星、体育/影视 IP、品牌吉祥物 | 版权与肖像权风险 |
| 恐怖、暴力、尖锐武器、血腥、宗教符号、政治符号 | 儿童向内容红线 |
| 整幅高反差暗调、大面积纯黑 | 与 `#141A2B` 底糊在一起 |
| 密集网格/细密花纹/低分辨率放大 | 320 缩小后变噪点 |
| 半透明主体边缘抠图感 | 缩小后出现锯齿光晕 |

---

## 5. 题材对照（按分类出图方向）

| 分类（一级目录） | 视觉母题 | 配色建议 | 主体举例 |
|---|---|---|---|
| 儿歌童谣 | 音乐、律动、日常场景 | 暖黄 + 珊瑚粉 + 天蓝 | 打拍子的小动物、音符泡泡、舞台 |
| 动画卡通 | 冒险、伙伴、夸张表情 | 高饱和三原色 + 深蓝底 | 双人/三人小队、交通工具、夸张动作 |
| 斑马百科 | 自然科普、真实世界的可爱化 | 青绿 + 大地棕 + 天空蓝 | 星球、动物、植物、显微镜下的世界 |
| 益智（自定义） | 拼图、积木、机械 | 薄荷绿 + 橙 + 灰蓝 | 齿轮、几何块、迷宫 |

同一合集内：**封面定基调，分集换场景**。角色造型、色温、光照方向保持一致，仅场景与动作变化。

---

## 6. 出图提示词模板

> 用于文生图模型。按需替换 `{...}`。**负向提示词必须带上**，否则极易生成文字与边框。

### 6.1 合集封面（2:3 竖版）

**正向**

```
children's book cover illustration, vertical 2:3 composition, {主体描述},
centered vertically in the middle band, {场景/环境}, soft volumetric lighting from upper left,
rounded 3D clay-render style, matte materials, warm cozy palette of {主色} and {辅色},
gentle rim light, high detail on subject, soft bokeh background, clean uncluttered background,
no text, no border, no frame, print-ready, high quality
```

**负向**

```
text, letters, numbers, watermark, logo, signature, border, frame, rounded corners,
white edge, drop shadow border, photorealistic human, celebrity, cartoon network logo,
scary, horror, blood, weapon, dark gloomy, low contrast, jpeg artifacts, blurry, cropped subject
```

### 6.2 视频封面（16:9 横版）

```
children's animation still, horizontal 16:9, {本集具体场景与动作}, single clear focal subject,
composited for center crop, soft natural light, rounded 3D clay-render style,
consistent character design with {合集名}, warm palette, clean background, no text, no border
```

负向同上，追加 `letterbox, black bars, split screen, multiple panels`。

### 6.3 三个可直接用的例子

| 合集 | 正向主体段 |
|---|---|
| 宝宝巴士 职业扮演儿歌 | `a cheerful panda cub in a tiny pilot uniform standing by a red propeller plane, airport runway at golden hour, floating musical notes` |
| 斑马百科 · 天文 | `a smiling sun with soft rays above a ringed planet, starry deep-blue sky, small rocket in the distance, curious eyes on the planet` |
| 汪汪队立大功 | `three rescue puppies in matching uniforms beside a red fire truck, suburban street, morning light, one puppy waving` |

---

## 7. 导出与验收

### 7.1 导出参数

| 项 | 合集封面 | 视频封面 |
|---|---|---|
| 尺寸 | 600 × 900 | 320 × 180 |
| 格式 | JPG（基线，非渐进亦可） | JPG |
| 品质 | 85 | 85 |
| 色彩 | sRGB | sRGB |
| 目标体积 | 80–250 KB | 8–40 KB |
| 文件名 | `poster.jpg` | `<视频名>-thumb.jpg` |

> 不要用「另存为网页用」那种强压缩，320 宽的图在 1080p 电视上已经是 1:1，压过头一眼能看出来。
> 不要给 2x/4x —— 管线会削到 320 宽，多出来的像素只会被丢掉。

### 7.2 质检清单

- [ ] 文件名与位置完全符合 §1.3（`poster.jpg` / `<视频名>-thumb.jpg`）
- [ ] 合集封面是 **jpg/jpeg**、宽 ≤ 1600、体积 ≤ 600 KB（三条全满足，否则被压到 320）
- [ ] 视频封面正好 320×180，没有被拉伸变形
- [ ] 主体完整落在 2:3 母版的 y 281–618 安全带内
- [ ] 2:3 卡底部 27%、16:9 卡底部 50% 没有主体/关键信息（会被标题遮罩压住）
- [ ] 画面里没有任何文字、数字、水印、Logo
- [ ] 没有自带圆角/边框/白边
- [ ] 缩到 40×60 仍能认出内容，平均亮度 ≥ 55
- [ ] 同一合集内角色造型一致、场景有区分
- [ ] 无恐怖/暴力/真实人物/IP 元素

### 7.3 生效流程

1. 按 §1.3 把图放进对应目录（U 盘需可写，应用会回写 `-thumb.jpg`）。
2. 电视端进入 家长 → **重新扫描**；已有库可只点 **生成封面**（只跑封面任务）。
3. 首页底部会显示 `正在生成封面 N/M` 的进度；跑完即生效。
4. 若某张没变：多半是缓存里已有更「新」的旧图 —— 删掉该文件后重新扫描，或改一次文件修改时间。

---

## 8. 已知限制

| 限制 | 影响 | 备注 |
|---|---|---|
| 视频封面固定 320px 宽 | 4K 屏上会偏软 | 改 `CoverHelper.TARGET_WIDTH` 可提升，需评估 1.5GB 机型内存 |
| 合集封面 PNG/WebP 会被压到 320 | **最容易踩的坑**，图明显糊 | 只接受 jpg/jpeg 直拷 |
| 合集封面 > 1600px 或 > 600KB 会被压到 320 | 同上 | 600×900 是最省事的甜点尺寸 |
| 一张海报同时服务 2:3 与 16:9 | 16:9 槽位只能看到中间 37.5% 高度 | 若将来分类页合集卡（200×112）启用，需按 §3.1 复核 |
| 封面任务串行、单线程 | 430 条视频约 5 分钟 | 进度见首页底部 |

---

## 附：数值来源

| 数值 | 出处 |
|---|---|
| 280×420 / 300×450 / 320×180 / 272×153 / 140×68 / 200×112 | `res/values/dimens.xml`：`home_poster_w/h`、`ep_poster_w/h`、`home_card_w/h`、`ep_card_w/h`、`hi_thumb_w/h`、`item_collection.xml` |
| 1dp = 1px @1920 | `ui/BaseActivity.kt` `withDesignDensity()`（`densityDpi = 160 × width/1920`） |
| 320 宽 / JPEG 80 / 1600 宽 / 600 KB | `scan/CoverHelper.kt`：`TARGET_WIDTH`、`JPEG_QUALITY`、`DIRECT_COPY_MAX_WIDTH`、`DIRECT_COPY_MAX_BYTES` |
| `-thumb.jpg` 命名、向上找海报 4 层 | `CoverHelper.thumbName()`、`findPosterUpward()` |
| 底部遮罩 112px / 27%（2:3 卡） | `item_home_poster.xml`：`poster_cap_pad_top 40` + 2 行 23sp(≈54) + `poster_cap_pad_bottom 18` |
| 底部遮罩 62px / 96px | `item_episode_card.xml` 的 62dp 渐变条、`hcard_scrim_h = 96dp` |
| 圆角 4dp、色值 | `dimens.xml` `radius_poster/radius_card`、`colors.xml` Token 区 |
