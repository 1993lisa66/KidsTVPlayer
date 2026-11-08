package com.kidstv.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.WatchConfig
import com.kidstv.player.data.source.RemoteScanState
import com.kidstv.player.databinding.ActivityParentSettingsBinding
import com.kidstv.player.scan.ScanState
import com.kidstv.player.scan.StorageLocator
import com.kidstv.player.watch.WatchController
import com.kidstv.player.web.LanServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 家长设置（电视端）：只做"选择题"。
 *
 * 遥控器没有数字键也没有软键盘，所以在电视上只保留左右切换的档位；
 * TMDB Key、精确分钟数、媒体路径、分类全部交给局域网网页端（[LanServer]）。
 */
class ParentSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityParentSettingsBinding
    private var authorized = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityParentSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.statusText.text = ""

        renderWebEntry()

        lifecycleScope.launch {
            val changed = ServiceLocator.settings.pinChanged()
            val expected = ServiceLocator.settings.pin()
            PinDialog(
                activity = this@ParentSettingsActivity,
                title = getString(R.string.parent_title),
                expected = expected,
                isDefaultPin = !changed,
                onSuccess = {
                    authorized = true
                    loadSettings()
                }
            ).show()
        }
    }

    /**
     * 这台固件上 ScrollView 内的自动寻焦会跳过中间几行，所以上下键按声明顺序显式串起来。
     * 左右键由 [SelectRow] 自己消费，不会走到这里。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN || event.keyCode == KeyEvent.KEYCODE_DPAD_UP)
        ) {
            val index = fieldOrder.indexOfFirst { it.hasFocus() }
            if (index >= 0) {
                val next = if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) index + 1 else index - 1
                if (next in fieldOrder.indices) {
                    fieldOrder[next].requestFocus()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private val fieldOrder: List<View>
        get() = listOf(
            binding.rowSession, binding.rowExtra,
            binding.rowCooldown, binding.rowDifficulty,
            binding.btnRescan, binding.btnScrape, binding.btnRescrapeAll,
            binding.btnImportKey, binding.btnReset, binding.btnHub
        )

    /** 网页地址可能比界面晚几十毫秒就绪（服务在 IO 线程启动），轮询几次 */
    private fun renderWebEntry() {
        lifecycleScope.launch {
            var url: String? = null
            for (i in 0 until 10) {
                url = LanServer.address()
                if (url != null) break
                delay(300)
            }
            val code = ServiceLocator.settings.lanCode()
            binding.webUrl.text = url ?: "未启动，请重新打开应用"
            binding.webCode.text = getString(R.string.parent_web_code, code)
        }
    }

    private fun loadSettings() {
        lifecycleScope.launch {
            val config = ServiceLocator.settings.config()

            bindNumberRow(
                binding.rowSession, getString(R.string.parent_session),
                SESSION_OPTIONS, config.sessionMinutes
            ) { "$it 分钟" }

            bindNumberRow(
                binding.rowExtra, getString(R.string.parent_extra),
                EXTRA_OPTIONS, config.extraMinutes
            ) { if (it == 0) "同本轮" else "+$it 分钟" }

            bindNumberRow(
                binding.rowCooldown, getString(R.string.parent_cooldown),
                COOLDOWN_OPTIONS, config.cooldownSec
            ) { if (it == 0) "立即出题" else "$it 秒" }

            bindNumberRow(
                binding.rowDifficulty, getString(R.string.parent_difficulty),
                DIFFICULTY_OPTIONS, config.difficulty
            ) { difficultyLabel(it) }

            binding.rowSession.onValueChanged = { persistRows() }
            binding.rowExtra.onValueChanged = { persistRows() }
            binding.rowCooldown.onValueChanged = { persistRows() }
            binding.rowDifficulty.onValueChanged = { persistRows() }

            binding.btnRescan.setOnClickListener { rescan() }
            binding.btnScrape.setOnClickListener { scrape() }
            binding.btnRescrapeAll.setOnClickListener { rescrapeAll() }
            binding.btnImportKey.setOnClickListener { importKeyFromUsb() }
            binding.btnReset.setOnClickListener { resetToday() }
            binding.btnSyncAlist.setOnClickListener { syncAlist() }
            // 网盘+直播合并入口：家长设置本身已在 PIN 门后，这里不再二次验证
            binding.btnHub.setOnClickListener {
                startActivity(
                    Intent(this@ParentSettingsActivity, HubActivity::class.java)
                        .putExtra(HubActivity.EXTRA_TAB, HubActivity.TAB_CLOUD)
                )
            }

            refreshUsage()
            renderAlistStatus()
            binding.rowSession.requestFocus()
        }

        observeWork()
    }

    private fun bindNumberRow(
        row: SelectRow,
        label: String,
        base: List<Int>,
        current: Int,
        format: (Int) -> String
    ) {
        val (values, index) = row.optionsWithCurrent(base, current)
        row.setLabel(label)
        row.setSelection(values.map(format), index)
        // 实际数值挂在 tag 上，读的时候不受显示文案影响
        row.tag = values
    }

    private fun rowValue(row: SelectRow): Int {
        @Suppress("UNCHECKED_CAST")
        val values = row.tag as? List<Int> ?: return 0
        return values.getOrElse(row.selectedIndex) { values.firstOrNull() ?: 0 }
    }

    /** 改完立即落库，避免家长改完忘了"保存" */
    private fun persistRows() {
        lifecycleScope.launch {
            val settings = ServiceLocator.settings
            val updated = WatchConfig(
                sessionMinutes = rowValue(binding.rowSession).coerceIn(1, 240),
                cooldownSec = rowValue(binding.rowCooldown).coerceIn(0, 600),
                difficulty = rowValue(binding.rowDifficulty).coerceIn(1, 3),
                extraMinutes = rowValue(binding.rowExtra).coerceIn(0, 120)
            )
            settings.saveConfig(updated)
            WatchController.applyConfig(settings.config(), settings.counters())
            refreshUsage()
            binding.statusText.text = getString(R.string.parent_saved)
        }
    }

    private fun difficultyLabel(value: Int): String = when (value) {
        1 -> "简单"
        3 -> "困难"
        else -> "中等"
    }

    /** 今日已看只做统计（不再有每日上限），本轮已看决定下一次熄屏 */
    private fun refreshUsage() {
        lifecycleScope.launch {
            val config = ServiceLocator.settings.config()
            val counters = ServiceLocator.settings.counters()
            binding.usageValue.text = buildString {
                append("今日已看 ${counters.dailyTotalSec / 60} 分钟（仅统计，不限制）")
                append("\n本轮已看 ${counters.accumulatedSec / 60} / ${config.sessionMinutes} 分钟")
            }
        }
    }

    private fun importKeyFromUsb() {
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                StorageLocator.findMountRoots().firstNotNullOfOrNull { root ->
                    val candidates = listOf(
                        File(root, "tmdb_key.txt"),
                        File(root, "TMDB_KEY.txt"),
                        File(File(root, "tmdb"), "key.txt")
                    )
                    candidates.firstOrNull { it.isFile }?.let { it to it.readLines() }
                }
            }
            if (found == null) {
                toast(getString(R.string.parent_import_missing))
                return@launch
            }
            val (file, lines) = found
            val key = lines.getOrNull(0)?.trim().orEmpty()
            val proxy = lines.getOrNull(1)?.trim().orEmpty()
            if (key.isBlank()) {
                toast(getString(R.string.parent_import_missing))
                return@launch
            }
            ServiceLocator.settings.saveTmdb(key, proxy)
            toast(getString(R.string.parent_import_ok, file.absolutePath))
        }
    }

    private fun resetToday() {
        lifecycleScope.launch {
            val settings = ServiceLocator.settings
            val counters = settings.counters()
            settings.saveCounters(
                counters.copy(
                    accumulatedSec = 0L,
                    dailyTotalSec = 0L,
                    dayKey = settings.todayKey()
                )
            )
            WatchController.applyConfig(settings.config(), settings.counters())
            WatchController.clearRest()
            refreshUsage()
            toast(getString(R.string.parent_reset_done))
        }
    }

    private fun rescrapeAll() {
        ServiceLocator.scraper.scrapeAsync(force = true)
        binding.statusText.text = getString(R.string.parent_rescrape_started)
    }

    private fun observeWork() {
        lifecycleScope.launch {
            ServiceLocator.scanner.state.collect { state ->
                binding.statusText.text = when (state) {
                    is ScanState.Scanning -> "${getString(R.string.status_scanning)} (${state.scanned})"
                    is ScanState.Done -> buildString {
                        append("扫描完成：${state.found} 个文件")
                        if (state.skipped > 0) append("，跳过 ${state.skipped} 个无法读取的")
                    }
                    is ScanState.NoStorage -> getString(R.string.status_no_usb)
                    is ScanState.Failed -> "扫描失败：${state.message}"
                    ScanState.Idle -> binding.statusText.text ?: ""
                }
            }
        }
        lifecycleScope.launch {
            ServiceLocator.remoteScanner.state.collect { state ->
                when (state) {
                    is RemoteScanState.Scanning ->
                        binding.statusText.text =
                            getString(R.string.parent_remote_syncing_count, state.dirs, state.files)
                    is RemoteScanState.Done -> {
                        binding.statusText.text = buildString {
                            append(getString(R.string.parent_remote_sync_done, state.found))
                            if (state.added > 0) append("，新增 ${state.added} 个")
                            if (state.covers > 0) append("，封面 ${state.covers} 张")
                        }
                        // 同步完条目数变了，刷新一下状态栏
                        renderAlistStatus()
                    }
                    is RemoteScanState.Failed ->
                        binding.statusText.text = getString(R.string.parent_remote_sync_failed, state.message)
                    RemoteScanState.Idle -> Unit
                }
            }
        }
        lifecycleScope.launch {
            ServiceLocator.scraper.progress.collect { progress ->
                if (progress.running) {
                    binding.statusText.text = "生成封面 ${progress.done}/${progress.total}：${progress.current}"
                } else if (progress.total > 0) {
                    binding.statusText.text = "封面生成完成：${progress.total} 条"
                }
            }
        }
    }

    private fun rescan() {
        ServiceLocator.scanner.scanAsync()
        ServiceLocator.scraper.scrapeAsync()
        binding.statusText.text = getString(R.string.status_scanning)
    }

    private fun scrape() {
        ServiceLocator.scraper.scrapeAsync()
        binding.statusText.text = "开始生成封面…"
    }

    /**
     * 网盘配置状态。
     *
     * 地址和账号在网页端改（电视上输密码太痛苦），这里只显示状态和同步结果；
     * 同步按钮必须留在电视上——家长坐在电视前发现「网盘里没更新」时，
     * 不该还要去开手机。
     */
    private fun renderAlistStatus() {
        lifecycleScope.launch {
            val source = ServiceLocator.settings.source()
            val synced = ServiceLocator.repository.countRemote()
            val kind = source.kind.label
            binding.alistStatus.text = when {
                source.baseUrl.isBlank() -> getString(R.string.parent_remote_idle)
                !source.enabled -> getString(R.string.parent_remote_off)
                synced > 0 -> getString(R.string.parent_remote_synced, kind, source.baseUrl, synced)
                else -> getString(R.string.parent_remote_not_synced, kind, source.baseUrl)
            }
        }
    }

    /** 手动触发网盘同步：递归扫一遍配置的根目录，把视频并进媒体库 */
    private fun syncAlist() {
        lifecycleScope.launch {
            val source = ServiceLocator.settings.source()
            if (!source.usable) {
                binding.statusText.text = getString(R.string.parent_remote_sync_need_config)
                return@launch
            }
            ServiceLocator.remoteScanner.scanAsync()
            binding.statusText.text = getString(R.string.parent_remote_syncing)
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private val SESSION_OPTIONS = listOf(15, 20, 30, 45, 60, 90)

        private val EXTRA_OPTIONS = listOf(0, 10, 15, 20, 30)
        private val COOLDOWN_OPTIONS = listOf(0, 10, 30, 60)
        private val DIFFICULTY_OPTIONS = listOf(1, 2, 3)
    }
}
