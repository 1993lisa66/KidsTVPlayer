package com.kidstv.player.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.kidstv.player.R
import com.kidstv.player.data.db.MediaItemEntity
import com.kidstv.player.databinding.ItemEpisodeCardBinding
import com.kidstv.player.util.Formats

/**
 * 集数卡片样式：显示封面、集号角标、已看进度。
 * 无封面时回落到占位图（刮削未完成时不会白块）。
 */
class EpisodeCardAdapter(
    private val onClick: (MediaItemEntity) -> Unit,
    private val onLongClick: (MediaItemEntity) -> Unit
) : ListAdapter<MediaItemEntity, EpisodeCardAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemEpisodeCardBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding, onClick, onLongClick)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(getItem(position), position)
    }

    class VH(
        private val binding: ItemEpisodeCardBinding,
        private val onClick: (MediaItemEntity) -> Unit,
        private val onLongClick: (MediaItemEntity) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: MediaItemEntity, position: Int) {
            val label = Formats.episodeLabel(item.season, item.episode)
                .ifBlank { "${position + 1}" }
            binding.title.text = item.displayTitle

            // 角标只保留「集号 / 已看完」：不再用「看到这里」文案占住封面左上角，
            // 正在观看的状态由底部进度条表达，视觉更干净。
            binding.badge.text = if (item.finished) {
                binding.root.context.getString(R.string.episode_badge_finished)
            } else {
                label
            }
            binding.badge.setBackgroundResource(R.drawable.bg_ep_badge)
            binding.badge.setTextColor(
                ContextCompat.getColor(
                    binding.root.context,
                    if (item.finished) R.color.safe else R.color.text_2
                )
            )

            // 与首页同一套加载策略：同图不重解、无动画，避免写库重绑时封面闪占位底色
            loadPoster(binding.poster, item.posterPath)

            val inProgress = !item.finished && item.positionMs > 5_000L
            binding.progress.isVisible = inProgress
            if (inProgress && item.durationMs > 0L) {
                binding.progress.max = 1000
                binding.progress.progress =
                    (item.positionMs * 1000 / item.durationMs).toInt().coerceIn(0, 1000)
            }

            binding.root.setOnClickListener { onClick(item) }
            binding.root.setOnLongClickListener {
                onLongClick(item)
                true
            }
            FocusFx.attach(binding.root)
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<MediaItemEntity>() {
            override fun areItemsTheSame(oldItem: MediaItemEntity, newItem: MediaItemEntity) =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: MediaItemEntity, newItem: MediaItemEntity) =
                oldItem == newItem
        }
    }
}
