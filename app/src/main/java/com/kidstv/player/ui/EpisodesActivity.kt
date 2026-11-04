package com.kidstv.player.ui

import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.db.MediaItemEntity
import com.kidstv.player.databinding.ActivityEpisodesBinding
import com.kidstv.player.scrape.CoverHelper
import com.kidstv.player.util.Formats
import com.kidstv.player.util.GridSpacingItemDecoration
import com.kidstv.player.util.NaturalOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 合集详情：海报 + 简介 + 集数（列表 / 卡片两种样式，可切换）。
 *
 * 封面设置入口：
 *   - 头部「设置封面」作用于合集封面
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

        loadCollection()
        observeEpisodes()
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
            binding.title.text = collection.title.ifBlank { getString(R.string.unknown_collection) }
            binding.overview.text = collection.overview.orEmpty()

            val poster = collection.posterPath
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
        lifecycleScope.launch {
            ServiceLocator.repository.observeEpisodes(collectionId).collect { list ->
                // 数据库按 season/episode 排，刮削改写过集号时会乱；改按文件名自然序，
                // 这样「列表顺序」和「自动连播顺序」永远一致（01 → 02 → … → 46）
                episodes = list.sortedWith(NaturalOrder.byFileName)
                submit()
                val total = episodes.size
                // 看完的集进度已被归一成 0，靠 finished 一起统计，否则「已看 N 集」会凭空变少
                val watched = episodes.count { it.positionMs > 5_000L || it.finished }
                binding.meta.text = "$total 集 · 已看 $watched 集"

                // 只在首次加载时定位焦点。之前每次数据库变更（刮削写库很频繁）都会把
                // 焦点抢回第一集，导致按上键永远离不开列表。
                if (!initialFocusDone && total > 0) {
                    initialFocusDone = true
                    binding.grid.post { binding.grid.getChildAt(0)?.requestFocus() }
                }
            }
        }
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
                        binding.btnView.requestFocus()
                        return true
                    }
                }

                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (isInButtonRow()) {
                        focusFirstItem()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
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

    override fun onResume() {
        super.onResume()
        loadCollection()
    }

    companion object {
        const val EXTRA_COLLECTION_ID = "extra_collection_id"
        private const val VIEW_LIST = 0
        private const val VIEW_CARD = 1
        private const val SPAN_COUNT = 4
    }
}
