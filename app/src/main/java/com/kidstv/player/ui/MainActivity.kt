package com.kidstv.player.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.KeyEvent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.db.CollectionWithCount
import com.kidstv.player.databinding.ActivityMainBinding
import com.kidstv.player.scan.ScanState
import com.kidstv.player.util.GridSpacingItemDecoration
import com.kidstv.player.watch.RestReason
import com.kidstv.player.watch.WatchController
import kotlinx.coroutines.launch

/**
 * 海报墙：合集网格 + 扫描状态 + 家长设置入口（长按 MENU）。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val adapter = CollectionAdapter { openCollection(it) }

    private var collectionCount = 0
    private var scanState: ScanState = ScanState.Idle
    private var scannedOnce = false

    private val permissionLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) scanIfEmpty()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.grid.layoutManager = GridLayoutManager(this, 4)
        binding.grid.adapter = adapter
        binding.grid.isFocusable = false
        binding.grid.addItemDecoration(
            GridSpacingItemDecoration(resources.getDimensionPixelSize(R.dimen.card_spacing), 4)
        )

        ensurePermission()
        observeCollections()
        observeScanState()
        checkLockOnLaunch()
    }

    override fun onResume() {
        super.onResume()
        scanIfEmpty()

        // 休息状态中返回海报墙：立刻把遮罩顶回去，避免儿童在列表页停留
        val rest = WatchController.state.value.restReason
        if (rest != null) {
            startActivity(
                Intent(this, RestOverlayActivity::class.java)
                    .putExtra(RestOverlayActivity.EXTRA_REASON, rest.name)
            )
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_MENU && event.isLongPress) {
            startActivity(Intent(this, ParentSettingsActivity::class.java))
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun ensurePermission() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            permissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun observeCollections() {
        lifecycleScope.launch {
            ServiceLocator.repository.observeCollections().collect { list ->
                collectionCount = list.size
                adapter.submitList(list)
                binding.empty.isVisible = list.isEmpty() && scanState !is ScanState.Scanning
                refreshStatus()

                if (list.isNotEmpty() && currentFocus == null) {
                    binding.grid.post { binding.grid.getChildAt(0)?.requestFocus() }
                }
            }
        }
    }

    private fun observeScanState() {
        lifecycleScope.launch {
            ServiceLocator.scanner.state.collect { state ->
                scanState = state
                binding.empty.isVisible = adapter.itemCount == 0 && state !is ScanState.Scanning
                refreshStatus()
                if (state is ScanState.Done) {
                    scannedOnce = true
                    ServiceLocator.scraper.scrapeAsync()
                }
            }
        }
    }

    private fun refreshStatus() {
        binding.status.text = when (val state = scanState) {
            is ScanState.Scanning -> getString(R.string.status_scanning) + " (${state.scanned})"
            is ScanState.NoStorage -> getString(R.string.status_no_usb)
            is ScanState.Failed -> "扫描失败：${state.message}"
            is ScanState.Done -> "共 $collectionCount 个合集 / ${state.found} 个文件"
            ScanState.Idle -> "共 $collectionCount 个合集"
        }
    }

    private fun scanIfEmpty() {
        if (scannedOnce) return
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return
        ServiceLocator.scanner.scanAsync()
    }

    /** 冷启动即检查每日上限：昨天用超了今天照常，今天用超了直接黑屏 */
    private fun checkLockOnLaunch() {
        lifecycleScope.launch {
            val settings = ServiceLocator.settings
            val counters = settings.rolloverIfNeeded()
            val config = settings.config()
            WatchController.applyConfig(config, counters)

            val limitSec = config.dailySec + counters.dailyBonusMinutes * 60L
            if (config.dailyEnabled && counters.dailyTotalSec >= limitSec) {
                startActivity(
                    Intent(this@MainActivity, RestOverlayActivity::class.java)
                        .putExtra(RestOverlayActivity.EXTRA_REASON, RestReason.DAILY_LIMIT.name)
                )
            }
        }
    }

    private fun openCollection(item: CollectionWithCount) {
        startActivity(
            Intent(this, EpisodesActivity::class.java)
                .putExtra(EpisodesActivity.EXTRA_COLLECTION_ID, item.collection.id)
        )
    }
}
