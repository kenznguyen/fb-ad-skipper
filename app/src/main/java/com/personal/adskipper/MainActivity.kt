package com.personal.adskipper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.View
import android.widget.CompoundButton
import androidx.appcompat.widget.SwitchCompat
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.personal.adskipper.databinding.ActivityMainBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * MainActivity: Màn hình chính của ứng dụng.
 *
 * - Hiển thị trạng thái Accessibility Service
 * - Hướng dẫn người dùng bật service
 * - Hiển thị thống kê quảng cáo đã bỏ qua
 * - Hiển thị log real-time
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    // BroadcastReceiver nhận cập nhật từ AdSkipperService
    private val statsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AdSkipperService.ACTION_STATS_UPDATED) return

            val count = intent.getIntExtra(AdSkipperService.EXTRA_SKIP_COUNT, 0)
            val lastSkip = intent.getStringExtra(AdSkipperService.EXTRA_LAST_SKIP) ?: "Chưa có"
            val logLine = intent.getStringExtra(AdSkipperService.EXTRA_LOG_LINE)

            binding.tvSkipCount.text = "Số quảng cáo đã bỏ qua: $count"
            binding.tvLastSkip.text = "Lần cuối: $lastSkip"

            if (logLine != null) {
                prependLog(logLine)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupClickListeners()
        setupToggle()
        loadSavedStats()
    }

    override fun onResume() {
        super.onResume()
        // Cập nhật trạng thái service mỗi khi quay lại màn hình
        updateServiceStatus()

        // Đăng ký receiver nhận cập nhật từ service
        val filter = IntentFilter(AdSkipperService.ACTION_STATS_UPDATED)
        registerReceiver(statsReceiver, filter, RECEIVER_NOT_EXPORTED)
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(statsReceiver)
        } catch (_: Exception) {}
    }

    private fun setupToggle() {
        val prefs = getSharedPreferences(AdSkipperService.PREFS_NAME, MODE_PRIVATE)
        val switchEnabled = binding.switchEnabled
        switchEnabled.isChecked = prefs.getBoolean(AdSkipperService.KEY_SERVICE_ENABLED, true)

        switchEnabled.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean(AdSkipperService.KEY_SERVICE_ENABLED, isChecked).apply()
            val msg = if (isChecked) "Đã bật tự động" else "Đã tắt tự động (service vẫn chạy nền)"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }

        // Disable toggle if accessibility service is not enabled
        updateToggleState()
    }

    private fun updateToggleState() {
        val enabled = isAccessibilityServiceEnabled()
        binding.switchEnabled.isEnabled = enabled
        if (!enabled) {
            binding.switchEnabled.isChecked = false
        }
    }

    private fun setupClickListeners() {
        // Nút mở cài đặt Accessibility
        binding.btnEnableService.setOnClickListener {
            openAccessibilitySettings()
        }

        // Nút làm mới trạng thái
        binding.btnRefresh.setOnClickListener {
            updateServiceStatus()
            Toast.makeText(this, "Đã làm mới", Toast.LENGTH_SHORT).show()
        }

        // Nút xóa log
        binding.btnClearLog.setOnClickListener {
            clearLog()
        }
    }

    /**
     * Tải thống kê đã lưu từ SharedPreferences.
     */
    private fun loadSavedStats() {
        val prefs = getSharedPreferences(AdSkipperService.PREFS_NAME, MODE_PRIVATE)
        val count = prefs.getInt(AdSkipperService.KEY_SKIP_COUNT, 0)
        val lastSkip = prefs.getString(AdSkipperService.KEY_LAST_SKIP, "Chưa có") ?: "Chưa có"
        val log = prefs.getString(AdSkipperService.KEY_LOG, "(chưa có hoạt động)") ?: "(chưa có hoạt động)"

        binding.tvSkipCount.text = "Số quảng cáo đã bỏ qua: $count"
        binding.tvLastSkip.text = "Lần cuối: $lastSkip"
        binding.tvLog.text = log
    }

    /**
     * Kiểm tra và cập nhật trạng thái Accessibility Service.
     */
    private fun updateServiceStatus() {
        val enabled = isAccessibilityServiceEnabled()
        if (enabled) {
            binding.tvServiceStatus.text = "✅ Service đang chạy"
            binding.tvServiceStatus.setTextColor(getColor(R.color.green_active))
            binding.btnEnableService.text = "✅ Service đã bật"
            binding.btnEnableService.isEnabled = false
            binding.btnRefresh.visibility = View.VISIBLE
            updateToggleState()
        } else {
            binding.tvServiceStatus.text = "⚠️ Service chưa bật"
            binding.tvServiceStatus.setTextColor(getColor(R.color.red_inactive))
            binding.btnEnableService.text = "Bật Accessibility Service"
            binding.btnEnableService.isEnabled = true
        }
        updateToggleState()
    }

    /**
     * Kiểm tra xem AdSkipperService có đang được bật trong Accessibility Settings không.
     */
    private fun isAccessibilityServiceEnabled(): Boolean {
        val serviceId = "${packageName}/${AdSkipperService::class.java.canonicalName}"
        return try {
            val enabledServices = Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false

            val colonSplitter = TextUtils.SimpleStringSplitter(':')
            colonSplitter.setString(enabledServices)
            while (colonSplitter.hasNext()) {
                if (colonSplitter.next().equals(serviceId, ignoreCase = true)) {
                    return true
                }
            }
            false
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Mở màn hình cài đặt Accessibility của Android.
     */
    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        Toast.makeText(
            this,
            "Tìm \"FB Ad Skipper\" và bật nó lên",
            Toast.LENGTH_LONG
        ).show()
    }

    /**
     * Thêm dòng log mới lên đầu.
     */
    private fun prependLog(line: String) {
        val current = binding.tvLog.text.toString()
        val newText = if (current == "(chưa có hoạt động)") line
                      else "$line\n$current"
        binding.tvLog.text = newText
    }

    /**
     * Xóa log hiển thị và trong SharedPreferences.
     */
    private fun clearLog() {
        binding.tvLog.text = "(chưa có hoạt động)"
        getSharedPreferences(AdSkipperService.PREFS_NAME, MODE_PRIVATE)
            .edit()
            .remove(AdSkipperService.KEY_LOG)
            .apply()
        Toast.makeText(this, "Đã xóa log", Toast.LENGTH_SHORT).show()
    }
}
