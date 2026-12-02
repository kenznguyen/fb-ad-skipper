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
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.personal.stealth.AdDetector
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors


/**
 * AdSkipperService: Accessibility Service chính
 *
 * Vòng lặp tự động cho Orb Quest:
 *   bấm banh màu (phát hiện từ ảnh chụp màn hình)
 *   -> popup nhận thưởng -> bấm "Nhận"
 *   -> đóng quảng cáo khi khả thi -> chờ về màn hình chính -> lặp lại.
 *
 * Nếu quá 2 phút không có tiến triển, tự khởi động lại game.
 */
class AdSkipperService : AccessibilityService() {

    companion object {
        const val TAG = "AdSkipperService"
        const val PREFS_NAME = "AdSkipperPrefs"
        const val KEY_SKIP_COUNT = "skip_count"
        const val KEY_LAST_SKIP = "last_skip_time"
        const val KEY_LOG = "recent_log"
        const val KEY_SERVICE_ENABLED = "service_enabled"

        // Danh sách game được theo dõi: bấm banh, nhận thưởng, bỏ qua quảng cáo.
        val FRUIT_BLAST_PACKAGES = setOf(
            // Orb Quest
            "com.omndev.mqgame.globeblast",
            // Crystal Blast
            "com.shadowgames.dev.crystal.blast",
            // Buble Crush
            "com.bubble.crush.stick.magicgames"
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

        // Package Play Store và trình duyệt — nếu bị đưa sang đây
        // trong lúc chơi game, tự động quay lại game.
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

        // Quảng cáo kiểu TikTok thường mở một trong các package này.
        // Nếu đang chơi game mà bị đẩy sang đây -> tự quay lại game.
        val TIKTOK_PACKAGES = setOf(
            "com.zhiliaoapp.musically",
            "com.zhiliaoapp.musically.go",
            "com.ss.android.ugc.trill",
            "com.ss.android.ugc.trill.lite",
            "com.ss.android.ugc.aweme",
            "com.ss.android.ugc.aweme.lite"
        )

        // Các app ngoài khác trong EXTERNAL_APP_HINTS — cũng tự quay lại game.
        val OTHER_EXTERNAL_PACKAGES = setOf(
            "com.facebook.katana",
            "com.facebook.lite",
            "com.instagram.android",
            "com.google.android.youtube",
            "com.google.android.apps.youtube.music",
            "com.zing.zalo",
            "com.shopee.vn",
            "com.shopee.app",
            "com.lazada.android",
            "com.temu.android"
        )

        // Tên app ngoài thường xuất hiện trong hộp thoại "Cho phép mở ...?".
        // Chỉ bấm Từ chối khi hộp thoại nhắc đúng các app này, tránh nhầm
        // popup trong game có chữ "mở" + "cho phép".
        val EXTERNAL_APP_HINTS = listOf(
            "tiktok", "trill", "douyin", "musically", "aweme",
            "play store", "google play", "cửa hàng play", "ch play",
            "chrome", "trình duyệt", "browser", "facebook", "instagram",
            "youtube", "zalo", "shopee", "lazada", "temu"
        )

        // Hộp thoại hệ thống hỏi "Cho phép ... mở TikTok/Ch Play?" do game/ad bật lên.
        // Tự bấm Từ chối để không bị đưa sang app khác.
        val SYSTEM_DIALOG_PACKAGES = setOf(
            "android",
            "com.miui.securitycenter",
            "com.lbe.security.miui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.intentresolver",
            "com.miui.packageinstaller"
        )
    }

    private lateinit var prefs: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())

    // Phân tích ảnh chạy nền để không làm giật UI/ANR
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    // ---------------------------------------------------------------------
    // Chống phát hiện: mọi nhịp đều có khoảng ngẫu nhiên kiểu người.
    // ---------------------------------------------------------------------
    private fun randBetween(min: Long, max: Long): Long =
        if (max <= min) min else min + (Math.random() * (max - min + 1)).toLong()

    private fun nextClickGap() = randBetween(950, 1900)
    private fun nextBallGap() =
        randBetween(1400, 2700) + if (Math.random() < 0.12) randBetween(300, 900) else 0
    private fun nextResumeDelay() = randBetween(3500, 6500)
    private fun nextTickDelay() = randBetween(550, 950)
    private fun nextProcessGap() = randBetween(320, 680)
    private fun nextDenyGap() = randBetween(2200, 4300)
    private fun nextBackGap() = randBetween(1200, 2500)
    private fun nextStartGap() = randBetween(3200, 5400)
    private fun nextForcedRestartGap() = randBetween(90_000, 115_000)
    private fun nextClaimGap() = randBetween(3000, 5000)

    // Chống click liên tục giữa các nút (Nhận / Đóng / Từ chối)
    private var nextClickAllowedAt = 0L

    private fun canClick(now: Long): Boolean = now >= nextClickAllowedAt

    private fun markClick(now: Long = System.currentTimeMillis()) {
        nextClickAllowedAt = now + nextClickGap()
    }

    // Cooldown riêng cho nút Nhận, tránh bấm lại khi popup chưa đóng hẳn.
    private var nextClaimAllowedAt = 0L

    // Bấm banh màu
    private var nextBallAllowedAt = 0L
    private var ballTapCount = 0
    private var lastBallSkipLogTime = 0L

    // Sau khi nhận thưởng/đóng quảng cáo, tạm dừng bấm bóng để chờ game
    // quay lại màn hình chính rồi mới tiếp tục vòng lặp.
    private var resumeBallTapTime = 0L

    // Tắt tiếng khi quảng cáo chạy
    private val audioManager: AudioManager by lazy {
        getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    private var savedMusicVolume = -1
    private var isMutedForAd = false

    // Theo dõi quảng cáo "1/3" (playable) để tắt app + mở lại
    private var lastAdStartTime = 0L
    private var nextForcedRestartAllowedAt = 0L

    // Quảng cáo thưởng dạng "25s left to rewarded": đợi đúng số giây đó.
    private var rewardWaitSeconds = 0L
    private var rewardWaitUntil = 0L

    private fun nextRewardBuffer() = randBetween(800, 2500)

    // QC thưởng 30s đôi khi vẫn chưa trả về game đúng giờ: chờ ít nhất 35s
    // mới vuốt tắt/mở lại, tránh restart oan khi quảng cáo sắp kết thúc.
    private val REWARD_AD_MIN_WAIT_MS = 35_000L

    // Tránh chụp màn hình chồng chéo
    @Volatile
    private var screenshotInFlight = false

    @Volatile
    private var screenshotStartTime = 0L

    // Token để bỏ kết quả chụp ảnh cũ (khi đã đổi game/restart trong lúc phân tích).
    @Volatile
    private var screenshotGeneration = 0L
    private val MAX_TAP_AGE_MS = 1200L

    // Nhịp xử lý: ngoài sự kiện accessibility còn có tick định kỳ,
    // vì màn hình game có thể đứng yên (không phát sinh event) nhưng vẫn cần bấm banh.
    private var nextProcessAt = 0L

    private fun markProcess(now: Long) {
        nextProcessAt = now + nextProcessGap()
    }

    private fun canProcess(now: Long): Boolean = now >= nextProcessAt

    // Class activity gần nhất của game (bắt từ TYPE_WINDOW_STATE_CHANGED)
    private var lastWindowClassName: String? = null

    // Đang ở màn hình chơi (không phải quảng cáo/popup)
    private var onGameBoard = false

    // Vùng khay banh (tỷ lệ màn hình) theo từng game.
    // Orb Quest: khay giữa-dưới; Crystal Blast: khay sát đáy màn hình.
    private var ballRegion = floatArrayOf(0.26f, 0.75f, 0.60f, 0.82f)

    private fun updateBallRegion(pkg: String) {
        ballRegion = when (pkg) {
            "com.shadowgames.dev.crystal.blast" ->
                floatArrayOf(0.15f, 0.85f, 0.72f, 0.93f)
            "com.bubble.crush.stick.magicgames" ->
                // Khay banh Buble Crush nằm rộng và cao hơn Crystal Blast.
                floatArrayOf(0.10f, 0.90f, 0.52f, 0.90f)
            else ->
                floatArrayOf(0.26f, 0.75f, 0.60f, 0.82f)
        }
    }

    // Watchdog: quá 2 phút không có tiến triển thật sự thì khởi động lại game.
    private var lastProgressTime = 0L
    private var restartingGame = false
    private var restartTargetPackage: String? = null
    private val STUCK_TIMEOUT_MS = 2 * 60 * 1000L

    // Khi hết năng lượng / đạt hạn mức thưởng hôm nay: chờ đến nửa đêm (0:00).

    // Chỉ tăng bộ đếm khi quảng cáo thực sự biến mất sau lần bấm đóng.
    private var pendingAdCloseTime = 0L
    private var pendingAdPackage: String? = null
    private var pendingAdClass: String? = null
    private val AD_CLOSE_CONFIRM_DELAY_MS = 1500L
    private val AD_CLOSE_CONFIRM_TIMEOUT_MS = 15_000L

    private var nextDenyAllowedAt = 0L

    // Thống kê số quảng cáo đã bỏ qua theo từng loại.
    private val skipCountByType = mutableMapOf<AdDetector.AdType, Int>(
        AdDetector.AdType.REWARDED to 0,
        AdDetector.AdType.INTERSTITIAL to 0,
        AdDetector.AdType.BANNER to 0,
        AdDetector.AdType.APP_OPEN to 0,
        AdDetector.AdType.SPLASH to 0,
        AdDetector.AdType.UNKNOWN to 0
    )

    private fun markDeny(now: Long = System.currentTimeMillis()) {
        nextDenyAllowedAt = now + nextDenyGap()
    }

    /** Mili giây từ `now` đến 0:00 ngày hôm sau (đồng hồ địa phương). */
    private fun millisUntilNextMidnight(now: Long): Long {
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = now
        cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        return cal.timeInMillis - now
    }

    // Phát hiện vòng lặp "từ chối hộp thoại / quay lại game" liên tục do quảng cáo.
    private var externalBurstCount = 0
    private var externalBurstStartTime = 0L
    private val EXTERNAL_BURST_WINDOW_MS = 20_000L
    private val MAX_EXTERNAL_BURST = 3

    // Theo dõi app foreground gần nhất để phát hiện bị đưa sang Play Store/web
    private var lastForegroundPackage: String? = null
    private var lastAnyForegroundPackage: String? = null
    private var lastTrackedApp: String? = null
    private var lastTrackedAppTime = 0L
    private var lastGameForegroundTime = 0L
    private var nextBackAllowedAt = 0L
    private val AUTO_BACK_WINDOW_MS = 3 * 60 * 1000L
    // Nếu vắng mặt khỏi game lâu hơn ngưỡng này thì coi là người dùng quay lại
    // và reset mốc watchdog (tránh khởi động lại oan).
    private val RETURN_GRACE_MS = 10_000L

    // Nút Chơi/Bắt đầu/Tiếp tục
    private var nextStartAllowedAt = 0L

    // ---------------------------------------------------------------------
    // Phiên chơi: chỉ thao tác khi đang có phiên chơi thật. AD_CONTEXT vẫn là
    // một phần của phiên (đang xem QC), RESTARTING là trạng thái trung gian.
    // ---------------------------------------------------------------------
    private enum class GamePhase {
        IDLE,
        GAME_SESSION_ACTIVE,
        AD_CONTEXT,
        RESTARTING
    }

    private var gamePhase = GamePhase.IDLE

    /**
     * Mốc "service tự nhìn thấy quảng cáo trên game". Chỉ các sự kiện ngay sau
     * đó (bị đẩy sang app ngoài, hộp thoại hệ thống hỏi mở app) mới được coi là
     * do quảng cáo gây ra. Không đoán chỉ dựa vào package đang foreground.
     */
    private var adContextUntil = 0L
    private var adContextOwner: String? = null
    private val AD_CONTEXT_WINDOW_MS = 20_000L

    // Log chẩn đoán bị bỏ qua (giới hạn 10s/lần).
    private var nextAdContextSkipLogAt = 0L

    private fun isGameSessionLive(): Boolean =
        gamePhase == GamePhase.GAME_SESSION_ACTIVE || gamePhase == GamePhase.AD_CONTEXT

    private fun clearAdContext() {
        adContextUntil = 0L
        adContextOwner = null
    }

    /** Ghi nhận ngữ cảnh QC đáng tin cậy (service tự nhìn thấy QC trong game). */
    private fun noteAdContext(now: Long, pkg: String?) {
        val owner = pkg ?: lastTrackedApp
        if (!FRUIT_BLAST_PACKAGES.contains(owner.orEmpty())) return
        adContextUntil = now + AD_CONTEXT_WINDOW_MS
        adContextOwner = owner
        if (gamePhase != GamePhase.RESTARTING) gamePhase = GamePhase.AD_CONTEXT
    }

    /**
     * Có bằng chứng gần đây cho thấy sự kiện ngoài/hộp thoại hệ thống là hậu
     * quả của quảng cáo hay không.
     */
    private fun hasReliableAdContext(now: Long): Boolean {
        if (!isGameSessionLive()) return false
        if (now < adContextUntil &&
            FRUIT_BLAST_PACKAGES.contains(adContextOwner.orEmpty())
        ) return true
        if (pendingAdCloseTime > 0 &&
            now - pendingAdCloseTime <= AD_CLOSE_CONFIRM_TIMEOUT_MS
        ) return true
        if (rewardWaitSeconds > 0 && rewardWaitUntil > 0 &&
            now <= rewardWaitUntil + 3000L
        ) return true
        return false
    }

    /** Xác nhận phiên chơi khi game lên foreground. */
    private fun activateGameSession(pkg: String, now: Long) {
        if (gamePhase == GamePhase.RESTARTING) return
        val newSession = !isGameSessionLive()
        if (newSession) {
            Log.i(TAG, "Bắt đầu phiên chơi: $pkg")
            externalBurstCount = 0
            externalBurstStartTime = 0L
        }
        gamePhase = GamePhase.GAME_SESSION_ACTIVE
        lastTrackedApp = pkg
        lastTrackedAppTime = now
    }

    /** Kết thúc phiên chơi: người dùng rời game / service dừng / restart. */
    private fun deactivateGameSession(reason: String) {
        if (gamePhase == GamePhase.IDLE) return
        Log.i(TAG, "Kết thúc phiên chơi ($reason)")
        gamePhase = GamePhase.IDLE
        clearAdContext()
        externalBurstCount = 0
        externalBurstStartTime = 0L
        onGameBoard = false
    }

    private fun logSkippedWithoutAdContext(kind: String, now: Long) {
        if (now < nextAdContextSkipLogAt) return
        nextAdContextSkipLogAt = now + 10_000L
        Log.d(TAG, "Bỏ qua $kind: không có ngữ cảnh quảng cáo đáng tin cậy")
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            try {
                tick()
            } catch (e: Exception) {
                Log.w(TAG, "tick lỗi: ${e.message}")
            }
            handler.postDelayed(this, nextTickDelay())
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        isRunning = true
        gamePhase = GamePhase.IDLE
        clearAdContext()
        lastProgressTime = System.currentTimeMillis()
        Log.i(TAG, "AdSkipperService đã khởi động")
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        deactivateGameSession("service dừng")
        screenshotGeneration++
        resetRestartState()
        handler.removeCallbacksAndMessages(null)
        if (isMutedForAd) restoreVolumeAfterAd()
        try {
            analysisExecutor.shutdownNow()
        } catch (_: Exception) {
        }
        isRunning = false
        Log.i(TAG, "AdSkipperService đã dừng")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()

        // Cấu hình service lúc runtime (backup nếu XML config không hoạt động)
        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                          AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                          AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                          AccessibilityEvent.TYPE_VIEW_SCROLLED
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        info.notificationTimeout = 100
        info.flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                     AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                     AccessibilityServiceInfo.FLAG_REQUEST_ENHANCED_WEB_ACCESSIBILITY or
                     AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        serviceInfo = info

        isRunning = true
        gamePhase = GamePhase.IDLE
        clearAdContext()
        resetRestartState()
        lastProgressTime = System.currentTimeMillis()
        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, randBetween(350, 750))
        log("✅ Service đã kết nối và sẵn sàng")

        // Thông báo cho MainActivity
        sendBroadcastUpdate()
    }

    /**
     * Đánh dấu có tiến triển THẬT SỰ (đã về màn hình chơi, đã xử lý hộp thoại,
     * vừa khởi động lại game...). Không tính mỗi lần bấm banh, để watchdog
     * vẫn phát hiện được trường hợp bấm mãi mà không hoàn thành nhiệm vụ.
     */
    private fun markProgress() {
        lastProgressTime = System.currentTimeMillis()
    }

    // ---------------------------------------------------------------------
    // Vòng lặp định kỳ
    // ---------------------------------------------------------------------

    private fun safeRoot(): AccessibilityNodeInfo? = try {
        rootInActiveWindow
    } catch (e: Exception) {
        null
    }

    private fun isServiceEnabled(): Boolean =
        prefs.getBoolean(KEY_SERVICE_ENABLED, true)

    private fun tick() {
        if (!isRunning) return
        if (!isServiceEnabled()) return
        val now = System.currentTimeMillis()

        // Quá 15s vẫn không thấy về game: bỏ pending (KHÔNG tính đã bỏ qua QC,
        // vì quảng cáo có thể chưa thực sự đóng).
        if (pendingAdCloseTime > 0 && now - pendingAdCloseTime >= AD_CLOSE_CONFIRM_TIMEOUT_MS) {
            pendingAdCloseTime = 0L
            pendingAdPackage = null
            pendingAdClass = null
        }

        // Thỉnh thoảng bỏ qua một nhịp để phá chu kỳ đều đặn của máy.
        if (Math.random() < 0.07) return

        // Tự giải phóng cờ chụp ảnh nếu callback không bao giờ trả về
        if (screenshotInFlight && screenshotStartTime > 0 &&
            now - screenshotStartTime > 8000
        ) {
            screenshotInFlight = false
            screenshotGeneration++
        }

        val root = safeRoot()
        val pkg = try {
            root?.packageName?.toString()
        } catch (e: Exception) {
            null
        }

        try {
            if (pkg != null && SYSTEM_DIALOG_PACKAGES.contains(pkg)) {
                if (root != null) handleOpenAppDialog(root)
                return
            }

            if (pkg != null) {
                noteForeground(pkg, now)
                handleAccidentalNavigation(pkg, now)
            }

            runWatchdog(pkg, now)

            if (restartingGame) return
            if (pkg != null && FRUIT_BLAST_PACKAGES.contains(pkg) && canProcess(now)
            ) {
                markProcess(now)
                if (root != null) {
                    processCurrentScreen(pkg, lastWindowClassName, now, root)
                }
            }
        } finally {
            root?.recycle()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        if (!isServiceEnabled()) return
        val pkg = event.packageName?.toString() ?: return
        val now = System.currentTimeMillis()

        // Hộp thoại hệ thống "Cho phép ... mở TikTok/Ch Play?"
        if (SYSTEM_DIALOG_PACKAGES.contains(pkg)) {
            val root = safeRoot()
            if (root != null) {
                try {
                    handleOpenAppDialog(root)
                } finally {
                    root.recycle()
                }
            }
            return
        }

        noteForeground(pkg, now)
        handleAccidentalNavigation(pkg, now)

        // Ghi nhớ activity gần nhất Sau khi noteForeground() — nếu không,
        // lệnh xoá class ở noteForeground() sẽ ghi đè class vừa lấy được.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            FRUIT_BLAST_PACKAGES.contains(pkg)
        ) {
            val cls = event.className?.toString()
            if (!cls.isNullOrEmpty()) lastWindowClassName = cls
        }

        // Chỉ xử lý sự kiện từ game được theo dõi
        if (!FRUIT_BLAST_PACKAGES.contains(pkg)) return
        if (restartingGame) return
        if (!canProcess(now)) return
        markProcess(now)

        val root = safeRoot() ?: return
        // Event có thể đến từ cửa sổ khác với rootInActiveWindow — dùng package
        // của root để tránh bấm nhầm UI lạ khi vẫn tưởng đang ở game.
        val rootPkg = try {
            root.packageName?.toString()
        } catch (e: Exception) {
            null
        }
        if (rootPkg != null && rootPkg != pkg && !FRUIT_BLAST_PACKAGES.contains(rootPkg)) {
            root.recycle()
            return
        }
        try {
            processCurrentScreen(rootPkg ?: pkg, lastWindowClassName, now, root)
        } finally {
            root.recycle()
        }
    }

    // ---------------------------------------------------------------------
    // Theo dõi app foreground / quay lại game
    // ---------------------------------------------------------------------

    private fun isIgnorablePackage(pkg: String): Boolean =
        pkg == "com.android.systemui" ||
        pkg == "com.google.android.inputmethod.latin" ||
        pkg == "com.miui.securityinputmethod" ||
        pkg == "com.miui.rom.inputmethod" ||
        pkg.endsWith(".inputmethod") ||
        pkg.contains("inputmethod")

    private fun noteForeground(pkg: String, now: Long) {
        if (isIgnorablePackage(pkg)) return

        if (FRUIT_BLAST_PACKAGES.contains(pkg)) {
            activateGameSession(pkg, now)
            // lastAnyForegroundPackage có thể là app ngoài (Ch Play/web) — dùng nó
            // để nhận diện trường hợp quay lại game sau một khoảng vắng mặt.
            if (pkg != lastForegroundPackage || lastAnyForegroundPackage != pkg) {
                val gap = now - lastGameForegroundTime
                // Quảng cáo có thể đẩy qua lại giữa 2 game liên tục. Chỉ coi là
                // đổi game THẬT sau một khoảng vắng mặt; nếu không, delay 5s bị
                // đặt lại mãi khiến service không bao giờ bấm banh.
                if (gap > RETURN_GRACE_MS) {
                    onGameBoard = false
                    resumeBallTapTime = now + nextResumeDelay()
                    lastWindowClassName = null
                    markProgress()
                } else {
                    resumeBallTapTime = maxOf(resumeBallTapTime, now + 1000L)
                }
            }
            lastGameForegroundTime = now
            lastTrackedApp = pkg
            lastTrackedAppTime = now
            // CHỈ cập nhật khi là game được theo dõi. Nếu cập nhật cho cả app
            // khác (OpenCode, Home, QC...) thì mỗi event lại đổi giá trị này,
            // khiến resumeBallTapTime bị đẩy +1s mãi và không bấm banh được.
            lastForegroundPackage = pkg
        } else if (isGameSessionLive() && !hasReliableAdContext(now)) {
            // Người dùng chủ động rời game: kết thúc phiên chơi. Không tự
            // can thiệp vào điều hướng của họ khi không có ngữ cảnh QC.
            deactivateGameSession("rời sang $pkg")
        }
        lastAnyForegroundPackage = pkg
    }

    private fun isExternalPackage(pkg: String): Boolean =
        PLAY_STORE_PACKAGES.contains(pkg) ||
        BROWSER_PACKAGES.contains(pkg) ||
        TIKTOK_PACKAGES.contains(pkg) ||
        OTHER_EXTERNAL_PACKAGES.contains(pkg)

    /**
     * Chọn đúng game đang/đã được theo dõi. Ưu tiên package vừa xử lý,
     * sau đó đến app foreground gần nhất. Không bao giờ trả package ngoài danh sách.
     */
    private fun resolveTrackedPackage(preferred: String?): String? {
        if (!preferred.isNullOrEmpty() && FRUIT_BLAST_PACKAGES.contains(preferred)) return preferred
        if (!lastTrackedApp.isNullOrEmpty() && FRUIT_BLAST_PACKAGES.contains(lastTrackedApp)) {
            return lastTrackedApp
        }
        if (!lastForegroundPackage.isNullOrEmpty() &&
            FRUIT_BLAST_PACKAGES.contains(lastForegroundPackage)
        ) {
            return lastForegroundPackage
        }
        return null
    }

    /**
     * Đếm số lần bị đẩy sang app ngoài / bấm Từ chối trong một khoảng ngắn.
     * Nếu lặp liên tục thì khởi động lại đúng game thay vì bấm mãi.
     */
    private fun noteExternalAppBurst(reason: String, now: Long): Boolean {
        // Không restart game vì các lần mở app ngoài khi không có bằng chứng QC.
        if (!hasReliableAdContext(now)) return false
        if (now - externalBurstStartTime > EXTERNAL_BURST_WINDOW_MS) {
            externalBurstStartTime = now
            externalBurstCount = 0
        }
        externalBurstCount++
        if (externalBurstCount < MAX_EXTERNAL_BURST) return false

        val target = resolveTrackedPackage(lastTrackedApp)
        externalBurstCount = 0
        externalBurstStartTime = 0L
        if (target != null) {
            log("⚠️ $reason lặp $MAX_EXTERNAL_BURST lần — khởi động lại $target")
            restartTrackedGame(target, reason)
            return true
        }
        return false
    }

    private fun handleAccidentalNavigation(pkg: String, now: Long) {
        if (restartingGame) return
        if (!isExternalPackage(pkg)) return
        if (!isGameSessionLive()) return

        // Chỉ xử lý điều hướng ngoài khi có bằng chứng gần đây service thấy QC
        // trên game (hoặc vừa bấm Nhận/đóng QC, hoặc đang đợi QC thưởng).
        // Nếu không, đây có thể là người dùng chủ động mở app khác.
        if (!hasReliableAdContext(now)) {
            logSkippedWithoutAdContext("điều hướng sang $pkg", now)
            return
        }

        val target = resolveTrackedPackage(lastTrackedApp) ?: return
        // Chỉ tự quay lại nếu game vừa được dùng gần đây.
        if (now - lastTrackedAppTime > AUTO_BACK_WINDOW_MS) return
        if (now < nextBackAllowedAt) return

        if (noteExternalAppBurst("Bị đẩy sang $pkg liên tục", now)) return
        nextBackAllowedAt = now + nextBackGap()
        Log.i(TAG, "QC đẩy sang $pkg, tự động quay lại $target")
        handler.postDelayed({
            if (!restartingGame && isRunning) performGlobalAction(GLOBAL_ACTION_BACK)
        }, randBetween(220, 520))
    }

    // ---------------------------------------------------------------------
    // Watchdog
    // ---------------------------------------------------------------------

    private fun runWatchdog(pkg: String?, now: Long) {
        if (restartingGame) return
        if (!isGameSessionLive()) return
        val tracked = lastTrackedApp ?: return
        if (!FRUIT_BLAST_PACKAGES.contains(tracked)) return
        // Chỉ khởi động lại khi game đang thực sự ở foreground,
        // tránh kéo người dùng ra khỏi app khác.
        if (pkg != tracked) return
        if (lastProgressTime <= 0) return
        if (now - lastProgressTime <= STUCK_TIMEOUT_MS) return

        restartTrackedGame(tracked, "Quá 2 phút không có tiến triển")
    }

    /**
     * Đóng quảng cáo "1/3" bằng cách mở đa nhiệm, vuốt tắt card, rồi mở lại
     * ĐÚNG game đã xử lý (Orb Quest -> Orb Quest, Crystal Blast -> Crystal Blast).
     */
    private fun restartTrackedGame(pkg: String, reason: String) {
        if (restartingGame) return
        val target = resolveTrackedPackage(pkg) ?: run {
            Log.w(TAG, "Không xác định được game để khởi động lại (nhận $pkg)")
            return
        }
        restartingGame = true
        gamePhase = GamePhase.RESTARTING
        clearAdContext()
        externalBurstCount = 0
        externalBurstStartTime = 0L
        restartTargetPackage = target
        markProgress()
        onGameBoard = false
        resumeBallTapTime = 0
        screenshotInFlight = false
        screenshotGeneration++
        lastAdStartTime = 0L
        rewardWaitSeconds = 0L
        rewardWaitUntil = 0L
        if (isMutedForAd) restoreVolumeAfterAd()
        log("⚠️ $reason — mở đa nhiệm, vuốt tắt và mở lại $target")

        // 1) Mở đa nhiệm. Không tin vào giá trị trả về — kiểm tra cửa sổ thật.
        val recentsRequested = performGlobalAction(GLOBAL_ACTION_RECENTS)

        handler.postDelayed({
            if (!isRunning) {
                resetRestartState()
                return@postDelayed
            }
            // 2) Vuốt tắt card trong đa nhiệm nếu recents thật sự đang hiện.
            val recentsVisible = isRecentsVisibleNow()
            if (recentsVisible) {
                swipeUpToDismissRecentCard()
                Log.d(TAG, "Đang ở đa nhiệm — đã vuốt tắt card")
            } else {
                // Không vuốt trên Home thường (dễ mở app drawer / đổi trang).
                Log.d(
                    TAG,
                    "Không xác nhận đa nhiệm (requested=$recentsRequested, " +
                        "pkg=${currentRootPackage()}) — về Home"
                )
                performGlobalAction(GLOBAL_ACTION_HOME)
            }

            handler.postDelayed({
                if (!isRunning) {
                    resetRestartState()
                    return@postDelayed
                }
                // 3) Dọn tiến trình còn lại của đúng game này.
                try {
                    val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                    am.killBackgroundProcesses(target)
                } catch (e: Exception) {
                    Log.w(TAG, "killBackgroundProcesses lỗi: ${e.message}")
                }

                handler.postDelayed({
                    if (!isRunning) {
                        resetRestartState()
                        return@postDelayed
                    }
                    // 4) Mở lại đúng package, có retry nếu chưa lên foreground.
                    launchGameWithRetry(target)
                }, randBetween(1000, 1500))
            }, randBetween(800, 1200))
        }, randBetween(900, 1400))
    }

    /** Package của cửa sổ đang active (để kiểm tra recents/foreground). */
    private fun currentRootPackage(): String? {
        val root = safeRoot() ?: return null
        val p = try {
            root.packageName?.toString()
        } catch (e: Exception) {
            null
        }
        root.recycle()
        return p
    }

    /**
     * MIUI dùng chung class Launcher cho Home và đa nhiệm, nhưng đa nhiệm có
     * node `com.miui.home:id/recents_container` — dùng id này để phân biệt.
     */
    private fun isRecentsVisibleNow(): Boolean {
        val root = safeRoot() ?: return false
        var found = false
        var budget = 200
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 20 || budget <= 0 || found) return
            budget--
            val id = node.viewIdResourceName?.lowercase() ?: ""
            val cls = node.className?.toString()?.lowercase() ?: ""
            if (id.contains("recents") || cls.contains("recent") || cls.contains("overview")) {
                found = true
                return
            }
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }
        visit(root, 0)
        root.recycle()
        return found
    }

    /** Xóa sạch trạng thái restart (dùng cả khi service bị ngắt giữa chừng). */
    private fun resetRestartState() {
        restartingGame = false
        restartTargetPackage = null
        lastWindowClassName = null
        clearAdContext()
        if (gamePhase == GamePhase.RESTARTING) gamePhase = GamePhase.IDLE
    }

    /** Kết thúc sequence restart, cho phép vòng lặp tiếp tục. */
    private fun finishRestart() {
        resetRestartState()
        gamePhase = GamePhase.IDLE // sẽ tự ACTIVE khi game lên foreground
        resumeBallTapTime = System.currentTimeMillis() + nextResumeDelay()
        markProgress()
    }

    private fun launchViaStartActivity(target: String): Boolean = try {
        val launch = packageManager.getLaunchIntentForPackage(target)
        if (launch == null) {
            log("❌ Không tìm thấy $target để mở lại")
            false
        } else {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            startActivity(launch)
            log("🔄 Đã gọi startActivity mở lại $target")
            true
        }
    } catch (e: Exception) {
        Log.w(TAG, "startActivity lỗi: ${e.message}")
        false
    }

    /**
     * Mở app bằng cách chạm vào icon trên màn hình Home. MIUI chặn startActivity
     * từ service/background, nhưng gesture tap thì được coi như thao tác người dùng.
     */
    private fun tapHomeAppIcon(target: String): Boolean {
        var label = try {
            packageManager.getApplicationLabel(
                packageManager.getApplicationInfo(target, 0)
            ).toString()
        } catch (e: Exception) {
            ""
        }
        // PM đôi khi trả chính package name (app vừa bị kill) — dùng nhãn dự phòng.
        if (label.isEmpty() || label == target) {
            label = when (target) {
                "com.omndev.mqgame.globeblast" -> "Orb Quest"
                "com.shadowgames.dev.crystal.blast" -> "Crystal Blast"
                "com.bubble.crush.stick.magicgames" -> "Bubble Crush"
                else -> target.substringAfterLast('.')
            }
        }
        val root = safeRoot() ?: return false
        var match: AccessibilityNodeInfo? = null
        var budget = 300
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 20 || budget <= 0 || match != null) return
            budget--
            val text = node.text?.toString()?.trim()?.lowercase() ?: ""
            val desc = node.contentDescription?.toString()?.trim()?.lowercase() ?: ""
            val l = label.lowercase()
            if ((text == l || desc == l || text.contains(l) || desc.contains(l)) &&
                node.isVisibleToUser
            ) {
                match = node
                return
            }
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }
        visit(root, 0)

        val node = match
        if (node == null) {
            root.recycle()
            return false
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        val clicked = if (r.width() > 0 && r.height() > 0) {
            dispatchTap(r.centerX(), r.centerY())
        } else {
            performClickOnNode(node)
        }
        root.recycle()
        if (clicked) log("🔄 Đã chạm icon '$label' để mở lại $target")
        return clicked
    }

    /**
     * Về Home rồi chạm icon app để mở lại. Nếu không thấy icon, thử startActivity.
     */
    private fun launchGameWithRetry(target: String, attempt: Int = 0) {
        performGlobalAction(GLOBAL_ACTION_HOME)
        handler.postDelayed({
            if (!isRunning) {
                finishRestart()
                return@postDelayed
            }
            val launched = if (attempt == 0) tapHomeAppIcon(target) else launchViaStartActivity(target)
            if (!launched) {
                if (attempt < 1) {
                    log("⚠️ Không thấy icon '$target' trên Home — thử startActivity")
                    launchGameWithRetry(target, 1)
                } else {
                    log("❌ Không mở lại được $target")
                    finishRestart()
                }
                return@postDelayed
            }
            handler.postDelayed({
                if (!isRunning) {
                    finishRestart()
                    return@postDelayed
                }
                if (currentRootPackage() == target) {
                    log("✅ $target đã lên foreground")
                    finishRestart()
                } else if (attempt < 1) {
                    log("⚠️ $target chưa lên foreground — thử startActivity")
                    launchGameWithRetry(target, 1)
                } else {
                    log("❌ Vẫn không đưa được $target lên foreground")
                    finishRestart()
                }
            }, randBetween(1200, 1800))
        }, randBetween(500, 900))
    }

    /** Vuốt card đang focus trong màn hình đa nhiệm lên trên để tắt nó. */
    private fun swipeUpToDismissRecentCard() {
        try {
            val dm = resources.displayMetrics
            val w = dm.widthPixels
            val h = dm.heightPixels
            if (w <= 0 || h <= 0) return
            val startX = (w * (0.48 + Math.random() * 0.04)).toFloat()
            val endX = startX + (w * (0.01 + Math.random() * 0.02)).toFloat()
            val startY = (h * (0.70 + Math.random() * 0.04)).toFloat()
            val endY = (h * (0.20 + Math.random() * 0.04)).toFloat()
            val path = Path().apply {
                moveTo(startX, startY)
                lineTo(endX, endY)
            }
            val stroke = GestureDescription.StrokeDescription(
                path,
                randBetween(0, 60),
                randBetween(230, 360)
            )
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
            Log.d(TAG, "Đã vuốt tắt card trong đa nhiệm")
        } catch (e: Exception) {
            Log.w(TAG, "Vuốt đa nhiệm lỗi: ${e.message}")
        }
    }

    // ---------------------------------------------------------------------
    // Âm lượng: tắt tiếng khi quảng cáo chạy
    // ---------------------------------------------------------------------

    private fun muteForAd() {
        try {
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            // Chỉ lưu sau khi set thành công, tránh khôi phục sai về sau.
            if (savedMusicVolume < 0) savedMusicVolume = cur
            isMutedForAd = true
            Log.d(TAG, "Đã tắt tiếng quảng cáo (volume $cur -> 0, max=$max)")
        } catch (e: Exception) {
            Log.w(TAG, "Tắt tiếng lỗi: ${e.message}")
        }
    }

    private fun restoreVolumeAfterAd() {
        try {
            if (savedMusicVolume >= 0) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, savedMusicVolume, 0)
                Log.d(TAG, "Đã khôi phục âm lượng: $savedMusicVolume")
            }
            isMutedForAd = false
            savedMusicVolume = -1
        } catch (e: Exception) {
            Log.w(TAG, "Khôi phục âm lượng lỗi: ${e.message}")
            isMutedForAd = false
        }
    }

    // ---------------------------------------------------------------------
    // Xử lý màn hình hiện tại
    // ---------------------------------------------------------------------

    private fun processCurrentScreen(
        pkg: String,
        windowClass: String?,
        now: Long,
        root: AccessibilityNodeInfo
    ) {
        updateBallRegion(pkg)

        // Quảng cáo nếu class activity là ad HOẶC trong cây node có dấu hiệu SDK ad
        val classAd = AdDetector.isAdWindow(pkg, windowClass)
        val contentAd = AdDetector.rootLooksLikeAd(root)
        val adWindow = classAd || contentAd
        // Service tự thấy QC trên game: đây là bằng chứng đáng tin để sau này
        // phân biệt điều hướng/hộp thoại do QC gây ra hay do người dùng.
        if (adWindow) noteAdContext(now, pkg)

        // Tắt tiếng khi quảng cáo chạy, khôi phục khi về bàn chơi
        if (adWindow) {
            if (!isMutedForAd) muteForAd()
            if (lastAdStartTime == 0L) {
                lastAdStartTime = now
                if (AdDetector.isRewardCountdownAd(root)) {
                    Log.d(TAG, "Nhận diện QC thưởng dạng 'left to rewarded'")
                }
            }
            // Trích "25s left to rewarded" -> phải đợi đúng 25 giây (thêm buffer nhỏ).
            if (rewardWaitSeconds <= 0) {
                val secs = AdDetector.extractRewardCountdownSeconds(root)
                if (secs != null && secs > 0) {
                    rewardWaitSeconds = secs
                    rewardWaitUntil = now +
                        maxOf(secs * 1000L + nextRewardBuffer(), REWARD_AD_MIN_WAIT_MS)
                    val untilStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                        .format(Date(rewardWaitUntil))
                    log("QC thưởng còn ${secs}s — đợi đến $untilStr")
                }
            }
        } else {
            if (isMutedForAd) restoreVolumeAfterAd()
            lastAdStartTime = 0L
            rewardWaitSeconds = 0L
            rewardWaitUntil = 0L
            val adType = AdDetector.detectAdType(pkg, windowClass, root)
            confirmAdSkipped(now, adType)
        }

        // Đang trong quảng cáo có đồng hồ "x s left to rewarded":
        // KHÔNG bấm gì (đặc biệt "Continue" trong hộp "Confirm to close?").
        if (adWindow && rewardWaitSeconds > 0 && now < rewardWaitUntil) return

        // Bỏ qua hoàn toàn hệ thống Lucky Bag (túi may mắn) — không bấm nhận.
        if (adWindow && AdDetector.isLuckyBagPopup(root)) {
            Log.d(TAG, getString(R.string.log_skipped_lucky_bag))
            return
        }

        // Kiểm tra hết năng lượng / đạt hạn mức thưởng hôm nay.
        if (AdDetector.hasNoEnergy(root)) {
            Log.i(TAG, getString(R.string.log_no_energy))
            gamePhase = GamePhase.IDLE
            resumeBallTapTime = now + millisUntilNextMidnight(now)
            return
        }

        // 1) Popup nhận thưởng / nút Nhận
        val claimButton = AdDetector.findClaimButton(root)
        // Luôn cần tiêu đề thưởng để tránh bấm nhầm nút "Yêu cầu"/"Nhận" ngoài popup.
        if (claimButton != null && now >= nextClaimAllowedAt &&
            AdDetector.hasRewardTitle(root) &&
            !AdDetector.isLuckyBagPopup(root)
        ) {
            if (canClick(now)) {
                if (performReliableClickOnNode(claimButton)) {
                    markClick(now)
                    noteAdContext(now, pkg)
                    nextClaimAllowedAt = now + nextClaimGap()
                    resumeBallTapTime = now + nextResumeDelay()
                    onGameBoard = false
                    Log.i(TAG, "Đã bấm Nhận thưởng")
                }
            }
            return
        }

        // 2) Nút đóng quảng cáo — CHỈ tìm khi chắc chắn đang ở cửa sổ quảng cáo.
        // Nếu không, nút "Đóng"/"X" của game có thể bị bấm nhầm.
        var closeButton: AccessibilityNodeInfo? = null
        if (adWindow) {
            val hasFeedback = AdDetector.hasFeedbackPopup(root)
            val hasConfirm = AdDetector.hasConfirmCloseDialog(root)
            closeButton = AdDetector.findCloseButton(
                root,
                allowEmptySquare = true,
                allowWeakTexts = !hasConfirm && !hasFeedback
            )
            // Popup feedback / confirm-close: KHÔNG dùng fallback vị trí, dễ bấm
            // nhầm icon đánh giá hoặc nút "Continue".
            if (closeButton == null && !hasFeedback && !hasConfirm) {
                closeButton = AdDetector.findPositionBasedCloseButton(root)
            }
            if (closeButton == null && hasFeedback) {
                Log.d(TAG, "Bỏ qua popup feedback (không bấm icon feedback)")
            }
            if (closeButton == null && hasConfirm) {
                Log.d(TAG, "Bỏ qua hộp xác nhận đóng QC (không bấm Continue)")
            }
        }
        if (closeButton != null) {
            if (canClick(now)) {
                val r = Rect()
                closeButton.getBoundsInScreen(r)
                val clicked = if (r.width() > 0 && r.height() > 0) {
                    // Quảng cáo thường nằm trong WebView, performAction(ACTION_CLICK)
                    // có thể báo thành công nhưng không thực sự đóng. Ưu tiên tap
                    // bằng gesture đúng tâm nút.
                    dispatchTap(r.centerX(), r.centerY())
                } else {
                    performClickOnNode(closeButton)
                }
                if (clicked) {
                    markClick(now)
                    noteAdContext(now, pkg)
                    resumeBallTapTime = now + nextResumeDelay()
                    onGameBoard = false
                    onAdCloseClicked(pkg, windowClass, now)
                }
            }
            return
        }

        // 3) Vẫn đang trong quảng cáo (đếm ngược/playable) -> xử lý đặc biệt
        if (adWindow) {
            onGameBoard = false

            // QC thưởng "25s left to rewarded": hết giờ mà vẫn không về game
            // thì khởi động lại (đã chờ ở bước trên).
            if (rewardWaitSeconds > 0 && now >= rewardWaitUntil &&
                now >= nextForcedRestartAllowedAt && !restartingGame
            ) {
                val waited = rewardWaitSeconds
                rewardWaitSeconds = 0L
                rewardWaitUntil = 0L
                nextForcedRestartAllowedAt = now + nextForcedRestartGap()
                restartTrackedGame(pkg, "QC thưởng ${waited}s không kết thúc")
                return
            }

            // Quảng cáo dạng "1/3" (playable, không có nút đóng): tắt app + mở lại
            if (AdDetector.isPlayableAd(root) &&
                lastAdStartTime > 0 &&
                now - lastAdStartTime >= 10000 &&
                now >= nextForcedRestartAllowedAt &&
                !restartingGame
            ) {
                nextForcedRestartAllowedAt = now + nextForcedRestartGap()
                restartTrackedGame(pkg, "Quảng cáo dạng 1/3 không đóng được")
            }
            return
        }

        // 4) Cửa sổ không toàn màn hình -> đang có popup/dialog che game,
        //    không bấm banh để tránh bấm nhầm nút trong popup.
        if (!isFullScreenWindow(root)) {
            onGameBoard = false
            tryClickStartButton(root, now)
            return
        }

        // 5) Màn hình chơi
        if (!onGameBoard) {
            onGameBoard = true
            markProgress()
            Log.d(TAG, "Đã về màn hình chơi")
        }
        // Hết quảng cáo, về lại bàn chơi trong cùng phiên.
        if (!isGameSessionLive()) activateGameSession(pkg, now)
        else if (gamePhase == GamePhase.AD_CONTEXT) gamePhase = GamePhase.GAME_SESSION_ACTIVE

        // Sau khi khởi động lại, game có thể đứng ở menu: bấm Chơi/Bắt đầu.
        if (tryClickStartButton(root, now)) return

        tryTapRandomBall(now)
    }

    private fun isFullScreenWindow(root: AccessibilityNodeInfo): Boolean {
        val r = Rect()
        root.getBoundsInScreen(r)
        val dm = resources.displayMetrics
        if (dm.widthPixels <= 0 || dm.heightPixels <= 0) return true
        return r.width() >= dm.widthPixels * 0.9f &&
               r.height() >= dm.heightPixels * 0.85f
    }

    /**
     * Bấm nút Chơi/Bắt đầu/Tiếp tục nếu đang ở menu (sau khi restart game).
     * Có cooldown để không bấm lặp liên tục.
     */
    private fun tryClickStartButton(root: AccessibilityNodeInfo, now: Long): Boolean {
        if (now < nextStartAllowedAt) return false
        if (!canClick(now)) return false

        val texts = listOf(
            "chơi ngay", "chơi tiếp", "chơi", "bắt đầu", "vào chơi",
            "quay lại trò chơi", "tiếp tục", "play", "start", "continue", "resume"
        )
        val dm = resources.displayMetrics
        if (dm.widthPixels <= 0 || dm.heightPixels <= 0) return false

        for (text in texts) {
            val nodes = try {
                root.findAccessibilityNodeInfosByText(text)
            } catch (_: Exception) {
                continue
            }
            for (node in nodes) {
                val label = node.text?.toString()?.trim()?.lowercase() ?: continue
                if (label != text) continue
                if (!node.isVisibleToUser) continue

                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() <= 0 || r.height() <= 0) continue

                val cx = r.centerX().toFloat() / dm.widthPixels
                val cy = r.centerY().toFloat() / dm.heightPixels
                if (cx < 0.15f || cx > 0.85f || cy < 0.25f || cy > 0.85f) continue

                if (performClickOnNode(node)) {
                    nextStartAllowedAt = now + nextStartGap()
                    markClick(now)
                    resumeBallTapTime = now + nextResumeDelay()
                    log("Đã bấm nút bắt đầu/tiếp tục: $label")
                    return true
                }
            }
        }
        return false
    }

    // ---------------------------------------------------------------------
    // Chụp màn hình + phát hiện banh màu
    // ---------------------------------------------------------------------

    /**
     * Chụp màn hình, tìm một quả banh màu ngẫu nhiên rồi bấm đúng vào tâm banh.
     * Không bấm theo toạ độ ngẫu nhiên để tránh trúng nút UI/cửa hàng.
     */
    private fun tryTapRandomBall(now: Long) {
        if (!isGameSessionLive()) return
        // Log chẩn đoán mỗi 5s khi không bấm được.
        if (now - lastBallSkipLogTime >= 5000 &&
            (now < resumeBallTapTime || now < nextBallAllowedAt || screenshotInFlight)
        ) {
            lastBallSkipLogTime = now
            Log.d(
                TAG,
                "Chờ bấm banh: resume=${resumeBallTapTime - now}ms, " +
                    "gap=${nextBallAllowedAt - now}ms, shot=$screenshotInFlight"
            )
        }
        // Đang chờ quay lại màn hình chính sau khi nhận thưởng/đóng quảng cáo
        if (now < resumeBallTapTime) return
        if (now < nextBallAllowedAt) return
        if (screenshotInFlight) return

        nextBallAllowedAt = now + nextBallGap()

        // API < 30 không hỗ trợ chụp màn hình qua AccessibilityService:
        // fallback bấm vào vùng trung tâm bàn chơi.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            tapAtRandomBoardPoint()
            return
        }

        screenshotInFlight = true
        screenshotStartTime = now
        screenshotGeneration++
        val generation = screenshotGeneration
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    var software: Bitmap? = null
                    try {
                        val buffer = screenshot.hardwareBuffer
                        try {
                            val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            software = hardware?.copy(Bitmap.Config.ARGB_8888, false)
                            hardware?.recycle()
                        } finally {
                            try { buffer.close() } catch (_: Exception) {}
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Không đọc được ảnh chụp màn hình: ${e.message}")
                    }

                    val bmp = software
                    if (bmp == null || bmp.isRecycled) {
                        if (screenshotGeneration == generation) screenshotInFlight = false
                        return
                    }

                    try {
                        analysisExecutor.execute {
                            try {
                                val point = detectRandomBall(bmp)
                                if (point != null) {
                                    val tapTime = System.currentTimeMillis()
                                    handler.post {
                                        // Bỏ kết quả cũ nếu đã restart/đổi game trong lúc phân tích.
                                        if (screenshotGeneration != generation ||
                                            !isRunning || restartingGame ||
                                            System.currentTimeMillis() - tapTime > MAX_TAP_AGE_MS
                                        ) return@post
                                        tapBall(point.first, point.second)
                                    }
                                } else {
                                    Log.d(TAG, "Không tìm thấy banh màu, chờ lần sau")
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "Phân tích ảnh lỗi: ${e.message}")
                            } finally {
                                bmp.recycle()
                                if (screenshotGeneration == generation) screenshotInFlight = false
                            }
                        }
                    } catch (e: Exception) {
                        bmp.recycle()
                        if (screenshotGeneration == generation) screenshotInFlight = false
                    }
                }

                override fun onFailure(errorCode: Int) {
                    if (screenshotGeneration == generation) screenshotInFlight = false
                    Log.w(TAG, "Chụp màn hình thất bại (mã $errorCode), thử lại sau")
                }
            })
        } catch (e: Exception) {
            screenshotInFlight = false
            Log.w(TAG, "takeScreenshot lỗi: ${e.message}")
        }
    }

    /**
     * Phân tích ảnh chụp màn hình để tìm một quả banh có màu CHIẾM ĐA SỐ
     * trong khay banh (ammo) ở nửa dưới màn hình (vùng theo từng game).
     *
     * Cách làm:
     *  - Lọc pixel "banh màu" theo độ rực cao (sat >= 0.5).
     *  - Xác định tông màu chiếm đa số (hue bucket có nhiều pixel banh nhất).
     *  - Chỉ giữ pixel banh thuộc tông màu đa số (±1 bucket để dung sai).
     *  - Với mỗi điểm, tính tỉ lệ pixel banh-majority trong đĩa bán kính 6 px.
     *    Nếu >= 0.80 -> điểm nằm chắc chắn trên một quả banh majority.
     *  - Chọn ngẫu nhiên một điểm.
     *
     * @return toạ độ tâm banh trên màn hình, hoặc null nếu không tìm thấy
     */
    private fun detectRandomBall(bitmap: Bitmap): Pair<Int, Int>? {
        val srcW = bitmap.width
        val srcH = bitmap.height
        if (srcW <= 0 || srcH <= 0) return null
        // Chụp một snapshot để luồng phân tích không đọc vùng đang bị main thread thay đổi.
        val region = ballRegion

        val targetW = 270
        val scale = targetW.toFloat() / srcW
        val dw = targetW
        val dh = (srcH * scale).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(bitmap, dw, dh, false)
        val pixels = IntArray(dw * dh)
        small.getPixels(pixels, 0, dw, 0, 0, dw, dh)
        if (small !== bitmap) small.recycle()

        // Vùng khay banh đã hiệu chuẩn theo từng game
        val x0 = (dw * region[0]).toInt().coerceIn(0, dw - 1)
        val x1 = (dw * region[1]).toInt().coerceIn(x0 + 1, dw)
        val y0 = (dh * region[2]).toInt().coerceIn(0, dh - 1)
        val y1 = (dh * region[3]).toInt().coerceIn(y0 + 1, dh)

        // Mặt nạ pixel "banh màu" (sat >= 0.5), không phụ thuộc độ sáng.
        val isBall = BooleanArray(dw * dh)
        var ballCount = 0
        for (y in y0 until y1) {
            val row = y * dw
            for (x in x0 until x1) {
                val c = pixels[row + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val mx = maxOf(r, g, b)
                if (mx < 40) continue
                val mn = minOf(r, g, b)
                val sat = (mx - mn).toFloat() / mx
                if (sat < 0.50f) continue
                isBall[row + x] = true
                ballCount++
            }
        }
        if (ballCount < 200) {
            Log.d(TAG, "Banh: mask quá ít ($ballCount), bỏ qua")
            return null
        }

        // Xác định tông màu chiếm đa số (hue bucket 30°) trong các pixel banh.
        val hueBuckets = IntArray(12)
        for (y in y0 until y1) {
            val row = y * dw
            for (x in x0 until x1) {
                if (!isBall[row + x]) continue
                val c = pixels[row + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val hue = computeHue(r, g, b)
                val bucket = (hue * 12f).toInt().coerceIn(0, 11)
                if (!isBallHueBucket(bucket)) continue
                hueBuckets[bucket]++
            }
        }
        var dominantBucket = 0
        var dominantCount = 0
        for (i in hueBuckets.indices) {
            if (hueBuckets[i] > dominantCount) {
                dominantCount = hueBuckets[i]
                dominantBucket = i
            }
        }
        // So tỷ lệ trong TỔNG màu banh hợp lệ, không phải trong mask có cả nền xanh.
        val allowedCount = hueBuckets.sum()
        if (allowedCount < 200) {
            Log.d(TAG, "Banh: màu banh hợp lệ quá ít ($allowedCount), bỏ qua")
            return null
        }
        // Nhiều tông màu trong khay (≥7 màu) thì mỗi tông chỉ ~12%; dùng ngưỡng 8%.
        if (dominantCount < maxOf(allowedCount * 0.08f, 100f)) {
            Log.d(TAG, "Banh: không có tông màu chiếm đa số, bỏ qua")
            return null
        }

        // Mặt nạ chỉ giữ pixel banh thuộc tông màu đa số (±1 bucket dung sai).
        val mask = BooleanArray(dw * dh)
        var maskCount = 0
        for (y in y0 until y1) {
            val row = y * dw
            for (x in x0 until x1) {
                if (!isBall[row + x]) continue
                val c = pixels[row + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val hue = computeHue(r, g, b)
                val bucket = (hue * 12f).toInt().coerceIn(0, 11)
                if (!isBallHueBucket(bucket)) continue
                val diff = kotlin.math.abs(bucket - dominantBucket)
                val wrapDiff = minOf(diff, 12 - diff)
                if (wrapDiff <= 1) {
                    mask[row + x] = true
                    maskCount++
                }
            }
        }
        if (maskCount < 100) {
            Log.d(TAG, "Banh: mask majority quá ít ($maskCount), bỏ qua")
            return null
        }

        // Tìm các điểm nằm chắc chắn trên banh majority: tỉ lệ pixel majority
        // trong đĩa bán kính 6 px phải >= 0.80.
        val radius = 6
        val candidates = ArrayList<Int>()
        for (y in y0 + radius until y1 - radius) {
            val row = y * dw
            for (x in x0 + radius until x1 - radius) {
                var n = 0
                var tot = 0
                for (dy in -radius..radius) {
                    val yy = y + dy
                    val yRow = yy * dw
                    for (dx in -radius..radius) {
                        if (dx * dx + dy * dy > radius * radius) continue
                        val xx = x + dx
                        tot++
                        if (mask[yRow + xx]) n++
                    }
                }
                if (tot > 0 && n.toFloat() / tot >= 0.80f) {
                    candidates.add(row + x)
                }
            }
        }

        if (candidates.isEmpty()) {
            Log.d(TAG, "Banh: mask=$maskCount (majority) nhưng không có điểm chắc chắn")
            return null
        }

        val chosen = candidates[(Math.random() * candidates.size).toInt()]
        val cx = chosen % dw
        val cy = chosen / dw
        // Ảnh chụp có thể khác kích thước màn hình thực (density/multi-window):
        // convert theo tỷ lệ thay vì dùng trực tiếp pixel của bitmap.
        val dm = resources.displayMetrics
        val displayW = dm.widthPixels.coerceAtLeast(1)
        val displayH = dm.heightPixels.coerceAtLeast(1)
        val screenX = ((cx.toFloat() / dw) * displayW).toInt().coerceIn(0, displayW - 1)
        val screenY = ((cy.toFloat() / dh) * displayH).toInt().coerceIn(0, displayH - 1)
        Log.d(
            TAG,
            "Banh: majority bucket=$dominantBucket (${dominantCount}px), " +
                "mask=$maskCount, ${candidates.size} điểm, chọn ($screenX,$screenY)"
        )
        return Pair(screenX, screenY)
    }

    /**
     * Chỉ các tông banh thật (đỏ/cam/vàng/xanh lá/tím/hồng) được phép.
     * Nền xanh dương/xanh ngọc của Crystal Blast & Orb Quest có saturation
     * cao nên dễ chiếm đa số nếu không lọc — dẫn tới bấm vào chỗ trống.
     */
    private fun isBallHueBucket(bucket: Int): Boolean = bucket <= 4 || bucket >= 9

    private fun computeHue(r: Int, g: Int, b: Int): Float {
        val mx = maxOf(r, g, b)
        val mn = minOf(r, g, b)
        if (mx == mn) return 0f
        val delta = (mx - mn).toFloat()
        val hue = when (mx) {
            r -> ((g - b).toFloat() / delta + (if (g < b) 6f else 0f)) / 6f
            g -> ((b - r).toFloat() / delta + 2f) / 6f
            else -> ((r - g).toFloat() / delta + 4f) / 6f
        }
        return hue
    }

    /**
     * Fallback khi API < 30 (không chụp được màn hình):
     * bấm vào vùng khay banh ở nửa dưới màn hình (không bấm bừa giữa màn hình).
     */
    private fun tapAtRandomBoardPoint() {
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        if (w <= 0 || h <= 0) return

        // Dùng vùng đã hiệu chuẩn theo game thay vì toạ độ cố định.
        val xMin = (w * ballRegion[0]).toInt()
        val xMax = (w * ballRegion[1]).toInt()
        val yMin = (h * ballRegion[2]).toInt()
        val yMax = (h * ballRegion[3]).toInt()
        if (xMax <= xMin || yMax <= yMin) return

        val x = xMin + (Math.random() * (xMax - xMin)).toInt()
        val y = yMin + (Math.random() * (yMax - yMin)).toInt()
        tapBall(x, y)
    }

    private fun tapBall(x: Int, y: Int) {
        if (!isRunning || !isServiceEnabled() || restartingGame) return
        // Kiểm tra lại ngay trước khi bấm: ảnh có thể đã cũ (đang QC/dialog).
        val root = safeRoot() ?: return
        val pkg = try {
            root.packageName?.toString()
        } catch (e: Exception) {
            null
        }
        // Không bấm banh nếu màn hình đã chuyển thành quảng cáo trong lúc chụp ảnh.
        val looksLikeAd = AdDetector.rootLooksLikeAd(root)
        root.recycle()
        if (pkg == null || !FRUIT_BLAST_PACKAGES.contains(pkg) || looksLikeAd) return

        ballTapCount++
        Log.d(TAG, "Bấm banh màu #$ballTapCount tại ($x,$y)")
        dispatchTap(x, y)
    }

    private fun dispatchTap(x: Int, y: Int): Boolean {
        return try {
            // Jitter + thời lượng ngẫu nhiên để mô phỏng ngón tay người (Klick'r-style)
            val jx = (Math.random() * 10 - 5).toInt()
            val jy = (Math.random() * 10 - 5).toInt()
            val dm = resources.displayMetrics
            val maxX = (dm.widthPixels - 1).coerceAtLeast(0)
            val maxY = (dm.heightPixels - 1).coerceAtLeast(0)
            // Path bounds không được âm — clamp sau khi thêm jitter.
            val tx = (x + jx).coerceIn(0, maxX)
            val ty = (y + jy).coerceIn(0, maxY)
            val path = Path().apply {
                moveTo(tx.toFloat(), ty.toFloat())
                // Thỉnh thoảng thêm dịch chuyển 1–2px như ngón tay trượt nhẹ.
                if (Math.random() < 0.3) {
                    lineTo(
                        (tx + (Math.random() * 5 - 2).toInt()).coerceIn(0, maxX).toFloat(),
                        (ty + (Math.random() * 5 - 2).toInt()).coerceIn(0, maxY).toFloat()
                    )
                }
            }
            val startDelay = randBetween(0, 45)
            val duration = randBetween(45, 105)
            val stroke = GestureDescription.StrokeDescription(path, startDelay, duration)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "dispatchGesture lỗi: ${e.message}")
            false
        }
    }

    // ---------------------------------------------------------------------
    // Hộp thoại hệ thống / click node
    // ---------------------------------------------------------------------

    /**
     * Xử lý hộp thoại hệ thống kiểu "Allow <app> to open TikTok?".
     * Nếu đúng là hộp thoại mở app khác, bấm nút Từ chối/Deny.
     *
     * @return true nếu đã bấm được nút Từ chối
     */
    private fun handleOpenAppDialog(root: AccessibilityNodeInfo): Boolean {
        if (restartingGame) return false
        if (!isGameSessionLive()) return false
        // Không đụng vào hộp thoại license/bản quyền của Pairip (com.pairip).
        val pkg = try { root.packageName?.toString() } catch (_: Exception) { null }
        if (pkg != null && pkg.startsWith("com.pairip")) return false
        val now = System.currentTimeMillis()
        // Không tự từ chối hộp thoại hệ thống khi không có ngữ cảnh QC đáng tin.
        // Đây có thể là quyết định của người dùng (cài app, mở link...).
        if (!hasReliableAdContext(now)) {
            logSkippedWithoutAdContext("hộp thoại hệ thống", now)
            return false
        }
        // Cooldown để tránh bấm lặp khi popup feedback/ad liên tục trigger
        if (now < nextDenyAllowedAt) return false

        // Chỉ xử lý khi hộp thoại có nội dung "open"/"mở" + "allow/cho phép/deny"
        val hasOpen = hasAnyText(root, listOf("open", "mở"))
        if (!hasOpen) return false
        val hasAllow = hasAnyText(
            root,
            listOf("allow", "cho phép", "deny", "từ chối", "always allow", "luôn cho phép")
        )
        if (!hasAllow) return false
        // Phải nhắc đúng app ngoài (TikTok/Ch Play/...) — tránh nhầm popup trong game.
        if (!hasAnyText(root, EXTERNAL_APP_HINTS)) return false

        // Ưu tiên nút phủ định chuẩn của Android (android:id/button2)
        val byId = try {
            root.findAccessibilityNodeInfosByViewId("android:id/button2")
        } catch (_: Exception) {
            emptyList()
        }
        val negativeById = byId.firstOrNull { it.isVisibleToUser }
        if (negativeById != null && performClickOnNode(negativeById)) {
            markClick()
            markDeny()
            noteExternalAppBurst("Hộp thoại mở app khác lặp liên tục", now)
            markProgress()
            log("Đã bấm Từ chối hộp thoại mở app khác")
            return true
        }

        // Fallback: tìm theo text (so khớp chính xác)
        val denyTexts = listOf(
            "deny", "từ chối", "không cho phép", "không", "cancel", "hủy"
        )
        for (text in denyTexts) {
            val nodes = try {
                root.findAccessibilityNodeInfosByText(text)
            } catch (_: Exception) {
                continue
            }
            for (node in nodes) {
                val label = node.text?.toString()?.trim()?.lowercase() ?: ""
                if (label == text && node.isVisibleToUser) {
                    if (performClickOnNode(node)) {
                        markClick()
                        markDeny()
                        noteExternalAppBurst("Hộp thoại mở app khác lặp liên tục", now)
                        markProgress()
                        log("Đã bấm Từ chối hộp thoại mở app khác")
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun hasAnyText(root: AccessibilityNodeInfo, texts: List<String>): Boolean {
        for (text in texts) {
            val nodes = try {
                root.findAccessibilityNodeInfosByText(text)
            } catch (_: Exception) {
                emptyList()
            }
            // Chỉ coi là hộp thoại hệ thống nếu text ngắn (tránh khớp URL dài trong quảng cáo)
            if (nodes.any { it.isVisibleToUser && (it.text?.toString()?.length ?: 0) <= 100 }) return true
        }
        return false
    }

    /**
     * Click chắc chắn cho nút Nhận thưởng: ưu tiên performAction (popup nhỏ,
     * gesture có jitter dễ trượt làm popup không đóng rồi bị bấm lại mãi).
     */
    private fun performReliableClickOnNode(node: AccessibilityNodeInfo): Boolean {
        if (!node.isVisibleToUser) return false
        if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        var current = node.parent
        var depth = 0
        while (current != null && depth < 3) {
            val ok = current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val parent = current.parent
            current.recycle()
            if (ok) return true
            current = parent
            depth++
        }
        return performClickOnNode(node)
    }

    private fun performClickOnNode(node: AccessibilityNodeInfo): Boolean {
        if (!node.isVisibleToUser) return false

        val r = Rect()
        node.getBoundsInScreen(r)

        // dispatchTap() đã tự thêm jitter; không cộng jitter ở đây lần nữa.
        if (r.width() > 0 && r.height() > 0 && dispatchTap(r.centerX(), r.centerY())) {
            return true
        }

        // Phương thức 1: performAction trực tiếp (fallback)
        if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }

        // Phương thức 2: click lên node cha (tối đa 4 cấp)
        var current: AccessibilityNodeInfo? = node.parent
        var depth = 0
        while (current != null && depth < 4) {
            if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                current.recycle()
                return true
            }
            val parent = current.parent
            current.recycle()
            current = parent
            depth++
        }

        return false
    }

    // ---------------------------------------------------------------------
    // Thống kê / log
    // ---------------------------------------------------------------------

    /** Đã bấm nút đóng QC: chỉ ghi nhận, chờ màn hình quảng cáo biến mất mới đếm. */
    private fun onAdCloseClicked(packageName: String, className: String?, now: Long) {
        if (now - pendingAdCloseTime < 1000L) {
            Log.i(TAG, "Đã bấm đóng QC (chưa xác nhận đóng, bỏ qua)")
            return
        }
        pendingAdCloseTime = now
        pendingAdPackage = packageName
        pendingAdClass = className
        Log.i(TAG, "Đã bấm đóng QC, chờ xác nhận đã về game")
    }

    /** Gọi khi không còn dấu hiệu quảng cáo — quảng cáo đã thực sự đóng. */
    private fun confirmAdSkipped(now: Long, adType: AdDetector.AdType) {
        if (pendingAdCloseTime <= 0 || now - pendingAdCloseTime < AD_CLOSE_CONFIRM_DELAY_MS) return

        val packageName = pendingAdPackage ?: lastTrackedApp
        val className = pendingAdClass
        pendingAdCloseTime = 0L
        pendingAdPackage = null
        pendingAdClass = null

        // Cập nhật thống kê theo loại quảng cáo.
        val typeCount = skipCountByType[adType] ?: 0
        skipCountByType[adType] = typeCount + 1

        val totalCount = prefs.getInt(KEY_SKIP_COUNT, 0) + 1
        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val typeLabel = when (adType) {
            AdDetector.AdType.REWARDED -> "rewarded"
            AdDetector.AdType.INTERSTITIAL -> "interstitial"
            AdDetector.AdType.BANNER -> "banner"
            AdDetector.AdType.APP_OPEN -> "app-open"
            AdDetector.AdType.SPLASH -> "splash"
            AdDetector.AdType.UNKNOWN -> "unknown"
        }
        val logLine = "[$timeStr] " + getString(R.string.log_skipped_type, typeLabel, totalCount)

        prefs.edit()
            .putInt(KEY_SKIP_COUNT, totalCount)
            .putString(KEY_LAST_SKIP, timeStr)
            .apply()

        appendLog(logLine)
        Log.i(TAG, "$logLine (pkg=$packageName, class=$className, type=$typeLabel)")
        sendBroadcastUpdate(logLine)
    }

    private fun appendLog(line: String) {
        val existing = prefs.getString(KEY_LOG, "") ?: ""
        val lines = existing.split("\n").filter { it.isNotBlank() }.toMutableList()
        lines.add(0, line)
        if (lines.size > 20) lines.subList(20, lines.size).clear()
        prefs.edit().putString(KEY_LOG, lines.joinToString("\n")).apply()
    }

    private fun sendBroadcastUpdate(logLine: String? = null) {
        val intent = Intent(ACTION_STATS_UPDATED).apply {
            setPackage(packageName)
            putExtra(EXTRA_SKIP_COUNT, prefs.getInt(KEY_SKIP_COUNT, 0))
            putExtra(EXTRA_LAST_SKIP, prefs.getString(KEY_LAST_SKIP, "Chưa có") ?: "Chưa có")
            if (logLine != null) putExtra(EXTRA_LOG_LINE, logLine)
        }
        sendBroadcast(intent)
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        appendLog(message)
    }

    override fun onInterrupt() {
        Log.w(TAG, "AdSkipperService bị gián đoạn")
        isRunning = false
        deactivateGameSession("service bị gián đoạn")
        screenshotGeneration++
        resetRestartState()
        handler.removeCallbacksAndMessages(null)
        if (isMutedForAd) restoreVolumeAfterAd()
    }
}
