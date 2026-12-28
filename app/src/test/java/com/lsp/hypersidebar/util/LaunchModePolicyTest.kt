package com.lsp.hypersidebar.util

import com.lsp.hypersidebar.prefs.LayoutDefaults
import com.lsp.hypersidebar.prefs.PrefKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 打开方式解析单测（2026-12-23 总开关 + 两个子开关，issue #19）：
 * - 总开关关 = 历史行为（应用小窗、快捷全屏），子开关与翻转都不生效；
 * - 总开关开 = 子开关定基础模式，长悬停翻转取反；
 * - 小窗尝试资格：活动类三类 + SHORTCUT_ID 可试（服务端透传已取证），无界面类不进小窗分支。
 */
class LaunchModePolicyTest {

    @Test
    fun `activity-like kinds may attempt freeform`() {
        assertTrue(LaunchModePolicy.canAttemptFreeform(ShortcutKind.ACTIVITY))
        assertTrue(LaunchModePolicy.canAttemptFreeform(ShortcutKind.COMPONENT))
        assertTrue(LaunchModePolicy.canAttemptFreeform(ShortcutKind.INTENT_URI))
        assertTrue(LaunchModePolicy.canAttemptFreeform(ShortcutKind.SHORTCUT_ID))
    }

    @Test
    fun `non-activity kinds never enter freeform branch`() {
        val allowed = ShortcutKind.values()
            .filter { LaunchModePolicy.canAttemptFreeform(it) }
            .toSet()
        assertEquals(
            setOf(
                ShortcutKind.ACTIVITY, ShortcutKind.COMPONENT, ShortcutKind.INTENT_URI,
                ShortcutKind.SHORTCUT_ID
            ),
            allowed
        )
        assertFalse(LaunchModePolicy.canAttemptFreeform(ShortcutKind.SERVICE))
        assertFalse(LaunchModePolicy.canAttemptFreeform(ShortcutKind.QS_TILE))
        assertFalse(LaunchModePolicy.canAttemptFreeform(ShortcutKind.TOOLBOX))
        assertFalse(LaunchModePolicy.canAttemptFreeform(ShortcutKind.GROUP))
    }

    @Test
    fun `master off keeps legacy modes`() {
        // 应用类别：历史行为 = 小窗（legacy=true），子开关/翻转的值不影响结果
        assertTrue(
            LaunchModePolicy.effectiveFreeform(
                masterEnabled = false, subDefaultFreeform = false,
                legacyFreeform = true, flipped = true
            )
        )
        assertTrue(
            LaunchModePolicy.effectiveFreeform(
                masterEnabled = false, subDefaultFreeform = true,
                legacyFreeform = true, flipped = false
            )
        )
        // 快捷方式类别：历史行为 = 全屏（legacy=false）
        assertFalse(
            LaunchModePolicy.effectiveFreeform(
                masterEnabled = false, subDefaultFreeform = true,
                legacyFreeform = false, flipped = true
            )
        )
        assertFalse(
            LaunchModePolicy.effectiveFreeform(
                masterEnabled = false, subDefaultFreeform = false,
                legacyFreeform = false, flipped = false
            )
        )
    }

    @Test
    fun `master on uses sub-switch default and flip inverts it`() {
        // 子开关=小窗：未翻转小窗、翻转全屏（应用默认形态）
        assertTrue(
            LaunchModePolicy.effectiveFreeform(
                masterEnabled = true, subDefaultFreeform = true,
                legacyFreeform = true, flipped = false
            )
        )
        assertFalse(
            LaunchModePolicy.effectiveFreeform(
                masterEnabled = true, subDefaultFreeform = true,
                legacyFreeform = true, flipped = true
            )
        )
        // 子开关=全屏：未翻转全屏、翻转小窗（快捷方式默认形态）
        assertFalse(
            LaunchModePolicy.effectiveFreeform(
                masterEnabled = true, subDefaultFreeform = false,
                legacyFreeform = false, flipped = false
            )
        )
        assertTrue(
            LaunchModePolicy.effectiveFreeform(
                masterEnabled = true, subDefaultFreeform = false,
                legacyFreeform = false, flipped = true
            )
        )
    }

    @Test
    fun `contract defaults match legacy behavior`() {
        assertEquals("hoverModeSwitchEnabled", PrefKeys.HOVER_MODE_SWITCH_ENABLED)
        assertEquals("appDefaultFreeform", PrefKeys.APP_DEFAULT_FREEFORM)
        assertEquals("shortcutDefaultFreeform", PrefKeys.SHORTCUT_DEFAULT_FREEFORM)
        assertEquals("hoverModeSwitchMs", PrefKeys.HOVER_MODE_SWITCH_MS)
        assertFalse(LayoutDefaults.HOVER_MODE_SWITCH_ENABLED)
        assertTrue(LayoutDefaults.APP_DEFAULT_FREEFORM)
        assertFalse(LayoutDefaults.SHORTCUT_DEFAULT_FREEFORM)
        assertEquals(500, LayoutDefaults.HOVER_MODE_SWITCH_MS)
        assertTrue(
            LayoutDefaults.HOVER_MODE_SWITCH_MS in
                LayoutDefaults.HOVER_MODE_SWITCH_MIN_MS..LayoutDefaults.HOVER_MODE_SWITCH_MAX_MS
        )
    }
}
