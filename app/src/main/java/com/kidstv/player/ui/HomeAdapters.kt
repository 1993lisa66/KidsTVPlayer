package com.kidstv.player.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.kidstv.player.R
import com.kidstv.player.data.db.CollectionWithCount
import com.kidstv.player.data.db.ResumeItem
import com.kidstv.player.databinding.ItemHomeAllFilmsBinding
import com.kidstv.player.databinding.ItemHomeContinueBinding
import com.kidstv.player.databinding.ItemHomePosterBinding
import com.kidstv.player.util.Formats
import java.io.File

/**
 * 首页推荐区条目。
 *
 * 分季剧的每一季仍是独立合集，这里只是展示层把同剧多季折成一张卡。
 */
sealed class HomeItem {
    data class Collection(val item: CollectionWithCount) : HomeItem()

    data class Series(
        val title: String,
        val seasons: List<CollectionWithCount>
    ) : HomeItem() {
        val episodeCount: Int get() = seasons.sumOf { it.itemCount }

        val poster: String?
            get() = seasons.asSequence()
                .mapNotNull { it.collection.posterPath?.takeIf { p -> p.isNotBlank() } }
                .firstOrNull()

        /** 默认进入哪一季：优先第一季，季号缺失时退回列表第一条 */
        val firstSeason: CollectionWithCount
            get() = seasons.minByOrNull { it.collection.season ?: Int.MAX_VALUE } ?: seasons.first()
    }

    /**
     * 收藏模式末尾的「全部影片」入口。
     * 收藏存在时首页只摆收藏，这张卡是回到完整片库的唯一出口。
     */
    data class AllFilms(val count: Int) : HomeItem()
}

/**
 * 首页两排卡片的适配器（PS-01）。
 *
 * 和旧的海报墙不同，这里一排只有一种卡：
 *  · 上排「继续观看」5 张 16:9，信息全部压在画面里（集号角标 + 标题 + 进度）；
 *  · 下排「为你推荐」6 张 2:3，合集名常显在底部渐变上。
 * 分成两个 adapter 而不是一个多类型列表，是因为两排的滚动、焦点出口、
 * 数据来源都独立（上排是播放记录，下排是合集），混在一起反而要处处判断 position。
 */
class HomeContinueAdapter(
    private val onClick: (ResumeItem) -> Unit
) : ListAdapter<ResumeItem, HomeContinueAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(
        ItemHomeContinueBinding.inflate(LayoutInflater.from(parent.context), parent, false),
        onClick
    )

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

    class VH(
        private val binding: ItemHomeContinueBinding,
        private val onClick: (ResumeItem) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ResumeItem) {
            val media = item.media
            // 稿面上卡名是「这部片叫什么」，集号放在左上角标里
            binding.title.text = item.collectionTitle?.takeIf { it.isNotBlank() }
                ?: media.displayTitle

            val label = episodeBadge(item)
            binding.badge.isVisible = label.isNotEmpty()
            binding.badge.text = label

            val duration = media.durationMs
            binding.progress.isVisible = duration > 0
            binding.progress.progress =
                if (duration > 0) ((media.positionMs * 100) / duration).toInt().coerceIn(0, 100) else 0

            loadCover(
                binding.poster,
                listOfNotNull(media.posterPath, item.collectionPoster)
                    .firstOrNull { it.isNotBlank() && File(it).exists() },
                640,
                360
            )
            binding.root.setOnClickListener { onClick(item) }
            FocusFx.attach(binding.root)
        }

        private fun episodeBadge(item: ResumeItem): String {
            val season = item.media.season
            val episode = item.media.episode
            return when {
                season != null && season > 1 && episode != null ->
                    binding.root.context.getString(R.string.home_episode_badge_season, season, episode)

                episode != null ->
                    binding.root.context.getString(R.string.home_episode_badge, episode)

                else -> ""
            }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<ResumeItem>() {
            override fun areItemsTheSame(oldItem: ResumeItem, newItem: ResumeItem) =
                oldItem.media.id == newItem.media.id

            override fun areContentsTheSame(oldItem: ResumeItem, newItem: ResumeItem) =
                oldItem == newItem
        }
    }
}

/**
 * 推荐区：280×420 竖版海报，合集名常显在底部渐变上。
 */
class HomePosterAdapter(
    private val onCollection: (CollectionWithCount) -> Unit,
    private val onSeries: (HomeItem.Series) -> Unit,
    private val onAllFilms: () -> Unit
) : ListAdapter<HomeItem, RecyclerView.ViewHolder>(DIFF) {

    /**
     * 分类页的网格模式：卡片宽度交给 GridLayoutManager 按列宽分配，
     * 高度用 [R.dimen.home_grid_card_h]。横滚模式则完全按 XML 里的 280×420 走。
     *
     * 切换时必须重建 VH（宽度写在 layoutParams 上，复用旧 VH 会保留旧尺寸），
     * 由 MainActivity 在换 LayoutManager 时重设 adapter 触发。
     */
    private var gridMode = false

    fun setGridMode(enabled: Boolean) {
        gridMode = enabled
    }

    override fun getItemViewType(position: Int): Int =
        if (getItem(position) is HomeItem.AllFilms) TYPE_ALL_FILMS else TYPE_POSTER

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        if (viewType == TYPE_ALL_FILMS) {
            val binding = ItemHomeAllFilmsBinding.inflate(inflater, parent, false)
            applyCardSize(binding.root, parent)
            return AllFilmsVH(binding, onAllFilms)
        }
        val binding = ItemHomePosterBinding.inflate(inflater, parent, false)
        applyCardSize(binding.root, parent)
        return PosterVH(binding, onCollection, onSeries)
    }

    private fun applyCardSize(root: View, parent: ViewGroup) {
        if (!gridMode) return
        root.layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            parent.context.resources.getDimensionPixelSize(R.dimen.home_grid_card_h)
        )
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val item = getItem(position)
        when (holder) {
            is PosterVH -> holder.bind(item)
            is AllFilmsVH -> holder.bind(item)
        }
    }

    class PosterVH(
        private val binding: ItemHomePosterBinding,
        private val onCollection: (CollectionWithCount) -> Unit,
        private val onSeries: (HomeItem.Series) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: HomeItem) {
            when (item) {
                is HomeItem.Collection -> {
                    // 分季剧的 collection.title 是季目录名（「第1季」），卡片上要显示剧名
                    binding.title.text = item.item.collection.displayTitle.ifBlank {
                        binding.root.context.getString(R.string.unknown_collection)
                    }
                    loadCover(binding.poster, item.item.collection.posterPath, 560, 840)
                    binding.root.setOnClickListener { onCollection(item.item) }
                }

                is HomeItem.Series -> {
                    binding.title.text = item.title
                    loadCover(binding.poster, item.poster, 560, 840)
                    binding.root.setOnClickListener { onSeries(item) }
                }

                is HomeItem.AllFilms -> Unit
            }
            // 合集名常显：以前是聚焦才淡入，一排卡光有图没有名字，家长认不出是哪部片。
            // 现在焦点只负责 1.04 放大 + 金色描边，文字一直在。
            FocusFx.attach(binding.root)
        }
    }

    class AllFilmsVH(
        private val binding: ItemHomeAllFilmsBinding,
        private val onAllFilms: () -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: HomeItem) {
            val count = (item as? HomeItem.AllFilms)?.count ?: 0
            binding.count.text =
                binding.root.context.getString(R.string.home_all_films_count, count)
            binding.root.setOnClickListener { onAllFilms() }
            FocusFx.attach(binding.root)
        }
    }

    companion object {
        private const val TYPE_POSTER = 0
        private const val TYPE_ALL_FILMS = 1

        private val DIFF = object : DiffUtil.ItemCallback<HomeItem>() {
            override fun areItemsTheSame(oldItem: HomeItem, newItem: HomeItem): Boolean = when {
                oldItem is HomeItem.Collection && newItem is HomeItem.Collection ->
                    oldItem.item.collection.id == newItem.item.collection.id

                oldItem is HomeItem.Series && newItem is HomeItem.Series ->
                    oldItem.title == newItem.title

                oldItem is HomeItem.AllFilms && newItem is HomeItem.AllFilms -> true

                else -> false
            }

            override fun areContentsTheSame(oldItem: HomeItem, newItem: HomeItem) =
                oldItem == newItem
        }
    }
}

/**
 * 封面加载：同一路径 + 同一 mtime 直接跳过，避免刮削写库时整排封面反复闪。
 * 与详情页 [loadPoster] 同一套策略，只是解码尺寸按新卡片给。
 */
private fun loadCover(view: ImageView, path: String?, width: Int, height: Int) {
    val key = path?.takeIf { it.isNotBlank() && File(it).exists() }
        ?.let { "$it|${File(it).lastModified()}" }
        ?: ""
    if (view.tag == key) return
    view.tag = key
    if (key.isEmpty()) {
        Glide.with(view).clear(view)
        return
    }
    Glide.with(view)
        .load(File(path!!))
        .centerCrop()
        .override(width, height)
        .dontAnimate()
        .into(view)
}

/**
 * 详情页 / 页面共用的本地封面加载。
 *
 * 同图不重解、无动画：刮削写库导致 rebind 时，已有封面不会闪回占位底色。
 */
internal fun loadPoster(view: ImageView, path: String?) {
    val key = path?.takeIf { it.isNotBlank() && File(it).exists() }
        ?.let { "$it|${File(it).lastModified()}" }
        ?: ""
    if (view.tag == key) return
    view.tag = key
    if (key.isEmpty()) {
        Glide.with(view).clear(view)
        return
    }
    Glide.with(view)
        .load(File(path!!))
        .centerCrop()
        .override(400, 224)
        .dontAnimate()
        .into(view)
}

/** 分区头右侧那行小字：「5 部 · 按上次观看时间排序」 */
internal fun View.setTextOrGone(text: CharSequence?) {
    if (text.isNullOrBlank()) {
        isVisible = false
    } else {
        isVisible = true
        if (this is android.widget.TextView) this.text = text
    }
}

/**
 * 横向列表的条目间距：给除最后一张外的每张卡右侧留 24px（稿面 gap 24）。
 * 用 ItemDecoration 而不是 item margin，最后一张不会多出一截空白，
 * 滚到末尾时正好与右安全区 48 对齐。
 */
class RailSpacingDecoration(private val spacing: Int) : RecyclerView.ItemDecoration() {
    override fun getItemOffsets(
        outRect: android.graphics.Rect,
        view: View,
        parent: RecyclerView,
        state: RecyclerView.State
    ) {
        val position = parent.getChildAdapterPosition(view)
        val last = (parent.adapter?.itemCount ?: 0) - 1
        outRect.right = if (position == last) 0 else spacing
    }
}

/**
 * 网格模式的条目间距：列间距靠每格的 right，行间距靠每格的 bottom，
 * 最后一列 / 最后一行不再补，避免右侧和底部多出一截空白。
 *
 * 不用 item 的 margin：RecyclerView 的 GridLayoutManager 计算 span 宽度时会把
 * ItemDecoration 的 offset 一起算进去，用 margin 则会让实际列宽与 span 对不上，
 * 7 列会挤出第 8 列只放得下半个卡片的空当。
 */
class GridSpacingDecoration(
    private val spanCount: Int,
    private val gap: Int
) : RecyclerView.ItemDecoration() {
    override fun getItemOffsets(
        outRect: android.graphics.Rect,
        view: View,
        parent: RecyclerView,
        state: RecyclerView.State
    ) {
        val position = parent.getChildAdapterPosition(view)
        if (position == RecyclerView.NO_POSITION) return
        val column = position % spanCount
        val count = parent.adapter?.itemCount ?: 0
        outRect.right = if (column == spanCount - 1) 0 else gap
        val isLastRow = position + spanCount >= count
        outRect.bottom = if (isLastRow) 0 else gap
    }
}
