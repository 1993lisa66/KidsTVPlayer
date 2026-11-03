package com.kidstv.player.ui

import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.db.MediaItemEntity
import com.kidstv.player.databinding.ActivityEpisodesBinding
import kotlinx.coroutines.launch
import java.io.File

/**
 * 合集详情：海报 + 简介 + 集数列表。
 */
class EpisodesActivity : AppCompatActivity() {

    private lateinit var binding: ActivityEpisodesBinding
    private val adapter = EpisodeAdapter { openPlayer(it) }
    private var collectionId = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEpisodesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        collectionId = intent.getLongExtra(EXTRA_COLLECTION_ID, 0L)
        if (collectionId == 0L) {
            finish()
            return
        }

        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = adapter
        binding.list.addItemDecoration(object : RecyclerView.ItemDecoration() {
            private val gap = resources.getDimensionPixelSize(R.dimen.list_gap)
            override fun getItemOffsets(
                outRect: Rect,
                view: View,
                parent: RecyclerView,
                state: RecyclerView.State
            ) {
                outRect.bottom = gap
            }
        })

        loadCollection()
        observeEpisodes()
    }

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
                    .override(264, 396)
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
                adapter.submitList(list)
                val total = list.size
                val watched = list.count { it.positionMs > 5_000L }
                binding.meta.text = "$total 集 · 已看 $watched 集"
                if (total > 0) {
                    binding.list.post { binding.list.getChildAt(0)?.requestFocus() }
                }
            }
        }
    }

    private fun openPlayer(item: MediaItemEntity) {
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_MEDIA_ID, item.id)
        )
    }

    companion object {
        const val EXTRA_COLLECTION_ID = "extra_collection_id"
    }
}
