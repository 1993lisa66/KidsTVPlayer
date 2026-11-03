package com.kidstv.player.ui

import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.TmdbConfig
import com.kidstv.player.data.WatchConfig
import com.kidstv.player.databinding.ActivityParentSettingsBinding
import com.kidstv.player.scan.ScanState
import com.kidstv.player.scan.StorageLocator
import com.kidstv.player.scrape.TmdbClient
import com.kidstv.player.watch.WatchController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 家长设置：PIN 门禁 + 时长/难度/PIN/Key/目录配置 + 扫描与刮削入口。
 * 所有配置改动立即生效（写 DataStore 并刷新 WatchController）。
 */
class ParentSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityParentSettingsBinding
    private var authorized = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityParentSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.statusText.text = ""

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
     * 这台固件上 ScrollView 内的自动寻焦会跳过中间几行（实测从顶部直接跳到只读路径），
     * 所以上下键按声明顺序显式串起来，遥控器行为才可预测。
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
            binding.sessionInput, binding.dailyInput, binding.cooldownInput, binding.difficultyInput,
            binding.extraInput, binding.pinInput, binding.tmdbKeyInput, binding.proxyInput,
            binding.btnDetect, binding.btnRescan, binding.btnScrape, binding.btnRescrapeAll,
            binding.btnVerify, binding.btnImportKey, binding.btnReset, binding.btnSave
        )

    private fun loadSettings() {
        lifecycleScope.launch {
            val config = ServiceLocator.settings.config()
            val pin = ServiceLocator.settings.pin()
            val tmdb = ServiceLocator.settings.tmdb()
            val roots = ServiceLocator.settings.roots()

            binding.sessionInput.setText(config.sessionMinutes.toString())
            binding.dailyInput.setText(config.dailyMinutes.toString())
            binding.cooldownInput.setText(config.cooldownSec.toString())
            binding.difficultyInput.setText(config.difficulty.toString())
            binding.extraInput.setText(config.extraMinutes.toString())
            binding.pinInput.setText(pin)
            binding.tmdbKeyInput.setText(tmdb.apiKey)
            binding.proxyInput.setText(tmdb.proxyBase)
            binding.rootValue.text = if (roots.isEmpty()) {
                "未设置（将扫描 U 盘根目录）"
            } else {
                roots.joinToString("\n")
            }
            binding.tmdbNote.text = if (tmdb.enabled) {
                "TMDB 已配置"
            } else {
                getString(R.string.parent_tmdb_empty)
            }
            refreshUsage()

            binding.btnSave.setOnClickListener { save() }
            binding.btnDetect.setOnClickListener { detectRoot() }
            binding.btnRescan.setOnClickListener { rescan() }
            binding.btnScrape.setOnClickListener { scrape() }
            binding.btnRescrapeAll.setOnClickListener { rescrapeAll() }
            binding.btnVerify.setOnClickListener { verifyKey() }
            binding.btnImportKey.setOnClickListener { importKeyFromUsb() }
            binding.btnReset.setOnClickListener { resetToday() }

            // 数值项都改成点开遥控器数字面板，否则电视上没有键盘可以改
            attachNumberEditor(binding.sessionInput, R.string.num_session, 1, 240)
            attachNumberEditor(binding.dailyInput, R.string.num_daily, 1, 480)
            attachNumberEditor(binding.cooldownInput, R.string.num_cooldown, 0, 600)
            attachNumberEditor(binding.difficultyInput, R.string.num_difficulty, 1, 3)
            attachNumberEditor(binding.extraInput, R.string.num_extra, 0, 120)
            attachNumberEditor(binding.pinInput, R.string.num_pin, 0, 9999, maxLength = 4) { value ->
                // 密码固定 4 位，补前导零
                val text = value.toString().padStart(4, '0')
                binding.pinInput.text = text
            }

            // 起始焦点直接落在第一个可改的项上，否则焦点会落到只读的路径文本上
            binding.sessionInput.requestFocus()
        }

        observeWork()
    }

    private fun attachNumberEditor(
        view: android.widget.TextView,
        titleRes: Int,
        min: Int,
        max: Int,
        maxLength: Int = 4,
        apply: (Int) -> Unit = { value -> view.text = value.toString() }
    ) {
        view.setOnClickListener {
            val current = view.text.toString().toIntOrNull() ?: min
            NumberInputDialog(
                activity = this,
                title = getString(titleRes),
                initial = current,
                maxLength = maxLength,
                min = min,
                max = max,
                onConfirm = { value ->
                    apply(value)
                    // 直接落库，避免家长改完忘记点保存
                    persistCurrentInputs()
                }
            ).show()
        }
    }

    /** 把当前界面上的值写回配置（不含 TMDB Key，Key 需要点保存） */
    private fun persistCurrentInputs() {
        lifecycleScope.launch {
            val settings = ServiceLocator.settings
            val old = settings.config()
            settings.saveConfig(
                old.copy(
                    sessionMinutes = binding.sessionInput.text.toString().toIntOrNull()
                        ?: old.sessionMinutes,
                    dailyMinutes = binding.dailyInput.text.toString().toIntOrNull()
                        ?: old.dailyMinutes,
                    cooldownSec = binding.cooldownInput.text.toString().toIntOrNull()
                        ?: old.cooldownSec,
                    difficulty = binding.difficultyInput.text.toString().toIntOrNull()
                        ?: old.difficulty,
                    extraMinutes = binding.extraInput.text.toString().toIntOrNull()
                        ?: old.extraMinutes
                )
            )
            val pin = binding.pinInput.text.toString()
            if (pin.length == 4) settings.setPin(pin)

            WatchController.applyConfig(settings.config(), settings.counters())
            refreshUsage()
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
            binding.tmdbKeyInput.setText(key)
            if (proxy.isNotBlank()) binding.proxyInput.setText(proxy)
            ServiceLocator.settings.saveTmdb(key, proxy)
            binding.tmdbNote.text = "TMDB 已配置"
            toast(getString(R.string.parent_import_ok, file.absolutePath))
        }
    }

    /** 今日已看 / 本轮已看，家长据此判断孩子还剩多少时间 */
    private fun refreshUsage() {
        lifecycleScope.launch {
            val config = ServiceLocator.settings.config()
            val counters = ServiceLocator.settings.counters()
            val dailyLimit = config.dailyMinutes + counters.dailyBonusMinutes
            binding.usageValue.text =
                "今日已看 ${counters.dailyTotalSec / 60} / $dailyLimit 分钟" +
                    "（豁免 +${counters.dailyBonusMinutes} 分钟）\n" +
                    "本轮已看 ${counters.accumulatedSec / 60} / ${config.sessionMinutes} 分钟"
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
                    dailyBonusMinutes = 0,
                    dayKey = settings.todayKey()
                )
            )
            val config = settings.config()
            WatchController.applyConfig(config, settings.counters())
            WatchController.clearRest()
            refreshUsage()
            Toast.makeText(
                this@ParentSettingsActivity,
                R.string.parent_reset_done,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun verifyKey() {
        val key = binding.tmdbKeyInput.text.toString().trim()
        val proxy = binding.proxyInput.text.toString().trim()
        if (key.isBlank()) {
            toast(getString(R.string.parent_key_empty))
            return
        }
        binding.statusText.text = getString(R.string.parent_key_checking)
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                TmdbClient(TmdbConfig(key, proxy)).verifyKey()
            }
            binding.statusText.text = getString(
                if (ok) R.string.parent_key_ok else R.string.parent_key_bad
            )
        }
    }

    private fun rescrapeAll() {
        ServiceLocator.scraper.scrapeAsync(force = true)
        binding.statusText.text = getString(R.string.parent_rescrape_started)
    }

    private fun observeWork() {
        lifecycleScope.launch {
            ServiceLocator.scanner.state.collect { state ->
                when (state) {
                    is ScanState.Scanning -> binding.statusText.text =
                        "${getString(R.string.status_scanning)} (${state.scanned})"

                    is ScanState.Done -> binding.statusText.text =
                        "扫描完成：${state.found} 个文件（新增 ${state.added}）"

                    is ScanState.NoStorage -> binding.statusText.text =
                        getString(R.string.status_no_usb)

                    is ScanState.Failed -> binding.statusText.text = "扫描失败：${state.message}"
                    ScanState.Idle -> Unit
                }
            }
        }
        lifecycleScope.launch {
            ServiceLocator.scraper.progress.collect { progress ->
                if (progress.running) {
                    binding.statusText.text =
                        "刮削中 ${progress.done}/${progress.total}：${progress.current}"
                } else if (progress.total > 0) {
                    binding.statusText.text = "刮削完成：${progress.total} 条"
                }
            }
        }
    }

    private fun save() {
        val session = binding.sessionInput.text.toString().toIntOrNull() ?: 30
        val daily = binding.dailyInput.text.toString().toIntOrNull() ?: 90
        val cooldown = binding.cooldownInput.text.toString().toIntOrNull() ?: 0
        val difficulty = binding.difficultyInput.text.toString().toIntOrNull() ?: 2
        val extra = binding.extraInput.text.toString().toIntOrNull() ?: 0
        val pin = binding.pinInput.text.toString().trim()
        val key = binding.tmdbKeyInput.text.toString().trim()
        val proxy = binding.proxyInput.text.toString().trim()

        if (pin.length != 4 || pin.toIntOrNull() == null) {
            toast(getString(R.string.parent_pin_invalid))
            return
        }

        lifecycleScope.launch {
            val settings = ServiceLocator.settings
            val oldPin = settings.pin()

            settings.saveConfig(
                WatchConfig(
                    sessionMinutes = session,
                    dailyMinutes = daily,
                    dailyEnabled = true,
                    cooldownSec = cooldown,
                    difficulty = difficulty,
                    extraMinutes = extra
                )
            )
            if (pin != oldPin) settings.setPin(pin)
            settings.saveTmdb(key, proxy)

            val config = settings.config()
            val counters = settings.counters()
            WatchController.applyConfig(config, counters)

            binding.tmdbNote.text = if (key.isBlank()) {
                getString(R.string.parent_tmdb_empty)
            } else {
                "TMDB 已配置"
            }
            refreshUsage()

            toast(getString(R.string.parent_saved))
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun detectRoot() {
        val roots = StorageLocator.findMountRoots()
        if (roots.isEmpty()) {
            Toast.makeText(this, "未检测到可用的 U 盘目录", Toast.LENGTH_SHORT).show()
            return
        }
        val target = roots.first()
        lifecycleScope.launch {
            ServiceLocator.settings.setRoots(listOf(target.absolutePath))
            binding.rootValue.text = target.absolutePath
            Toast.makeText(
                this@ParentSettingsActivity,
                "已设置：${target.absolutePath}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun rescan() {
        ServiceLocator.scanner.scanAsync()
        ServiceLocator.scraper.scrapeAsync()
        binding.statusText.text = getString(R.string.status_scanning)
    }

    private fun scrape() {
        ServiceLocator.scraper.scrapeAsync()
        binding.statusText.text = "开始刮削…"
    }
}
