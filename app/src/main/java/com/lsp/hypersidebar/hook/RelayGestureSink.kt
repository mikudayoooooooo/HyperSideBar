package com.lsp.hypersidebar.hook

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.MotionEvent
import com.lsp.hypersidebar.prefs.HostPackages
import com.lsp.hypersidebar.prefs.PrefKeys
import com.lsp.hypersidebar.util.HLog
import com.lsp.hypersidebar.util.RelayToken
import io.github.kyuubiran.ezxhelper.core.finder.MethodFinder
import io.github.kyuubiran.ezxhelper.xposed.dsl.HookFactory.`-Static`.createAfterHook

/**
 * B2-1 流回流终点（os4-trigger-final-plan §7，:ui 进程）：接收 SystemUI spy 转发的
 * 触发带内手势流，喂给 TurboLayout 条上状态机——判定逻辑单源（计划 §7 铁律），
 * SystemUI 只是哑管道。
 *
 * 门控与退路（与条上 hook 同款）：isOs4Sidebar + 模块启用 + 未熔断 + 数据未死
 *（owner 实例提供，见 TurboLayout.b2Enabled）。条上 hook 让位纯吞（防同一触摸双喂），
 * 本 sink 是竖屏唯一驱动源（全边缘触发恒开，2026-10-13 起无实验开关）。
 *
 *（2026-10-13 清理，用户 m03028）「抢占指令」只保留**底角线**用途：
 * 条上（竖屏触发带）STALL 后的抢占已删除——那条是给 native 的冗余兜底，真机实证
 * pilfer 一开 launcher Rust 立刻收 CANCEL、native 停顿判定链走不完，而 native 才是
 * 判定单源。底角线仍用 [requestPilfer] 夺流（反向接管模型：系统收到 CANCEL 才不弹
 * recents/home），调用方=TurboLayout.feedCornerGesture 的 SHOW 分支。
 *
 * 注册点：[arm] 由 TurboLayout init 调用（:ui），自挂 Application.attach 注册接收器
 * （与 LogDumpBridge/FreeformRelay 同款生命周期，init 早于 attach 恰好赶上）。
 */
object RelayGestureSink {

    private const val TAG = "SpySink"

    @Volatile private var armed = false
    @Volatile private var registered = false
    @Volatile private var appCtx: Context? = null
    @Volatile private var owner: TurboLayout? = null

    /**
     * spy 流转发接收器：**原先匿名注册（无处注销）**——它由宿主 AMS 持有，热重载下会把
     * 旧代 classloader 钉住；而新代再注册一份就会把同一条转发流喂给两代状态机
     * （条上/底角判定各跑两遍，是"两个扇形"级别的错误）。
     */
    @Volatile private var streamReceiver: BroadcastReceiver? = null

    /** 当前转发流的手势五要素快照（DOWN 时写入；底角线 [requestPilfer] 的身份匹配用） */
    @Volatile private var streamDownTime: Long = 0L
    @Volatile private var streamDeviceId: Int = -1
    @Volatile private var streamSource: Int = 0
    @Volatile private var streamEdgeFlags: Int = 0
    @Volatile private var streamPointerId: Int = 0
    /** 当前流区域（spy DOWN 处判定单源，随流下发；角落流走独立状态机 §14.6） */
    @Volatile private var streamCorner = false

    /** TurboLayout init 调用（:ui）：挂 attach 钩子，attach 时注册接收器 */
    fun arm(ownerInstance: TurboLayout) {
        if (armed) return
        armed = true
        owner = ownerInstance
        runCatching {
            MethodFinder.fromClass(Application::class.java)
                .filterByName("attach")
                .filterByParamTypes(Context::class.java)
                .firstOrNull()
                ?.createAfterHook {
                    val ctx = it.args[0] as? Context ?: return@createAfterHook
                    register(ctx)
                }
                ?: HLog.w(TAG, "Application.attach hook not found — sink inert")
        }.onFailure { HLog.w(TAG, "arm failed: ${it.message}") }
    }

    /**
     * 热重载重挂（API 102；与 [releaseForReload] 严格对称）。
     *
     * 为什么需要：本 sink 的接收器挂在**它自己的** `Application.attach` 钩子里（[arm] 装的），
     * 热重载不重放 attach ⇒ 释放后 :ui 收不到 spy 转发的流，竖屏条上/底角触发整体失效。
     * 由 [TurboLayout.rearmHostSide] 转发（同进程同代，新代的 `arm(this)` 已把 owner 接回来）。
     * [register] 自身幂等（`registered` 守卫），且会重设 [appCtx]（`requestPilfer` 要用）。
     */
    fun rearmHostSide(ctx: Context) {
        register(ctx)
    }

    private fun register(ctx: Context) {
        if (registered) return
        registered = true
        // 存原始 context（attach 传 base ContextImpl）：applicationContext 在 attach 时刻
        // 仍为 null（LoadedApk 未挂完）——1005 实锤 register NPE，SystemUiInputSpy 同款教训
        appCtx = ctx
        runCatching {
            val recv = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    cRxIntent++
                    val ev = intent.getParcelableExtra<MotionEvent>(PrefKeys.SPY_EXTRA_EVENT)
                    if (ev == null) {
                        // 2026-11-26（issue #18）：投递到了但负载空 ⇒ 与"没投递"原本同形（都静默）
                        cNullPayload++
                        HLog.w(TAG, "stream intent without event extra (sender=${intent.`package`})")
                        return
                    }
                    if (!verifyStream(intent)) return
                    cRxEvent++
                    try {
                        dispatch(c, intent, ev)
                    } finally {
                        ev.recycle()
                    }
                }
            }
            ctx.registerReceiver(
                recv,
                IntentFilter(PrefKeys.SPY_STREAM_ACTION),
                // 2026-11-26（issue #18 回退）：NOT_EXPORTED 只在**收发双方同 uid** 时可达
                //（2026-11-11 架构收口的前提：SystemUI 与 securitycenter:ui 都是 uid 1000）。
                // 小米17PM / OS4.0.8.0.XPBCNXM 上两例用户都是"spy 说有 sent=81，:ui 一条都没收到
                // 且零日志"——这种**整条流全静默**只有两种因：不同 uid 被 AMS 丢弃，或后台优先级
                // 排队。这里回到 EXPORTED + RelayToken（令牌本来就随流下发，见 SystemUiInputSpy
                // drainStreams 的 attach，只是没人校验）；鉴权边界仍成立：无有效令牌一律丢弃。
                // 代价：任意 App 可把伪造流送到本接收器——令牌闸在最前面，MOVE 不会进入判定。
                Context.RECEIVER_EXPORTED
            )
            streamReceiver = recv
            HLog.i(TAG, "spy stream sink registered (OS4 恒开，b2Enabled 门控)")
        }.onFailure { HLog.w(TAG, "register failed: ${it.message}") }
    }

    /**
     * API 102 热重载释放（由 [TurboLayout.releaseForReload] 调用；幂等）。
     *
     * 为什么必须：本 object 在 :ui 进程注册了一个 spy 流转发接收器——宿主 AMS 持有它，
     * 不注销则旧代 classloader 回收不了；新代再注册一份会让**同一条转发流**同时喂给
     * 两代状态机（§7 铁律"判定逻辑单源"被破坏，症状是重复呼出）。
     * 复位 `armed`/`owner` 使同代内可重新 [arm]（新代由 `installFor(UI)` → TurboLayout.init
     * 重新 arm，或同代重启路径重新挂）。
     * 任一步失败只 `HLog.w`。
     */
    fun releaseForReload() {
        runCatching {
            val r = streamReceiver
            val c = appCtx
            if (r != null && c != null) c.unregisterReceiver(r)
        }.onFailure { HLog.w(TAG, "unregister failed: ${it.message}") }
        streamReceiver = null
        registered = false
        armed = false
        owner = null
        appCtx = null
        // 流身份快照清零：旧代的过期 requestPilfer 不该再撞新代的手势
        streamDownTime = 0L
        streamCorner = false
        HLog.i(TAG, "releaseForReload: spy stream sink released")
    }

    /**
     * 转发流的令牌闸（2026-11-26，issue #18）。
     *
     * 为什么恢复令牌校验：接收器回到 EXPORTED（理由见 [register] 的注册处注释）后，
     * "任意 App 都能发这个 action"重新成立，必须有一道与 uid 无关的闸。令牌本来就由
     * `SystemUiInputSpy.drainStreams` 随每条流附上；[RelayToken.verifyFan] 的分档语义
     *（令牌尚未下发=放行，下发后严格比对）正好覆盖"全新安装、宿主没重启"的窗口。
     *
     * 拒绝日志**每进程只打一条**：一条流 60+/s，逐条打会把真正有用的入口行淹掉；但
     * `sender=` 是关键证据——出现 `sender=com.android.systemui` 就说明投递是通的、
     * 只是令牌不同步，与"根本没投递"（连这条都没有）能一眼分开。
     */
    @Volatile private var tokenRejectLogged = false

    /** owner 未接回（arm 前/热重载空窗）时的静默丢弃：也留一条，否则同样是"没投递"同形 */
    @Volatile private var ownerNullLogged = false

    private fun verifyStream(intent: Intent): Boolean {
        val p = owner?.b2Prefs
        if (p == null) {
            if (!ownerNullLogged) {
                ownerNullLogged = true
                HLog.w(TAG, "stream dropped: sink owner not armed (TurboLayout.arm 未接回)")
            }
            return false
        }
        if (RelayToken.verifyFan(intent, RelayToken.read(p))) return true
        cRejToken++
        if (!tokenRejectLogged) {
            tokenRejectLogged = true
            HLog.w(
                TAG,
                "stream rejected: bad token (sender=${intent.`package`})" +
                    "——投递是通的，问题在令牌同步；若这条不出现则等于没投递"
            )
        }
        return false
    }

    // ===== 取证计数器（2026-11-26，issue #18）=====
    // 纯 long 自增，热路径零分配；只在导出（有序广播探针）时汇总成一行字符串。
    // 存在的理由：这条 hop 的失败分支原本全是静默 `return`，"没投递"与"投递了被拦"
    // 在导出里同形——#18 只能靠反推 isOs4 才敢下结论。
    private var cRxIntent = 0L   // 收到带本 action 的广播（含负载空/令牌拒）
    private var cRxEvent = 0L    // 负载反序列化成功、进入 verifyStream
    private var cRxDown = 0L     // 进入 dispatch 的 DOWN
    private var cAccepted = 0L   // 过门、真正喂给条上状态机
    private var cRejToken = 0L   // 令牌闸拒绝
    private var cRejGate = 0L    // allowed=false（见 gateLine）
    private var cNullPayload = 0L
    private var cOwnerNull = 0L
    private var cRxUp = 0L       // 收到结局事件（UP/CANCEL）

    /** 当前/上一条流的延迟与几何（H2 判据：跨进程相减，eventTime 与 uptimeMillis 同源） */
    private var lagFirst = 0L
    private var lagMax = 0L
    private var lastDt = 0L
    private var lastZone = ""
    private var lastLand = false
    private var curAllowed = false

    /**
     * 探针应答载荷（`k=v;k=v`，见 [PrefKeys.PROBE_EXTRA_STATUS]）。
     *
     * `build` 用 [TurboLayout.buildTag]：缺项/旧值 ⇒ 该进程还在跑旧 dex（装完没重启），
     * 一切判读都应作废重来——这是本套取证的地基。
     */
    fun statusLine(): String = buildString {
        append("build=").append(owner?.buildTag() ?: "no-owner")
        append(";sink=").append(if (registered) "on" else "off")
        append(";exported=1")
        append(";rxIntent=").append(cRxIntent)
        append(";rxEvent=").append(cRxEvent)
        append(";rxDown=").append(cRxDown)
        append(";accepted=").append(cAccepted)
        append(";rejToken=").append(cRejToken)
        append(";rejGate=").append(cRejGate)
        append(";nullPayload=").append(cNullPayload)
        append(";ownerNull=").append(cOwnerNull)
        append(";rxUp=").append(cRxUp)
        append(";lastDt=").append(lastDt)
        append(";lastZone=").append(lastZone)
        append(";land=").append(if (lastLand) 1 else 0)
        append(";lagFirst=").append(lagFirst)
        append(";lagMax=").append(lagMax)
        append(";gate=").append(owner?.gateLine() ?: "no-owner")
    }

    private fun dispatch(c: Context, intent: Intent, ev: MotionEvent) {
        val o = owner ?: run {
            cOwnerNull++
            return
        }
        val zone = intent.getIntExtra(PrefKeys.SPY_EXTRA_ZONE, PrefKeys.SPY_ZONE_STRIP)
        // 逐区放行（2026-10-31）：
        //  · OS4（b2Enabled）条上/角区恒开；
        //  · OS2/3 只在"底角斜滑兜底"打开且无小白条时接收**角区**流——条上通道属于 OS4
        //    的侧边条几何，不能因为开了兜底就在 OS2/3 一并放开（用户拍板：只兜底底角）。
        val cornerStream = zone == PrefKeys.SPY_ZONE_CORNER
        val allowed = if (cornerStream) o.b2Enabled() || o.cornerFallbackOwned() else o.b2Enabled()
        val landscape = intent.getBooleanExtra(PrefKeys.SPY_EXTRA_LANDSCAPE, false)
        val a = ev.actionMasked
        // H2：投递延迟。MotionEvent.eventTime 与 SystemClock.uptimeMillis 同源（都走
        // CLOCK_MONOTONIC 时基），跨进程相减合法 ⇒ lagMax 接近 dur 就说明整条流被压后了。
        val lag = (android.os.SystemClock.uptimeMillis() - ev.eventTime).coerceAtLeast(0L)
        if (a == MotionEvent.ACTION_DOWN) {
            curAllowed = allowed
            lagFirst = lag
            lagMax = lag
            lastDt = ev.downTime
            lastZone = if (cornerStream) "corner" else "strip"
            lastLand = landscape
            cRxDown++
            if (allowed) cAccepted++ else cRejGate++
            // 每条流一条默认级入口行（原先是 vlog，被"详细日志"开关挡住 ⇒ #18 的导出里
            // 三次手势一行都没有）。四项门分解同屏，`allowed=false` 可直接定位到哪一项。
            HLog.i(
                TAG,
                "stream DOWN zone=$lastZone land=$landscape allowed=$allowed " +
                    "${o.gateLine()} lag=${lag}ms build=${o.buildTag()}"
            )
        } else {
            if (lag > lagMax) lagMax = lag
        }
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            cRxUp++
            // 结局行独立于状态机：即使被门拦（不喂状态机）也要留下"流确实到了、
            // 只是没进去"的证据——这正是 #18 缺的那一条。
            HLog.i(
                TAG,
                "stream end a=$a dt=${ev.downTime} dur=${ev.eventTime - ev.downTime}ms " +
                    "allowed=$curAllowed lagFirst=${lagFirst}ms lagMax=${lagMax}ms"
            )
        }
        if (!allowed) {
            streamDownTime = 0L
            return
        }
        if (a == MotionEvent.ACTION_DOWN) {
            streamDownTime = ev.downTime
            streamDeviceId = ev.deviceId
            streamSource = ev.source
            streamEdgeFlags = ev.edgeFlags
            streamPointerId = ev.getPointerId(0)
            streamCorner = cornerStream
            if (HLog.verboseEnabled) {
                HLog.i(TAG, "stream DOWN (${ev.rawX.toInt()},${ev.rawY.toInt()}) land=$landscape" +
                    if (streamCorner) " zone=corner" else "")
            }
        }
        if (cornerStream) {
            o.feedCornerGesture(
                c, ev,
                sysPilfered = intent.getBooleanExtra(
                    com.lsp.hypersidebar.prefs.PrefKeys.SPY_EXTRA_SYS_PILFERED, false
                ),
            )
        } else {
            o.feedStripGesture(c, landscape, ev)
        }
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            // 流结束清身份：防后置的过期 requestPilfer 撞旧手势（1005 实锤 mismatch）
            streamDownTime = 0L
        }
    }

    /** 底角线抢占指令：底角锥内确认（TurboLayout feedCornerGesture 的 SHOW）→ 定向广播回
     *  SystemUI，带手势五要素；SystemUI 全匹配才 pilferPointers。条上（竖屏触发带）路径
     *  已于 2026-10-13 删除调用（用户 m03028：那是给 native 的冗余兜底）。 */
    fun requestPilfer() {
        val ctx = appCtx ?: return
        if (streamDownTime == 0L) return
        val o = owner ?: return
        val intent = Intent(PrefKeys.SPY_PILFER_ACTION)
            .setPackage(HostPackages.SYSTEM_UI)
            .putExtra(PrefKeys.SPY_EXTRA_DOWN_TIME, streamDownTime)
            .putExtra(PrefKeys.SPY_EXTRA_DEVICE_ID, streamDeviceId)
            .putExtra(PrefKeys.SPY_EXTRA_SOURCE, streamSource)
            .putExtra(PrefKeys.SPY_EXTRA_EDGE_FLAGS, streamEdgeFlags)
            .putExtra(PrefKeys.SPY_EXTRA_POINTER_ID, streamPointerId)
        RelayToken.attach(intent, RelayToken.read(o.b2Prefs))
        runCatching { ctx.sendBroadcast(intent) }
            .onFailure { HLog.w(TAG, "pilfer request failed: ${it.message}") }
        HLog.i(TAG, "pilfer requested: dt=$streamDownTime dev=$streamDeviceId")
    }
}
