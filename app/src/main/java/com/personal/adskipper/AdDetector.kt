package com.personal.adskipper

import android.view.accessibility.AccessibilityNodeInfo

/**
 * AdDetector: Logic phát hiện nút đóng/bỏ qua quảng cáo
 * trong cây UI của Fruit Blast.
 *
 * Hỗ trợ nhiều SDK quảng cáo phổ biến:
 * - Google AdMob
 * - Unity Ads
 * - IronSource
 * - Vungle
 * - Facebook Audience Network
 * - AppLovin
 */
object AdDetector {

    /**
     * Danh sách các text/label thường xuất hiện trên nút đóng quảng cáo.
     * So sánh không phân biệt hoa thường.
     */
    private val CLOSE_BUTTON_TEXTS = setOf(
        // Tiếng Anh phổ biến
        "skip", "skip ad", "skip ads", "skip video",
        "close", "close ad", "close ads",
        "x", "×", "✕", "✗", "✖",
        "dismiss", "done", "no thanks", "not now",
        "continue", "resume", "got it",
        // Ký tự Unicode đặc biệt
        "\u00D7", "\u2715", "\u2716", "\u2717", "\u2718",
        // Tiếng Việt
        "bỏ qua", "đóng", "tiếp tục", "xong"
    )

    /**
     * Danh sách resource ID thường dùng cho nút đóng quảng cáo.
     * Lấy từ các SDK quảng cáo phổ biến.
     */
    private val CLOSE_BUTTON_RESOURCE_IDS = setOf(
        // Google AdMob
        "com.google.android.gms:id/close_button",
        // Unity Ads
        "com.unity3d.ads.video:id/close_button",
        "unity_close_button",
        // IronSource
        "com.ironsource.sdk:id/close_button",
        // Vungle
        "com.vungle.warren:id/vungle_close_btn",
        // AppLovin
        "com.applovin.sdk:id/applovin_close_button",
        // Facebook AN
        "com.facebook.ads:id/ad_close_button",
        // Pattern chung
        "close_button", "closeButton", "btnClose",
        "skip_button", "skipButton", "btnSkip",
        "close_ad", "skip_ad",
        // MBridge/Mintegral (Orb Quest)
        "mbridge_video_close", "mbridge_close",
        // SmartDigiMkt (Fruit Blast)
        "close_iv", "close_iv_view", "iv_close", "btn_close",
        // ByteDance/Pangle
        "tt_video_close", "tt_close_btn"
    )

    /**
     * Tìm nút đóng quảng cáo trong cây Accessibility Node.
     *
     * @param rootNode Node gốc của cửa sổ hiện tại
     * @param allowEmptySquare Trong cửa sổ quảng cáo, cho phép nút X nhỏ vuông
     *   KHÔNG có text (nhiều SDK quảng cáo vẽ X rỗng chữ, vd SmartDigiMkt ATPortrait)
     * @return AccessibilityNodeInfo của nút đóng nếu tìm thấy, null nếu không
     */
    fun findCloseButton(
        rootNode: AccessibilityNodeInfo?,
        allowEmptySquare: Boolean = false
    ): AccessibilityNodeInfo? {
        if (rootNode == null) return null

        // Thử tìm theo resource ID trước (nhanh và chính xác nhất)
        for (resourceId in CLOSE_BUTTON_RESOURCE_IDS) {
            val nodes = rootNode.findAccessibilityNodeInfosByViewId(resourceId)
            if (nodes.isNotEmpty()) {
                val clickable = nodes.firstOrNull { it.isClickable && it.isVisibleToUser }
                if (clickable != null) return clickable
            }
        }

        // Tìm theo text
        for (text in CLOSE_BUTTON_TEXTS) {
            val nodes = rootNode.findAccessibilityNodeInfosByText(text)
            if (nodes.isNotEmpty()) {
                val clickable = nodes.firstOrNull {
                    it.isClickable && it.isVisibleToUser &&
                    it.text?.toString()?.trim()?.lowercase() == text.lowercase()
                }
                if (clickable != null) return clickable
            }
        }

        // Tìm đệ quy sâu hơn trong cây node
        return findCloseButtonRecursive(rootNode, depth = 0, allowEmptySquare = allowEmptySquare)
    }

    /**
     * Duyệt đệ quy cây node để tìm nút đóng quảng cáo.
     * Giới hạn độ sâu để tránh vòng lặp vô tận.
     */
    private fun findCloseButtonRecursive(
        node: AccessibilityNodeInfo?,
        depth: Int,
        allowEmptySquare: Boolean
    ): AccessibilityNodeInfo? {
        if (node == null || depth > 15) return null

        // Kiểm tra node hiện tại
        if (isCloseButton(node, allowEmptySquare)) return node

        // Duyệt các node con
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findCloseButtonRecursive(child, depth + 1, allowEmptySquare)
            if (result != null) return result
        }

        return null
    }

    /**
     * Kiểm tra xem một node có phải là nút đóng quảng cáo không.
     */
    private fun isCloseButton(node: AccessibilityNodeInfo, allowEmptySquare: Boolean): Boolean {
        if (!node.isClickable || !node.isVisibleToUser) return false

        // Kiểm tra text
        val text = node.text?.toString()?.trim()?.lowercase() ?: ""
        if (text.isNotEmpty() && CLOSE_BUTTON_TEXTS.any { it.lowercase() == text }) return true

        // Kiểm tra content description (mô tả cho accessibility)
        val desc = node.contentDescription?.toString()?.trim()?.lowercase() ?: ""
        if (desc.isNotEmpty() && CLOSE_BUTTON_TEXTS.any { desc.contains(it.lowercase()) }) return true

        // Kiểm tra resource ID
        val viewId = (node.viewIdResourceName ?: "").lowercase()
        if (CLOSE_BUTTON_RESOURCE_IDS.any { viewId.endsWith(it.lowercase()) || viewId == it.lowercase() }) return true
        // Tên id chứa "close"/"skip" (vd SmartDigiMkt: ...close..., ...skip...)
        if (viewId.contains("close") || viewId.contains("skip")) return true

        // Kiểm tra nút nhỏ hình vuông (thường là nút X đóng quảng cáo)
        // Các nút X của quảng cáo thường có kích thước 30dp-60dp.
        // Node có glyph X rõ ràng luôn tính; node rỗng chữ CHỈ tính khi đang ở
        // cửa sổ quảng cáo (allowEmptySquare) để tránh bấm nhầm popup khác.
        val hasXGlyph = text == "x" || text == "×" || text == "✕" || text == "✗" || text == "✖"
        if (hasXGlyph || (allowEmptySquare && text.isEmpty())) {
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            val width = bounds.width()
            val height = bounds.height()
            // Nút X quảng cáo thường là hình vuông nhỏ
            if (width in 50..250 && height in 50..250 &&
                kotlin.math.abs(width - height) < 50) {
                return true
            }
        }

        return false
    }

    /**
     * Từ khóa nút NHẬN THƯỞNG — nút này ĐƯỢC bấm để nhận, KHÔNG phải nút tắt.
     */
    private val CLAIM_REWARD_TEXTS = listOf(
        "nhận", "nhận thêm", "nhận quà", "nhận thưởng", "nhận ngay",
        "nhận +", "claim", "claim reward", "collect", "receive", "get reward"
    )

    /**
     * Tìm nút nhận thưởng ("Nhận"...) trong cây node.
     * Không nhầm với nút tắt/đóng. Trả node khớp; `performClickOnNode`
     * sẽ thử node rồi node cha clickable.
     */
    fun findClaimButton(rootNode: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (rootNode == null) return null
        return findClaimButtonRecursive(rootNode, depth = 0)
    }

    private fun findClaimButtonRecursive(
        node: AccessibilityNodeInfo,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > 15) return null

        if (isClaimText(node.text?.toString()) || isClaimText(node.contentDescription?.toString())) {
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
        val t = raw?.trim()?.lowercase() ?: ""
        if (t.isEmpty()) return false
        return CLAIM_REWARD_TEXTS.any { k -> t == k.lowercase() || t.contains(k.lowercase()) }
    }

    /**
     * Kiểm tra cửa sổ hiện tại có phải popup nhận thưởng không
     * (tiêu đề phần thưởng + nút Nhận/claim). Nếu là popup này,
     * KHÔNG auto-click nút đóng, chỉ bấm nút nhận thưởng.
     *
     * Chỉ coi là reward popup khi có nút nhận thưởng (Nhận/claim/collect/receive),
     * để tránh coi rewarded ad (vd MBRewardVideoActivity có chữ "reward" nhưng không có nút Nhận)
     * là reward popup và không đóng được.
     */
    fun isRewardPopup(rootNode: AccessibilityNodeInfo?): Boolean {
        if (rootNode == null) return false
        return containsRewardTitleKeyword(rootNode, depth = 0) && findClaimButton(rootNode) != null
    }

    private val REWARD_TITLE_KEYWORDS = listOf(
        "phần thưởng", "nhận thêm", "nhận quà", "nhận thưởng", "thưởng",
        "free gift", "gift", "quà"
    )

    private fun containsRewardTitleKeyword(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 15) return false

        val text = node.text?.toString()?.trim()?.lowercase() ?: ""
        val desc = node.contentDescription?.toString()?.trim()?.lowercase() ?: ""
        if (REWARD_TITLE_KEYWORDS.any { k ->
                val kw = k.lowercase()
                (text.isNotEmpty() && text.contains(kw)) ||
                (desc.isNotEmpty() && desc.contains(kw))
            }) {
            return true
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = containsRewardTitleKeyword(child, depth + 1)
            // Giải phóng node con sau khi kiểm tra để tránh memory leak
            try { child.recycle() } catch (_: Exception) {}
            if (found) return true
        }

        return false
    }

    /**
     * Kiểm tra xem cửa sổ hiện tại có phải đang hiển thị quảng cáo không.
     * Dựa trên các class name phổ biến của SDK quảng cáo.
     */
    fun isAdWindow(packageName: String, className: String?): Boolean {
        val adClasses = setOf(
            "com.google.android.gms.ads.AdActivity",
            "com.unity3d.player.UnityPlayerActivity",
            "com.ironsource.mediationsdk.activities.InterstitialActivity",
            "com.vungle.warren.ui.VungleActivity",
            "com.applovin.adview.AppLovinFullscreenActivity",
            "com.facebook.ads.AudienceNetworkActivity",
            // SmartDigiMkt ad SDK (vd Fruit Blast trên máy kia hiện quảng cáo này)
            "com.smartdigimkt.sdk.basead.ui.ATPortraitActivity",
            "com.smartdigimkt.sdk",
            "com.smartdigimkt",
            "ATPortraitActivity",
            // ByteDance/Pangle rewarded video (đã thấy trong log máy kia)
            "com.bytedance.sdk.openadsdk.activity.TTRewardExpressVideoActivity",
            "com.bytedance.sdk.openadsdk",
            "TTRewardExpressVideoActivity",
            // MBridge/Mintegral (Orb Quest có SDK này)
            "com.mbridge.msdk.reward.player.MBRewardVideoActivity",
            "com.mbridge.msdk",
            "mbridge",
            // Vungle (đã có class VungleActivity, bổ sung package)
            "com.vungle.warren",
            "vungle",
            // AppLovin MAX mediation (Orb Quest/AppLovin)
            "com.applovin"
        )
        return adClasses.any { className?.contains(it) == true } ||
               className?.lowercase()?.contains("ad") == true
    }
}
