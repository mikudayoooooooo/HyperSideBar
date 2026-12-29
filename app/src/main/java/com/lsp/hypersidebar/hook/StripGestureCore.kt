package com.lsp.hypersidebar.hook

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * 侧边条状态机的纯判定核（2026-12-28 从 `TurboLayout.handleStripGestureCore` 抽出）。
 *
 * 与旧实现的差异：
 * - OS4 竖屏条（[strictInward]）确认距离改用**内滑分量** `inward >= confirmPx`，
 *   不再用斜边 `hypot(dx,dy)`——旧口径在 60° 边界上只需一半水平位移就能确认，
 *   贴边斜擦容易误呼出；横屏条保留旧的对角线投影语义，不动已验收路径。
 * - 逐采样推进（[onSample] 接受 `MotionEvent.toRawGestureSamples()` 展开的历史点），
 *   解决 10–20ms 快擦被批处理并成首尾两点、中间速度窗测不到的问题。
 *
 * 纯 JVM、无 Android 依赖；由 `StripGestureCoreTest` 覆盖。
 */
class StripGestureCore(
    private val downX: Float,
    private val downY: Float,
    private val confirmPx: Float,
    private val resetPx: Float,
    private val inwardUx: Float,
    private val inwardUy: Float,
    private val strictInward: Boolean,
) {
    /** 本条流是否已过确认门。 */
    var confirmed: Boolean = false
        private set

    /** 速度窗起点时刻（事件自带 eventTime，与 [GestureThresholds.STALL_SPEED_WINDOW_MS] 同源）。 */
    var speedWinT: Long = 0L
        private set

    /** 速度窗起点坐标。 */
    var anchorX: Float = downX
        private set
    var anchorY: Float = downY
        private set

    data class Outcome(
        val confirmedNow: Boolean = false,
        val restartTimer: Boolean = false,
        val reset: Boolean = false,
    )

    /** 喂一个采样点（历史点或当前点），返回本采样引发的判定动作。 */
    fun onSample(x: Float, y: Float, eventTime: Long): Outcome {
        val dx = x - downX
        val dy = y - downY
        val inward = dx * inwardUx + dy * inwardUy
        val perp = abs(dx * inwardUy - dy * inwardUx)

        // 滑回条：整体重置（滞回 = 确认距离 × SWIPE_RESET_RATIO）
        if (confirmed && inward < resetPx) {
            resetConfirm()
            return Outcome(reset = true)
        }
        if (!confirmed) {
            val angle = Math.toDegrees(atan2(perp.toDouble(), inward.toDouble())).toFloat()
            val distance = if (strictInward) inward else hypot(dx, dy)
            if (distance >= confirmPx && inward > 0f &&
                angle <= GestureThresholds.MAX_SWIPE_ANGLE_DEG
            ) {
                confirmed = true
                anchorX = x
                anchorY = y
                speedWinT = eventTime
                return Outcome(confirmedNow = true)
            }
            return Outcome()
        }

        val dt = eventTime - speedWinT
        if (dt >= GestureThresholds.STALL_SPEED_WINDOW_MS) {
            val speed = hypot(x - anchorX, y - anchorY) * 1000f / dt
            anchorX = x
            anchorY = y
            speedWinT = eventTime
            if (speed > GestureThresholds.STALL_MAX_SPEED_PX_S) {
                return Outcome(restartTimer = true)
            }
        }
        return Outcome()
    }

    /** 滑回条或未确认时清掉确认态（停顿定时器/授权轮询由调用方一并撤销）。 */
    fun resetConfirm() {
        confirmed = false
        speedWinT = 0L
        anchorX = downX
        anchorY = downY
    }
}
