package com.kidstv.player.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.kidstv.player.R
import com.kidstv.player.data.source.RemoteEntry
import com.kidstv.player.databinding.ItemRemoteEntryBinding
import com.kidstv.player.util.Formats

/**
 * 网盘目录列表：一行一个条目，和历史页同一套行高 / 缩略图 / 焦点态。
 *
 * 目录与视频用**图标**区分（`ic_folder` / `ic_movie`），不靠底色；
 * 视频有缩略图就用缩略图，没有才回落影片图标。
 *
 * 条目数量一次就是整目录，直接整表替换即可，不需要 DiffUtil。
 * 数据来源是 [RemoteEntry]，与协议无关（Alist / WebDAV 都行）。
 */
class RemoteEntryAdapter(
    private val onClick: (RemoteEntry) -> Unit
) : RecyclerView.Adapter<RemoteEntryAdapter.VH>() {

    private val items = ArrayList<RemoteEntry>()

    fun submit(entries: List<RemoteEntry>) {
        items.clear()
        items.addAll(entries)
        notifyDataSetChanged()
    }

    /** 首个视频条目的下标；没有视频就退回 0（全目录也是能聚焦的） */
    fun firstVideoPosition(): Int =
        items.indexOfFirst { !it.isDir }.takeIf { it >= 0 } ?: 0

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemRemoteEntryBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val entry = items[position]
        holder.bind(entry)
        holder.itemView.setOnClickListener { onClick(entry) }
    }

    class VH(private val binding: ItemRemoteEntryBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(entry: RemoteEntry) {
            val context = binding.root.context

            // 目录：文件夹图标，不加载缩略图
            if (entry.isDir) {
                binding.thumb.visibility = View.GONE
                Glide.with(binding.thumb).clear(binding.thumb)

                binding.icon.visibility = View.VISIBLE
                binding.icon.setImageResource(R.drawable.ic_folder)
                binding.icon.setColorFilter(context.getColor(R.color.brand))
            } else {
                // 服务端给了缩略图才显示；加载失败留在影片图标上，不留白块
                val thumbUrl = entry.thumb
                if (thumbUrl.isNullOrBlank()) {
                    binding.thumb.visibility = View.GONE
                    Glide.with(binding.thumb).clear(binding.thumb)
                    binding.icon.visibility = View.VISIBLE
                    binding.icon.setImageResource(R.drawable.ic_movie)
                    binding.icon.setColorFilter(context.getColor(R.color.text_2))
                } else {
                    binding.thumb.visibility = View.VISIBLE
                    binding.icon.visibility = View.GONE
                    Glide.with(binding.thumb)
                        .load(thumbUrl)
                        .centerCrop()
                        .override(280, 136)
                        .into(binding.thumb)
                }
            }

            binding.title.text = entry.name
            binding.meta.text = if (entry.isDir) {
                context.getString(R.string.remote_dir_arrow)
            } else {
                Formats.size(entry.size)
            }
        }
    }
}
