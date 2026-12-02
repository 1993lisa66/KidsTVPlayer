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
import com.kidstv.player.data.db.ResumeItem
import com.kidstv.player.databinding.ItemHistoryBinding
import com.kidstv.player.databinding.ItemHistoryGroupBinding
import com.kidstv.player.util.Formats
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * 历史页的一行：要么是「今天 / 昨天 / 更早」分组标题，要么是一条播放记录。
 *
 * 分组标题也进列表（而不是在 RecyclerView 外面拼三个子列表），
 * 这样滚动、回收、焦点搜索都由同一个 LinearLayoutManager 管，
 * 不会出现「三块列表各自滚、滚到接缝就卡住」。
 */
sealed class HistoryRow {
    data class Group(val label: String) : HistoryRow()

    data class Entry(val item: ResumeItem) : HistoryRow()
}

/**
 * 播放历史列表（PS-07）。
 *
 * 和首页「继续观看」不同，这里不过滤已看完的：历史要回答的是「我看过什么」，
 * 一集看完了也应该留个痕迹，只是进度条拉满、文案换成「已看完」。
 *
 * 行内有两个可聚焦点：整行（OK 继续播放）与右侧删除键（OK 删这一条）。
 * 左右键在两者之间移动，上下键交给 RecyclerView 的焦点搜索 ——
 * 行是整宽控件，下一行的中心正好在正下方，按键会落回「行」而不是「删除键」。
 */
class HistoryAdapter(
    private val onOpen: (ResumeItem) -> Unit,
    private val onDelete: (ResumeItem) -> Unit
) : ListAdapter<HistoryRow, RecyclerView.ViewHolder>(DIFF) {

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is HistoryRow.Group -> TYPE_GROUP
        else -> TYPE_ENTRY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_GROUP) {
            GroupVH(ItemHistoryGroupBinding.inflate(inflater, parent, false))
        } else {
            EntryVH(ItemHistoryBinding.inflate(inflater, parent, false), onOpen, onDelete)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is HistoryRow.Group -> (holder as GroupVH).bind(row, position == 0)
            is HistoryRow.Entry -> (holder as EntryVH).bind(row.item)
        }
    }

    /** 只统计真正的记录条数，不含分组标题 */
    val entryCount: Int
        get() = currentList.count { it is HistoryRow.Entry }

    /** 第一条记录的位置（用于默认焦点），空列表返回 -1 */
    fun firstEntryPosition(): Int =
        currentList.indexOfFirst { it is HistoryRow.Entry }

    companion object {
        private const val TYPE_GROUP = 0
        private const val TYPE_ENTRY = 1

        private val DIFF = object : DiffUtil.ItemCallback<HistoryRow>() {
            override fun areItemsTheSame(oldItem: HistoryRow, newItem: HistoryRow): Boolean =
                when {
                    oldItem is HistoryRow.Group && newItem is HistoryRow.Group ->
                        oldItem.label == newItem.label

                    oldItem is HistoryRow.Entry && newItem is HistoryRow.Entry ->
                        oldItem.item.media.id == newItem.item.media.id

                    else -> false
                }

            override fun areContentsTheSame(oldItem: HistoryRow, newItem: HistoryRow): Boolean =
                oldItem == newItem
        }
    }

    /** 分组标题：首组不带上间距（稿面第一组紧贴列表顶） */
    class GroupVH(private val binding: ItemHistoryGroupBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(group: HistoryRow.Group, first: Boolean) {
            binding.root.text = group.label
            val params = binding.root.layoutParams as? RecyclerView.LayoutParams ?: return
            val top = if (first) 0 else binding.root.resources
                .getDimensionPixelSize(R.dimen.hi_group_top)
            if (params.topMargin != top) {
                params.topMargin = top
                binding.root.layoutParams = params
            }
        }
    }

    class EntryVH(
        private val binding: ItemHistoryBinding,
        private val onOpen: (ResumeItem) -> Unit,
        private val onDelete: (ResumeItem) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ResumeItem) {
            val context = binding.root.context
            val media = item.media

            // 标题照稿面写成「合集名 · 第 N 集」——一行读完，不用再分主副标题
            val parts = ArrayList<String>(2)
            item.collectionTitle?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
            Formats.episodeLabel(media.season, media.episode)
                .takeIf { it.isNotBlank() }
                ?.let { parts.add(it) }
            binding.title.text = if (parts.isEmpty()) media.displayTitle else parts.joinToString(" · ")

            val duration = media.durationMs
            val finished = media.finished
            binding.meta.text = when {
                finished -> context.getString(R.string.history_finished)
                duration > 0 -> context.getString(
                    R.string.history_seen,
                    Formats.clock(media.positionMs),
                    Formats.clock(duration)
                )

                else -> context.getString(
                    R.string.history_seen_simple,
                    Formats.clock(media.positionMs)
                )
            }
            binding.progress.progress = when {
                finished -> 100
                duration > 0 -> ((media.positionMs * 100) / duration).toInt().coerceIn(0, 100)
                else -> 0
            }

            binding.playedAt.text = relativeTime(media.lastPlayedAt)

            loadPoster(
                binding.poster,
                listOfNotNull(media.posterPath, item.collectionPoster)
                    .firstOrNull { it.isNotBlank() && File(it).exists() }
            )

            binding.root.setOnClickListener { onOpen(item) }
            // 遥控器长按 OK 仍然可以删（老习惯保留），主要入口是右侧删除键
            binding.root.setOnLongClickListener {
                onDelete(item)
                true
            }
            binding.delete.setOnClickListener { onDelete(item) }

            // 整行不缩放：放大行会把相邻行挤变形，也会让 2dp 描边落进半像素网格
            FocusFx.attach(binding.root, scale = 1f)
            FocusFx.attach(binding.delete, scale = 1f)
        }

        /** 1.5GB 机型上固定解码尺寸，避免大图把内存顶满 */
        private fun loadPoster(view: ImageView, path: String?) {
            if (path.isNullOrBlank()) {
                view.setImageDrawable(null)
                return
            }
            Glide.with(view)
                .load(File(path))
                .centerCrop()
                .override(280, 136)
                .dontAnimate()
                .placeholder(R.drawable.bg_history_thumb)
                .error(R.drawable.bg_history_thumb)
                .into(view)
        }

        /** 「今天 19:20」「昨天 07:05」「11 月 6 日」——孩子看得懂的说法 */
        private fun relativeTime(at: Long): String {
            if (at <= 0L) return ""
            val context = binding.root.context
            return runCatching {
                val zone = ZoneId.systemDefault()
                val then = Instant.ofEpochMilli(at).atZone(zone)
                val days = ChronoUnit.DAYS.between(
                    then.toLocalDate(),
                    java.time.LocalDate.now(zone)
                )
                val clock = then.format(DateTimeFormatter.ofPattern("HH:mm"))
                when {
                    days <= 0L -> context.getString(R.string.history_today, clock)
                    days == 1L -> context.getString(R.string.history_yesterday, clock)
                    else -> then.format(DateTimeFormatter.ofPattern("M月d日"))
                }
            }.getOrDefault("")
        }
    }
}
