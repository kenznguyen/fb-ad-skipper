package com.personal.flickadskipper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.content.IntentFilter
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.personal.flickadskipper.databinding.ActivityMainBinding
import com.personal.flickadskipper.remote.RemoteControlService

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

    // Tránh ghi đè preference khi tự đặt lại trạng thái Switch theo service
    private var suppressToggleSave = false

    private val requestProjection = 9101

    // BroadcastReceiver nhận cập nhật từ FlickAdSkipperService
    private val statsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != FlickAdSkipperService.ACTION_STATS_UPDATED) return

            val count = intent.getIntExtra(FlickAdSkipperService.EXTRA_SKIP_COUNT, 0)
            val lastSkip = intent.getStringExtra(FlickAdSkipperService.EXTRA_LAST_SKIP) ?: "Chưa có"
            val logLine = intent.getStringExtra(FlickAdSkipperService.EXTRA_LOG_LINE)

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
        setupRemoteControls()
        loadSavedStats()
    }

    override fun onResume() {
        super.onResume()
        // Cập nhật trạng thái service mỗi khi quay lại màn hình
        updateServiceStatus()
        updateRemoteStatus()

        // Đăng ký receiver nhận cập nhật từ service
        val filter = IntentFilter(FlickAdSkipperService.ACTION_STATS_UPDATED)
        // RECEIVER_NOT_EXPORTED chỉ có từ API 33; minSdk là 26.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statsReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(statsReceiver, filter)
        }
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(statsReceiver)
        } catch (_: Exception) {}
    }

    private fun setupToggle() {
        val prefs = getSharedPreferences(FlickAdSkipperService.PREFS_NAME, MODE_PRIVATE)
        val switchEnabled = binding.switchEnabled

        // Đặt trạng thái ban đầu TRƯỚC khi gắn listener để không ghi đè preference.
        val serviceOn = isAccessibilityServiceEnabled()
        switchEnabled.isEnabled = serviceOn
        switchEnabled.isChecked = serviceOn && prefs.getBoolean(
            FlickAdSkipperService.KEY_SERVICE_ENABLED, true
        )

        switchEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (suppressToggleSave) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FlickAdSkipperService.KEY_SERVICE_ENABLED, isChecked).apply()

            // Gửi lệnh tới service của CHÍNH app này (không ảnh hưởng module game).
            val toggle = Intent(FlickAdSkipperService.ACTION_MODULE_TOGGLE)
                .setPackage(packageName)
                .putExtra(FlickAdSkipperService.EXTRA_MODULE_ENABLED, isChecked)
            sendBroadcast(toggle)

            val msg = if (isChecked) {
                "Đã bật FlickJoy Ad Skipper"
            } else {
                "Đã tắt FlickJoy Ad Skipper (service đã dừng)"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateToggleState() {
        val prefs = getSharedPreferences(FlickAdSkipperService.PREFS_NAME, MODE_PRIVATE)
        val enabled = isAccessibilityServiceEnabled()
        suppressToggleSave = true
        binding.switchEnabled.isEnabled = enabled
        // Khi service tắt: hiển thị tắt nhưng GIữ preference để bật lại sau.
        binding.switchEnabled.isChecked = enabled && prefs.getBoolean(
            FlickAdSkipperService.KEY_SERVICE_ENABLED, true
        )
        suppressToggleSave = false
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
     * Xem màn hình / điều khiển từ xa (kiểu scrcpy, chạy ngay trong app FlickJoy).
     */
    private fun setupRemoteControls() {
        binding.btnStartRemote.setOnClickListener {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(manager.createScreenCaptureIntent(), requestProjection)
        }

        binding.btnStopRemote.setOnClickListener {
            startService(
                Intent(this, RemoteControlService::class.java).setAction(RemoteControlService.ACTION_STOP)
            )
            Toast.makeText(this, "Đã tắt xem từ xa", Toast.LENGTH_SHORT).show()
            updateRemoteStatus()
        }

        binding.tvRemoteUrl.setOnClickListener {
            val url = RemoteControlService.localUrl
            if (url.isEmpty()) return@setOnClickListener
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("FlickJoy Remote", url))
            Toast.makeText(this, "Đã copy link remote", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != requestProjection) return
        if (resultCode == RESULT_OK && data != null) {
            val intent = Intent(this, RemoteControlService::class.java).apply {
                action = RemoteControlService.ACTION_START
                putExtra(RemoteControlService.EXTRA_RESULT_CODE, resultCode)
                putExtra(RemoteControlService.EXTRA_PROJECTION_DATA, data)
            }
            startForegroundService(intent)
            Toast.makeText(this, "Đang khởi động xem từ xa…", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Không cấp quyền ghi màn hình", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateRemoteStatus() {
        val running = RemoteControlService.isRunning
        binding.tvRemoteStatus.text = if (running) {
            "✅ Đang phát màn hình"
        } else {
            "⚠️ Chưa bật xem từ xa"
        }
        binding.tvRemoteUrl.text = if (running) {
            "${RemoteControlService.localUrl}\n(chạm để copy)"
        } else {
            "Token: ${RemoteControlService.token(this)}"
        }
        binding.btnStopRemote.isEnabled = running
    }

    /**
     * Tải thống kê đã lưu từ SharedPreferences.
     */
    private fun loadSavedStats() {
        val prefs = getSharedPreferences(FlickAdSkipperService.PREFS_NAME, MODE_PRIVATE)
        val count = prefs.getInt(FlickAdSkipperService.KEY_SKIP_COUNT, 0)
        val lastSkip = prefs.getString(FlickAdSkipperService.KEY_LAST_SKIP, "Chưa có") ?: "Chưa có"
        val log = prefs.getString(FlickAdSkipperService.KEY_LOG, "(chưa có hoạt động)") ?: "(chưa có hoạt động)"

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
        } else {
            binding.tvServiceStatus.text = "⚠️ Service chưa bật"
            binding.tvServiceStatus.setTextColor(getColor(R.color.red_inactive))
            binding.btnEnableService.text = "Bật Accessibility Service"
            binding.btnEnableService.isEnabled = true
            binding.btnRefresh.visibility = View.GONE
        }
        updateToggleState()
    }

    /**
     * Kiểm tra xem FlickAdSkipperService có đang được bật trong Accessibility Settings không.
     */
    private fun isAccessibilityServiceEnabled(): Boolean {
        val serviceId = "${packageName}/${FlickAdSkipperService::class.java.canonicalName}"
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
            "Tìm \"FlickJoy Ad Skipper\" và bật nó lên",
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
        binding.tvLog.text = newText.lineSequence().take(20).joinToString("\n")
    }

    /**
     * Xóa log hiển thị và trong SharedPreferences.
     */
    private fun clearLog() {
        binding.tvLog.text = "(chưa có hoạt động)"
        getSharedPreferences(FlickAdSkipperService.PREFS_NAME, MODE_PRIVATE)
            .edit()
            .remove(FlickAdSkipperService.KEY_LOG)
            .apply()
        Toast.makeText(this, "Đã xóa log", Toast.LENGTH_SHORT).show()
    }
}
