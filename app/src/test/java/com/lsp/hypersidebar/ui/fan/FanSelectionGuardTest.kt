package com.lsp.hypersidebar.ui.fan

import com.lsp.hypersidebar.prefs.LayoutDefaults
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 非点选态拖选启动判定核单测（2026-12-28）：
 * - 快速扫过即抬手不启动；同项停留够久才启动；
 * - 换项/取消区/收窗清零重计；
 * - 0ms 阈值等价于旧的「松手即开」。
 */
class FanSelectionGuardTest {

    private val dwell = LayoutDefaults.SELECT_COMMIT_DWELL_MS.toLong()

    @Test
    fun `fast sweep is rejected until dwell elapses`() {
        val g = FanSelectionGuard(dwell)
        g.onSelection("fan:2", 1_000L)
        assertFalse(g.canCommit("fan:2", 1_000L))
        assertFalse(g.canCommit("fan:2", 1_000L + dwell - 1))
        assertTrue(g.canCommit("fan:2", 1_000L + dwell))
    }

    @Test
    fun `micro movement within item continues dwell`() {
        val g = FanSelectionGuard(dwell)
        g.onSelection("fan:2", 1_000L)
        g.onSelection("fan:2", 1_020L)
        g.onSelection("fan:2", 1_040L)
        assertFalse(g.canCommit("fan:2", 1_000L + dwell - 1))
        assertTrue(g.canCommit("fan:2", 1_000L + dwell))
    }

    @Test
    fun `changing item restarts dwell`() {
        val g = FanSelectionGuard(dwell)
        g.onSelection("fan:2", 1_000L)
        g.onSelection("fan:3", 1_900L)
        assertFalse(g.canCommit("fan:3", 1_900L + dwell - 1))
        assertTrue(g.canCommit("fan:3", 1_900L + dwell))
        assertFalse(g.canCommit("fan:2", 5_000L))
    }

    @Test
    fun `cancel zone and reset clear pending dwell`() {
        val g = FanSelectionGuard(dwell)
        g.onSelection("quick:1", 1_000L)
        g.onSelection(null, 1_100L)
        assertFalse(g.canCommit("quick:1", 9_000L))
        g.onSelection("quick:1", 2_000L)
        assertFalse(g.canCommit("quick:1", 2_000L + dwell - 1))
        assertTrue(g.canCommit("quick:1", 2_000L + dwell))
        g.reset()
        assertFalse(g.canCommit("quick:1", 9_000L))
    }

    @Test
    fun `zero threshold preserves tap-on-release`() {
        val g = FanSelectionGuard(0L)
        assertFalse(g.canCommit(null, 1_000L))
        assertFalse(g.canCommit("fan:0", 1_000L))
        g.onSelection("fan:0", 1_000L)
        assertTrue(g.canCommit("fan:0", 1_000L))
        assertTrue(g.canCommit("fan:0", 1_001L))
        assertFalse(g.canCommit("fan:1", 1_001L))
    }

    @Test
    fun `clock going backwards never commits`() {
        val g = FanSelectionGuard(dwell)
        g.onSelection("fan:0", 1_000L)
        assertFalse(g.canCommit("fan:0", 999L))
    }
}
