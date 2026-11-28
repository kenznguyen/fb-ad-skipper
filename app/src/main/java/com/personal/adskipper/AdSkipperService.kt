package com.personal.adskipper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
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

        // Hộp thoại hệ thống hỏi "Cho phép ... mở TikTok/Ch Play?" do game/ad bật lên.
        // Tự bấm Từ chối để không bị đưa sang app khác.
        val SYSTEM_DIALOG_PACKAGES = setOf(
            "com.miui.securitycenter",
            "com.lbe.security.miui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller"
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

    // Tránh chụp màn hình chồng chéo
    private var screenshotInFlight = false

    // Watchdog: nếu quá 2 phút không có tiến triển (không tắt được quảng cáo,
    // không nhận được thưởng, không bấm được banh...) thì khởi động lại game.
    private var lastProgressTime = 0L
    private var restartingGame = false
    private val STUCK_TIMEOUT_MS = 2 * 60 * 1000L
    private val WATCHDOG_INTERVAL_MS = 15 * 1000L

    // Đếm số lần đã bỏ qua quảng cáo trong session này
    private var sessionSkipCount = 0

    // Theo dõi app foreground gần nhất để phát hiện bấm nhầm sang Play Store/web
    private var lastForegroundPackage: String? = null
    // App được theo dõi gần nhất (FB Ad Skipper / Fruit Blast / Orb Quest)
    private var lastTrackedApp: String? = null

    // Watchdog định kỳ kiểm tra tiến triển
    private val watchdogRunnable = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val tracked = lastTrackedApp
            if (!restartingGame && tracked != null &&
                FRUIT_BLAST_PACKAGES.contains(tracked) &&
                lastProgressTime > 0 && now - lastProgressTime > STUCK_TIMEOUT_MS) {
                restartTrackedGame(tracked, "Quá 2 phút không có tiến triển")
            }
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        isRunning = true
        lastProgressTime = System.currentTimeMillis()
        Log.i(TAG, "AdSkipperService đã khởi động")
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(watchdogRunnable)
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
        lastProgressTime = System.currentTimeMillis()
        handler.removeCallbacks(watchdogRunnable)
        handler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)
        log("✅ Service đã kết nối và sẵn sàng")

        // Thông báo cho MainActivity
        sendBroadcastUpdate()
    }

    /**
     * Đánh dấu có tiến triển (bấm banh, nhận thưởng, tắt quảng cáo...).
     * Watchdog dùng mốc này để phát hiện bị kẹt quá 2 phút.
     */
    private fun markProgress() {
        lastProgressTime = System.currentTimeMillis()
    }

    /**
     * Khởi động lại game khi bị kẹt: về Home, kill process nền rồi mở lại app.
     */
    private fun restartTrackedGame(pkg: String, reason: String) {
        if (restartingGame) return
        restartingGame = true
        markProgress()
        log("⚠️ $reason — khởi động lại $pkg")

        performGlobalAction(GLOBAL_ACTION_HOME)

        handler.postDelayed({
            try {
                val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                am.killBackgroundProcesses(pkg)
            } catch (e: Exception) {
                Log.w(TAG, "killBackgroundProcesses lỗi: ${e.message}")
            }

            handler.postDelayed({
                try {
                    val launch = packageManager.getLaunchIntentForPackage(pkg)
                    if (launch != null) {
                        launch.addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        )
                        startActivity(launch)
                        log("🔄 Đã khởi động lại $pkg")
                    } else {
                        log("❌ Không tìm thấy app $pkg để khởi động lại")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Khởi động lại game lỗi: ${e.message}")
                } finally {
                    restartingGame = false
                    markProgress()
                }
            }, 1200)
        }, 800)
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
        val newTracked = if (FRUIT_BLAST_PACKAGES.contains(pkg) || pkg == packageName) pkg else null
        // Khi quay lại game từ app khác, reset mốc tiến triển để watchdog
        // không khởi động lại oan.
        if (newTracked != null && FRUIT_BLAST_PACKAGES.contains(newTracked) &&
            newTracked != lastTrackedApp) {
            markProgress()
        }
        lastTrackedApp = newTracked
        lastForegroundPackage = pkg
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return

        val packageName = event.packageName?.toString() ?: return

        // Hộp thoại hệ thống "Cho phép ... mở TikTok/Ch Play?": tự bấm Từ chối
        // để quảng cáo không đưa người dùng sang app khác.
        if (SYSTEM_DIALOG_PACKAGES.contains(packageName)) {
            val dialogRoot = try {
                rootInActiveWindow
            } catch (e: Exception) {
                null
            }
            if (dialogRoot != null) {
                val handled = handleOpenAppDialog(dialogRoot)
                dialogRoot.recycle()
                if (handled) return
            }
            return
        }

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
                    markProgress()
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
                markProgress()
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
     * Chụp màn hình, tìm một quả banh màu ngẫu nhiên rồi bấm đúng vào tâm quả banh đó.
     * Không bấm theo toạ độ ngẫu nhiên để tránh trúng nút UI/cửa hàng.
     * Chỉ thực hiện khi đã qua thời gian cooldown giữa các lần bấm.
     */
    private fun tryTapRandomBall(now: Long) {
        // Đang chờ quay lại màn hình chính sau khi nhận thưởng/đóng quảng cáo
        if (now < resumeBallTapTime) return
        if (now - lastBallTapTime < MIN_BALL_TAP_INTERVAL) return
        if (screenshotInFlight) return

        // API < 30 không hỗ trợ chụp màn hình qua AccessibilityService:
        // fallback bấm vào vùng trung tâm bàn chơi.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            lastBallTapTime = now
            tapAtRandomBoardPoint()
            return
        }

        screenshotInFlight = true
        lastBallTapTime = now
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    var software: Bitmap? = null
                    val buffer = screenshot.hardwareBuffer
                    try {
                        val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                        software = hardware?.copy(Bitmap.Config.ARGB_8888, false)
                        hardware?.recycle()
                    } catch (e: Exception) {
                        Log.w(TAG, "Không đọc được ảnh chụp màn hình: ${e.message}")
                    } finally {
                        try { buffer.close() } catch (_: Exception) {}
                    }
                    screenshotInFlight = false

                    val bmp = software ?: return
                    try {
                        val point = detectRandomBall(bmp)
                        if (point != null) {
                            tapAt(point.first, point.second)
                        } else {
                            Log.d(TAG, "Không tìm thấy banh màu, chờ lần sau")
                        }
                    } finally {
                        bmp.recycle()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    screenshotInFlight = false
                    Log.w(TAG, "Chụp màn hình thất bại (mã $errorCode), thử lại sau")
                }
            })
        } catch (e: Exception) {
            screenshotInFlight = false
            Log.w(TAG, "takeScreenshot lỗi: ${e.message}")
        }
    }

    /**
     * Phân tích ảnh chụp màn hình để tìm các quả banh màu (cụm pixel rực màu,
     * gần tròn) trong vùng bàn chơi, rồi chọn ngẫu nhiên một quả.
     *
     * @return toạ độ tâm quả banh trên màn hình, hoặc null nếu không tìm thấy
     */
    private fun detectRandomBall(bitmap: Bitmap): Pair<Int, Int>? {
        val srcW = bitmap.width
        val srcH = bitmap.height
        if (srcW <= 0 || srcH <= 0) return null

        // Thu nhỏ ảnh để phân tích nhanh
        val targetW = 270
        val scale = targetW.toFloat() / srcW
        val dw = targetW
        val dh = (srcH * scale).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(bitmap, dw, dh, false)
        val pixels = IntArray(dw * dh)
        small.getPixels(pixels, 0, dw, 0, 0, dw, dh)
        if (small !== bitmap) small.recycle()

        // Vùng bàn chơi theo tỉ lệ màn hình Orb Quest
        val x0 = (dw * 0.15f).toInt().coerceIn(0, dw - 1)
        val x1 = (dw * 0.85f).toInt().coerceIn(x0 + 1, dw)
        val y0 = (dh * 0.36f).toInt().coerceIn(0, dh - 1)
        val y1 = (dh * 0.64f).toInt().coerceIn(y0 + 1, dh)

        // Tìm màu nền chiếm ưu thế trong vùng bàn chơi (lượng tử 4 bit/kênh)
        val hist = IntArray(4096)
        for (y in y0 until y1) {
            val row = y * dw
            for (x in x0 until x1) {
                val c = pixels[row + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                hist[((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)]++
            }
        }
        var domKey = 0
        var domCount = 0
        for (i in hist.indices) {
            if (hist[i] > domCount) {
                domCount = hist[i]
                domKey = i
            }
        }
        val domR = (((domKey shr 8) and 0xF) shl 4) + 8
        val domG = (((domKey shr 4) and 0xF) shl 4) + 8
        val domB = ((domKey and 0xF) shl 4) + 8

        // Mặt nạ pixel khác nền + rực màu (banh), loại nền và chữ xám
        val mask = BooleanArray(dw * dh)
        for (y in y0 until y1) {
            val row = y * dw
            for (x in x0 until x1) {
                val c = pixels[row + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val max = maxOf(r, g, b)
                if (max < 80) continue
                val min = minOf(r, g, b)
                val sat = (max - min).toFloat() / max
                if (sat < 0.30f) continue
                val dr = r - domR
                val dg = g - domG
                val db = b - domB
                if (dr * dr + dg * dg + db * db < 70 * 70) continue
                mask[row + x] = true
            }
        }

        // Tìm các cụm pixel màu liên thông (mỗi cụm thường là một quả banh)
        val visited = BooleanArray(dw * dh)
        val queue = IntArray(dw * dh)
        val candidates = ArrayList<IntArray>() // [cx, cy, area]
        val minArea = 15

        for (y in y0 until y1) {
            val row = y * dw
            for (x in x0 until x1) {
                val start = row + x
                if (!mask[start] || visited[start]) continue

                var head = 0
                var tail = 0
                queue[tail++] = start
                visited[start] = true
                var sumX = 0L
                var sumY = 0L
                var count = 0
                var minX = x
                var maxX = x
                var minY = y
                var maxY = y

                while (head < tail) {
                    val cur = queue[head++]
                    val cx = cur % dw
                    val cy = cur / dw
                    sumX += cx
                    sumY += cy
                    count++
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    if (cx > x0) {
                        val ni = cur - 1
                        if (mask[ni] && !visited[ni]) { visited[ni] = true; queue[tail++] = ni }
                    }
                    if (cx + 1 < x1) {
                        val ni = cur + 1
                        if (mask[ni] && !visited[ni]) { visited[ni] = true; queue[tail++] = ni }
                    }
                    if (cy > y0) {
                        val ni = cur - dw
                        if (mask[ni] && !visited[ni]) { visited[ni] = true; queue[tail++] = ni }
                    }
                    if (cy + 1 < y1) {
                        val ni = cur + dw
                        if (mask[ni] && !visited[ni]) { visited[ni] = true; queue[tail++] = ni }
                    }
                }

                if (count >= minArea) {
                    val bw = maxX - minX + 1
                    val bh = maxY - minY + 1
                    val ratio = bw.toFloat() / bh
                    val cxAvg = (sumX / count).toInt()
                    val cyAvg = (sumY / count).toInt()
                    // Banh gần tròn và kích thước vừa phải; loại dải màu dài
                    // (chữ, viền, thanh tiến trình) và các mảng UI quá lớn.
                    val isBall = ratio in 0.4f..2.5f && bw in 4..40 && bh in 4..40
                    // Loại vùng nút cửa hàng/UI ở góc trên phải
                    val isTopRightUi = cxAvg > dw * 0.78f && cyAvg < dh * 0.40f
                    if (isBall && !isTopRightUi) {
                        candidates.add(intArrayOf(cxAvg, cyAvg, count))
                    }
                }
            }
        }

        if (candidates.isEmpty()) return null

        // Chọn ngẫu nhiên một quả banh
        val pick = candidates[(Math.random() * candidates.size).toInt()]
        val screenX = (pick[0] / scale).toInt().coerceIn(0, srcW - 1)
        val screenY = (pick[1] / scale).toInt().coerceIn(0, srcH - 1)
        Log.d(TAG, "Chọn banh màu area=${pick[2]} -> màn hình ($screenX,$screenY)")
        return Pair(screenX, screenY)
    }

    /**
     * Fallback khi không chụp được màn hình: bấm vào vùng trung tâm bàn chơi.
     */
    private fun tapAtRandomBoardPoint() {
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        if (w <= 0 || h <= 0) return

        val xMin = (w * 0.45).toInt()
        val xMax = (w * 0.55).toInt()
        val yMin = (h * 0.52).toInt()
        val yMax = (h * 0.60).toInt()
        if (xMax <= xMin || yMax <= yMin) return

        val x = xMin + (Math.random() * (xMax - xMin)).toInt()
        val y = yMin + (Math.random() * (yMax - yMin)).toInt()
        tapAt(x, y)
    }

    /**
     * Bấm (tap) vào một toạ độ trên màn hình.
     */
    private fun tapAt(x: Int, y: Int) {
        ballTapCount++
        markProgress()
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 50)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                Log.d(TAG, "Đã bấm banh màu #$ballTapCount tại ($x,$y)")
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.w(TAG, "Bấm banh bị huỷ")
            }
        }, null)
    }

    /**
     * Xử lý hộp thoại hệ thống kiểu "Allow <app> to open TikTok?".
     * Nếu đúng là hộp thoại mở app khác, bấm nút Từ chối/Deny.
     *
     * @return true nếu đã bấm được nút Từ chối
     */
    private fun handleOpenAppDialog(root: AccessibilityNodeInfo): Boolean {
        // Chỉ xử lý khi hộp thoại có nội dung "open"/"mở"
        val hasOpenIntent =
            root.findAccessibilityNodeInfosByText("open").isNotEmpty() ||
            root.findAccessibilityNodeInfosByText("mở").isNotEmpty()
        if (!hasOpenIntent) return false

        // Tìm nút Từ chối/Deny (so khớp chính xác để tránh nhầm)
        val denyTexts = listOf("deny", "từ chối", "cancel", "hủy")
        for (text in denyTexts) {
            val nodes = root.findAccessibilityNodeInfosByText(text)
            for (node in nodes) {
                val label = node.text?.toString()?.trim()?.lowercase() ?: ""
                if (label == text) {
                    val clicked = performClickOnNode(node)
                    if (clicked) {
                        lastClickTime = System.currentTimeMillis()
                        markProgress()
                        log("Đã bấm Từ chối hộp thoại mở app khác")
                        return true
                    }
                }
            }
        }
        return false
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
