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
import com.kidstv.player.util.Formats
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * 播放历史列表。
 *
 * 和首页「继续观看」不同，这里不过滤已看完的：历史要回答的是「我看过什么」，
 * 一集看完了也应该留个痕迹，只是角标和进度条换个样子。
 */
class HistoryAdapter(
    private val onOpen: (ResumeItem) -> Unit,
    private val onDelete: (ResumeItem) -> Unit
) : ListAdapter<ResumeItem, HistoryAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(
            ItemHistoryBinding.inflate(LayoutInflater.from(parent.context), parent, false),
            onOpen,
            onDelete
        )

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

    class VH(
        private val binding: ItemHistoryBinding,
        private val onOpen: (ResumeItem) -> Unit,
        private val onDelete: (ResumeItem) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ResumeItem) {
            val context = binding.root.context
            val media = item.media
            binding.title.text = media.displayTitle

            // 副标题：剧名 · S01E05（没有季号就只显示第 N 集）
            val parts = ArrayList<String>(2)
            item.collectionTitle?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
            val season = media.season
            val episode = media.episode
            if (season != null && season > 0 && episode != null && episode > 0) {
                parts.add(String.format("S%02dE%02d", season, episode))
            } else if (episode != null && episode > 0) {
                parts.add(context.getString(R.string.history_episode, episode))
            }
            binding.subtitle.text = parts.joinToString(" · ")
            binding.subtitle.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE

            val duration = media.durationMs
            val finished = media.finished
            binding.finished.visibility = if (finished) View.VISIBLE else View.GONE
            // 卡片只有一行位置放数字：卡片封面上已经有「已看完」角标了，这里不再重复那句话
            binding.meta.text = when {
                finished -> context.getString(R.string.history_replay)
                duration > 0 -> context.getString(
                    R.string.resume_time,
                    Formats.clock(media.positionMs),
                    Formats.clock(duration)
                )

                else -> context.getString(R.string.resume_time_simple, Formats.clock(media.positionMs))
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
            // 遥控器长按 OK 删除：确认弹层自己会处理焦点，这里只负责发起
            binding.root.setOnLongClickListener {
                onDelete(item)
                true
            }
            // 与首页海报墙同一套聚焦反馈：放大 + 抬升
            binding.root.onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.07f else 1f
                v.animate().scaleX(scale).scaleY(scale).setDuration(130).start()
                v.elevation = if (hasFocus) 16f else 0f
            }
        }

        /** 1.5GB 机型上固定解码尺寸，避免大图把内存顶满 */
        private fun loadPoster(view: ImageView, path: String?) {
            val context = view.context
            if (path.isNullOrBlank()) {
                view.setImageResource(R.drawable.bg_poster)
                return
            }
            Glide.with(view)
                .load(File(path))
                .centerCrop()
                .override(400, 224)
                .dontAnimate()
                .placeholder(R.drawable.bg_poster)
                .error(R.drawable.bg_poster)
                .into(view)
        }

        /** 「今天 19:20」「昨天 07:05」「3 天前」——孩子看得懂的说法 */
        private fun relativeTime(at: Long): String {
            if (at <= 0L) return ""
            val context = binding.root.context
            return runCatching {
                val zone = ZoneId.systemDefault()
                val then = Instant.ofEpochMilli(at).atZone(zone)
                val days = ChronoUnit.DAYS.between(then.toLocalDate(), java.time.LocalDate.now(zone))
                val clock = then.format(DateTimeFormatter.ofPattern("HH:mm"))
                when {
                    days <= 0L -> context.getString(R.string.history_today, clock)
                    days == 1L -> context.getString(R.string.history_yesterday, clock)
                    days < 7L -> context.getString(R.string.history_days_ago, days)
                    else -> then.format(DateTimeFormatter.ofPattern("M月d日"))
                }
            }.getOrDefault("")
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<ResumeItem>() {
            override fun areItemsTheSame(oldItem: ResumeItem, newItem: ResumeItem): Boolean =
                oldItem.media.id == newItem.media.id

            override fun areContentsTheSame(oldItem: ResumeItem, newItem: ResumeItem): Boolean =
                oldItem == newItem
        }
    }
}
