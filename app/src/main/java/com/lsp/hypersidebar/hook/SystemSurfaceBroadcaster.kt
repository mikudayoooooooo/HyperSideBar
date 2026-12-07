package com.lsp.hypersidebar.hook

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.lsp.hypersidebar.prefs.HostPackages
import com.lsp.hypersidebar.prefs.PrefKeys
import com.lsp.hypersidebar.util.HLog

/**
 * 系统表面状态广播器（2026-12-06，OS3/OS2 的 launcher 通道）。
 *
 * ## 为什么单独一个组件
 * OS3 竖屏扇形由 **launcher** 的 `EdgeGestureHook` 触发，而读 shade/锁屏状态的反射实现
 * （Dagger → `NotificationShadeWindowController`）只在 SystemUI 进程可用。launcher 拿不到
 * 状态 ⇒ QS 展开时照样弹扇（真机 2026-12-06 确认）。
 *
 * 最初把这套轮询放在 [SystemUiInputSpy] 里，**装机后发现这条路不成立**：OS3 上
 * `SpyInputPolicy.needed(...)` 返回 false（os4=false 且未开底角兜底/空白点击），spy 直接
 * idle ⇒ 广播器永远不启动，闸等于没装。所以抽成独立组件，挂在 [SystemUiHook] 的 arm 路径上，
 * 与 spy 是否运行无关。
 *
 * ## 协议
 * - 每 [POLL_MS] 读一次状态；
 * - 值变化 ⇒ 立即发；`blocked=true` 期间每次轮询都发（心跳），接收方 TTL 见
 *   [com.lsp.hypersidebar.util.SurfaceGate.STALE_MS]（6s）。不心跳的话，QS 开着不动 6s
 *   接收方就会判过期放行，bug 复现；
 * - 广播显式指向 [HostPackages.HOME]（只有 launcher 需要；避免隐式广播扩散）。
 *
 * ## 生命周期
 * [start] 由 `SystemUiHook.armHostSide` 调用（冷启动 + 热重载都走），幂等；[stop] 由
 * `SystemUiHook.releaseForReload` 调用，必须在热重载释放清单里——否则旧代 Handler 回调会
 * 钉住 classloader。
 */
internal object SystemSurfaceBroadcaster {

    private const val TAG = "SurfaceBroadcast"
    private val POLL_MS = 2_000L
    /** 探针失败的最小日志间隔（每 30s 最多一行，避免刷屏）。 */
    private const val FAIL_LOG_GAP_MS = 30_000L

    private val handler = Handler(Looper.getMainLooper())
    private var ctx: Context? = null
    private var prefs: SharedPreferences? = null
    private var runnable: Runnable? = null
    /** 查询接收器（有序广播，resultData 回 "1"/"0"/""）。 */
    private var queryReceiver: android.content.BroadcastReceiver? = null
    /** `FreeformBlankTapHook.current` 缺席时的本地探针实例（只用于读状态）。 */
    private var fallbackProbe: FreeformBlankTapHook? = null
    @Volatile private var lastBlocked = false
    @Volatile private var lastFailLogMs = 0L

    fun start(context: Context, prefs: SharedPreferences) {
        if (runnable != null) return
        ctx = context.applicationContext ?: context
        this.prefs = prefs
        val r = object : Runnable {
            override fun run() {
                if (runnable !== this) return
                runCatching { pollOnce() }
                    .onFailure { HLog.w(TAG, "poll failed: ${it.message}") }
                handler.postDelayed(this, POLL_MS)
            }
        }
        runnable = r
        handler.postDelayed(r, POLL_MS)
        registerQueryReceiver(this.ctx!!)
        HLog.i(TAG, "surface broadcaster started (${POLL_MS}ms)")
    }

    /**
     * 有序广播查询（launcher 手势 DOWN 时来问）：
     * `resultData` 回 `"1"`（表面在上）/ `"0"`（明确没有）/ `""`（探针未知）。
     * 每次查询都顺手刷新一次心跳状态，避免轮询与查询两个来源互相打架。
     */
    private fun registerQueryReceiver(c: Context) {
        if (queryReceiver != null) return
        runCatching {
            val r = object : android.content.BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    val blocked = runCatching { currentBlocked() }.getOrNull()
                    if (blocked != null) {
                        lastBlocked = blocked
                        resultData = if (blocked) "1" else "0"
                    } else {
                        resultData = ""
                    }
                    setResultCode(android.app.Activity.RESULT_OK)
                }
            }
            c.registerReceiver(
                r,
                android.content.IntentFilter(PrefKeys.SYSTEM_SURFACE_QUERY),
                Context.RECEIVER_EXPORTED
            )
            queryReceiver = r
        }.onFailure { HLog.w(TAG, "query receiver register failed: ${it.message}") }
    }

    /** 读一次当前状态；null=探针未就绪。 */
    private fun currentBlocked(): Boolean? {
        val c = ctx ?: return null
        val p = FreeformBlankTapHook.current
            ?: fallbackProbe
            ?: prefs?.let { FreeformBlankTapHook(it) }?.also { fallbackProbe = it }
            ?: return null
        return runCatching { p.systemSurfaceOnTop(c) }.getOrNull()
    }

    fun stop() {
        runnable?.let { handler.removeCallbacks(it) }
        runnable = null
        runCatching {
            val r = queryReceiver
            val c = ctx
            if (r != null && c != null) c.unregisterReceiver(r)
        }.onFailure { HLog.w(TAG, "query receiver unregister failed: ${it.message}") }
        queryReceiver = null
        ctx = null
        prefs = null
        fallbackProbe = null
        HLog.i(TAG, "surface broadcaster stopped")
    }

    private fun pollOnce() {
        val c = ctx ?: return
        val p = FreeformBlankTapHook.current
            ?: fallbackProbe
            ?: prefs?.let { FreeformBlankTapHook(it) }?.also {
                fallbackProbe = it
                HLog.i(TAG, "using local probe instance (hook.current absent)")
            }
            ?: return
        val blocked = runCatching { p.systemSurfaceOnTop(c) }.getOrNull()
        if (blocked == null) {
            // 探针未就绪/读取失败：不发（接收方靠 TTL 自然放行），只按间隔留痕
            val now = SystemClock.elapsedRealtime()
            if (now - lastFailLogMs > FAIL_LOG_GAP_MS) {
                lastFailLogMs = now
                HLog.w(TAG, "surface probe unknown ⇒ skip publish (receiver will fail-open)")
            }
            return
        }
        val changed = blocked != lastBlocked
        lastBlocked = blocked
        // 变化即发；blocked 期间每次轮询都发，保证接收方 TTL 不过期
        if (!changed && !blocked) return
        runCatching {
            // 必须带 user：system 进程裸 sendBroadcast 会触发
            // "Calling a method in the system process without a qualified user"，
            // 且用户域不明确时投递不可靠（OS3 实测有该警告）。
            c.sendBroadcastAsUser(
                Intent(PrefKeys.SYSTEM_SURFACE_STATE)
                    .setPackage(HostPackages.HOME)
                    .putExtra(PrefKeys.SYSTEM_SURFACE_EXTRA_BLOCKED, blocked),
                android.os.Process.myUserHandle()
            )
        }.onFailure { HLog.w(TAG, "broadcast failed: ${it.message}") }
        if (changed) HLog.i(TAG, "surface state → blocked=$blocked")
    }
}
