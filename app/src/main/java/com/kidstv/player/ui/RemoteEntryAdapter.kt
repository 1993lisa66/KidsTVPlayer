package com.kidstv.player.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.kidstv.player.R
import com.kidstv.player.data.source.RemoteEntry
import com.kidstv.player.databinding.ItemRemoteEntryBinding
import com.kidstv.player.util.Formats

/**
 * 网盘目录浏览列表：目录在上、视频在下，都能点。
 * 条目数量一次就是整目录，直接整表替换即可，不需要 DiffUtil。
 *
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

    fun isEmpty(): Boolean = items.isEmpty()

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
            binding.icon.setImageResource(
                if (entry.isDir) R.drawable.ic_folder else R.drawable.ic_movie
            )
            binding.title.text = entry.name
            binding.meta.text = if (entry.isDir) {
                binding.root.context.getString(R.string.remote_dir_arrow)
            } else {
                Formats.size(entry.size)
            }
        }
    }
}
