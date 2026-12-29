package com.lsp.hypersidebar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OS4 侧边中带确认门与批处理采样单测（2026-12-28）：
 * - 斜边够 15dp 但内滑不足时不确认（防贴边斜擦误呼出）；
 * - 历史采样里的快速移动必须触发定时器重启，不被批处理首尾两点抹平；
 * - 滑回条整体重置；横屏保留旧的对角线确认语义。
 */
class StripGestureCoreTest {

    // 纯核测试用 15dp@3x=45px 作通用阈值；OS4 55dp 由 BackgroundAndSwipeContractTest 锁死
    private val confirmPx = GestureThresholds.SWIPE_CONFIRM_DP * 3f
    private val resetPx = confirmPx * GestureThresholds.SWIPE_RESET_RATIO
    private val speedWindow = GestureThresholds.STALL_SPEED_WINDOW_MS

    private fun core(strictInward: Boolean) = StripGestureCore(
        downX = 0f, downY = 0f,
        confirmPx = confirmPx, resetPx = resetPx,
        inwardUx = 1f, inwardUy = 0f,
        strictInward = strictInward,
    )

    @Test
    fun `os4 portrait requires actual inward travel`() {
        val c = core(strictInward = true)
        // 53° 方向斜擦：斜边 50px ≥ confirm 且角度 ≤60°，但水平内滑仅 30px < 45px
        assertFalse(c.onSample(30f, 40f, 100L).confirmedNow)
        assertFalse(c.confirmed)
        assertTrue(c.onSample(45f, 0f, 120L).confirmedNow)
        assertTrue(c.confirmed)
    }

    @Test
    fun `landscape keeps diagonal travel confirmation`() {
        val c = core(strictInward = false)
        assertTrue(c.onSample(30f, 40f, 100L).confirmedNow)
    }

    @Test
    fun `slide back to edge resets confirmation`() {
        val c = core(strictInward = true)
        assertTrue(c.onSample(60f, 0f, 100L).confirmedNow)
        assertTrue(c.onSample(5f, 0f, 200L).reset)
        assertFalse(c.confirmed)
        assertEquals(0L, c.speedWinT)
    }

    @Test
    fun `fast move inside one batched event restarts stall timer`() {
        val c = core(strictInward = true)
        assertTrue(c.onSample(60f, 0f, 1_000L).confirmedNow)
        // 一段被合成到同一事件里的 160ms 内 150px 快滑（≈937px/s > 500px/s），
        // 只看首/尾两点算出的平均速度也是 937px/s ⇒ 重启；再测中间停顿+末段快冲：
        assertFalse(c.onSample(65f, 0f, 1_000L + speedWindow).restartTimer)
        // 上一采样重置了窗起点；随后 160ms 内冲出 150px ⇒ 超速重启
        assertTrue(c.onSample(215f, 0f, 1_000L + 2 * speedWindow).restartTimer)
    }

    @Test
    fun `slow drift does not restart stall timer`() {
        val c = core(strictInward = true)
        assertTrue(c.onSample(60f, 0f, 1_000L).confirmedNow)
        // 160ms 内 10px ≈ 62.5px/s，低于阈值
        assertFalse(c.onSample(70f, 0f, 1_000L + speedWindow).restartTimer)
    }
}
