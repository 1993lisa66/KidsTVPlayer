package com.kidstv.player.ui

import android.content.Intent
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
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
import com.kidstv.player.scrape.CoverHelper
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
class EpisodesActivity : AppCompatActivity() {

    private lateinit var binding: ActivityEpisodesBinding
    private val listAdapter = EpisodeAdapter({ openPlayer(it) }, { showEpisodeMenu(it) })
    private val cardAdapter = EpisodeCardAdapter({ openPlayer(it) }, { showEpisodeMenu(it) })

    private var collectionId = 0L
    private var viewMode = VIEW_LIST
    private var episodes: List<MediaItemEntity> = emptyList()
    private var focused: MediaItemEntity? = null
    private var decoration: RecyclerView.ItemDecoration? = null
    private var initialFocusDone = false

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEpisodesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        collectionId = intent.getLongExtra(EXTRA_COLLECTION_ID, 0L)
        if (collectionId == 0L) {
            finish()
            return
        }

        binding.btnView.setOnClickListener { toggleViewMode() }
        binding.btnCover.setOnClickListener { showCoverMenuForCollection() }
        binding.btnRescan.setOnClickListener {
            ServiceLocator.scraper.scrapeCollectionAsync(collectionId)
            toast(getString(R.string.episodes_rescrape_started))
        }

        // 与首页同理：刮削写库会反复 submitList，条目 change 动画会让封面淡出淡入
        binding.grid.itemAnimator = null

        lifecycleScope.launch {
            viewMode = ServiceLocator.settings.episodeView()
            applyViewMode()
        }

        bootstrap()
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
            GridSpacingItemDecoration(
                resources.getDimensionPixelSize(R.dimen.card_spacing), SPAN_COUNT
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

        binding.btnView.text = if (grid) {
            getString(R.string.episodes_switch_to_list)
        } else {
            getString(R.string.episodes_switch_to_card)
        }

        submit()
    }

    private fun toggleViewMode() {
        viewMode = if (viewMode == VIEW_CARD) VIEW_LIST else VIEW_CARD
        lifecycleScope.launch { ServiceLocator.settings.setEpisodeView(viewMode) }
        applyViewMode()

        // 必须把焦点留在按钮上：切换对话框/适配器的瞬间若把焦点交给列表项，
        // 同一次按键的 ACTION_UP 会落到列表项上，直接误触发播放。
        binding.btnView.post { binding.btnView.requestFocus() }
    }

    private fun submit() {
        if (viewMode == VIEW_CARD) cardAdapter.submitList(episodes) else listAdapter.submitList(episodes)
    }

    // ---------- 数据 ----------

    private fun loadCollection() {
        lifecycleScope.launch {
            val collection = ServiceLocator.repository.collection(collectionId) ?: return@launch
            // 分季剧显示剧名（不是「第3季」），季号已经由下面的季标签表达了
            binding.title.text = seriesTitle
                ?: collection.title.ifBlank { getString(R.string.unknown_collection) }
            binding.overview.text = collection.overview.orEmpty()

            val poster = collection.posterPath
            if (poster == loadedPoster) return@launch
            loadedPoster = poster
            if (!poster.isNullOrBlank() && File(poster).exists()) {
                Glide.with(binding.poster)
                    .load(File(poster))
                    .centerCrop()
                    // 和首页海报卡同一比例（16:9），避免同一张封面在两处被裁得不一样
                    .override(416, 234)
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
                val total = episodes.size
                // 看完的集进度已被归一成 0，靠 finished 一起统计，否则「已看 N 集」会凭空变少
                val watched = episodes.count { it.positionMs > 5_000L || it.finished }
                seasonMeta = if (seriesTitle != null) {
                    val label = seasons.firstOrNull { it.id == target }?.seasonLabel.orEmpty()
                    listOf(label, "$total 集", "已看 $watched 集")
                        .filter { it.isNotBlank() }
                        .joinToString(" · ")
                } else {
                    "$total 集 · 已看 $watched 集"
                }
                updateMeta()

                // 只在首次加载时定位焦点。之前每次数据库变更（刮削写库很频繁）都会把
                // 焦点抢回第一集，导致按上键永远离不开列表。
                if (!initialFocusDone && total > 0) {
                    initialFocusDone = true
                    binding.grid.post {
                        // getChildAt(0) 在首次布局没完成时是 null，焦点就留在按钮行上，
                        // 孩子得自己按几下才能进列表；ViewHolder 查询能等到真正 attach。
                        val holder = binding.grid.findViewHolderForAdapterPosition(0)
                        (holder?.itemView ?: binding.grid.getChildAt(0))?.requestFocus()
                    }
                }
            }
        }
    }

    private fun updateMeta() {
        binding.meta.text = listOf(seasonMeta, seriesMeta)
            .filter { it.isNotBlank() }
            .joinToString("　|　")
    }

    /** 整部剧的集数与已看数，和当前季的进度分开算，meta 行两段并排 */
    private fun refreshSeriesMeta() {
        if (seriesTitle == null || seasons.isEmpty()) {
            seriesMeta = ""
            updateMeta()
            return
        }
        lifecycleScope.launch {
            val (total, watched) = ServiceLocator.repository.seriesCounts(seasons.map { it.id })
            seriesMeta = "全剧 ${seasons.size} 季 $total 集 · 已看 $watched 集"
            updateMeta()
        }
    }

    // ---------- 季标签 ----------

    private fun renderSeasonBar() {
        binding.seasonBar.removeAllViews()
        seasonChips.clear()

        if (seasons.size < 2) {
            binding.seasonScroll.isVisible = false
            return
        }
        binding.seasonScroll.isVisible = true

        seasons.forEach { season ->
            val chip = TextView(this).apply {
                text = season.season?.let { "第 $it 季" } ?: season.title
                textSize = 15f
                gravity = Gravity.CENTER
                setPadding(dp(18), dp(9), dp(18), dp(9))
                // 比首页分类胶囊更重的选中态：琥珀实心 + 深色字
                background = ContextCompat.getDrawable(this@EpisodesActivity, R.drawable.bg_season_chip)
                isFocusable = true
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(12) }
            }
            chip.isSelected = season.id == collectionId
            paintSeasonChip(chip)
            chip.setOnClickListener { switchSeason(season) }
            chip.onFocusChangeListener = View.OnFocusChangeListener { view, hasFocus ->
                view.animate().scaleX(if (hasFocus) 1.06f else 1f)
                    .scaleY(if (hasFocus) 1.06f else 1f).setDuration(110).start()
                paintSeasonChip(view as TextView)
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
        initialFocusDone = true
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
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    val focused = binding.grid.findFocus()
                    if (focused != null && isTopRow(focused)) {
                        // 有季标签时先回到季标签（视觉上就贴在列表上方），再往上才是按钮
                        if (seasonChips.isNotEmpty()) focusSelectedSeasonChip()
                        else binding.btnView.requestFocus()
                        return true
                    }
                    if (isInSeasonBar()) {
                        binding.btnView.requestFocus()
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
                }

                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (isInSeasonBar()) {
                        moveSeasonFocus(1)
                        return true
                    }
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

    private fun isTopRow(focused: View): Boolean {
        val position = binding.grid.getChildAdapterPosition(focused)
        if (position == RecyclerView.NO_POSITION) return true
        val span = (binding.grid.layoutManager as? GridLayoutManager)?.spanCount ?: 1
        return position < span
    }

    private fun isInButtonRow(): Boolean =
        binding.btnView.hasFocus() || binding.btnCover.hasFocus() || binding.btnRescan.hasFocus()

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
            getString(R.string.episode_menu_rescrape)
        )
        AlertDialog.Builder(this)
            .setTitle(item.displayTitle)
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> showEpisodeCoverMenu(item)
                    1 -> copyCurrentPoster(item, toCollection = true)
                    2 -> {
                        ServiceLocator.scraper.scrapeCollectionAsync(collectionId)
                        toast(getString(R.string.episodes_rescrape_started))
                    }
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
                        val dest = ServiceLocator.scraper.posterFile(System.currentTimeMillis())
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
                        val out = ServiceLocator.scraper.posterFile(System.currentTimeMillis())
                        if (CoverHelper.importImage(source, out)) out else null
                    }
                    if (dest != null) onPicked(dest) else toast("图片读取失败")
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 把选好的临时图片落到最终位置并写库 */
    private fun applyCover(temp: File, item: MediaItemEntity, toCollection: Boolean) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    if (toCollection) {
                        val dest = ServiceLocator.scraper.collectionPosterFile(collectionId)
                        temp.copyTo(dest, overwrite = true)
                        ServiceLocator.repository.updateCollectionPoster(collectionId, dest.absolutePath)
                    } else {
                        val dest = ServiceLocator.scraper.posterFile(item.id)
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
                    val dest = ServiceLocator.scraper.collectionPosterFile(collectionId)
                    File(poster).copyTo(dest, overwrite = true)
                    ServiceLocator.repository.updateCollectionPoster(collectionId, dest.absolutePath)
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
        private const val SPAN_COUNT = 4
    }
}
