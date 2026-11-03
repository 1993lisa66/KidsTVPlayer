package com.kidstv.player.ui

import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.kidstv.player.R
import com.kidstv.player.core.ServiceLocator
import com.kidstv.player.data.WatchConfig
import com.kidstv.player.databinding.ActivityParentSettingsBinding
import com.kidstv.player.scan.ScanState
import com.kidstv.player.scan.StorageLocator
import com.kidstv.player.watch.WatchController
import kotlinx.coroutines.launch

/**
 * 家长设置：PIN 门禁 + 时长/难度/PIN/Key/目录配置 + 扫描与刮削入口。
 * 所有配置改动立即生效（写 DataStore 并刷新 WatchController）。
 */
class ParentSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityParentSettingsBinding
    private var wrongPinCount = 0
    private var authorized = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityParentSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.statusText.text = ""

        lifecycleScope.launch {
            val changed = ServiceLocator.settings.pinChanged()
            requestPin(changed)
        }
    }

    private fun requestPin(pinChanged: Boolean) {
        if (authorized) return

        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = if (pinChanged) getString(R.string.parent_pin_hint) else "默认密码 0000"
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.parent_pin_hint)
            .setView(input)
            .setCancelable(false)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                lifecycleScope.launch {
                    val expected = ServiceLocator.settings.pin()
                    if (input.text.toString() == expected) {
                        authorized = true
                        loadSettings()
                    } else {
                        onWrongPin()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .show()
    }

    private fun onWrongPin() {
        wrongPinCount++
        if (wrongPinCount >= 3) {
            Toast.makeText(this, getString(R.string.parent_pin_locked, 60), Toast.LENGTH_LONG).show()
            finish()
        } else {
            Toast.makeText(this, R.string.parent_pin_wrong, Toast.LENGTH_SHORT).show()
            requestPin(true)
        }
    }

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

            binding.btnSave.setOnClickListener { save() }
            binding.btnDetect.setOnClickListener { detectRoot() }
            binding.btnRescan.setOnClickListener { rescan() }
            binding.btnScrape.setOnClickListener { scrape() }
        }

        observeWork()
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
        val pin = binding.pinInput.text.toString().trim()
        val key = binding.tmdbKeyInput.text.toString().trim()
        val proxy = binding.proxyInput.text.toString().trim()

        if (pin.length != 4 || pin.toIntOrNull() == null) {
            Toast.makeText(this, "家长密码需为 4 位数字", Toast.LENGTH_SHORT).show()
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
                    difficulty = difficulty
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

            Toast.makeText(this@ParentSettingsActivity, R.string.parent_saved, Toast.LENGTH_SHORT).show()
        }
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
