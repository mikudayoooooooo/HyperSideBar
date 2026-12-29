package com.lsp.hypersidebar.ui.fan

/**
 * 非点选态拖选的启动判定核（2026-12-28）。
 *
 * 背景：`301bfbc`（「松手即命中」）删掉了旧的 150ms/60ms 预选门之后，OS4 侧边中带
 * 在扇形落地那一刻由 [com.lsp.hypersidebar.hook.TurboLayout] 合成 DOWN，若手指正扫过某个
 * 图标就当拍预选，紧接着 UP 零停留直接启动 —— 快速滑动误开应用。
 *
 * 语义：
 * - 只对**非点选态**（`ComposeFanHost.released == false`）的拖选生效；点选态走点按即开，
 *   本类完全不参与，避免「呼出后常驻」与组弹层的正常点击被时间门卡住。
 * - 一次手势只认**当前高亮项**的连续停留：换项、进死区/内外取消区、收窗都清零重计。
 * - [minDwellMs] <= 0 时恒放行（保留「松手即开」手感的可调回退）。
 *
 * 纯 JVM、无 Android 依赖；由 `FanSelectionGuardTest` 覆盖时序与换项/取消边界。
 */
class FanSelectionGuard(
    private val minDwellMs: Long,
) {
    private var key: String? = null
    private var sinceMs = 0L

    /** 清空本手势的选中计时（DOWN / CANCEL / 取消区 / 收窗调用）。 */
    fun reset() {
        key = null
        sinceMs = 0L
    }

    /**
     * 每次 DOWN/MOVE 解析出高亮项后调用。
     * [selectionKey] = 当前高亮项身份，null = 无选中或落在取消区。
     * 同一项内的微移续计；换项重新起算。
     */
    fun onSelection(selectionKey: String?, nowMs: Long) {
        if (selectionKey == null) {
            reset()
            return
        }
        if (selectionKey != key) {
            key = selectionKey
            sinceMs = nowMs
        }
    }

    /** UP 提交判定：提交项与计时项一致且停留够久才成立。 */
    fun canCommit(selectionKey: String?, nowMs: Long): Boolean {
        if (selectionKey == null || selectionKey != key) return false
        if (sinceMs <= 0L || nowMs < sinceMs) return false
        return minDwellMs <= 0L || nowMs - sinceMs >= minDwellMs
    }

    /** 当前高亮项的停留时长（ms）；无计时或时钟倒退返回 -1（仅取证日志用）。 */
    fun elapsedMs(nowMs: Long): Long =
        if (sinceMs <= 0L || nowMs < sinceMs) -1L else nowMs - sinceMs
}
