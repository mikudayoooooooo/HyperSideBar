package com.lsp.hypersidebar.util

/**
 * 「系统表面是否压住手势」的接收端判定（2026-12-06，OS3/launcher 与 :ui 共用）。
 *
 * 为什么单独抽出来：状态由 SystemUI 进程周期性广播（它才有读 shade 的反射通道），
 * 接收方（launcher / :ui）只能拿到「最近一次广播的值 + 到达时刻」。这里把它变成一条
 * 可测的纯规则：
 *
 * - `blocked=false` ⇒ 一律放行（明确没有系统表面）；
 * - `blocked=true` 且距上次更新 ≤ [STALE_MS] ⇒ 拦截；
 * - `blocked=true` 但已过期 ⇒ **放行**（fail-open）。
 *
 * 过期为什么放行而不是继续拦：广播端在 `blocked` 期间每 2s 心跳一次，正常情况不会过期；
 * 一旦过期说明 SystemUI 侧已经不发（进程重启/探针失效），此时继续拦等于把扇形整条禁用，
 * 代价远大于"偶尔在 QS 上弹一次扇"。
 */
object SurfaceGate {

    /** 广播新鲜度上限：心跳 2s，留 3 个周期的余量。 */
    const val STALE_MS = 6_000L

    /**
     * @param blocked 最近一次广播的值
     * @param updatedAtMs 该广播的接收时刻（elapsedRealtime）
     * @param nowMs 当前 elapsedRealtime
     */
    fun isBlocked(blocked: Boolean, updatedAtMs: Long, nowMs: Long): Boolean {
        if (!blocked) return false
        val age = nowMs - updatedAtMs
        // age<0：时钟/写入竞态（理论上不会），按新鲜处理，避免把状态误判成过期
        return age < 0 || age <= STALE_MS
    }
}
