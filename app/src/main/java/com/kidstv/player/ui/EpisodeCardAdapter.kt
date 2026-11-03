package com.kidstv.player.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.kidstv.player.R
import com.kidstv.player.data.db.MediaItemEntity
import com.kidstv.player.databinding.ItemEpisodeCardBinding
import com.kidstv.player.util.Formats
import java.io.File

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
            binding.badge.text = label
            binding.badge.isVisible = true
            binding.title.text = item.displayTitle

            val posterPath = item.posterPath
            if (!posterPath.isNullOrBlank() && File(posterPath).exists()) {
                Glide.with(binding.poster)
                    .load(File(posterPath))
                    .centerCrop()
                    .override(368, 208)
                    .placeholder(R.drawable.bg_poster)
                    .error(R.drawable.bg_poster)
                    .into(binding.poster)
            } else {
                Glide.with(binding.poster).clear(binding.poster)
                binding.poster.setImageResource(R.drawable.bg_poster)
            }

            val watched = item.positionMs > 5_000L
            binding.progress.isVisible = watched
            if (watched) {
                binding.progress.text = if (item.durationMs > 0L) {
                    "${Formats.clock(item.positionMs)} / ${Formats.clock(item.durationMs)}"
                } else {
                    "已看到 ${Formats.clock(item.positionMs)}"
                }
            }

            binding.root.setOnClickListener { onClick(item) }
            binding.root.setOnLongClickListener {
                onLongClick(item)
                true
            }
            binding.root.onFocusChangeListener = View.OnFocusChangeListener { view, hasFocus ->
                val scale = if (hasFocus) 1.06f else 1f
                view.animate().scaleX(scale).scaleY(scale).setDuration(110).start()
                view.elevation = if (hasFocus) 16f else 0f
            }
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
