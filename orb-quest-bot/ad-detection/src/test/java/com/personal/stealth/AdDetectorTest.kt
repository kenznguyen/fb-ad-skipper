package com.personal.stealth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit test không cần emulator: kiểm tra matching thuần + nhánh null,
 * không cần `AccessibilityNodeInfo` thật (chưa có Robolectric/instrumentation).
 */
class AdDetectorTest {

    // ----- isAdWindow -----

    @Test
    fun `isAdWindow recognizes known ad SDK packages`() {
        assertTrue(AdDetector.isAdWindow("com.bytedance.sdk.openadsdk", null))
        assertTrue(AdDetector.isAdWindow("com.applovin.sdk", null))
        assertTrue(AdDetector.isAdWindow("com.mbridge.msdk", null))
        assertTrue(AdDetector.isAdWindow("sg.bigo.ads", null))
        assertTrue(AdDetector.isAdWindow("com.smartdigimkt.sdk", null))
        assertTrue(AdDetector.isAdWindow("com.tramini.plugin.api", null))
        assertTrue(AdDetector.isAdWindow("com.vungle.warren", null))
    }

    @Test
    fun `isAdWindow recognizes ad class names even in game package`() {
        assertTrue(
            AdDetector.isAdWindow(
                "com.shadowgames.dev.crystal.blast",
                "com.bytedance.sdk.openadsdk.activity.TTRewardVideoActivity"
            )
        )
        assertTrue(
            AdDetector.isAdWindow(
                "com.shadowgames.dev.crystal.blast",
                "com.applovin.adview.AppLovinFullscreenActivity"
            )
        )
    }

    @Test
    fun `isAdWindow false for normal game window`() {
        assertFalse(
            AdDetector.isAdWindow(
                "com.shadowgames.dev.crystal.blast",
                "com.shadowgames.dev.crystal.blast.MainActivity"
            )
        )
    }

    // ----- detectAdType -----

    @Test
    fun `detectAdType classifies rewarded`() {
        assertEquals(
            AdDetector.AdType.REWARDED,
            AdDetector.detectAdType(
                "com.bytedance.sdk.openadsdk",
                "com.bytedance.sdk.openadsdk.activity.TTRewardVideoActivity",
                null
            )
        )
        assertEquals(
            AdDetector.AdType.REWARDED,
            AdDetector.detectAdType(
                "com.mbridge.msdk",
                "com.mbridge.msdk.reward.player.MBRewardVideoActivity",
                null
            )
        )
    }

    @Test
    fun `detectAdType classifies interstitial`() {
        assertEquals(
            AdDetector.AdType.INTERSTITIAL,
            AdDetector.detectAdType(
                "com.bytedance.sdk.openadsdk",
                "com.bytedance.sdk.openadsdk.activity.TTInterstitialActivity",
                null
            )
        )
    }

    @Test
    fun `detectAdType classifies splash`() {
        assertEquals(
            AdDetector.AdType.SPLASH,
            AdDetector.detectAdType(
                "sg.bigo.ads",
                "sg.bigo.ads.ad.splash.AdSplashActivity",
                null
            )
        )
    }

    @Test
    fun `detectAdType classifies app open`() {
        assertEquals(
            AdDetector.AdType.APP_OPEN,
            AdDetector.detectAdType(
                "com.bytedance.sdk.openadsdk",
                "com.bytedance.sdk.openadsdk.activity.TTAppOpenAdActivity",
                null
            )
        )
    }

    @Test
    fun `detectAdType returns unknown for normal game window`() {
        assertEquals(
            AdDetector.AdType.UNKNOWN,
            AdDetector.detectAdType(
                "com.shadowgames.dev.crystal.blast",
                "com.shadowgames.dev.crystal.blast.MainActivity",
                null
            )
        )
    }

    // ----- null safety -----

    @Test
    fun `null root returns false or null`() {
        assertFalse(AdDetector.isLuckyBagPopup(null))
        assertFalse(AdDetector.hasNoEnergy(null))
        assertFalse(AdDetector.isRewardPopup(null))
        assertFalse(AdDetector.rootLooksLikeAd(null))
        assertFalse(AdDetector.isPlayableAd(null))
        assertFalse(AdDetector.hasRewardTitle(null))
        assertNull(AdDetector.findCloseButton(null))
        assertNull(AdDetector.findClaimButton(null))
        assertNull(AdDetector.findPositionBasedCloseButton(null))
    }
}
