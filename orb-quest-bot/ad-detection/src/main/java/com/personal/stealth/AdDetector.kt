package com.personal.stealth

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.abs

/**
 * AdDetector: Logic phát hiện nút đóng/bỏ qua quảng cáo và popup nhận thưởng
 * trong cây Accessibility Node.
 *
 * Hỗ trợ nhiều SDK quảng cáo phổ biến:
 * - Google AdMob
 * - Unity Ads / IronSource / Vungle
 * - Facebook Audience Network / AppLovin
 * - ByteDance/Pangle (Orb Quest)
 * - MBridge/Mintegral (Orb Quest)
 * - SmartDigiMkt
 */
object AdDetector {

    /**
     * Text kiểu "Bỏ qua sau 5s", "Skip in 5", "Đóng 3" — đây là nút bỏ qua
     * có đếm ngược, vẫn phải bấm được.
     */
    private val CLOSE_COUNTDOWN_REGEX = Regex(
        "^(skip|bỏ qua|close|đóng|tắt)(?![a-zà-ỹ]).{0,24}\\d{1,3}\\s*(s|giây|sec|seconds?)?$",
        RegexOption.IGNORE_CASE
    )

    private val FEEDBACK_POPUP_TEXTS = listOf(
        "bạn thích quảng cáo này chứ", "do you like this ad",
        "bạn có thích quảng cáo này", "like this ad"
    )

    /**
     * Dấu hiệu của biểu tượng/phản hồi feedback (icon tim, thumbs, form đánh giá...).
     * KHÔNG được coi là nút đóng quảng cáo dù nằm ở góc trên.
     */
    private val FEEDBACK_NODE_HINTS = listOf(
        "feedback", "phản hồi", "góp ý", "đánh giá", "rate us", "rating",
        "thích quảng cáo", "like this ad", "dislike", "không thích",
        "bạn thích", "do you like", "what do you think", "tell us"
    )

    /** Icon AdChoices/"i" ở góc trên không phải nút X đóng quảng cáo. */
    private val ADCHOICES_NODE_HINTS = listOf(
        "adchoices", "ad choices", "about this ad", "why this ad",
        "privacy", "advertisement info", "ad info", "thông tin quảng cáo"
    )

    /**
     * Quảng cáo thưởng dạng TikTok creative thường render ngay trong game,
     * không có resource-id SDK để nhận diện. Nhận diện qua text đếm ngược.
     */
    private val REWARD_VIDEO_TEXT_HINTS = listOf(
        "left to be rewarded", "left to rewarded", "s to rewarded",
        "rewarded after", "rewarded in", "video rewarded", "get rewarded",
        "watch to earn", "được thưởng sau", "nhận thưởng sau",
        "để nhận thưởng", "xem video nhận"
    )

    /** "25s left to be rewarded", "30s left to rewarded", "0:30 left", "Còn 30s..." */
    private val REWARD_LEFT_REGEX = Regex(
        "(?:\\d{1,3}\\s*(?:s|sec|secs|seconds|giây)\\s*left|" +
        "left\\s*(?:to\\s*(?:be\\s+)?rewarded|\\s*:?\\s*\\d{1,3}\\s*(?:s|sec|seconds))|" +
        "(?:\\d{1,2}:\\d{2})\\s*left|" +
        "còn\\s+\\d{1,3}\\s*(?:s|giây)\\s+để\\s+nhận)",
        RegexOption.IGNORE_CASE
    )

    private val TIKTOK_CREATIVE_HINTS = listOf("tiktok", "trill", "douyin")

    private val REWARD_SECONDS_LEFT_REGEX = Regex(
        "(\\d{1,3})\\s*(?:s|sec|secs|seconds|giây)\\s*left",
        RegexOption.IGNORE_CASE
    )
    private val REWARD_LEFT_SECONDS_REGEX = Regex(
        "left\\s*:?\\s*(\\d{1,3})\\s*(?:s|sec|secs|seconds|giây)",
        RegexOption.IGNORE_CASE
    )
    private val REWARD_MMSS_LEFT_REGEX = Regex(
        "(\\d{1,2})\\s*:\\s*(\\d{2})\\s*left",
        RegexOption.IGNORE_CASE
    )
    private val REWARD_VI_SECONDS_REGEX = Regex(
        "còn\\s+(\\d{1,3})\\s*(?:s|giây)\\s+để\\s+nhận",
        RegexOption.IGNORE_CASE
    )

    /**
     * Text chắc chắn là nút đóng/bỏ qua quảng cáo.
     * So khớp CHÍNH XÁC sau khi trim + lowercase.
     */
    private val STRONG_CLOSE_TEXTS = setOf(
        "skip", "skip ad", "skip ads", "skip video", "skip in",
        "close", "close ad", "close ads",
        "x", "×", "✕", "✗", "✖",
        "\u00D7", "\u2715", "\u2716", "\u2717", "\u2718",
        "dismiss",
        "bỏ qua", "bỏ qua qc", "bỏ qua quảng cáo",
        "đóng", "đóng qc", "đóng quảng cáo", "tắt", "tắt qc",
        "close it", "đóng quảng cáo này"
    )

    /**
     * Text gợi ý popup "Lucky Bag" (túi may mắn).
     */
    private val LUCKY_BAG_TEXTS = listOf(
        "lucky bag", "túi may mắn", "surprise lucky bag", "luckybag",
        "limited-time surprise lucky bag", "click lucky bag"
    )

    /**
     * Nút nhận thưởng trên popup Lucky Bag Smartdigimkt.
     */
    private val LUCKY_BAG_CLAIM_TEXTS = listOf(
        "nhận thưởng lucky bag", "nhận thưởng", "nhận quà", "nhận", "nhận ngay",
        "lucky bag", "claim", "claim reward", "receive", "get reward"
    )

    /**
     * Text gợi ý hết năng lượng / đạt hạn mức thưởng hôm nay.
     */
    private val NO_ENERGY_TEXTS = listOf(
        "all daily rewards earned", "đã nhận đủ thưởng hôm nay",
        "today's rewards are all claimed", "return tomorrow",
        "quay lại ngày mai", "you've hit the daily limit. try again tomorrow",
        "hết năng lượng để nhận thưởng", "no energy to claim reward"
    )

    /**
     * Phân loại loại quảng cáo để thống kê riêng.
     */
    enum class AdType {
        REWARDED, INTERSTITIAL, BANNER, APP_OPEN, SPLASH, UNKNOWN
    }

    /**
     * Text chỉ coi là nút đóng khi đang ở cửa sổ quảng cáo
     * (tránh bấm nhầm "Tiếp tục" trên màn hình game).
     * Bao gồm cả các biến thể popup "giữ chừng xem quảng cáo".
     * KHÔNG bao gồm "có"/"yes"/"ok"/"đồng ý" vì dễ khớp nhầm với
     * popup "Bạn thích quảng cáo này chứ?" (feedback).
     */
    private val WEAK_CLOSE_TEXTS = setOf(
        "continue", "resume", "done", "no thanks", "not now", "got it", "later",
        "tiếp tục", "xem tiếp", "tiếp tục xem", "xem tiếp quảng cáo",
        "xong", "để sau", "không phải bây giờ"
    )

    /**
     * Resource ID đầy đủ của nút đóng ở các SDK quảng cáo phổ biến.
     */
    private val CLOSE_BUTTON_RESOURCE_IDS = setOf(
        // Google AdMob
        "com.google.android.gms:id/close_button",
        // Unity Ads
        "com.unity3d.ads.video:id/close_button",
        // IronSource
        "com.ironsource.sdk:id/close_button",
        // Vungle
        "com.vungle.warren:id/vungle_close_btn",
        // AppLovin
        "com.applovin.sdk:id/applovin_close_button",
        // Facebook AN
        "com.facebook.ads:id/ad_close_button",
        // ByteDance/Pangle
        "tt_video_close", "tt_close_btn",
        // MBridge/Mintegral
        "mbridge_video_close", "mbridge_close",
        // SmartDigiMkt
        "close_iv", "close_iv_view", "iv_close", "btn_close",
        // Bigo Ads
        "sg.bigo.ads:id/close_button",
        // Tramini
        "com.tramini.plugin:id/close_btn",
        // ByteDance/Pangle (reward/interstitial)
        "com.bytedance.sdk.openadsdk:id/tt_video_close",
        "com.bytedance.sdk.openadsdk:id/tt_close_btn"
    )

    /**
     * Dấu hiệu nhận biết SDK quảng cáo trong resource-id / class name.
     * KHÔNG dùng chữ "ad" đơn lẻ vì rất dễ khớp nhầm
     * (download, shadow, header, adapter...).
     */
    private val AD_SDK_HINTS = listOf(
        "bytedance", "pangle", "mbridge", "mintegral", "applovin", "unityads",
        "ironsource", "vungle", "smartdigimkt", "chartboost", "adcolony",
        "anythink", "weblandpage",
        "inmobi", "startapp", "tapjoy", "mopub", "fyber", "smaato",
        "baidu.mobads", "qq.e", "kwad", "kuaishou", "gdt",
        "bigo", "sg.bigo.ads", "inneractive",
        "com.smartdigimkt", "com.tramini",
        // ByteDance/Pangle dùng id dạng tt_video_*, tt_reward_*
        "tt_video", "tt_reward", "tt_ad_", "tt_playable", "reward_express"
    )

    /**
     * Dấu hiệu class activity của quảng cáo.
     */
    private val AD_CLASS_HINTS = listOf(
        "com.google.android.gms.ads.adactivity",
        "com.unity3d.ads",
        "com.ironsource",
        "com.vungle",
        "com.anythink",
        "weblandpage",
        "com.applovin",
        "com.facebook.ads",
        "com.smartdigimkt",
        "com.bytedance.sdk.openadsdk",
        "com.mbridge.msdk",
        "com.pangle",
        "com.mintegral",
        "com.chartboost",
        "com.adcolony",
        "com.inmobi",
        "com.startapp",
        "com.tapjoy",
        "com.fyber",
        "com.fyber.inneractive",
        "com.smaato",
        "com.mopub",
        "sg.bigo.ads",
        "com.smartdigimkt", "com.tramini",
        "rewardvideo", "rewardedvideo", "interstitial",
        "fullscreenad", "expressvideo", "ttreward", "adactivity"
    )

    /**
     * Text đếm ngược kiểu "Bỏ qua sau 5s", "Skip in 5", "Ad 5s".
     * Chỉ dùng cho text ngắn để tránh khớp nhầm nội dung dài.
     */
    private val COUNTDOWN_REGEX = Regex(
        "(?<![a-zà-ỹ])(skip|bỏ qua|close|đóng|quảng cáo|advertisement|ad)(?![a-zà-ỹ])\\s*(in|sau|after)?\\s*\\d{1,3}\\s*(s|giây|sec|seconds?)?",
        RegexOption.IGNORE_CASE
    )

    /**
     * Từ khóa nút NHẬN THƯỞNG — nút này ĐƯỢC bấm để nhận, KHÔNG phải nút tắt.
     */
    private val CLAIM_REWARD_TEXTS = listOf(
        "nhận", "nhận thêm", "nhận quà", "nhận thưởng", "nhận ngay",
        "nhận +", "nhận miễn phí", "yêu cầu", "xem video",
        "claim", "claim reward", "collect", "collect reward",
        "receive", "get reward", "watch video",
        // Khôi phục claim Lucky Bag (túi may mắn)
        "lucky bag", "click lucky bag", "túi may mắn"
    )

    private val REWARD_TITLE_KEYWORDS = listOf(
        "phần thưởng", "nhận thêm", "nhận quà", "nhận thưởng", "thưởng",
        "free gift", "gift", "quà", "chúc mừng",
        // Các dạng popup của Bubble Crush / game khác
        "hoàn thành", "vượt qua", "đạt được", "nhận được", "quà tặng",
        "mở khóa", "tăng cấp", "chiến thắng", "thành công",
        "reward", "bonus", "congratulations", "level up", "you win", "great job",
        // Khôi phục claim Lucky Bag
        "lucky bag", "túi may mắn", "surprise lucky bag", "limited-time surprise lucky bag"
    )

    private fun normalize(raw: String?): String = raw?.trim()?.lowercase() ?: ""

    /**
     * Tìm nút đóng quảng cáo trong cây Accessibility Node.
     *
     * @param rootNode Node gốc của cửa sổ hiện tại
     * @param allowEmptySquare Trong cửa sổ quảng cáo, cho phép nút X nhỏ vuông
     *   KHÔNG có text (nhiều SDK vẽ X bằng hình ảnh).
     * @param allowWeakTexts Cho phép các text yếu như "Continue"/"Done" —
     *   chỉ nên bật khi chắc chắn đang ở cửa sổ quảng cáo.
     */
    fun findCloseButton(
        rootNode: AccessibilityNodeInfo?,
        allowEmptySquare: Boolean = false,
        allowWeakTexts: Boolean = false
    ): AccessibilityNodeInfo? {
        if (rootNode == null) return null

        // Ưu tiên nút "Tiếp tục" của popup "giữ chừng xem quảng cáo"
        // khi đang ở cửa sổ quảng cáo (để đóng popup trước).
        // NHƯNG nếu đang có popup feedback "Bạn thích quảng cáo này chứ?",
        // KHÔNG bấm các nút weak (Có/Không/...) — chỉ bấm nút X đóng thật.
        val hasFeedback = hasFeedbackPopup(rootNode)
        if (allowWeakTexts && !hasFeedback) {
            for (weak in WEAK_CLOSE_TEXTS) {
                val nodes = try {
                    rootNode.findAccessibilityNodeInfosByText(weak)
                } catch (_: Exception) {
                    emptyList()
                }
                val match = nodes.firstOrNull { node ->
                    if (!node.isVisibleToUser || isNonCloseNode(node)) return@firstOrNull false
                    val t = normalize(node.text?.toString())
                    val d = normalize(node.contentDescription?.toString())
                    // So khớp chính xác hoặc bắt đầu bằng weak (để bắt "Tiếp tục xem...")
                    (t.isNotEmpty() && (t == weak || t.startsWith("$weak ") || t.startsWith("$weak,"))) ||
                    (d.isNotEmpty() && (d == weak || d.startsWith("$weak ") || d.startsWith("$weak,")))
                }
                if (match != null) return match
            }
        }

        // 1) Tìm theo resource ID đầy đủ (nhanh và chính xác nhất)
        for (resourceId in CLOSE_BUTTON_RESOURCE_IDS) {
            if (!resourceId.contains('/')) continue // ID rút gọn xử lý ở bước đệ quy
            val nodes = try {
                rootNode.findAccessibilityNodeInfosByViewId(resourceId)
            } catch (_: Exception) {
                emptyList()
            }
            val match = nodes.firstOrNull { it.isVisibleToUser && !isNonCloseNode(it) }
            if (match != null) return match
        }

        // 2) Tìm theo text chắc chắn
        for (text in STRONG_CLOSE_TEXTS) {
            val nodes = try {
                rootNode.findAccessibilityNodeInfosByText(text)
            } catch (_: Exception) {
                emptyList()
            }
            val match = nodes.firstOrNull {
                it.isVisibleToUser && !isNonCloseNode(it) && normalize(it.text?.toString()) == text
            }
            if (match != null) return match
        }

        // 3) Duyệt đệ quy (resource-id rút gọn, content-desc, nút X rỗng, weak text, countdown)
        val rootRect = Rect()
        rootNode.getBoundsInScreen(rootRect)
        val budget = intArrayOf(400)
        return findCloseButtonRecursive(
            rootNode,
            depth = 0,
            allowEmptySquare = allowEmptySquare,
            allowWeakTexts = allowWeakTexts,
            rootRect = rootRect,
            budget = budget
        )
    }

    /**
     * Duyệt đệ quy cây node để tìm nút đóng quảng cáo.
     * Giới hạn độ sâu + số node để tránh vòng lặp và quá tải.
     */
    private fun findCloseButtonRecursive(
        node: AccessibilityNodeInfo?,
        depth: Int,
        allowEmptySquare: Boolean,
        allowWeakTexts: Boolean,
        rootRect: Rect,
        budget: IntArray
    ): AccessibilityNodeInfo? {
        if (node == null || depth > 15 || budget[0] <= 0) return null
        budget[0]--

        if (isCloseButton(node, allowEmptySquare, allowWeakTexts, rootRect)) return node

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findCloseButtonRecursive(
                child, depth + 1, allowEmptySquare, allowWeakTexts, rootRect, budget
            )
            if (result != null) return result
        }

        return null
    }

    /**
     * Kiểm tra xem một node có phải là nút đóng quảng cáo không.
     */
    private fun isCloseButton(
        node: AccessibilityNodeInfo,
        allowEmptySquare: Boolean,
        allowWeakTexts: Boolean,
        rootRect: Rect
    ): Boolean {
        if (!node.isClickable || !node.isVisibleToUser) return false
        // Feedback / AdChoices không phải nút đóng, dù có id dạng close_iv hay nằm ở góc.
        if (isNonCloseNode(node)) return false

        val text = normalize(node.text?.toString())
        if (text.isNotEmpty()) {
            if (STRONG_CLOSE_TEXTS.contains(text)) return true
            if (CLOSE_COUNTDOWN_REGEX.matches(text)) return true
            if (allowWeakTexts && WEAK_CLOSE_TEXTS.any { t ->
                    text == t || text.startsWith("$t ") || text.startsWith("$t,") || text.startsWith("$t.")
                }) {
                return true
            }
        }

        val desc = normalize(node.contentDescription?.toString())
        if (desc.isNotEmpty()) {
            if (STRONG_CLOSE_TEXTS.contains(desc)) return true
            if (CLOSE_COUNTDOWN_REGEX.matches(desc)) return true
            if (allowWeakTexts && WEAK_CLOSE_TEXTS.any { t ->
                    desc == t || desc.startsWith("$t ") || desc.startsWith("$t,") || desc.startsWith("$t.")
                }) {
                return true
            }
            // content-desc kiểu "Close ad", "Skip video"
            if (STRONG_CLOSE_TEXTS.any { desc.startsWith("$it ") || desc.endsWith(" $it") }) {
                return true
            }
        }

        if (idLooksLikeClose(node.viewIdResourceName)) return true

        // Nút X nhỏ vuông không có text — chỉ xét khi đang ở cửa sổ quảng cáo
        if (allowEmptySquare && text.isEmpty() && desc.isEmpty() &&
            isEmptySquareCloseButton(node, rootRect)
        ) {
            return true
        }

        return false
    }

    /**
     * resource-id có giống nút close/skip không.
     * Chỉ so trên tên id (sau dấu '/') để tránh khớp nhầm package.
     */
    private fun idLooksLikeClose(viewIdRaw: String?): Boolean {
        val viewId = viewIdRaw?.lowercase() ?: return false
        if (viewId.isEmpty()) return false
        if ((FEEDBACK_NODE_HINTS + ADCHOICES_NODE_HINTS).any { viewId.contains(it) }) return false

        if (CLOSE_BUTTON_RESOURCE_IDS.any { viewId.endsWith(it) }) return true

        val name = viewId.substringAfterLast('/')
        if (name.isEmpty()) return false
        return name == "close" || name == "skip" ||
            name.contains("close") || name.contains("skip")
    }

    /**
     * Nút X rỗng: hình vuông nhỏ, nằm ở góc trên (trái/phải) hoặc góc dưới phải.
     */
    private fun isEmptySquareCloseButton(node: AccessibilityNodeInfo, rootRect: Rect): Boolean {
        val r = Rect()
        node.getBoundsInScreen(r)
        val w = r.width()
        val h = r.height()
        if (w < 45 || h < 45 || w > 220 || h > 220) return false
        if (abs(w - h) > 45) return false

        // Không có bounds gốc thì chấp nhận (một số cửa sổ không báo bounds)
        if (rootRect.width() <= 0 || rootRect.height() <= 0) return true

        val cx = (r.centerX() - rootRect.left).toFloat() / rootRect.width()
        val cy = (r.centerY() - rootRect.top).toFloat() / rootRect.height()
        val topCorner = cy < 0.28f && (cx < 0.30f || cx > 0.70f)
        val bottomRight = cy > 0.82f && cx > 0.70f
        return topCorner || bottomRight
    }

    /**
     * Tìm nút nhận thưởng ("Nhận"...) trong cây node.
     * Không nhầm với nút tắt/đóng.
     */
    fun findClaimButton(rootNode: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (rootNode == null) return null

        // Tìm phía server bằng findAccessibilityNodeInfosByText (nhanh hơn duyệt cây)
        for (text in CLAIM_REWARD_TEXTS) {
            val nodes = try {
                rootNode.findAccessibilityNodeInfosByText(text)
            } catch (_: Exception) {
                emptyList()
            }
            val match = nodes.firstOrNull {
                it.isVisibleToUser && it.isClickable && isClaimText(it.text?.toString())
            }
            if (match != null) return match
        }

        // Fallback: nút chỉ có content-desc
        return findClaimButtonRecursive(rootNode, depth = 0)
    }

    private fun findClaimButtonRecursive(
        node: AccessibilityNodeInfo,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > 15) return null

        if (node.isVisibleToUser && node.isClickable &&
            (isClaimText(node.text?.toString()) || isClaimText(node.contentDescription?.toString()))
        ) {
            return node
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findClaimButtonRecursive(child, depth + 1)
            if (result != null) return result
        }

        return null
    }

    private fun isClaimText(raw: String?): Boolean {
        val t = normalize(raw)
        if (t.isEmpty()) return false
        return CLAIM_REWARD_TEXTS.any { k ->
            val key = k.lowercase()
            t == key || t.startsWith("$key ") || t.startsWith("$key+") || t.startsWith("$key -")
        }
    }

    /**
     * Có tiêu đề/nội dung gợi ý popup nhận thưởng không.
     */
    fun hasRewardTitle(rootNode: AccessibilityNodeInfo?): Boolean {
        if (rootNode == null) return false

        for (kw in REWARD_TITLE_KEYWORDS) {
            val nodes = try {
                rootNode.findAccessibilityNodeInfosByText(kw)
            } catch (_: Exception) {
                emptyList()
            }
            if (nodes.any { it.isVisibleToUser }) return true
        }

        // Fallback: tiêu đề chỉ có content-desc
        return containsRewardTitleKeyword(rootNode, depth = 0)
    }

    /**
     * Popup nhận thưởng: có cả tiêu đề thưởng lẫn nút Nhận.
     */
    fun isRewardPopup(rootNode: AccessibilityNodeInfo?): Boolean {
        if (rootNode == null) return false
        return hasRewardTitle(rootNode) && findClaimButton(rootNode) != null
    }

    private fun containsRewardTitleKeyword(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 15) return false

        val text = normalize(node.text?.toString())
        val desc = normalize(node.contentDescription?.toString())
        if (REWARD_TITLE_KEYWORDS.any { k ->
                val kw = k.lowercase()
                (text.isNotEmpty() && text.contains(kw)) ||
                (desc.isNotEmpty() && desc.contains(kw))
            }) {
            return true
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (containsRewardTitleKeyword(child, depth + 1)) return true
        }

        return false
    }

    /**
     * Quảng cáo dạng playable "quảng cáo 1/3", "quảng cáo 2/3"... không có nút đóng,
     * cần tắt app + mở lại để bỏ qua.
     */
    fun isPlayableAd(rootNode: AccessibilityNodeInfo?): Boolean {
        if (rootNode == null) return false
        // Tìm text "quảng cáo X/Y" hoặc "ad X/Y"
        val nodes = try {
            rootNode.findAccessibilityNodeInfosByText("quảng cáo")
        } catch (_: Exception) {
            emptyList()
        }
        for (node in nodes) {
            val t = node.text?.toString() ?: continue
            if (PLAYABLE_AD_REGEX.containsMatchIn(t)) return true
            val d = node.contentDescription?.toString()
            if (d != null && PLAYABLE_AD_REGEX.containsMatchIn(d)) return true
        }
        // Fallback: quét cây
        return containsPlayableAd(rootNode, depth = 0)
    }

    private val PLAYABLE_AD_REGEX = Regex(
        "quảng cáo\\s*\\d+\\s*/\\s*\\d+",
        RegexOption.IGNORE_CASE
    )

    private fun containsPlayableAd(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 15) return false
        val t = node.text?.toString()
        if (t != null && PLAYABLE_AD_REGEX.containsMatchIn(t)) return true
        val d = node.contentDescription?.toString()
        if (d != null && PLAYABLE_AD_REGEX.containsMatchIn(d)) return true
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (containsPlayableAd(child, depth + 1)) return true
        }
        return false
    }
    /**
     * Node này có phải biểu tượng/khu vực feedback không (text, content-desc, resource-id).
     */
    private fun isFeedbackNode(node: AccessibilityNodeInfo): Boolean {
        val text = normalize(node.text?.toString())
        val desc = normalize(node.contentDescription?.toString())
        val id = normalize(node.viewIdResourceName)
        return FEEDBACK_NODE_HINTS.any { hint ->
            (text.isNotEmpty() && text.contains(hint)) ||
            (desc.isNotEmpty() && desc.contains(hint)) ||
            (id.isNotEmpty() && id.contains(hint))
        }
    }

    /** Feedback + AdChoices + icon info: đều KHÔNG phải nút đóng. */
    private fun isNonCloseNode(node: AccessibilityNodeInfo): Boolean {
        if (isFeedbackNode(node)) return true
        val text = normalize(node.text?.toString())
        val desc = normalize(node.contentDescription?.toString())
        val id = normalize(node.viewIdResourceName)
        return ADCHOICES_NODE_HINTS.any { hint ->
            (text.isNotEmpty() && text.contains(hint)) ||
            (desc.isNotEmpty() && desc.contains(hint)) ||
            (id.isNotEmpty() && id.contains(hint))
        }
    }

    /**
     * Hộp xác nhận "Confirm to close? / You will not be rewarded...".
     * Không được bấm "Continue" ở đây vì nó khiến quảng cáo chạy tiếp.
     * Chỉ dùng câu xác nhận — KHÔNG đưa nhãn nút đóng ("close ad",
     * "đóng quảng cáo") vào đây vì chúng cũng là text của nút đóng thật.
     */
    fun hasConfirmCloseDialog(rootNode: AccessibilityNodeInfo?): Boolean {
        if (rootNode == null) return false
        val hints = listOf(
            "confirm to close", "you will not be rewarded", "lose your reward",
            "not be rewarded", "are you sure", "xác nhận đóng", "mất thưởng"
        )
        return hints.any { hint ->
            val nodes = try {
                rootNode.findAccessibilityNodeInfosByText(hint)
            } catch (_: Exception) {
                emptyList()
            }
            nodes.any { node ->
                node.isVisibleToUser &&
                    (normalize(node.text?.toString()).contains(hint) ||
                        normalize(node.contentDescription?.toString()).contains(hint))
            }
        }
    }

    fun hasFeedbackPopup(rootNode: AccessibilityNodeInfo?): Boolean {
        if (rootNode == null) return false
        for (kw in FEEDBACK_POPUP_TEXTS) {
            val nodes = try {
                rootNode.findAccessibilityNodeInfosByText(kw)
            } catch (_: Exception) {
                emptyList()
            }
            if (nodes.any { it.isVisibleToUser }) return true
        }
        // Không quét bừa resource-id/rating icon — dễ làm ads không đóng được.
        return false
    }

    /**
     * Tìm nút đóng quảng cáo dựa trên VỊ TRÍ (góc trên phải/trái),
     * dùng khi không có text/id (quảng cáo WebView, popup feedback...).
     * Cơ chế Klick'r: nút X luôn ở góc trên.
     */
    fun findPositionBasedCloseButton(
        rootNode: AccessibilityNodeInfo?
    ): AccessibilityNodeInfo? {
        if (rootNode == null) return null
        val rr = Rect()
        rootNode.getBoundsInScreen(rr)
        if (rr.width() <= 0 || rr.height() <= 0) return null

        val result = arrayOf<AccessibilityNodeInfo?>(null)
        var budget = 400
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 20 || budget <= 0) return
            budget--
            if (result[0] != null) return
            if (node.isClickable && node.isVisibleToUser && !isNonCloseNode(node)) {
                val r = Rect()
                node.getBoundsInScreen(r)
                val w = r.width()
                val h = r.height()
                if (w in 25..180 && h in 25..180 && kotlin.math.abs(w - h) <= 60) {
                    val cx = (r.centerX() - rr.left).toFloat() / rr.width()
                    val cy = (r.centerY() - rr.top).toFloat() / rr.height()
                    val topRight = cy < 0.18f && cx > 0.72f
                    val topLeft = cy < 0.18f && cx < 0.28f
                    if ((topRight || topLeft) && result[0] == null) {
                        result[0] = node
                    }
                }
            }
            for (i in 0 until node.childCount) {
                visit(node.getChild(i), depth + 1)
            }
        }
        visit(rootNode, 0)
        return result[0]
    }

    fun isAdWindow(packageName: String, className: String?): Boolean {
        val p = packageName.lowercase()
        if (AD_SDK_HINTS.any { p.contains(it) }) return true

        val c = className?.lowercase() ?: return false
        return AD_CLASS_HINTS.any { c.contains(it) }
    }

    /** Text kiểu "30s left to rewarded" có phải đồng hồ quảng cáo thưởng không. */
    private fun matchesRewardCountdown(raw: String?): Boolean {
        if (raw.isNullOrEmpty() || raw.length > 120) return false
        val s = raw.lowercase()
        // Bắt buộc có ngữ cảnh thưởng — tránh nhầm "5s left" của nút Skip.
        if (!(s.contains("reward") || s.contains("thưởng") || s.contains("để nhận"))) return false
        return REWARD_LEFT_REGEX.containsMatchIn(s) ||
            REWARD_VIDEO_TEXT_HINTS.any { s.contains(it) }
    }

    /** Trích số giây từ "25s left to be rewarded", "left: 30s", "0:45 left"... */
    private fun parseRewardSeconds(raw: String?): Long? {
        if (raw.isNullOrEmpty() || raw.length > 120) return null
        val s = raw.lowercase()
        if (!(s.contains("reward") || s.contains("thưởng") || s.contains("để nhận"))) return null
        val candidates = mutableListOf<Long>()
        REWARD_SECONDS_LEFT_REGEX.findAll(s).forEach { candidates.add(it.groupValues[1].toLongOrNull() ?: 0) }
        REWARD_LEFT_SECONDS_REGEX.findAll(s).forEach { candidates.add(it.groupValues[1].toLongOrNull() ?: 0) }
        REWARD_MMSS_LEFT_REGEX.findAll(s).forEach {
            val m = it.groupValues[1].toLongOrNull() ?: 0
            val sec = it.groupValues[2].toLongOrNull() ?: 0
            candidates.add(m * 60 + sec)
        }
        REWARD_VI_SECONDS_REGEX.findAll(s).forEach { candidates.add(it.groupValues[1].toLongOrNull() ?: 0) }
        return candidates.filter { it in 1..600 }.maxOrNull()
    }

    /**
     * Lấy số giây còn lại lớn nhất tìm được trong cây node (đếm ngược quảng cáo thưởng).
     * @return số giây, hoặc null nếu không thấy.
     */
    fun extractRewardCountdownSeconds(rootNode: AccessibilityNodeInfo?): Long? {
        if (rootNode == null) return null
        var best = -1L
        var budget = 300
        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 20 || budget <= 0) return
            budget--
            val found = listOf(
                parseRewardSeconds(node.text?.toString()),
                parseRewardSeconds(node.contentDescription?.toString())
            ).filterNotNull().maxOrNull()
            if (found != null && found > best) best = found
            for (i in 0 until node.childCount) visit(node.getChild(i), depth + 1)
        }
        visit(rootNode, 0)
        return if (best > 0) best else null
    }

    /** Kiểm tra toàn cây xem có đồng hồ "left to rewarded" không. */
    fun isRewardCountdownAd(rootNode: AccessibilityNodeInfo?): Boolean {
        if (rootNode == null) return false
        var budget = 300
        fun visit(node: AccessibilityNodeInfo?, depth: Int): Boolean {
            if (node == null || depth > 20 || budget <= 0) return false
            budget--
            if (matchesRewardCountdown(node.text?.toString()) ||
                matchesRewardCountdown(node.contentDescription?.toString())
            ) return true
            for (i in 0 until node.childCount) {
                if (visit(node.getChild(i), depth + 1)) return true
            }
            return false
        }
        return visit(rootNode, 0)
    }

    /**
     * Quét nội dung cây node hiện tại để tìm dấu hiệu quảng cáo thật sự
     * (resource-id của SDK, class của SDK, hoặc text đếm ngược).
     *
     * Cách này chính xác hơn việc chỉ dựa vào class activity, vì
     * TYPE_WINDOW_CONTENT_CHANGED thường trả về class của View
     * (vd android.widget.FrameLayout) chứ không phải Activity.
     */
    fun rootLooksLikeAd(rootNode: AccessibilityNodeInfo?): Boolean {
        if (rootNode == null) return false

        val rootRect = Rect()
        rootNode.getBoundsInScreen(rootRect)
        val rootW = rootRect.width()
        val rootH = rootRect.height()
        val rootArea = rootW.toLong() * rootH

        var budget = 300

        fun visit(node: AccessibilityNodeInfo?, depth: Int): Boolean {
            if (node == null || depth > 20 || budget <= 0) return false
            budget--

            val id = node.viewIdResourceName?.lowercase() ?: ""
            val cls = node.className?.toString()?.lowercase() ?: ""
            val isAdNode =
                (id.isNotEmpty() && AD_SDK_HINTS.any { id.contains(it) }) ||
                (cls.isNotEmpty() && AD_SDK_HINTS.any { cls.contains(it) })

            if (isAdNode) {
                // Chỉ coi là quảng cáo toàn màn hình khi node quảng cáo đủ lớn.
                // Banner quảng cáo nhỏ ở đáy màn hình không được chặn việc bấm banh.
                val r = Rect()
                node.getBoundsInScreen(r)
                val w = r.width()
                val h = r.height()
                val bigEnough = if (rootArea > 0) {
                    w.toLong() * h >= (rootArea * 0.30).toLong() ||
                    (w >= rootW * 0.5f && h >= rootH * 0.30f)
                } else {
                    true
                }
                if (bigEnough) return true
            }

            val text = node.text?.toString()
            if (!text.isNullOrEmpty() && text.length <= 120) {
                if (COUNTDOWN_REGEX.containsMatchIn(text)) return true
                if (matchesRewardCountdown(text)) return true
                // Logo TikTok + ngữ cảnh thưởng -> chắc chắn là quảng cáo.
                val lower = text.lowercase()
                if (TIKTOK_CREATIVE_HINTS.any { lower.contains(it) } &&
                    (lower.contains("reward") || lower.contains("thưởng"))
                ) return true
            }

            val desc = node.contentDescription?.toString()
            if (!desc.isNullOrEmpty() && desc.length <= 120) {
                if (COUNTDOWN_REGEX.containsMatchIn(desc)) return true
                if (matchesRewardCountdown(desc)) return true
            }

            for (i in 0 until node.childCount) {
                if (visit(node.getChild(i), depth + 1)) return true
            }
            return false
        }

        return visit(rootNode, 0)
    }

    /**
     * Phát hiện popup "Lucky Bag" (túi may mắn).
     */
    fun isLuckyBagPopup(rootNode: AccessibilityNodeInfo?): Boolean {
        if (rootNode == null) return false
        for (kw in LUCKY_BAG_TEXTS) {
            val nodes = try {
                rootNode.findAccessibilityNodeInfosByText(kw)
            } catch (_: Exception) {
                emptyList()
            }
            if (nodes.any { it.isVisibleToUser }) return true
        }
        return false
    }

    /**
     * Popup Lucky Bag từ Smartdigimkt (`com.smartdigimkt`, myoffer/lucky_bag...).
     */
    fun isSmartdigimktPopup(pkg: String, className: String?, rootNode: AccessibilityNodeInfo?): Boolean {
        val p = pkg.lowercase()
        val c = className?.lowercase() ?: ""
        val smart = p.contains("com.smartdigimkt") || p.contains("com.tramini") ||
            c.contains("com.smartdigimkt") || c.contains("com.tramini") ||
            c.contains("sdm") || c.contains("myoffer")
        return smart || isLuckyBagPopup(rootNode)
    }

    /**
     * Tìm nút "Nhận thưởng Lucky Bag" / "nhận thưởng" tương ứng trên popup Lucky Bag.
     */
    fun findLuckyBagClaimButton(rootNode: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (rootNode == null) return null
        if (!isLuckyBagPopup(rootNode)) return null
        for (text in LUCKY_BAG_CLAIM_TEXTS) {
            val nodes = try {
                rootNode.findAccessibilityNodeInfosByText(text)
            } catch (_: Exception) {
                emptyList()
            }
            val match = nodes.firstOrNull {
                (it.isVisibleToUser && it.isClickable && isLuckyBagClaimText(it.text?.toString())) ||
                    (it.isVisibleToUser && it.isClickable && isLuckyBagClaimText(it.contentDescription?.toString()))
            }
            if (match != null) return match
        }
        // Fallback: duyệt cây, tìm node bấm được khớp text nhận thưởng trên popup Lucky Bag
        return findLuckyBagClaimRecursive(rootNode, depth = 0)
    }

    private fun findLuckyBagClaimRecursive(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 15) return null
        if (node.isVisibleToUser && node.isClickable &&
            (isLuckyBagClaimText(node.text?.toString()) || isLuckyBagClaimText(node.contentDescription?.toString()))
        ) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findLuckyBagClaimRecursive(child, depth + 1)
            if (result != null) return result
        }
        return null
    }

    private fun isLuckyBagClaimText(raw: String?): Boolean {
        val t = normalize(raw)
        if (t.isEmpty()) return false
        return LUCKY_BAG_CLAIM_TEXTS.any { k ->
            val key = k.lowercase()
            t == key || t.startsWith("$key ") || t.startsWith("$key+") || t.startsWith("$key -")
        }
    }

    /**
     * Phát hiện hết năng lượng / đạt hạn mức thưởng hôm nay.
     */
    fun hasNoEnergy(rootNode: AccessibilityNodeInfo?): Boolean {
        if (rootNode == null) return false
        for (kw in NO_ENERGY_TEXTS) {
            val nodes = try {
                rootNode.findAccessibilityNodeInfosByText(kw)
            } catch (_: Exception) {
                emptyList()
            }
            if (nodes.any { it.isVisibleToUser }) return true
        }
        return false
    }

    /**
     * Phân loại loại quảng cáo dựa trên text, content-desc, package, window class.
     */
    fun detectAdType(
        pkg: String,
        className: String?,
        rootNode: AccessibilityNodeInfo?
    ): AdType {
        val p = pkg.lowercase()
        val c = className?.lowercase() ?: ""

        // Rewarded video
        val rewardTexts = listOf("reward", "thưởng", "rewarded", "xem video nhận")
        if (rootNode != null) {
            for (kw in rewardTexts) {
                val nodes = try {
                    rootNode.findAccessibilityNodeInfosByText(kw)
                } catch (_: Exception) {
                    emptyList()
                }
                if (nodes.any { it.isVisibleToUser }) return AdType.REWARDED
            }
        }
        if (c.contains("rewarded") || c.contains("rewardvideo") || c.contains("reward_video")) {
            return AdType.REWARDED
        }
        if (c.contains("interstitial")) return AdType.INTERSTITIAL
        if (c.contains("banner")) return AdType.BANNER
        if (c.contains("appopen") || c.contains("app_open")) return AdType.APP_OPEN
        if (c.contains("splash")) return AdType.SPLASH
        if (p.contains("bigo") || p.contains("smartdigimkt") || p.contains("tramini")) {
            return AdType.INTERSTITIAL
        }
        return AdType.UNKNOWN
    }
}
