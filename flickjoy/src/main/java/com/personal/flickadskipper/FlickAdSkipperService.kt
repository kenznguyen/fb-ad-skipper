package com.personal.flickadskipper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.personal.stealth.Stealth
import com.personal.stealth.TaskGroup
import com.personal.stealth.TapSpec
import com.personal.stealth.NetworkAwareness
import com.personal.stealth.ResourceControl
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Accessibility Service RIÊNG cho FlickJoy (com.popreels.dramas).
 *
 * Phạm vi:
 * - QC app-open (Pangle TTAppOpenAdActivity): bấm nút close/default_close.
 * - QC thưởng dạng chuỗi "quảng cáo 1/3, 2/3, 3/3": chờ cho đến khi hết chuỗi,
 *   bấm nút X khi xuất hiện, KHÔNG bấm CTA (Xem ngay/Cài đặt/NHÂN ĐÔI).
 * - Popup "Đã tích lũy / Xem quảng cáo để nhân đôi thưởng": bấm "NHÂN ĐÔI"
 *   tối đa 3 lần/phiên, sau đó bấm "Nhận ít hơn" để thoát vòng QC.
 * - Điều hướng/hộp thoại hệ thống: chỉ can thiệp khi có ngữ cảnh QC đáng tin.
 */
class FlickAdSkipperService : AccessibilityService() {

    companion object {
        const val TAG = "FlickAdSkipper"
        const val PREFS_NAME = "FlickAdSkipperPrefs"
        const val KEY_SKIP_COUNT = "skip_count"
        const val KEY_LAST_SKIP = "last_skip_time"
        const val KEY_LOG = "recent_log"
        const val KEY_SERVICE_ENABLED = "service_enabled"

        const val ACTION_STATS_UPDATED = "com.personal.flickadskipper.STATS_UPDATED"
        const val EXTRA_SKIP_COUNT = "skip_count"
        const val EXTRA_LAST_SKIP = "last_skip_time"
        const val EXTRA_LOG_LINE = "log_line"

        // Công tắc bật/tắt module FlickJoy (chỉ ảnh hưởng app này).
        const val ACTION_MODULE_TOGGLE = "com.personal.flickadskipper.MODULE_TOGGLE"
        const val EXTRA_MODULE_ENABLED = "module_enabled"

        const val TARGET = "com.popreels.dramas"

        @Volatile
        var isRunning = false
            private set
    }

    private lateinit var prefs: android.content.SharedPreferences
    private val stealth = Stealth()
    private val handler = Handler(Looper.getMainLooper())

    // Network awareness độc lập với Ad Detection Engine.
    private lateinit var stealthNetwork: NetworkAwareness

    // Foreground service để giảm nguy cơ MIUI杀 accessibility service.
    private lateinit var notificationManager: NotificationManager
    private val NOTIFICATION_ID = 1
    private val FOREGROUND_CHANNEL_ID = "flickjoy_ad_skipper"
    private var foregroundStarted = false

    // Nhận lệnh bật/tắt từ MainActivity của chính app này.
    private var toggleReceiver: BroadcastReceiver? = null
    private var toggleReceiverRegistered = false

    // Trạng thái phiên xem drama (giống nguyên tắc bản game).
    private enum class Phase { IDLE, SESSION_ACTIVE, AD_CONTEXT, RESTARTING }
    private var phase = Phase.IDLE
    private var lastWindowClass: String? = null
    private var adContextUntil = 0L
    private var lastAdStart = 0L
    private var pendingAdCloseAt = 0L
    private var lastProgressAt = 0L
    private var restarting = false
    private var nextLogSkipAt = 0L

    // Cooldown ngẫu nhiên kiểu người.
    private var nextProcessAt = 0L
    private var nextClickAt = 0L
    private var nextClaimAt = 0L

    // Số lần bấm "NHÂN ĐÔI" theo từng nhiệm vụ (key = id@vị trí).
    // Khi đạt 3 lần cho cùng một nhiệm vụ → chuyển sang "Nhận ít hơn" cho nhiệm vụ đó.
    // Reset về 0 sau mỗi lần bấm "Nhận ít hơn" của nhiệm vụ đó.
    private var doubleClaimCounts = mutableMapOf<String, Int>()
    private val MAX_DOUBLE_CLAIMS_PER_TASK = 3

    // Nhiệm vụ hàng ngày: chỉ bật sau khi người dùng chuyển từ MainActivity
    // sang tab "Nhiệm vụ" (tab_task được chọn / có node "Thưởng hằng ngày").
    private enum class ScreenKind { MAIN, TASK, OTHER }
    private var previousScreenKind = ScreenKind.OTHER
    private var dailyTaskActive = false
    private var nextTaskClaimAt = 0L
    private var lastTaskClaimKey: String? = null
    private var lastTaskClaimTime = 0L
    // Luân phiên khắt khe: DAILY -> AD_REWARD -> DAILY...
    private var nextTaskGroup = TaskGroup.DAILY
    private var dailyRotationIndex = 0
    private var nextBackAt = 0L
    private var nextDenyAt = 0L
    private var nextRestartAllowedAt = 0L

    private var mutedForAd = false
    private var savedVolume = -1
    private var externalBurstCount = 0
    private var externalBurstStart = 0L

    private fun randBetween(min: Long, max: Long): Long =
        stealth.timing.randBetween(min, max)

    private fun nextTickGap(): Long = stealth.timing.nextTickGap()
    private fun nextClickGap(): Long = stealth.timing.nextClickGap()
    private fun nextClaimGap(): Long = stealth.timing.nextClaimGap()
    private fun nextBackGap(): Long = stealth.timing.nextBackGap()
    private fun nextDenyGap(): Long = stealth.timing.nextDenyGap()
    private fun nextRestartGap(): Long = stealth.timing.nextRestartGap()

    private val AD_CONTEXT_WINDOW_MS = 25_000L
    private val AD_STUCK_MS = 120_000L
    private val SESSION_STUCK_MS = 3 * 60 * 1000L
    private val EXTERNAL_BURST_WINDOW_MS = 20_000L
    private val MAX_EXTERNAL_BURST = 3
    private val AD_CLOSE_CONFIRM_MS = 1500L
    private val SYSTEM_DIALOG_PACKAGES = setOf(
        "android", "com.miui.securitycenter", "com.lbe.security.miui",
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.intentresolver", "com.miui.packageinstaller"
    )
    private val EXTERNAL_PACKAGES = setOf(
        "com.android.vending", "com.google.android.apps.playconsole",
        "com.android.chrome", "org.mozilla.firefox", "com.ss.android.ugc.trill",
        "com.zhiliaoapp.musically", "com.facebook.katana", "com.instagram.android",
        "com.google.android.youtube", "com.zing.zalo", "com.shopee.vn", "com.temu.android"
    )
    private val EXTERNAL_HINTS = listOf(
        "tiktok", "trill", "douyin", "play store", "google play", "ch play",
        "chrome", "browser", "trình duyệt", "facebook", "youtube", "zalo", "shopee", "temu"
    )
    private val CTA_TEXTS = listOf(
        "xem ngay", "install", "cài đặt", "tải về", "tải ứng dụng", "nhân đôi",
        "mở ngay", "open", "try now", "learn more", "xem thêm"
    )
    private val AD_EXTRA_CLASS_HINTS = listOf(
        "ttappopenadactivity", "ttrewardwebactivity", "ttrewardvideoactivity",
        "bytedance.sdk.openadsdk", "mbridge", "anythink", "pangle",
        "rewardvideo", "interstitial", "splashad", "adactivity"
    )

    private val tickRunnable = object : Runnable {
        override fun run() {
            try {
                tick()
            } catch (e: Exception) {
                Log.w(TAG, "tick lỗi: ${e.message}")
            }
            handler.postDelayed(this, nextTickGap())
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        isRunning = true
        phase = Phase.IDLE
        stealth.reset()
        stealthNetwork = NetworkAwareness(applicationContext)
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureForegroundChannel()
        registerToggleReceiver()
        lastProgressAt = System.currentTimeMillis()
        Log.i(TAG, "FlickJoy Ad Skipper đã khởi động (pid=${android.os.Process.myPid()}, bật=${isEnabled()})")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Module đang tắt: không đăng foreground, không chạy tick, không xử lý sự kiện.
        // Service vẫn được hệ thống bind lại, nhưng ở trạng thái "nghỉ" hoàn toàn.
        if (!isEnabled()) {
            isRunning = false
            handler.removeCallbacksAndMessages(null)
            stopForegroundIfNeeded()
            Log.i(TAG, "Module FlickJoy đang tắt — service nghỉ (pid=${android.os.Process.myPid()})")
            sendBroadcastUpdate()
            return
        }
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
        resetRuntimeState()
        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, randBetween(350, 700))
        ensureForeground()
        log("✅ FlickJoy Ad Skipper sẵn sàng (pid=${android.os.Process.myPid()})")
        sendBroadcastUpdate()
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        deactivateSession("service dừng")
        handler.removeCallbacksAndMessages(null)
        restoreVolume()
        stopForegroundIfNeeded()
        unregisterToggleReceiver()
        if (::stealthNetwork.isInitialized) stealthNetwork.unregister()
        Log.i(TAG, "FlickJoy Ad Skipper đã dừng (pid=${android.os.Process.myPid()})")
    }

    override fun onInterrupt() {
        isRunning = false
        deactivateSession("service gián đoạn")
        handler.removeCallbacksAndMessages(null)
        restoreVolume()
        stopForegroundIfNeeded()
        unregisterToggleReceiver()
        if (::stealthNetwork.isInitialized) stealthNetwork.unregister()
        Log.w(TAG, "FlickJoy Ad Skipper bị gián đoạn (pid=${android.os.Process.myPid()})")
    }

    private fun isEnabled(): Boolean = prefs.getBoolean(KEY_SERVICE_ENABLED, true)

    // ---------------------------------------------------------------------
    // Công tắc bật/tắt module — chỉ áp dụng cho FlickJoy.
    // Khi tắt: dừng foreground, dừng tick, hủy mọi thao tác và stopSelf().
    // Hệ thống có thể bind lại service, nhưng onServiceConnected sẽ giữ ở trạng
    // thái nghỉ cho đến khi người dùng bật lại từ MainActivity.
    // ---------------------------------------------------------------------

    private fun registerToggleReceiver() {
        if (toggleReceiverRegistered) return
        toggleReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != ACTION_MODULE_TOGGLE) return
                val enabled = intent.getBooleanExtra(EXTRA_MODULE_ENABLED, isEnabled())
                if (enabled) enableModule() else disableModule()
            }
        }
        val filter = IntentFilter(ACTION_MODULE_TOGGLE)
        val receiver = toggleReceiver ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }
            toggleReceiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Đăng ký receiver công tắc lỗi: ${e.message}")
            toggleReceiver = null
        }
    }

    private fun unregisterToggleReceiver() {
        if (!toggleReceiverRegistered) return
        try {
            toggleReceiver?.let { unregisterReceiver(it) }
        } catch (_: Exception) {
        }
        toggleReceiverRegistered = false
        toggleReceiver = null
    }

    private fun enableModule() {
        if (!isEnabled()) {
            prefs.edit().putBoolean(KEY_SERVICE_ENABLED, true).apply()
        }
        Log.i(TAG, "Bật module FlickJoy — kích hoạt lại automation")
        isRunning = true
        resetRuntimeState()
        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, randBetween(350, 700))
        ensureForeground()
        log("✅ FlickJoy Ad Skipper sẵn sàng (pid=${android.os.Process.myPid()})")
        sendBroadcastUpdate()
    }

    private fun disableModule() {
        Log.i(TAG, "Tắt module FlickJoy — dừng service hoàn toàn")
        isRunning = false
        deactivateSession("module tắt")
        handler.removeCallbacksAndMessages(null)
        restoreVolume()
        stopForegroundIfNeeded()
        unregisterToggleReceiver()
        sendBroadcastUpdate()
        stopSelf()
    }

    private fun markProgress() {
        lastProgressAt = System.currentTimeMillis()
    }

    private fun safeRoot(): AccessibilityNodeInfo? = try {
        rootInActiveWindow
    } catch (e: Exception) {
        null
    }

    private fun rootPackage(root: AccessibilityNodeInfo?): String? = try {
        root?.packageName?.toString()
    } catch (e: Exception) {
        null
    }

    // ---------------------------------------------------------------------
    // Trạng thái phiên / ngữ cảnh QC
    // ---------------------------------------------------------------------

    private fun isSessionLive(): Boolean =
        phase == Phase.SESSION_ACTIVE || phase == Phase.AD_CONTEXT

    private fun clearAdContext() {
        adContextUntil = 0L
    }

    private fun noteAdContext(now: Long) {
        adContextUntil = now + AD_CONTEXT_WINDOW_MS
        if (phase != Phase.RESTARTING) phase = Phase.AD_CONTEXT
    }

    private fun hasReliableAdContext(now: Long): Boolean {
        if (!isSessionLive()) return false
        if (now < adContextUntil) return true
        if (pendingAdCloseAt > 0 && now - pendingAdCloseAt <= 15_000L) return true
        if (lastAdStart > 0 && now - lastAdStart <= AD_STUCK_MS) return true
        return false
    }

    private fun activateSession(now: Long) {
        if (phase == Phase.RESTARTING) return
        if (!isSessionLive()) {
            Log.i(TAG, "Bắt đầu phiên xem FlickJoy")
            externalBurstCount = 0
            externalBurstStart = 0L
            doubleClaimCounts.clear()
        }
        phase = Phase.SESSION_ACTIVE
    }

    private fun deactivateSession(reason: String) {
        if (phase == Phase.IDLE) return
        Log.i(TAG, "Kết thúc phiên xem FlickJoy ($reason)")
        phase = Phase.IDLE
        clearAdContext()
        externalBurstCount = 0
        externalBurstStart = 0L
        doubleClaimCounts.clear()
        dailyTaskActive = false
        previousScreenKind = ScreenKind.OTHER
        nextTaskGroup = TaskGroup.DAILY
        dailyRotationIndex = 0
    }

    private fun resetRuntimeState() {
        phase = Phase.IDLE
        restarting = false
        lastWindowClass = null
        clearAdContext()
        lastAdStart = 0L
        pendingAdCloseAt = 0L
        doubleClaimCounts.clear()
        dailyTaskActive = false
        previousScreenKind = ScreenKind.OTHER
        nextTaskGroup = TaskGroup.DAILY
        dailyRotationIndex = 0
    }

    private fun skippedByAdCheck(now: Long, what: String) {
        if (now < nextLogSkipAt) return
        nextLogSkipAt = now + 10_000L
        Log.d(TAG, "Bỏ qua $what: không có ngữ cảnh quảng cáo đáng tin cậy")
    }

    // ---------------------------------------------------------------------
    // Màn hình nhiệm vụ hàng ngày (tab trong MainActivity)
    // ---------------------------------------------------------------------

    /** tab_task được chọn hoặc đang thấy nhóm "Thưởng hằng ngày". */
    private fun isTaskTabVisible(root: AccessibilityNodeInfo): Boolean {
        try {
            val tab = root.findAccessibilityNodeInfosByViewId(
                "com.popreels.dramas:id/tab_task"
            ).firstOrNull { it.isVisibleToUser && it.isSelected }
            if (tab != null) return true
        } catch (_: Exception) {
        }
        val texts = collectTexts(root, 200)
        return texts.any {
            it == "Thưởng hằng ngày" || it == "Điểm danh hằng ngày" ||
                    it.contains("Thưởng hằng ngày")
        }
    }

    private fun currentScreenKind(root: AccessibilityNodeInfo, cls: String?): ScreenKind {
        val c = cls?.lowercase() ?: ""
        if (!c.contains("mainactivity")) return ScreenKind.OTHER
        return if (isTaskTabVisible(root)) ScreenKind.TASK else ScreenKind.MAIN
    }

    /**
     * Chỉ bật tự nhận khi người dùng chuyển MAIN -> TASK. Mở app thẳng vào TASK
     * (previous = OTHER) thì KHÔNG bật. Khi QC mở ra thì vẫn giữ trạng thái để
     * quay lại nhận thưởng sau khi QC đóng.
     */
    private fun updateTaskScreenState(root: AccessibilityNodeInfo, cls: String?, now: Long) {
        val kind = currentScreenKind(root, cls)
        if (kind == ScreenKind.TASK && previousScreenKind == ScreenKind.MAIN) {
            dailyTaskActive = true
            Log.i(TAG, "Đã vào màn hình nhiệm vụ hàng ngày — bật tự nhận thưởng")
        } else if (kind != ScreenKind.TASK && dailyTaskActive && !hasReliableAdContext(now)) {
            dailyTaskActive = false
            Log.i(TAG, "Đã rời màn hình nhiệm vụ — tắt tự nhận thưởng")
        }
        previousScreenKind = kind
    }

    private fun nodeKey(id: String, node: AccessibilityNodeInfo): String {
        val r = Rect()
        node.getBoundsInScreen(r)
        return "$id@${r.centerX()},${r.centerY()}"
    }

    /**
     * Nhận thưởng trên tab Nhiệm vụ, LUÂN PHIÊN không bấm đồng thời:
     * - DAILY ("Thưởng hằng ngày"): mTVGetDurationReward + mTVTimeDifference,
     *   đều là nút bấm khi text `Nhận` khả dụng; round-robin trong nhóm.
     * - AD_REWARD ("Thưởng quảng cáo"): mTVPlayAd — bấm rồi xem QC, sau đó
     *   nhận thưởng qua popup "Đã tích lũy" (NHÂN ĐÔI/Nhận ít hơn hiện có).
     * Mỗi chu kỳ tối đa 1 claim. Nhóm đang đến trống -> fallback nhóm kia.
     * Bỏ qua "Đã nhận", node không khả dụng, per-key cooldown.
     */
    private fun scanDailyTasks(root: AccessibilityNodeInfo, now: Long) {
        if (!dailyTaskActive || now < nextTaskClaimAt) return

        val order = if (nextTaskGroup == TaskGroup.AD_REWARD) {
            listOf(TaskGroup.AD_REWARD, TaskGroup.DAILY)
        } else {
            listOf(TaskGroup.DAILY, TaskGroup.AD_REWARD)
        }
        for (group in order) {
            if (tryClaimFromGroup(root, group, now)) return
        }
    }

    private fun tryClaimFromGroup(root: AccessibilityNodeInfo, group: TaskGroup, now: Long): Boolean {
        val ids = when (group) {
            TaskGroup.DAILY -> listOf(
                "com.popreels.dramas:id/mTVGetDurationReward",
                "com.popreels.dramas:id/mTVTimeDifference"
            )
            TaskGroup.AD_REWARD -> listOf("com.popreels.dramas:id/mTVPlayAd")
        }

        // Gom các node khả dụng cho nhóm.
        val candidates = mutableListOf<Pair<String, AccessibilityNodeInfo>>()
        for (id in ids) {
            val nodes = try {
                root.findAccessibilityNodeInfosByViewId(id)
            } catch (_: Exception) {
                emptyList()
            }
            for (node in nodes) {
                if (!node.isVisibleToUser || !node.isEnabled) continue
                if (normalize(node.text?.toString()) != "nhận") continue
                candidates.add(Pair(id, node))
            }
        }
        if (candidates.isEmpty()) return false

        // Round-robin trong nhóm + bỏ node đang cooldown.
        val keyCooldown = if (group == TaskGroup.AD_REWARD) 45_000L else 15_000L
        val size = candidates.size
        val start = dailyRotationIndex.mod(size)
        for (offset in 0 until size) {
            val idx = (start + offset).mod(size)
            val (id, node) = candidates[idx]
            val key = nodeKey(id, node)
            if (key == lastTaskClaimKey && now - lastTaskClaimTime < keyCooldown) continue
            if (tapNode(node)) {
                nextTaskClaimAt = now + stealth.timing.nextTaskClaimGap()
                lastTaskClaimKey = key
                lastTaskClaimTime = now
                dailyRotationIndex = (idx + 1).mod(size)
                // Nút nhận có thể mở ngay QC — ghi nhận ngữ cảnh.
                noteAdContext(now)
                markProgress()
                // Luân phiên: claim xong nhóm này -> sang nhóm kia.
                nextTaskGroup = if (group == TaskGroup.DAILY) TaskGroup.AD_REWARD else TaskGroup.DAILY
                val msg = if (group == TaskGroup.AD_REWARD) {
                    "Đã bấm Nhận thưởng quảng cáo FlickJoy — đang chờ QC"
                } else {
                    "Đã nhận thưởng nhiệm vụ hàng ngày FlickJoy"
                }
                log(msg)
                return true
            }
        }
        return false
    }

    // ---------------------------------------------------------------------
    // Vòng lặp
    // ---------------------------------------------------------------------

    private fun tick() {
        if (!isRunning || !isEnabled()) return
        // Đôi khi bỏ qua một nhịp để phá chu kỳ đều đặn của máy. (Stealth)
        if (stealth.timing.shouldSkipTick()) return
        val now = System.currentTimeMillis()
        // Resource Control: không chạy khi thiếu RAM / pin quá thấp / nền.
        if (!stealth.resource.canRun(resourceSnapshot())) return
        // Network Awareness: backoff khi mất mạng / lỗi; không che giấu lỗi.
        if (::stealthNetwork.isInitialized && !stealthNetwork.canAttempt(now)) return
        val root = safeRoot() ?: return
        try {
            val pkg = rootPackage(root)
            if (pkg != null && SYSTEM_DIALOG_PACKAGES.contains(pkg)) {
                handleSystemDialog(root, now)
                return
            }
            if (pkg == TARGET) {
                activateSession(now)
                val cls = lastWindowClass ?: root.className?.toString()
                updateTaskScreenState(root, cls, now)
                processFlick(root, cls, now)
            } else {
                if (isSessionLive() && !hasReliableAdContext(now)) {
                    deactivateSession("rời sang ${pkg ?: "?"}")
                } else if (pkg != null && EXTERNAL_PACKAGES.contains(pkg)) {
                    handleExternalNavigation(pkg, now)
                }
            }
            runWatchdog(pkg, now)
        } finally {
            root.recycle()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        if (!isEnabled()) return
        val pkg = event.packageName?.toString() ?: return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            pkg == TARGET
        ) {
            val cls = event.className?.toString()
            if (!cls.isNullOrEmpty()) lastWindowClass = cls
        }
    }

    private fun runWatchdog(pkg: String?, now: Long) {
        if (restarting || !isSessionLive()) return
        if (pkg != TARGET) return
        if (lastProgressAt <= 0 || now - lastProgressAt <= SESSION_STUCK_MS) return
        restartApp("Quá 3 phút không có tiến triển")
    }

    // ---------------------------------------------------------------------
    // Xử lý màn hình FlickJoy
    // ---------------------------------------------------------------------

    private fun adChainStage(root: AccessibilityNodeInfo): Pair<Int, Int>? {
        val texts = collectTexts(root, 200)
        for (t in texts) {
            val m = Regex("quảng\\s*cáo\\s*(\\d+)\\s*/\\s*(\\d+)", RegexOption.IGNORE_CASE)
                .find(t)
            if (m != null) {
                return Pair(m.groupValues[1].toIntOrNull() ?: 0, m.groupValues[2].toIntOrNull() ?: 0)
            }
        }
        return null
    }

    private fun isAdWindow(cls: String?, root: AccessibilityNodeInfo): Boolean {
        val c = cls?.lowercase() ?: ""
        if (AD_EXTRA_CLASS_HINTS.any { c.contains(it) }) return true
        if (AdDetector.isAdWindow(TARGET, cls)) return true
        return AdDetector.rootLooksLikeAd(root)
    }

    private fun processFlick(root: AccessibilityNodeInfo, cls: String?, now: Long) {
        if (restarting) return
        if (!canProcess(now)) return
        nextProcessAt = now + randBetween(350, 800) +
                stealth.timing.randomExtra(300, 900, 0.10)

        val adWindow = isAdWindow(cls, root)
        if (adWindow) {
            noteAdContext(now)
            if (lastAdStart == 0L) lastAdStart = now
            muteForAd()
            handleAd(root, cls, now)
            return
        }

        if (mutedForAd) restoreVolume()
        lastAdStart = 0L

        if (pendingAdCloseAt > 0 && now - pendingAdCloseAt >= AD_CLOSE_CONFIRM_MS) {
            countSkippedAd(now, cls)
        }

        // Popup thưởng sau khi xem đủ QC: nhận thưởng (không vào chuỗi nhân đôi).
        if (isRewardPopup(root, cls)) {
            claimReward(root, now)
            return
        }

        if (dailyTaskActive) scanDailyTasks(root, now)

        phase = Phase.SESSION_ACTIVE
        markProgress()
    }

    private fun handleAd(root: AccessibilityNodeInfo, cls: String?, now: Long) {
        if (AdDetector.hasFeedbackPopup(root)) {
            Log.d(TAG, "Bỏ qua popup feedback trong QC")
            return
        }
        if (AdDetector.hasConfirmCloseDialog(root)) {
            Log.d(TAG, "Bỏ qua hộp xác nhận đóng QC")
            return
        }

        // Nút đóng: ưu tiên detector dùng chung, sau đó quét content-desc
        // (Pangle app-open dùng "default_close").
        var close = AdDetector.findCloseButton(
            root,
            allowEmptySquare = true,
            allowWeakTexts = false
        )
        if (close == null) close = findCloseByDescription(root)

        if (close != null && now >= nextClickAt) {
            if (!isCtaNode(close)) {
                if (tapNode(close)) {
                    nextClickAt = now + nextClickGap() +
                            stealth.timing.randomExtra(150, 600, 0.10)
                    pendingAdCloseAt = now
                    log("Đã bấm đóng QC FlickJoy")
                    return
                }
            }
        }

        val stage = adChainStage(root)
        if (stage != null && stage.first < stage.second) {
            Log.d(TAG, "QC chuỗi ${stage.first}/${stage.second} — chờ hết chuỗi")
        }

        if (now - lastAdStart > AD_STUCK_MS && now >= nextRestartAllowedAt) {
            nextRestartAllowedAt = now + nextRestartGap()
            restartApp("QC FlickJoy không đóng sau ${AD_STUCK_MS / 1000}s")
        }
    }

    private fun isRewardPopup(root: AccessibilityNodeInfo, cls: String?): Boolean {
        if (cls?.contains("TaskGZActivity", ignoreCase = true) == true) return true
        val texts = collectTexts(root, 200).map { it.lowercase() }
        return texts.any { it.contains("đã tích lũy") || it.contains("nhân đôi thưởng") }
    }

    private fun claimReward(root: AccessibilityNodeInfo, now: Long) {
        if (now < nextClaimAt) return

        var node: AccessibilityNodeInfo? = null
        var isDouble = false
        var taskKey: String? = null

        // Ưu tiên NHÂN ĐÔI nếu nhiệm vụ này chưa đạt 3 lần.
        try {
            node = root.findAccessibilityNodeInfosByViewId(
                "com.popreels.dramas:id/doubleCashBt"
            ).firstOrNull { it.isVisibleToUser && it.isEnabled }
        } catch (_: Exception) {
        }
        if (node != null) {
            taskKey = nodeKey("com.popreels.dramas:id/doubleCashBt", node)
            val doubleCount = doubleClaimCounts[taskKey] ?: 0
            if (doubleCount < MAX_DOUBLE_CLAIMS_PER_TASK) {
                isDouble = true
            } else {
                // Đã đạt 3 lần cho nhiệm vụ này → bỏ qua NHÂN ĐÔI, xuống fallback.
                // Giữ taskKey để khi bấm "Nhận ít hơn" reset đúng bộ đếm của task này.
                node = null
            }
        }

        if (node == null) {
            // Thử theo text "NHÂN ĐÔI" (fallback ID).
            try {
                val nodes = root.findAccessibilityNodeInfosByText("NHÂN ĐÔI")
                val doubleNode = nodes.firstOrNull {
                    it.isVisibleToUser && it.isEnabled && it.isClickable &&
                            normalize(it.text?.toString()).contains("nhân đôi") &&
                            !normalize(it.text?.toString()).contains("thưởng")
                }
                if (doubleNode != null) {
                    taskKey = nodeKey("NHÂN ĐÔI", doubleNode)
                    val doubleCount = doubleClaimCounts[taskKey] ?: 0
                    if (doubleCount < MAX_DOUBLE_CLAIMS_PER_TASK) {
                        node = doubleNode
                        isDouble = true
                    } else {
                        node = null
                        // Giữ taskKey để fallback "Nhận ít hơn" reset counter task này.
                    }
                }
            } catch (_: Exception) {
            }
        }

        // Fallback: lấy thưởng thường (dùng khi đã đạt 3 lần nhân doubles với task này).
        if (node == null) {
            try {
                node = root.findAccessibilityNodeInfosByViewId(
                    "com.popreels.dramas:id/singleCashTv"
                ).firstOrNull { it.isVisibleToUser && it.isEnabled }
            } catch (_: Exception) {
            }
            if (node == null) {
                val nodes = try {
                    root.findAccessibilityNodeInfosByText("Nhận ít hơn")
                } catch (_: Exception) {
                    emptyList()
                }
                node = nodes.firstOrNull {
                    it.isVisibleToUser && it.isEnabled &&
                            normalize(it.text?.toString()) == "nhận ít hơn"
                }
            }
        }
        if (node == null) return

        if (tapNode(node)) {
            nextClaimAt = now + nextClaimGap()
            phase = Phase.SESSION_ACTIVE
            markProgress()
            if (isDouble && taskKey != null) {
                doubleClaimCounts[taskKey] = (doubleClaimCounts[taskKey] ?: 0) + 1
                // Sau NHÂN ĐÔI app mở ngay chuỗi QC mới — ghi nhận ngữ cảnh.
                noteAdContext(now)
                log("Đã bấm NHÂN ĐÔI FlickJó (${doubleClaimCounts[taskKey]}/$MAX_DOUBLE_CLAIMS_PER_TASK)")
            } else {
                // "Nhận ít hơn": reset bộ đếm nhân doubles của nhiệm vụ này.
                if (taskKey != null) {
                    doubleClaimCounts[taskKey] = 0
                }
                log("Đã nhận thưởng FlickJoy (Nhận ít hơn)")
            }
        }
    }

    // ---------------------------------------------------------------------
    // Tìm/nhấn node
    // ---------------------------------------------------------------------

    private fun collectTexts(root: AccessibilityNodeInfo?, limit: Int): List<String> {
        val out = mutableListOf<String>()
        var budget = limit
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 20 || budget <= 0 || out.size >= limit) return
            budget--
            val t = node.text?.toString()?.trim().orEmpty()
            val d = node.contentDescription?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) out.add(t)
            if (d.isNotEmpty()) out.add(d)
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }
        visit(root, 0)
        return out
    }

    private fun normalize(s: String?): String = s?.trim()?.lowercase() ?: ""

    private fun isCtaNode(node: AccessibilityNodeInfo): Boolean {
        val text = normalize(node.text?.toString())
        val desc = normalize(node.contentDescription?.toString())
        return CTA_TEXTS.any { text.contains(it) || desc.contains(it) }
    }

    /** Tìm nút đóng theo content-desc/id (Pangle: "default_close"). */
    private fun findCloseByDescription(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var found: AccessibilityNodeInfo? = null
        var budget = 300
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 20 || budget <= 0 || found != null) return
            budget--
            val id = normalize(node.viewIdResourceName)
            val desc = normalize(node.contentDescription?.toString())
            val text = normalize(node.text?.toString())
            val hit = listOf(id, desc, text).any { s ->
                s.contains("default_close") || s == "close" || s.contains("close_btn") ||
                        s.contains("store-view-close") || s == "đóng" || s == "close ad" || s == "skip ad"
            }
            if (hit && node.isVisibleToUser && !isCtaNode(node)) {
                found = node
                return
            }
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }
        visit(root, 0)
        return found
    }

    private fun tapNode(node: AccessibilityNodeInfo): Boolean {
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0) {
            // ACTION_CLICK là phương thức chính trên MIUI (gesture bị chặn 100%).
            if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            val b = com.personal.stealth.InteractionControl.TapBounds(r.left, r.top, r.right, r.bottom)
            val p = stealth.interaction.randomPointInRect(b)
            val spec = stealth.interaction.shapeTap(p.first, p.second, b)
            if (dispatchTap(spec)) return true
        }
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (e: Exception) {
            false
        }
    }

    private fun clampInt(v: Int, lo: Int, hi: Int): Int =
        if (v < lo) lo else if (v > hi) hi else v

    private fun dispatchTap(spec: TapSpec): Boolean {
        val path = android.graphics.Path().apply {
            moveTo(spec.x.toFloat(), spec.y.toFloat())
            if (spec.hasDrift) {
                lineTo(spec.endX.toFloat(), spec.endY.toFloat())
            }
        }
        // Dùng uptimeMillis hiện tại (không cộng startDelay), cap thời lượng ngắn
        // để tránh lỗi "Gesture would exceed maximum duration" trên MIUI.
        val eventTime = android.os.SystemClock.uptimeMillis()
        val durationMs = spec.durationMs.coerceAtMost(80L)
        val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(
            path,
            eventTime,
            durationMs
        )
        return try {
            dispatchGesture(
                android.accessibilityservice.GestureDescription.Builder()
                    .addStroke(stroke).build(), null, null
            )
        } catch (e: Exception) {
            Log.w(TAG, "dispatchGesture lỗi: ${e.message}")
            false
        }
    }

    private fun canProcess(now: Long) = now >= nextProcessAt

    private fun resourceSnapshot(): ResourceControl.ResourceSnapshot {
        val lowMemory = try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val info = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            info.lowMemory
        } catch (_: Exception) { false }
        val batteryPercent = try {
            val bm = getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
            val v = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (v in 0..100) v else -1
        } catch (_: Exception) { -1 }
        val isCharging = try {
            (getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager).isCharging
        } catch (_: Exception) { false }
        val powerSave = try {
            (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isPowerSaveMode
        } catch (_: Exception) { false }
        return ResourceControl.ResourceSnapshot(
            batteryPercent = batteryPercent,
            isCharging = isCharging,
            isPowerSaveMode = powerSave,
            lowMemory = lowMemory,
            foreground = true
        )
    }

    // ---------------------------------------------------------------------
    // Điều hướng ngoài / hộp thoại hệ thống (chỉ khi có ngữ cảnh QC)
    // ---------------------------------------------------------------------

    private fun handleExternalNavigation(pkg: String, now: Long) {
        if (restarting || !isSessionLive() || !hasReliableAdContext(now)) return
        if (now < nextBackAt) return
        if (now - externalBurstStart > EXTERNAL_BURST_WINDOW_MS) {
            externalBurstStart = now
            externalBurstCount = 0
        }
        externalBurstCount++
        if (externalBurstCount >= MAX_EXTERNAL_BURST) {
            externalBurstCount = 0
            externalBurstStart = 0L
            restartApp("QC đẩy sang $pkg liên tục")
            return
        }
        nextBackAt = now + nextBackGap()
        Log.i(TAG, "QC đẩy sang $pkg — tự quay lại FlickJoy")
        handler.postDelayed({
            if (isRunning && !restarting) performGlobalAction(GLOBAL_ACTION_BACK)
        }, randBetween(220, 500))
    }

    private fun handleSystemDialog(root: AccessibilityNodeInfo, now: Long) {
        if (restarting || !isSessionLive()) return
        if (!hasReliableAdContext(now)) {
            skippedByAdCheck(now, "hộp thoại hệ thống")
            return
        }
        if (now < nextDenyAt) return
        val texts = collectTexts(root, 200).map { normalize(it) }
        val hasOpen = texts.any { it == "open" || it == "mở" || it.contains("mở ") }
        val hasDeny = texts.any {
            it == "deny" || it == "từ chối" || it == "allow" || it == "cho phép"
        }
        val hasExternal = texts.any { t -> EXTERNAL_HINTS.any { t.contains(it) } }
        if (!hasOpen || !hasDeny || !hasExternal) return

        var target: AccessibilityNodeInfo? = null
        try {
            target = root.findAccessibilityNodeInfosByViewId("android:id/button2")
                .firstOrNull { it.isVisibleToUser }
        } catch (_: Exception) {
        }
        if (target == null) {
            val nodes = try {
                root.findAccessibilityNodeInfosByText("Từ chối")
            } catch (_: Exception) {
                emptyList()
            }
            target = nodes.firstOrNull { normalize(it.text?.toString()) == "từ chối" && it.isVisibleToUser }
        }
        if (target != null && tapNode(target)) {
            nextDenyAt = now + nextDenyGap()
            markProgress()
            log("Đã bấm Từ chối hộp thoại mở app khác")
        }
    }

    // ---------------------------------------------------------------------
    // Khởi động lại FlickJoy
    // ---------------------------------------------------------------------

    private fun restartApp(reason: String) {
        if (restarting) return
        restarting = true
        phase = Phase.RESTARTING
        clearAdContext()
        externalBurstCount = 0
        externalBurstStart = 0L
        lastAdStart = 0L
        pendingAdCloseAt = 0L
        if (mutedForAd) restoreVolume()
        markProgress()
        log("⚠️ $reason — mở lại FlickJoy")
        performGlobalAction(GLOBAL_ACTION_RECENTS)

        handler.postDelayed({
            if (!isRunning) {
                finishRestart()
                return@postDelayed
            }
            if (isRecentsVisibleNow()) swipeUpToDismissRecentCard()
            else performGlobalAction(GLOBAL_ACTION_HOME)

            handler.postDelayed({
                if (!isRunning) {
                    finishRestart()
                    return@postDelayed
                }
                try {
                    (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                        .killBackgroundProcesses(TARGET)
                } catch (e: Exception) {
                    Log.w(TAG, "kill lỗi: ${e.message}")
                }
                launchApp()
            }, randBetween(800, 1300))
        }, randBetween(900, 1400))
    }

    private fun launchApp() {
        performGlobalAction(GLOBAL_ACTION_HOME)
        handler.postDelayed({
            if (!isRunning) {
                finishRestart()
                return@postDelayed
            }
            var launched = tapHomeIcon()
            if (!launched) {
                launched = try {
                    val i = packageManager.getLaunchIntentForPackage(TARGET)
                    if (i != null) {
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        startActivity(i)
                        true
                    } else false
                } catch (e: Exception) {
                    false
                }
            }
            handler.postDelayed({
                if (!isRunning) {
                    finishRestart()
                    return@postDelayed
                }
                if (rootPackage(safeRoot()) == TARGET) {
                    log("✅ FlickJoy đã lên foreground")
                    finishRestart()
                } else {
                    Log.w(TAG, "Không xác nhận FlickJoy lên foreground")
                    finishRestart()
                }
            }, randBetween(1200, 1800))
        }, randBetween(500, 900))
    }

    private fun tapHomeIcon(): Boolean {
        val label = try {
            val info = packageManager.getApplicationInfo(TARGET, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (e: Exception) {
            "FlickJoy"
        }
        val root = safeRoot() ?: return false
        var match: AccessibilityNodeInfo? = null
        var budget = 300
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 20 || budget <= 0 || match != null) return
            budget--
            val t = normalize(node.text?.toString())
            val d = normalize(node.contentDescription?.toString())
            if ((t.contains(label.lowercase()) || d.contains(label.lowercase())) &&
                node.isVisibleToUser
            ) {
                match = node
                return
            }
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }
        visit(root, 0)
        val node = match
        val clicked = node != null && tapNode(node)
        root.recycle()
        return clicked
    }

    private fun isRecentsVisibleNow(): Boolean {
        val root = safeRoot() ?: return false
        var found = false
        var budget = 200
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 20 || budget <= 0 || found) return
            budget--
            val id = normalize(node.viewIdResourceName)
            val cls = normalize(node.className?.toString())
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

    private fun swipeUpToDismissRecentCard() {
        try {
            val w = resources.displayMetrics.widthPixels
            val h = resources.displayMetrics.heightPixels
            val x = (w * randBetween(35, 65) / 100).toFloat()
            val from = (h * 0.72f).toFloat()
            val to = (h * 0.18f).toFloat()
            val path = android.graphics.Path().apply {
                moveTo(x, from)
                lineTo(x + randBetween(-8, 8), to)
            }
            val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(
                path, 0, randBetween(200, 360)
            )
            dispatchGesture(
                android.accessibilityservice.GestureDescription.Builder()
                    .addStroke(stroke).build(), null, null
            )
        } catch (e: Exception) {
            Log.w(TAG, "vuốt đa nhiệm lỗi: ${e.message}")
        }
    }

    private fun finishRestart() {
        restarting = false
        phase = Phase.IDLE
        lastWindowClass = null
        doubleClaimCounts.clear()
        dailyTaskActive = false
        previousScreenKind = ScreenKind.OTHER
        nextTaskGroup = TaskGroup.DAILY
        dailyRotationIndex = 0
        nextProcessAt = System.currentTimeMillis() + randBetween(3000, 5000)
        markProgress()
    }

    // ---------------------------------------------------------------------
    // Âm lượng / thống kê
    // ---------------------------------------------------------------------

    private fun muteForAd() {
        if (mutedForAd) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            savedVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            mutedForAd = true
        } catch (e: Exception) {
            Log.w(TAG, "tắt tiếng lỗi: ${e.message}")
        }
    }

    private fun restoreVolume() {
        if (!mutedForAd) return
        try {
            if (savedVolume >= 0) {
                (getSystemService(Context.AUDIO_SERVICE) as AudioManager)
                    .setStreamVolume(AudioManager.STREAM_MUSIC, savedVolume, 0)
            }
        } catch (e: Exception) {
            Log.w(TAG, "khôi phục tiếng lỗi: ${e.message}")
        }
        savedVolume = -1
        mutedForAd = false
    }

    private fun countSkippedAd(now: Long, cls: String?) {
        pendingAdCloseAt = 0L
        val total = prefs.getInt(KEY_SKIP_COUNT, 0) + 1
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(now))
        prefs.edit().putInt(KEY_SKIP_COUNT, total).putString(KEY_LAST_SKIP, time).apply()
        val line = "[$time] Đã bỏ qua QC FlickJoy #$total (${cls ?: "?"})"
        appendLog(line)
        Log.i(TAG, line)
        sendBroadcastUpdate(line)
    }

    private fun appendLog(line: String) {
        val current = prefs.getString(KEY_LOG, "(chưa có hoạt động)") ?: "(chưa có hoạt động)"
        val next = if (current == "(chưa có hoạt động)") line else "$line\n$current"
        prefs.edit().putString(KEY_LOG, next.lineSequence().take(20).joinToString("\n")).apply()
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        appendLog("[" + SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date()) + "] $message")
        sendBroadcastUpdate()
    }

    private fun sendBroadcastUpdate(line: String? = null) {
        val i = Intent(ACTION_STATS_UPDATED)
        i.putExtra(EXTRA_SKIP_COUNT, prefs.getInt(KEY_SKIP_COUNT, 0))
        i.putExtra(EXTRA_LAST_SKIP, prefs.getString(KEY_LAST_SKIP, "Chưa có"))
        if (line != null) i.putExtra(EXTRA_LOG_LINE, line)
        try {
            sendBroadcast(i)
        } catch (e: Exception) {
            Log.w(TAG, "broadcast lỗi: ${e.message}")
        }
    }

    // ---------------------------------------------------------------------
    // Foreground service (giảm nguy cơ MIUI杀 accessibility service)
    // ---------------------------------------------------------------------

    private fun ensureForegroundChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            FOREGROUND_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        channel.description = getString(R.string.notification_channel_description)
        channel.enableLights(false)
        channel.enableVibration(false)
        try {
            notificationManager.createNotificationChannel(channel)
        } catch (e: Exception) {
            Log.w(TAG, "Tạo notification channel lỗi: ${e.message}")
        }
    }

    private fun ensureForeground() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || foregroundStarted) return
        val builder = Notification.Builder(this, FOREGROUND_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_channel_name))
            .setContentText(getString(R.string.notification_ongoing))
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setOngoing(true)
            .setPriority(Notification.PRIORITY_LOW)
        try {
            startForeground(NOTIFICATION_ID, builder.build())
            foregroundStarted = true
            Log.i(TAG, "Foreground service đã bắt đầu")
        } catch (e: Exception) {
            Log.w(TAG, "Không thể bắt đầu foreground service: ${e.message}")
        }
    }

    private fun stopForegroundIfNeeded() {
        if (foregroundStarted) {
            try {
                stopForeground(true)
                foregroundStarted = false
            } catch (e: Exception) {
                Log.w(TAG, "Dừng foreground service lỗi: ${e.message}")
            }
        }
    }

    private fun showMiuiWhitelistHint() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            intent.data = android.net.Uri.parse("package:$TARGET")
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Không thể mở cài đặt ứng dụng: ${e.message}")
        }
    }
}
