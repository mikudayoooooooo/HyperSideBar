package com.lsp.hypersidebar.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SurfaceGate] 接收端判定的纯逻辑测试（2026-12-06）。
 *
 * 这条规则的代价是不对称的，测试必须把两侧都钉住：
 * - 该拦不拦 ⇒ 回到"QS 上弹扇形"的原始 bug；
 * - 过期还拦 ⇒ SystemUI 一重启，扇形整条失效（比 bug 更糟）。
 */
class SurfaceGateTest {

    @Test
    fun `not blocked always passes`() {
        assertFalse(SurfaceGate.isBlocked(false, updatedAtMs = 0L, nowMs = 0L))
        assertFalse(SurfaceGate.isBlocked(false, updatedAtMs = 1_000L, nowMs = 999_999L))
    }

    @Test
    fun `fresh blocked is intercepted`() {
        val now = 100_000L
        assertTrue(SurfaceGate.isBlocked(true, now - 0L, now))
        assertTrue(SurfaceGate.isBlocked(true, now - 2_000L, now))
        assertTrue("边界内仍算新鲜", SurfaceGate.isBlocked(true, now - SurfaceGate.STALE_MS, now))
    }

    @Test
    fun `stale blocked fails open`() {
        val now = 100_000L
        assertFalse(
            "超过 TTL 必须放行：SystemUI 停发时不能把扇形整条禁用",
            SurfaceGate.isBlocked(true, now - SurfaceGate.STALE_MS - 1L, now)
        )
        assertFalse(SurfaceGate.isBlocked(true, 0L, 999_999L))
    }

    @Test
    fun `clock skew backwards is treated as fresh`() {
        // 广播时间戳来自另一进程的 elapsedRealtime，理论上同源；真出现负年龄按新鲜处理，
        // 避免"刚收到就判过期"的抖动。
        assertTrue(SurfaceGate.isBlocked(true, updatedAtMs = 5_000L, nowMs = 1_000L))
    }
}
