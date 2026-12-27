package com.kidstv.player.ui

import android.content.Intent
import android.graphics.Rect
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.db.CollectionEntity
import com.kidstv.player.data.db.MediaItemEntity
import com.kidstv.player.databinding.ActivityEpisodesBinding
import com.kidstv.player.scan.CoverHelper
import com.kidstv.player.scan.NfoParser
import com.kidstv.player.util.Formats
import com.kidstv.player.util.GridSpacingItemDecoration
import com.kidstv.player.util.NaturalOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 合集详情：海报 + 简介 + 集数（列表 / 卡片两种样式，可切换）。
 *
 * 分季剧（汪汪队立大功 第1…10季）在这里按「系列」展示：
 * 标题显示剧名，下方多出一条季标签，左右换季、上下进列表。
 * 每季仍然是一个独立合集，封面 / 进度 / 分类互不影响。
 *
 * 封面设置入口：
 *   - 头部「设置封面」作用于当前季的合集封面
 *   - 长按某一集可设本集封面、或用本集封面覆盖合集封面
 */
class EpisodesActivity : BaseActivity() {

    private lateinit var binding: ActivityEpisodesBinding
    private val listAdapter = EpisodeAdapter({ openPlayer(it) }, { showEpisodeMenu(it) })
    private val cardAdapter = EpisodeCardAdapter({ openPlayer(it) }, { showEpisodeMenu(it) })

    private var collectionId = 0L
    private var viewMode = VIEW_CARD
    private var episodes: List<MediaItemEntity> = emptyList()
    private var focused: MediaItemEntity? = null
    private var decoration: RecyclerView.ItemDecoration? = null

    /** 分季剧的剧名；null 表示这是普通合集，不显示季标签 */
    private var seriesTitle: String? = null
    private var seasons: List<CollectionEntity> = emptyList()
    private val seasonChips = mutableListOf<Pair<Long, TextView>>()
    private var episodesJob: Job? = null

    /** 当前季的「27 集 · 已看 5 集」与整部剧的「共 10 季 262 集 · 已看 87 集」 */
    private var seasonMeta = ""
    private var seriesMeta = ""

    /** 切季时封面不变就不重新加载，避免列表每换一次季海报闪一下 */
    private var loadedPoster: String? = null

    /** 当前合集的收藏状态：收藏挂在季上，切季要重新读 */
    private var favorite = false

    /** 「继续播放」的目标集；为空表示这个合集还没有进度，按钮写「从头播放」 */
    private var resumeEpisode: MediaItemEntity? = null

    /** 用户还没按过方向键之前，由页面负责把焦点稳在「继续播放」上，防异步列表抢焦点 */
    private var userInteracted = false

    private fun restoreInitialFocus() {
        if (userInteracted || isFinishing || isDestroyed) return
        binding.btnPlay.post {
            if (!userInteracted && !isFinishing && !isDestroyed) binding.btnPlay.requestFocus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEpisodesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        collectionId = intent.getLongExtra(EXTRA_COLLECTION_ID, 0L)
        if (collectionId == 0L) {
            finish()
            return
        }

        binding.btnPlay.setOnClickListener { playFromHero() }
        binding.btnRestart.setOnClickListener { playFromStart() }
        binding.btnFav.setOnClickListener { toggleFavorite() }
        binding.btnBack.setOnClickListener { onBackPressedDispatcher.onBackPressed() }

        // 操作行三颗键统一走全局焦点反馈（1.04 放大 + 暖金光晕），
        // 配合各自背景的 state_focused 描边，遥控器停在哪一颗一眼可见
        FocusFx.attach(binding.btnPlay)
        FocusFx.attach(binding.btnRestart)
        FocusFx.attach(binding.btnFav)

        // 与首页同理：刮削写库会反复 submitList，条目 change 动画会让封面淡出淡入
        binding.grid.itemAnimator = null

        lifecycleScope.launch {
            viewMode = ServiceLocator.settings.episodeView()
            applyViewMode()
        }

        bootstrap()

        // 进页默认聚焦主按钮（继续播放 / 从头播放）：
        // 之前让根容器接住焦点，画面上没有任何选中提示，遥控器按方向键还会被
        // 固件 FocusFinder 甩到左上角返回键，用户根本选不中操作行。
        // 现在一进页就有明确的金边高亮，OK 直接播放，左右键切「从头播放 / 收藏合集」，
        // 下键进选集，选集顶行按上键再回到操作行。
        restoreInitialFocus()
        // 列表异步加载 / 窗口焦点变化时，RecyclerView 或系统焦点搜索仍可能把焦点
        // 抢到首张卡上；用户还没开始操作前，只要焦点跑了就拉回主按钮。
        binding.root.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
            if (!userInteracted && newFocus != binding.btnPlay) restoreInitialFocus()
        }
    }

    /** 先确定这是不是分季剧，再决定标题、季标签和列表 */
    private fun bootstrap() {
        lifecycleScope.launch {
            val entry = ServiceLocator.repository.collection(collectionId)
            val requested = intent.getStringExtra(EXTRA_SERIES_TITLE)?.takeIf { it.isNotBlank() }
            val series = requested ?: entry?.seriesTitle?.takeIf { it.isNotBlank() }

            if (series != null) {
                val all = ServiceLocator.repository.seriesCollections(series)
                // 只有一季就不显示季标签，避免一个孤零零的「第1季」占掉一行
                if (all.size >= 2) {
                    seasons = all.sortedBy { it.season ?: Int.MAX_VALUE }
                    seriesTitle = series
                    // 孩子上次看到哪一季就停在哪一季；没记录时保留首页点进来的那季
                    ServiceLocator.repository.lastPlayedSeason(seasons.map { it.id })
                        ?.let { id -> seasons.firstOrNull { it.id == id } }
                        ?.let { collectionId = it.id }
                }
            }

            renderSeasonBar()
            loadCollection()
            observeEpisodes()
            refreshSeriesMeta()
        }
    }

    // ---------- 视图样式 ----------

    private fun applyViewMode() {
        val grid = viewMode == VIEW_CARD
        binding.grid.layoutManager = if (grid) {
            GridLayoutManager(this, SPAN_COUNT)
        } else {
            LinearLayoutManager(this)
        }
        binding.grid.adapter = if (grid) cardAdapter else listAdapter

        decoration?.let { binding.grid.removeItemDecoration(it) }
        decoration = if (grid) {
            // 定宽 272 的卡片：交给装饰类算精确的 24 间距（首行不留上间距，网格贴 640 起）
            GridSpacingItemDecoration(
                resources.getDimensionPixelSize(R.dimen.ep_gap),
                SPAN_COUNT,
                resources.getDimensionPixelSize(R.dimen.ep_card_w),
                topGapOnFirstRow = false
            )
        } else {
            object : RecyclerView.ItemDecoration() {
                private val gap = resources.getDimensionPixelSize(R.dimen.list_gap)
                override fun getItemOffsets(
                    outRect: Rect,
                    view: View,
                    parent: RecyclerView,
                    state: RecyclerView.State
                ) {
                    outRect.bottom = gap
                }
            }
        }.also { binding.grid.addItemDecoration(it) }

        submit()
    }

    private fun toggleViewMode() {
        viewMode = if (viewMode == VIEW_CARD) VIEW_LIST else VIEW_CARD
        lifecycleScope.launch { ServiceLocator.settings.setEpisodeView(viewMode) }
        applyViewMode()

        // 必须把焦点留在按钮上：切换对话框/适配器的瞬间若把焦点交给列表项，
        // 同一次按键的 ACTION_UP 会落到列表项上，直接误触发播放。
        restoreInitialFocus()
    }

    private fun submit() {
        if (viewMode == VIEW_CARD) cardAdapter.submitList(episodes) else listAdapter.submitList(episodes)
        // ListAdapter 异步 diff 完成后 RecyclerView 会把焦点重新交给首张卡，
        // 这里在列表提交后再补一次，保证进页第一眼看到操作行高亮
        restoreInitialFocus()
    }

    // ---------- 数据 ----------

    private fun loadCollection() {
        lifecycleScope.launch {
            val collection = ServiceLocator.repository.collection(collectionId) ?: return@launch
            // 分季剧显示剧名（不是「第3季」），季号已经由下面的季标签表达了
            binding.title.text = seriesTitle
                ?: collection.title.ifBlank { getString(R.string.unknown_collection) }
            // 没有刮到简介时也给一段可读的合集解释，避免详情页中间出现一块空白
            binding.overview.text = collection.overview?.takeIf { it.isNotBlank() }
                ?: getString(R.string.collection_overview_fallback)
            renderCrumb(collection)
            renderTags(collection)
            favorite = collection.favorite
            renderFavorite()

            // 当前季还没生成封面时，先从同系列其他季借一张，
            // 避免第一季已经扫到、第二季没封面时详情页左侧出现一块空白。
            val poster = collection.posterPath?.takeIf { it.isNotBlank() }
                ?: seasons.firstOrNull { !it.posterPath.isNullOrBlank() }?.posterPath
            if (poster == loadedPoster) return@launch
            loadedPoster = poster
            if (!poster.isNullOrBlank() && File(poster).exists()) {
                // 海报框是 300×450 的竖版（2:3），解码尺寸必须跟着框走。
                // 这里原来是写死的 override(416, 234)（16:9）：竖版海报先被压成横版、
                // 再被 centerCrop 回 2:3，等于上下各切掉一大块，人脸经常只剩下半张。
                val posterW = resources.getDimensionPixelSize(R.dimen.ep_poster_w)
                val posterH = resources.getDimensionPixelSize(R.dimen.ep_poster_h)
                Glide.with(binding.poster)
                    .load(File(poster))
                    .centerCrop()
                    .override(posterW, posterH)
                    .placeholder(R.drawable.bg_poster)
                    .into(binding.poster)
            } else {
                binding.poster.setImageResource(R.drawable.bg_poster)
            }
        }
    }

    private fun observeEpisodes() {
        // 换季时旧订阅必须先停，否则上一季的列表会晚一步把新季的覆盖掉
        episodesJob?.cancel()
        val target = collectionId
        episodesJob = lifecycleScope.launch {
            ServiceLocator.repository.observeEpisodes(target).collect { list ->
                if (target != collectionId) return@collect
                // 数据库按 season/episode 排，刮削改写过集号时会乱；改按文件名自然序，
                // 这样「列表顺序」和「自动连播顺序」永远一致（01 → 02 → … → 46）
                episodes = list.sortedWith(NaturalOrder.byFileName)
                submit()
                updateHeroButton()
                val total = episodes.size
                // 只数「真看完」的：positionMs>5000 只是看了几秒，写进「已看完 N 集」
                // 会和列表里那行 00:17/01:00 自相矛盾（真机走查时就是这么发现的）
                val finished = episodes.count { it.finished }
                // 季标签就压在选集上方，季号不必在这里再写一遍：
                // 以前这一行是「第 1 季 · 2 集 · 已看完 0 集 · 全剧 2 季 4 集」，
                // 和左边选中的季标签重复，还和全剧规模挤在一起，读起来像四句话连成一串
                seasonMeta = "$total 集 · 已看完 $finished 集"
                // 底部这条只留操作提示。集数 / 已看完已经在标题下的 meta 行写着了
                // （真机截图里同一屏出现两次「共 4 集 · 已看完 3 集」，读起来像重影）
                binding.hint.text = getString(
                    if (seriesTitle != null) R.string.hint_episodes_footer_seasons
                    else R.string.hint_episodes_footer
                )
                updateMeta()
                renderMetaChips()
                renderHeroProgress()

            }
        }
    }

    /**
     * 面包屑（稿面 .crumb）：首页 / 分类 / 合集名。
     * 前两段是弱提示色，当前层级用白字加粗——这一段在遥控器上不可点，
     * 只负责告诉家长「现在在哪一层」。
     */
    private fun renderCrumb(collection: CollectionEntity) {
        val parts = listOfNotNull(
            getString(R.string.nav_home),
            collection.category?.takeIf { it.isNotBlank() },
            seriesTitle ?: collection.title.ifBlank { null }
        )
        val text = parts.joinToString("  /  ")
        val span = SpannableString(text)
        val last = parts.lastOrNull().orEmpty()
        if (last.isNotEmpty()) {
            val start = text.length - last.length
            span.setSpan(
                ForegroundColorSpan(ContextCompat.getColor(this, R.color.text_1)),
                start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            span.setSpan(
                StyleSpan(Typeface.BOLD), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        binding.crumb.text = span
    }

    /** 分类 / 适龄标签（稿面 .detail-tag）：内容随数据变，所以代码里拼 */
    private suspend fun renderTags(collection: CollectionEntity) {
        // 先读 nfo（会切到 IO 线程让出主线程），再一次性重建视图；
        // 反过来写的话两次并发调用会在让出点交错，标签胶囊会重复出现两遍。
        val genres = genreTags(collection)
        binding.tags.removeAllViews()
        collection.category?.takeIf { it.isNotBlank() }
            ?.let { addTag(binding.tags, it, teal = false) }
        // 文件夹里的 tvshow.nfo 才是标签的家：genre 按「·」拆成若干项，
        // 去掉与目录分类重复的那一项（「动画 · 童话 · 睡前」→ 童话 / 睡前）
        genres.forEach { addTag(binding.tags, it, teal = false) }
        // 儿童向应用：能进这个库的内容默认都是适龄的，用青色标签说清楚
        addTag(binding.tags, getString(R.string.collection_tag_all_ages), teal = true)
    }

    /**
     * 从合集目录（分季剧自动向上找到剧名层）的 tvshow.nfo 读标签。
     * 不写数据库：文件夹就是数据源，家长改完 nfo 下次打开详情页就生效。
     */
    private suspend fun genreTags(collection: CollectionEntity): List<String> {
        val dir = collection.dirPath?.let(::File)?.takeIf { it.isDirectory } ?: return emptyList()
        val nfo = withContext(Dispatchers.IO) {
            runCatching {
                val dirs = generateSequence(dir) { it.parentFile }.take(5).toList()
                NfoParser.findCollectionNfo(dirs)?.let { NfoParser.parse(it) }
            }.getOrNull()
        } ?: return emptyList()
        val category = collection.category?.trim()
        return nfo.genre.orEmpty()
            .split('·', '/', '／', ',', '，', '|')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != category && it.length <= 6 }
            .distinct()
            .take(2)
    }

    /** 元信息行（稿面 .detail-meta）：集数 / 每集时长 / 完结状态 */
    private fun renderMetaChips() {
        binding.metaRow.removeAllViews()
        val total = episodes.size
        if (total <= 0) return
        addTag(binding.metaRow, getString(R.string.collection_tag_episodes, total), teal = false)
        val minutes = episodes.mapNotNull { it.durationMs.takeIf { d -> d > 0 } }
            .takeIf { it.isNotEmpty() }
            ?.let { it.sum() / it.size / 60_000L }
        if (minutes != null && minutes > 0) {
            addTag(
                binding.metaRow,
                getString(R.string.collection_tag_minutes, minutes.toInt()),
                teal = false
            )
        }
        val finished = episodes.count { it.finished }
        if (finished >= total) {
            addTag(binding.metaRow, getString(R.string.collection_tag_done), teal = true)
        }
    }

    /** 标签胶囊：高度 / 字号 / 左右内边距整体放大 1.3 倍，和全应用字号保持一致 */
    private fun addTag(row: LinearLayout, label: String, teal: Boolean) {
        val chip = TextView(this).apply {
            text = label
            textSize = 18f
            includeFontPadding = false
            gravity = Gravity.CENTER
            minWidth = 0
            setPadding(dp(21), 0, dp(21), 0)
            background = ContextCompat.getDrawable(
                this@EpisodesActivity,
                if (teal) R.drawable.bg_detail_tag_teal else R.drawable.bg_detail_tag
            )
            setTextColor(
                ContextCompat.getColor(
                    this@EpisodesActivity,
                    if (teal) R.color.safe else R.color.text_2
                )
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                resources.getDimensionPixelSize(R.dimen.ep_tag_h)
            ).apply { marginEnd = dp(16) }
        }
        row.addView(chip)
    }

    /**
     * hero 里的「上次看到 第 N 集 · 还剩 M 分钟」+ 640×8 进度条。
     * 没有进度就整块收起来，标题和简介自己占满高度。
     */
    private fun renderHeroProgress() {
        val resume = episodes.firstOrNull { it.positionMs > 5_000L && !it.finished }
        if (resume == null || resume.durationMs <= 0L) {
            binding.heroProgress.isVisible = false
            return
        }
        binding.heroProgress.isVisible = true
        val remainMin = ((resume.durationMs - resume.positionMs) / 60_000L).coerceAtLeast(1L)
        val episode = resume.episode ?: 0
        binding.heroProgressText.text = if (episode > 0) {
            getString(R.string.collection_progress_episode, episode, remainMin)
        } else {
            getString(R.string.collection_progress_remain, remainMin)
        }
        binding.heroBar.max = 1000
        binding.heroBar.progress =
            (resume.positionMs * 1000 / resume.durationMs).toInt().coerceIn(0, 1000)
    }

    private fun updateMeta() {
        // 选集行：这一季的集数与进度；季标签行：整部剧的规模。两处各说一件事
        binding.meta.text = seasonMeta
        binding.seriesMeta.text = seriesMeta
    }

    /** 整部剧的集数与已看数，和当前季的进度分开算，meta 行两段并排 */
    private fun refreshSeriesMeta() {
        if (seriesTitle == null || seasons.isEmpty()) {
            seriesMeta = ""
            updateMeta()
            return
        }
        lifecycleScope.launch {
            val (total, _) = ServiceLocator.repository.seriesCounts(seasons.map { it.id })
            // 全剧这一行只说规模：进度已经在季那句里，两处都写「已看」只会重复
            seriesMeta = "全剧 ${seasons.size} 季 $total 集"
            updateMeta()
        }
    }

    // ---------- 季标签 ----------

    private fun renderSeasonBar() {
        binding.seasonBar.removeAllViews()
        seasonChips.clear()

        // 只有一季就不出现这一行：一个孤零零的「第 1 季」只会占掉一行高度
        if (seasons.size < 2) {
            binding.seasonRow.isVisible = false
            return
        }
        binding.seasonRow.isVisible = true

        seasons.forEach { season ->
            val chip = TextView(this).apply {
                text = season.season?.let { "第 $it 季" } ?: season.title
                textSize = 21f
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(dp(31), 0, dp(31), 0)
                minHeight = resources.getDimensionPixelSize(R.dimen.ep_season_chip_h)
                minWidth = 0
                // 比首页分类胶囊更重的选中态：琥珀实心 + 深色字
                background = ContextCompat.getDrawable(this@EpisodesActivity, R.drawable.bg_season_chip)
                isFocusable = true
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    resources.getDimensionPixelSize(R.dimen.ep_season_chip_h)
                ).apply { marginEnd = dp(12) }
            }
            chip.isSelected = season.id == collectionId
            paintSeasonChip(chip)
            chip.setOnClickListener { switchSeason(season) }
            // 不做缩放：52 高的胶囊一放大就落在半像素上，2px 白描边会糊成 1px。
            // 焦点靠白描边 + 光晕 + 琥珀底表达，够清楚了。
            FocusFx.attach(chip, scale = 1f) { hasFocus ->
                paintSeasonChip(chip)
                // 焦点走到哪一季就换到哪一季：遥控器只需要左右按，不用再按 OK
                if (hasFocus) switchSeason(season)
            }
            seasonChips += season.id to chip
            binding.seasonBar.addView(chip)
        }
    }

    private fun paintSeasonChip(chip: TextView) {
        val focused = chip.hasFocus()
        // 选中 / 聚焦都是琥珀实心底，文字必须反过来用深色，白字在橙底上糊成一片
        val onAccent = focused || chip.isSelected
        chip.setTextColor(
            ContextCompat.getColor(
                this,
                if (onAccent) R.color.text_on_accent else R.color.text_secondary
            )
        )
        chip.setTypeface(null, if (onAccent) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun switchSeason(season: CollectionEntity) {
        if (season.id == collectionId && episodesJob != null) return
        collectionId = season.id
        seasonChips.forEach { (id, chip) ->
            chip.isSelected = id == season.id
            paintSeasonChip(chip)
        }
        // 焦点停在季标签上，列表刷新不抢焦点
        loadCollection()
        observeEpisodes()
    }

    private fun seasonChipOf(id: Long): TextView? =
        seasonChips.firstOrNull { it.first == id }?.second

    private fun isInSeasonBar(): Boolean =
        seasonChips.any { it.second.hasFocus() }

    private fun focusSelectedSeasonChip() {
        val chip = seasonChipOf(collectionId) ?: seasonChips.firstOrNull()?.second ?: return
        chip.requestFocus()
    }

    // ---------- 主按钮与收藏 ----------

    /**
     * 主按钮文案：有进度就写「继续播放 · 第 N 集」，没有就写「从头播放」。
     *
     * 进度门槛取 5 秒：刚点开就退出的记录不该被当成「上次看到这里」。
     */
    private fun updateHeroButton() {
        val resume = episodes.firstOrNull { it.positionMs > 5_000L && !it.finished }
        resumeEpisode = resume
        // 稿面这颗键只写「继续播放」——第几集在 hero 的进度行里已经说了，
        // 按钮上再写一遍就成了同一句话出现两次
        binding.btnPlay.text = if (resume == null) {
            getString(R.string.episodes_play_start)
        } else {
            getString(R.string.episodes_play_resume)
        }
        // 已经有进度时，主按钮是「继续播放」，旁边补一颗「从头播放」；
        // 没进度时主按钮本身就是「从头播放」，再放一颗就重了
        binding.btnRestart.isVisible = resume != null
    }

    private fun playFromStart() {
        val target = episodes.firstOrNull()
        if (target == null) {
            toast(getString(R.string.episodes_no_episode))
            return
        }
        openPlayer(target)
    }

    private fun playFromHero() {
        val target = resumeEpisode ?: episodes.firstOrNull()
        if (target == null) {
            toast(getString(R.string.episodes_no_episode))
            return
        }
        openPlayer(target)
    }

    private fun toggleFavorite() {
        val next = !favorite
        lifecycleScope.launch {
            runCatching { ServiceLocator.repository.setFavorite(collectionId, next) }
                .onFailure { return@launch }
            favorite = next
            renderFavorite()
            toast(getString(if (next) R.string.episodes_fav_added else R.string.episodes_fav_removed))
        }
    }

    private fun renderFavorite() {
        binding.btnFav.setCompoundDrawablesWithIntrinsicBounds(
            if (favorite) R.drawable.ic_heart_filled else R.drawable.ic_heart,
            0, 0, 0
        )
        binding.btnFav.setText(
            if (favorite) R.string.episodes_favorited else R.string.episodes_favorite
        )
    }

    private fun openPlayer(item: MediaItemEntity) {
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_MEDIA_ID, item.id)
                // 带上合集 id：一集播完自动接下一集，不退回列表
                .putExtra(PlayerActivity.EXTRA_COLLECTION_ID, collectionId)
        )
    }

    // ---------- 遥控器焦点 ----------
    /*
     * 这台小米固件上，从 RecyclerView 里按上键无法自动跳到上方的按钮区
     * （FocusFinder 找不到候选，按键直接被丢弃）。这里显式接管边界方向键，
     * 只在自己处理不了时才交回系统。
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) restoreInitialFocus()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            userInteracted = true
            // 焦点意外落到根容器时，统一送回操作行，避免按方向键被固件甩到返回键
            if (binding.root.isFocused) {
                binding.btnPlay.requestFocus()
                return true
            }
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    // 已经在操作行：上键不再让 FocusFinder 跳到左上角返回键，稳定留在当前按钮
                    if (isInButtonRow()) return true
                    val focused = binding.grid.findFocus()
                    if (focused != null && isTopRow(focused)) {
                        // 有季标签时先回到季标签（视觉上就贴在列表上方），再往上才是按钮
                        if (seasonChips.isNotEmpty()) focusSelectedSeasonChip()
                        else binding.btnPlay.requestFocus()
                        return true
                    }
                    if (isInSeasonBar()) {
                        binding.btnPlay.requestFocus()
                        return true
                    }
                }

                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (isInButtonRow()) {
                        if (seasonChips.isNotEmpty()) focusSelectedSeasonChip() else focusFirstItem()
                        return true
                    }
                    if (isInSeasonBar()) {
                        focusFirstItem()
                        return true
                    }
                }

                /*
                 * 季标签的左右必须自己接管。
                 *
                 * 这台小米固件的 FocusFinder 在横向 ScrollView 里找右邻时会挑到上方的按钮行
                 * （「设置合集封面」），表现为按右键焦点往上跳、季切不动。这里直接按顺序取邻居。
                 */
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (isInSeasonBar()) {
                        moveSeasonFocus(-1)
                        return true
                    }
                    if (isInButtonRow()) {
                        moveHeroFocus(-1)
                        return true
                    }
                    // 首列再往左没有邻居，默认搜索会跑去左上角的返回键 —— 直接吃掉
                    if (isAtColumnEdge(-1)) return true
                }

                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (isInSeasonBar()) {
                        moveSeasonFocus(1)
                        return true
                    }
                    if (isInButtonRow()) {
                        moveHeroFocus(1)
                        return true
                    }
                    // 末列往右同理：默认搜索会跳到上方按钮行，很突兀
                    if (isAtColumnEdge(1)) return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** 季标签内左右移动；换到哪一季由 chip 的 focus 回调负责加载 */
    private fun moveSeasonFocus(delta: Int) {
        val index = seasonChips.indexOfFirst { it.second.hasFocus() }
        if (index < 0) return
        val target = (index + delta).coerceIn(0, seasonChips.lastIndex)
        if (target == index) return
        seasonChips[target].second.requestFocus()
    }

    /**
     * 焦点是否已经顶到网格的列边界。
     *
     * 网格只处理「列内移动」，越界的方向键直接吃掉：
     * 这台固件的 FocusFinder 在末列按右键会挑中上方操作行的按钮，
     * 在首列按左键会挑中返回键 —— 都是离得很远、完全不符合预期的跳转。
     *
     * @param delta -1 表示往左，1 表示往右
     */
    private fun isAtColumnEdge(delta: Int): Boolean {
        val focused = binding.grid.findFocus() ?: return false
        val position = binding.grid.getChildAdapterPosition(focused)
        if (position == RecyclerView.NO_POSITION) return false
        val span = (binding.grid.layoutManager as? GridLayoutManager)?.spanCount ?: 1
        val column = position % span
        return if (delta < 0) column == 0 else column == span - 1 || position + 1 >= episodes.size
    }

    private fun isTopRow(focused: View): Boolean {
        val position = binding.grid.getChildAdapterPosition(focused)
        if (position == RecyclerView.NO_POSITION) return true
        val span = (binding.grid.layoutManager as? GridLayoutManager)?.spanCount ?: 1
        return position < span
    }

    private fun isInButtonRow(): Boolean =
        binding.btnPlay.hasFocus() || binding.btnRestart.hasFocus() || binding.btnFav.hasFocus()

    /** 操作行里可见的按钮，按从左到右顺序；跳过「从头播放」未显示的情况 */
    private fun heroButtons(): List<View> = buildList {
        add(binding.btnPlay)
        if (binding.btnRestart.isVisible) add(binding.btnRestart)
        add(binding.btnFav)
    }

    /** 操作行左右自己接管，不依赖固件 FocusFinder（它经常把焦点甩到季标签或返回键） */
    private fun moveHeroFocus(delta: Int) {
        val buttons = heroButtons()
        val index = buttons.indexOfFirst { it.hasFocus() }
        if (index < 0) return
        val target = (index + delta).coerceIn(0, buttons.lastIndex)
        if (target != index) buttons[target].requestFocus()
    }

    private fun focusFirstItem() {
        val lm = binding.grid.layoutManager
        val position = (lm as? LinearLayoutManager)?.findFirstVisibleItemPosition() ?: 0
        binding.grid.post {
            binding.grid.findViewHolderForAdapterPosition(position)?.itemView?.requestFocus()
        }
    }

    // ---------- 封面设置 ----------

    /** 当前获得焦点的那一集；没有焦点时退回第一集 */
    private fun currentTarget(): MediaItemEntity? {
        val focusedView = binding.grid.findFocus()
        if (focusedView != null) {
            val position = binding.grid.getChildAdapterPosition(focusedView)
            if (position != RecyclerView.NO_POSITION) {
                episodes.getOrNull(position)?.let { return it }
            }
        }
        return focused ?: episodes.firstOrNull()
    }

    /** 头部按钮：设置合集封面，取当前聚焦集作为取图来源 */
    private fun showCoverMenuForCollection() {
        val item = currentTarget()
        if (item == null) {
            toast("还没有可用的剧集")
            return
        }

        val labels = mutableListOf(getString(R.string.cover_from_frames, item.displayTitle))
        val actions = mutableListOf<() -> Unit>({ pickFrame(item) { dest -> applyCover(dest, item, toCollection = true) } })

        val images = CoverHelper.localImages(File(item.filePath).parentFile)
        if (images.isNotEmpty()) {
            labels += getString(R.string.cover_from_local_images, images.size)
            actions += { pickLocalImage(item) { dest -> applyCover(dest, item, toCollection = true) } }
        }
        if (!item.posterPath.isNullOrBlank()) {
            labels += getString(R.string.cover_from_current_episode)
            actions += { copyCurrentPoster(item, toCollection = true) }
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.cover_dialog_title_collection)
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 长按某一集 */
    private fun showEpisodeMenu(item: MediaItemEntity) {
        focused = item
        val labels = arrayOf(
            getString(R.string.episode_menu_cover),
            getString(R.string.episode_menu_set_collection),
            getString(R.string.episodes_menu_view)
        )
        AlertDialog.Builder(this)
            .setTitle(item.displayTitle)
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> showEpisodeCoverMenu(item)
                    1 -> copyCurrentPoster(item, toCollection = true)
                    2 -> toggleViewMode()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showEpisodeCoverMenu(item: MediaItemEntity) {
        val labels = mutableListOf(getString(R.string.cover_from_frames, item.displayTitle))
        val actions = mutableListOf<() -> Unit>({ pickFrame(item) { dest -> applyCover(dest, item, toCollection = false) } })

        val images = CoverHelper.localImages(File(item.filePath).parentFile)
        if (images.isNotEmpty()) {
            labels += getString(R.string.cover_from_local_images, images.size)
            actions += { pickLocalImage(item) { dest -> applyCover(dest, item, toCollection = false) } }
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.cover_dialog_title_episode)
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 列出一组时间点的画面供选择 */
    private fun pickFrame(item: MediaItemEntity, onPicked: (File) -> Unit) {
        val video = File(item.filePath)
        if (!video.exists()) {
            toast("文件不存在，请检查 U 盘")
            return
        }

        val duration = item.durationMs
        val points: List<Long> = if (duration > 0L) {
            CoverHelper.SAMPLE_RATIOS.map { (duration * it).toLong() }
        } else {
            listOf(0L, 60_000L, 180_000L, 300_000L, 600_000L, 900_000L)
        }
        val labels = points.map { Formats.clock(it) }.toTypedArray()
        val fixed = points

        AlertDialog.Builder(this)
            .setTitle(R.string.cover_pick_frame)
            .setItems(labels) { _, which ->
                toast("正在截取画面…")
                lifecycleScope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        val dest = CoverHelper.customPosterFile(applicationContext)
                        CoverHelper.extractFrame(video, fixed[which], dest).takeIf { it }?.let { dest }
                    }
                    if (ok != null) onPicked(ok) else toast("截取失败，换个时间点试试")
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun pickLocalImage(item: MediaItemEntity, onPicked: (File) -> Unit) {
        val images = CoverHelper.localImages(File(item.filePath).parentFile)
        if (images.isEmpty()) {
            toast("该目录下没有图片")
            return
        }
        val names = images.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.cover_pick_image)
            .setItems(names) { _, which ->
                val source = images[which]
                lifecycleScope.launch {
                    val dest = withContext(Dispatchers.IO) {
                        val out = CoverHelper.customPosterFile(applicationContext)
                        if (CoverHelper.importImage(source, out)) out else null
                    }
                    if (dest != null) onPicked(dest) else toast("图片读取失败")
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 把选好的临时图片落到最终位置并写库；合集封面还会回写 poster.jpg 到媒体文件夹 */
    private fun applyCover(temp: File, item: MediaItemEntity, toCollection: Boolean) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    if (toCollection) {
                        val dest = CoverHelper.collectionPosterFile(applicationContext, collectionId)
                        temp.copyTo(dest, overwrite = true)
                        ServiceLocator.repository.updateCollectionPoster(collectionId, dest.absolutePath)
                        // 封面的家在文件夹：顺手写一份 poster.jpg，重装 / 换设备都不丢
                        ServiceLocator.repository.collection(collectionId)?.dirPath?.let { dir ->
                            runCatching { temp.copyTo(File(dir, "poster.jpg"), overwrite = true) }
                        }
                    } else {
                        val dest = CoverHelper.posterFile(applicationContext, item.id)
                        temp.copyTo(dest, overwrite = true)
                        ServiceLocator.repository.setMediaPoster(item.id, dest.absolutePath)
                    }
                }.isSuccess.also { temp.delete() }
            }
            if (ok) {
                toast(getString(R.string.cover_saved))
                if (toCollection) loadCollection()
            } else {
                toast(getString(R.string.cover_failed))
            }
        }
    }

    private fun copyCurrentPoster(item: MediaItemEntity, toCollection: Boolean) {
        val poster = item.posterPath
        if (poster.isNullOrBlank() || !File(poster).exists()) {
            toast("这一集还没有封面，先截取一张")
            return
        }
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                if (toCollection) {
                    val dest = CoverHelper.collectionPosterFile(applicationContext, collectionId)
                    File(poster).copyTo(dest, overwrite = true)
                    ServiceLocator.repository.updateCollectionPoster(collectionId, dest.absolutePath)
                    ServiceLocator.repository.collection(collectionId)?.dirPath?.let { dir ->
                        runCatching { File(poster).copyTo(File(dir, "poster.jpg"), overwrite = true) }
                    }
                } else {
                    ServiceLocator.repository.setMediaPoster(item.id, poster)
                }
                true
            }
            if (ok) {
                toast(getString(R.string.cover_saved))
                loadCollection()
            }
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onResume() {
        super.onResume()
        loadCollection()
        refreshSeriesMeta()
    }

    override fun onDestroy() {
        episodesJob?.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_COLLECTION_ID = "extra_collection_id"

        /** 从首页系列卡进来时带的剧名；为空则在 [bootstrap] 里从合集自身推断 */
        const val EXTRA_SERIES_TITLE = "extra_series_title"
        private const val VIEW_LIST = 0
        private const val VIEW_CARD = 1
        private const val SPAN_COUNT = 6
    }
}
