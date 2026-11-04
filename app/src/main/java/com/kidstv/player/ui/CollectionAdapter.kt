package com.kidstv.player.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.kidstv.player.R
import com.kidstv.player.data.db.CollectionWithCount
import com.kidstv.player.data.db.ResumeItem
import com.kidstv.player.databinding.ItemCollectionBinding
import com.kidstv.player.databinding.ItemResumeBinding
import com.kidstv.player.util.Formats
import java.io.File

/**
 * 海报墙的条目：第一张可能是「继续观看」，其余是合集或（分季剧折叠成的）系列。
 * 三种卡共用同一套外框与文字排版，只是续播卡多了角标和进度。
 */
sealed class HomeItem {
    data class Resume(val item: ResumeItem) : HomeItem()

    data class Collection(val item: CollectionWithCount) : HomeItem()

    /**
     * 一部剧的所有季折叠成的一张卡。
     *
     * 季仍然是独立的合集（封面 / 进度 / 分类都挂在季上），这里只是展示层的聚合，
     * 点进去再选季。
     */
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
}

/**
 * 海报墙适配器。焦点放大 + 高亮边框，1.5GB 机型上刻意用固定解码尺寸。
 */
class CollectionAdapter(
    private val onCollection: (CollectionWithCount) -> Unit,
    private val onSeries: (HomeItem.Series) -> Unit,
    private val onResume: (ResumeItem) -> Unit
) : ListAdapter<HomeItem, RecyclerView.ViewHolder>(DIFF) {

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is HomeItem.Resume -> TYPE_RESUME
        else -> TYPE_COLLECTION
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_RESUME) {
            ResumeVH(ItemResumeBinding.inflate(inflater, parent, false), onResume)
        } else {
            VH(ItemCollectionBinding.inflate(inflater, parent, false), onCollection, onSeries)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val entry = getItem(position)) {
            is HomeItem.Resume -> (holder as ResumeVH).bind(entry.item)
            is HomeItem.Collection -> (holder as VH).bind(entry)
            is HomeItem.Series -> (holder as VH).bind(entry)
        }
    }

    /**
     * 首屏取焦点的兜底通道。
     *
     * DiffUtil 是异步的，MainActivity 在数据回来那一刻 post 出去找 position 0 的 ViewHolder
     * 经常还拿不到（列表还没 attach），重试几次就放弃了，随后系统默认寻焦会随手挑一张卡，
     * 并把列表滚过去。这里在 position 0 真正 attach 的瞬间接管一次，超时（3 秒）作废，
     * 避免后续用户自己移动焦点时又被抢回去。
     */
    private var focusFirstUntil = 0L

    fun requestFocusOnFirstItem(timeoutMs: Long = 3000L) {
        focusFirstUntil = System.currentTimeMillis() + timeoutMs
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (System.currentTimeMillis() > focusFirstUntil) return
        if (holder.bindingAdapterPosition != 0) return
        focusFirstUntil = 0L
        holder.itemView.post {
            val current = holder.bindingAdapterPosition
            if (current == 0 && !holder.itemView.hasFocus()) holder.itemView.requestFocus()
        }
    }

    /** 合集卡 / 系列卡：封面 + 标题 + 集数 */
    class VH(
        private val binding: ItemCollectionBinding,
        private val onCollection: (CollectionWithCount) -> Unit,
        private val onSeries: (HomeItem.Series) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: HomeItem) {
            val context = binding.root.context
            when (item) {
                is HomeItem.Collection -> {
                    binding.title.text = item.item.collection.title.ifBlank {
                        context.getString(R.string.unknown_collection)
                    }
                    binding.subtitle.text = "${item.item.itemCount} 集"
                    loadPoster(binding.poster, item.item.collection.posterPath)
                    binding.root.setOnClickListener { onCollection(item.item) }
                }

                is HomeItem.Series -> {
                    val seasons = item.seasons.size
                    binding.title.text = item.title
                    // 「10 季 · 262 集」：一眼看出这是一整部剧而不是一季
                    binding.subtitle.text = "$seasons 季 · ${item.episodeCount} 集"
                    loadPoster(binding.poster, item.poster)
                    binding.root.setOnClickListener { onSeries(item) }
                }

                is HomeItem.Resume -> return
            }
            binding.root.onFocusChangeListener = focusScale(binding.root)
        }
    }

    /** 继续观看卡：和合集卡同款，封面多角标与进度条 */
    class ResumeVH(
        private val binding: ItemResumeBinding,
        private val onClick: (ResumeItem) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ResumeItem) {
            val context = binding.root.context
            val media = item.media
            binding.title.text = media.displayTitle

            val duration = media.durationMs
            binding.subtitle.text = if (duration > 0) {
                context.getString(
                    R.string.resume_time,
                    Formats.clock(media.positionMs),
                    Formats.clock(duration)
                )
            } else {
                context.getString(R.string.resume_time_simple, Formats.clock(media.positionMs))
            }
            binding.progress.progress =
                if (duration > 0) ((media.positionMs * 100) / duration).toInt().coerceIn(0, 100) else 0

            // 分集封面优先，没有就用合集封面
            loadPoster(
                binding.poster,
                listOfNotNull(media.posterPath, item.collectionPoster)
                    .firstOrNull { it.isNotBlank() && File(it).exists() }
            )

            binding.root.setOnClickListener { onClick(item) }
            binding.root.onFocusChangeListener = focusScale(binding.root)
        }
    }

    companion object {
        private const val TYPE_RESUME = 0
        private const val TYPE_COLLECTION = 1

        /**
         * 封面加载。
         *
         * 刮削阶段每写一次库 Room 就重新 emit 一次，DiffUtil 发现 posterPath 变了就 rebind，
         * 而默认的 placeholder 会先把已显示的图换回占位底色，解码完再贴回去——首页第一张卡
         * 于是反复"闪一下"。这里两处规避：
         *   1. 同一路径 + 同一 mtime 直接跳过，不重新请求也不动现有画面；
         *   2. 不用 placeholder / error（空态由布局里的 bg_poster 背景兜底），
         *      旧图会一直留到新图解码完成，交接是无感的。
         * mtime 参与 key，是为了家长在电视上换了封面（路径不变、文件被覆盖）时能刷新。
         */
        fun loadPoster(view: ImageView, path: String?) {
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

        /** 两种卡同一套聚焦反馈：放大 + 抬升，保证观感一致 */
        private fun focusScale(view: View): View.OnFocusChangeListener =
            View.OnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.07f else 1f
                v.animate().scaleX(scale).scaleY(scale).setDuration(130).start()
                v.elevation = if (hasFocus) 16f else 0f
            }

        private val DIFF = object : DiffUtil.ItemCallback<HomeItem>() {
            override fun areItemsTheSame(oldItem: HomeItem, newItem: HomeItem): Boolean = when {
                oldItem is HomeItem.Resume && newItem is HomeItem.Resume ->
                    oldItem.item.media.id == newItem.item.media.id

                oldItem is HomeItem.Collection && newItem is HomeItem.Collection ->
                    oldItem.item.collection.id == newItem.item.collection.id

                oldItem is HomeItem.Series && newItem is HomeItem.Series ->
                    oldItem.title == newItem.title

                else -> false
            }

            override fun areContentsTheSame(oldItem: HomeItem, newItem: HomeItem): Boolean =
                oldItem == newItem
        }
    }
}
