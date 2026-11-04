package com.kidstv.player.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.kidstv.player.data.db.MediaItemEntity
import com.kidstv.player.databinding.ItemEpisodeBinding
import com.kidstv.player.util.Formats

/**
 * 集数列表样式。显示季集号、标题、已看进度。
 * 长按 OK 可设置单集封面 / 设为合集封面。
 */
class EpisodeAdapter(
    private val onClick: (MediaItemEntity) -> Unit,
    private val onLongClick: (MediaItemEntity) -> Unit
) : ListAdapter<MediaItemEntity, EpisodeAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemEpisodeBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding, onClick, onLongClick)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(getItem(position), position)
    }

    class VH(
        private val binding: ItemEpisodeBinding,
        private val onClick: (MediaItemEntity) -> Unit,
        private val onLongClick: (MediaItemEntity) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: MediaItemEntity, position: Int) {
            val label = Formats.episodeLabel(item.season, item.episode)
            binding.index.text = label.ifBlank { "${position + 1}" }
            binding.title.text = item.displayTitle

            binding.progress.text = when {
                item.finished -> "已看完"
                item.positionMs > 5_000L && item.durationMs > 0L ->
                    "${Formats.clock(item.positionMs)} / ${Formats.clock(item.durationMs)}"

                item.positionMs > 5_000L -> "已看到 ${Formats.clock(item.positionMs)}"
                else -> ""
            }

            binding.root.setOnClickListener { onClick(item) }
            binding.root.setOnLongClickListener {
                onLongClick(item)
                true
            }
            binding.root.onFocusChangeListener = View.OnFocusChangeListener { view, hasFocus ->
                view.animate().scaleX(if (hasFocus) 1.02f else 1f)
                    .scaleY(if (hasFocus) 1.02f else 1f)
                    .setDuration(110)
                    .start()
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
