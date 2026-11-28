package com.personal.adskipper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.graphics.Path
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * AdSkipperService: Accessibility Service chính
 *
 * Lắng nghe sự kiện UI từ Fruit Blast và tự động
 * nhấn nút đóng/bỏ qua khi phát hiện quảng cáo.
 */
class AdSkipperService : AccessibilityService() {

    companion object {
        const val TAG = "AdSkipperService"
        const val PREFS_NAME = "AdSkipperPrefs"
        const val KEY_SKIP_COUNT = "skip_count"
        const val KEY_LAST_SKIP = "last_skip_time"
        const val KEY_LOG = "recent_log"

        // Tạm thời chỉ tập trung Orb Quest; Fruit Blast loại khỏi phạm vi.
        val FRUIT_BLAST_PACKAGES = setOf(
            // Orb Quest (đã cài trên máy này)
            "com.omndev.mqgame.globeblast"
        )

        // Broadcast action để cập nhật UI
        const val ACTION_STATS_UPDATED = "com.personal.adskipper.STATS_UPDATED"
        const val EXTRA_SKIP_COUNT = "skip_count"
        const val EXTRA_LAST_SKIP = "last_skip_time"
        const val EXTRA_LOG_LINE = "log_line"

        // Singleton để kiểm tra service đang chạy
        @Volatile
        var isRunning = false
            private set

        // Package Play Store và trình duyệt — nếu người dùng bấm nhầm sang đây
        // từ app FB Ad Skipper, tự động quay lại app.
        val PLAY_STORE_PACKAGES = setOf(
            "com.android.vending",
            "com.google.android.apps.playconsole"
        )
        val BROWSER_PACKAGES = setOf(
            "com.android.chrome",
            "com.android.browser",
            "org.mozilla.firefox",
            "com.microsoft.emmx",
            "com.opera.browser",
            "com.opera.mini.native",
            "com.brave.browser",
            "com.sec.android.app.sbrowser",
            "com.UCMobile.intl",
            "com.qihoo.browser",
            "com.duckduckgo.mobile.android",
            "org.torproject.torbrowser"
        )
    }

    private lateinit var prefs: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())

    // Chống click liên tục: đợi ít nhất 1 giây giữa các lần skip
    private var lastClickTime = 0L
    private val MIN_CLICK_INTERVAL = 1000L

    // Cơ chế bấm vào các quả banh ngẫu nhiên cho đến khi popup nhận thưởng hiện lên
    private var lastBallTapTime = 0L
    private val MIN_BALL_TAP_INTERVAL = 3000L
    private var ballTapCount = 0

    // Sau khi nhận thưởng/đóng quảng cáo, tạm dừng bấm bóng để chờ game
    // quay lại màn hình chính rồi mới tiếp tục vòng lặp.
    private var resumeBallTapTime = 0L
    private val RESUME_BALL_TAP_DELAY = 5000L

    // Đếm số lần đã bỏ qua quảng cáo trong session này
    private var sessionSkipCount = 0

    // Theo dõi app foreground gần nhất để phát hiện bấm nhầm sang Play Store/web
    private var lastForegroundPackage: String? = null
    // App được theo dõi gần nhất (FB Ad Skipper / Fruit Blast / Orb Quest)
    private var lastTrackedApp: String? = null

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        isRunning = true
        Log.i(TAG, "AdSkipperService đã khởi động")
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        Log.i(TAG, "AdSkipperService đã dừng")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()

        // Cấu hình service lúc runtime (backup nếu XML config không hoạt động)
        serviceInfo = serviceInfo.apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                         AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            notificationTimeout = 100
            flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }

        isRunning = true
        log("✅ Service đã kết nối và sẵn sàng")

        // Thông báo cho MainActivity
        sendBroadcastUpdate()
    }

    /**
     * Nếu người dùng đang ở app FB Ad Skipper và bấm nhầm mở Ch Play/web,
     * tự động bấm Back để quay lại app.
     */
    private fun handleAccidentalNavigation(pkg: String) {
        if (pkg == packageName) {
            lastForegroundPackage = pkg
            lastTrackedApp = pkg
            return
        }
        // Bỏ qua system UI / bàn phím để không ghi đè app foreground gần nhất
        if (pkg == "com.android.systemui" ||
            pkg == "com.google.android.inputmethod.latin" ||
            pkg == "com.miui.securityinputmethod" ||
            pkg == "com.miui.rom.inputmethod" ||
            pkg.endsWith(".inputmethod") ||
            pkg.contains("inputmethod")) return

        if (pkg in PLAY_STORE_PACKAGES || pkg in BROWSER_PACKAGES) {
            if (lastTrackedApp != null) {
                Log.i(TAG, "Phát hiện bấm nhầm sang $pkg, tự động quay lại $lastTrackedApp")
                handler.postDelayed({ performGlobalAction(GLOBAL_ACTION_BACK) }, 400)
            }
            return
        }
        // Cập nhật app được theo dõi gần nhất
        lastTrackedApp = if (FRUIT_BLAST_PACKAGES.contains(pkg) || pkg == packageName) pkg else null
        lastForegroundPackage = pkg
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return

        val packageName = event.packageName?.toString() ?: return

        // Cơ chế quay lại app khi bấm nhầm sang Ch Play / web
        handleAccidentalNavigation(packageName)

        // Chỉ xử lý sự kiện từ các app được theo dõi
        if (!FRUIT_BLAST_PACKAGES.contains(packageName)) return

        // Kiểm tra cooldown để tránh spam click
        val now = System.currentTimeMillis()
        if (now - lastClickTime < MIN_CLICK_INTERVAL) return

        // Lấy root node của cửa sổ hiện tại
        val rootNode = try {
            rootInActiveWindow
        } catch (e: Exception) {
            Log.w(TAG, "Không thể lấy root node: ${e.message}")
            return
        } ?: return

        // Popup nhận thưởng (vd "Phần thưởng Rõ ràng"):
        // KHÔNG bấm tắt/đóng; KHI KHẢ THI tự bấm nút "Nhận" để nhận thưởng.
        if (AdDetector.isRewardPopup(rootNode)) {
            val claimButton = AdDetector.findClaimButton(rootNode)
            if (claimButton != null) {
                val clicked = performClickOnNode(claimButton)
                if (clicked) {
                    lastClickTime = now
                    // Chờ animation nhận thưởng kết thúc và về màn hình chính
                    resumeBallTapTime = now + RESUME_BALL_TAP_DELAY
                    Log.i(TAG, "Đã bấm Nhận nhận thưởng (không bấm tắt popup)")
                }
            }
            rootNode.recycle()
            return
        }

        // Tìm nút đóng quảng cáo.
        // Nếu đây là cửa sổ quảng cáo (vd SmartDigiMkt ATPortraitActivity),
        // cho phép nút X nhỏ vuông KHÔNG có text để đóng khi khả thi.
        val adWindow = AdDetector.isAdWindow(packageName, event.className?.toString())
        val closeButton = AdDetector.findCloseButton(rootNode, allowEmptySquare = adWindow)

        if (closeButton != null) {
            // Thử click nút đóng
            val clicked = performClickOnNode(closeButton)
            if (clicked) {
                lastClickTime = now
                // Chờ quảng cáo đóng hẳn rồi mới tiếp tục bấm bóng
                resumeBallTapTime = now + RESUME_BALL_TAP_DELAY
                onAdSkipped(packageName, event.className?.toString())
            }
            rootNode.recycle()
            return
        }

        // Đang ở cửa sổ quảng cáo nhưng chưa có nút đóng (vd đang đếm ngược):
        // không bấm bóng, chờ sự kiện sau để tìm nút đóng.
        if (adWindow) {
            rootNode.recycle()
            return
        }

        // Màn hình game (không quảng cáo, không popup nhận thưởng):
        // bấm vào các quả banh ngẫu nhiên cho đến khi popup nhận thưởng hiện lên.
        tryTapRandomBall(now)

        // Giải phóng node để tránh memory leak
        rootNode.recycle()
    }

    /**
     * Bấm vào một quả banh ngẫu nhiên trên màn hình game.
     * Chỉ thực hiện khi đã qua thời gian cooldown giữa các lần bấm.
     * Dừng tự động khi popup nhận thưởng xuất hiện (xử lý ở nhánh reward popup).
     */
    private fun tryTapRandomBall(now: Long) {
        // Đang chờ quay lại màn hình chính sau khi nhận thưởng/đóng quảng cáo
        if (now < resumeBallTapTime) return
        if (now - lastBallTapTime < MIN_BALL_TAP_INTERVAL) return
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        if (w <= 0 || h <= 0) return

        // Vùng bàn chơi: chỉ bấm vào trung tâm để tránh các nút cửa hàng/UI
        // ở hai bên và trên/dưới (dựa trên phân tích ảnh chụp màn hình Orb Quest).
        val xMin = (w * 0.45).toInt()
        val xMax = (w * 0.55).toInt()
        val yMin = (h * 0.52).toInt()
        val yMax = (h * 0.60).toInt()
        if (xMax <= xMin || yMax <= yMin) return

        val x = xMin + (Math.random() * (xMax - xMin)).toInt()
        val y = yMin + (Math.random() * (yMax - yMin)).toInt()

        lastBallTapTime = now
        ballTapCount++

        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 50)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                Log.d(TAG, "Đã bấm quả banh ngẫu nhiên #$ballTapCount tại ($x,$y)")
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.w(TAG, "Bấm quả banh bị huỷ")
            }
        }, null)
    }

    /**
     * Thực hiện click lên node.
     * Thử nhiều phương thức để tăng độ tin cậy.
     */
    private fun performClickOnNode(node: AccessibilityNodeInfo): Boolean {
        // Phương thức 1: performAction trực tiếp
        if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }

        // Phương thức 2: Click lên node cha nếu cha có thể click
        val parent = node.parent
        if (parent != null && parent.isClickable) {
            if (parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                parent.recycle()
                return true
            }
            parent.recycle()
        }

        return false
    }

    /**
     * Xử lý khi đã bỏ qua quảng cáo thành công.
     */
    private fun onAdSkipped(packageName: String, className: String?) {
        val totalCount = prefs.getInt(KEY_SKIP_COUNT, 0) + 1
        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val logLine = "[$timeStr] Đã bỏ qua QC #$totalCount"

        // Lưu thống kê
        prefs.edit()
            .putInt(KEY_SKIP_COUNT, totalCount)
            .putString(KEY_LAST_SKIP, timeStr)
            .apply()

        // Thêm vào log
        appendLog(logLine)

        Log.i(TAG, logLine)
        sessionSkipCount++

        // Thông báo cho MainActivity cập nhật UI
        sendBroadcastUpdate(logLine)
    }

    /**
     * Thêm dòng vào log lưu trong SharedPreferences.
     * Giữ tối đa 20 dòng gần nhất.
     */
    private fun appendLog(line: String) {
        val existing = prefs.getString(KEY_LOG, "") ?: ""
        val lines = existing.split("\n").filter { it.isNotBlank() }.toMutableList()
        lines.add(0, line) // Thêm vào đầu
        if (lines.size > 20) lines.subList(20, lines.size).clear()
        prefs.edit().putString(KEY_LOG, lines.joinToString("\n")).apply()
    }

    /**
     * Gửi broadcast để cập nhật UI trong MainActivity.
     */
    private fun sendBroadcastUpdate(logLine: String? = null) {
        val intent = Intent(ACTION_STATS_UPDATED).apply {
            setPackage(packageName)
            putExtra(EXTRA_SKIP_COUNT, prefs.getInt(KEY_SKIP_COUNT, 0))
            putExtra(EXTRA_LAST_SKIP, prefs.getString(KEY_LAST_SKIP, "Chưa có") ?: "Chưa có")
            if (logLine != null) putExtra(EXTRA_LOG_LINE, logLine)
        }
        sendBroadcast(intent)
    }

    /**
     * Log nội bộ.
     */
    private fun log(message: String) {
        Log.i(TAG, message)
        appendLog(message)
    }

    override fun onInterrupt() {
        Log.w(TAG, "AdSkipperService bị gián đoạn")
        isRunning = false
    }
}
