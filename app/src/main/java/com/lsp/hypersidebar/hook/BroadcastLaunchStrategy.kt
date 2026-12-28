package com.lsp.hypersidebar.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.lsp.hypersidebar.prefs.HostPackages
import com.lsp.hypersidebar.prefs.PrefKeys
import com.lsp.hypersidebar.ui.fan.FanLaunchStrategy
import com.lsp.hypersidebar.util.AppKey
import com.lsp.hypersidebar.util.RelayToken
import com.lsp.hypersidebar.util.LaunchResult
import com.lsp.hypersidebar.util.NativeGateBridge
import com.lsp.hypersidebar.util.ShortcutKind
import com.lsp.hypersidebar.util.ShortcutLauncher
import com.lsp.hypersidebar.util.ShortcutRelayBridge
import com.lsp.hypersidebar.util.Trace
import com.lsp.hypersidebar.util.ShortcutAction
import com.lsp.hypersidebar.util.HLog

private const val TAG = "FanLaunch"

/**
 * com.miui.home（launcher）进程的广播策略：执行动作转发给 securitycenter:ui。
 * 广播 action 与 :ui 侧 FreeformRelayHook 注册的接收器对应。
 *
 * :ui 存活探测（1C，PRD §9.4 ":ui 进程不存活 → toast"）：全部转发走有序广播，
 * 初始 code=0，:ui 中继接收器收到即置 1；最终回调读 0 = :ui 已死或接收器未注册
 * （典型场景：用户关掉系统侧边栏开关）→ toast 提示 + [onRelayResult] 上报
 * （熔断器数据源，连续 5 次失联 = 机制性失败）。"尝试拉起"未实现——
 * :ui 内无可验证的启动入口 service，凭空发明违反纪律，PRD 场景由提示替代。
 */
class BroadcastLaunchStrategy(
    private val launchAction: String,
    private val onRelayResult: ((alive: Boolean, what: String) -> Unit)? = null,
    /** 调试开关（熔断链路验证用）：真机 :ui 死亡窗口太短（~10s 即被系统重绑），无法自然复现 */
    private val shouldSimulateRelayDead: () -> Boolean = { false },
    /** 跨进程防伪令牌（批次 0 安全修复）：取 launcher 侧 remotePrefs 读到的值，未下发则 null */
    private val relayToken: () -> String? = { null }
) : FanLaunchStrategy {

    override fun launchFreeform(
        context: Context, pkg: String, source: String?, userId: Int, useFreeform: Boolean
    ) {
        if (!AppKey.isSupported(userId)) {
            HLog.w(TAG, "relay rejected invalid userId: user=$userId pkg=$pkg")
            return
        }
        val key = AppKey(pkg, userId)
        sendToRelay(context, "freeform user=$userId pkg=$pkg key=${key.wire}") {
            putExtra(PrefKeys.FAN_EXTRA_PKG, pkg)
            if (userId != AppKey.MAIN_USER_ID) {
                putExtra(PrefKeys.FAN_EXTRA_USER_ID, userId)
            }
            putExtra(PrefKeys.FAN_EXTRA_FREEFORM_MODE, useFreeform)
            source?.let { putExtra(PrefKeys.FAN_EXTRA_SOURCE, it) }
        }
    }

    override fun launchAllApps(context: Context, source: String?, useFreeform: Boolean) {
        sendToRelay(context, "allApps") {
            putExtra(PrefKeys.FAN_EXTRA_ALL_APPS, true)
            putExtra(PrefKeys.FAN_EXTRA_FREEFORM_MODE, useFreeform)
            source?.let { putExtra(PrefKeys.FAN_EXTRA_SOURCE, it) }
        }
    }

    override fun launchShortcut(context: Context, shortcut: ShortcutAction, useFreeform: Boolean) {
        val appCtx = context.applicationContext
        val token = relayToken()

        // ① SHORTCUT_ID（2026-11-12）：OS2/3 的 launcher 自己有 Java startShortcut 桥——
        // 本地代发最快，且不受模块 App 被 SmartPower 冻结影响。失败仍往下走代发链。
        // 全屏（useFreeform=false）保持本地桥；小窗形态跳本地桥走 ② 到 :ui——由 :ui 取
        // options bundle 后再经本广播桥透传（launcher 进程取不到 ROM 小窗资格）。
        if (shortcut.kind == ShortcutKind.SHORTCUT_ID && !useFreeform &&
            !runCatching { NativeGateBridge.isOs4NativeLauncher() }.getOrDefault(false)
        ) {
            Thread {
                val local = ShortcutLauncher.launchShortcutId(
                    appCtx, shortcut, token, allowRootFallback = false,
                    launcherBridgeAbsent = false
                )
                if (local is LaunchResult.Success) {
                    Handler(Looper.getMainLooper()).post {
                        runCatching {
                            Toast.makeText(
                                appCtx, "已启动：${shortcut.label}", Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    return@Thread
                }
                HLog.w(TAG, "launcher local startShortcut failed, fallback relay: $local")
                relayShortcutToModuleApp(appCtx, shortcut, token, useFreeform)
            }.start()
            return
        }

        // ② 其余类型先交给 :ui（2026-11-26，issue #17 第 2 条）——**与 OS4 同一条执行链**。
        //
        // 改前：除 SHORTCUT_ID 外一律 bind 模块 App 代发。模块 App 是普通 uid 的普通应用
        // 进程，被 bind 起来时仍在后台；`Context.startActivity` 会被后台活动启动规则静默
        // 丢弃（不抛异常），而 DefaultLaunchStrategy 恒 `return true` ⇒ 回执 ok=true、
        // toast「已启动」、屏幕没反应（假成功）。三条升级到 root 的兜底全靠异常触发，
        // 一条都不会命中。真机症状：Intent 快捷方式只在模块 App 前台时能起。
        //
        // 改后：由 :ui（uid 1000/system）走 DirectLaunchStrategy——先 validate，通过就
        // startActivityAsUser 直启，不受后台启动限制；非导出/找不到的目标它自己 bind
        // 模块 App 走 su（root 兜底仍然在，只是触发面收窄到真正需要它的目标）。
        // :ui 失联（有序广播未被投递）时才由本进程直接 bind 模块 App 兜底。
        sendToRelay(
            context,
            "shortcut id=${shortcut.id} kind=${shortcut.kind}",
            onDead = {
                HLog.w(TAG, "relay dead for shortcut, fallback to module app: id=${shortcut.id}")
                Thread { relayShortcutToModuleApp(appCtx, shortcut, token, useFreeform) }.start()
            }
        ) {
            putExtra(PrefKeys.FAN_EXTRA_SHORTCUT, shortcut.toJson().toString())
            putExtra(PrefKeys.FAN_EXTRA_FREEFORM_MODE, useFreeform)
        }
    }

    /**
     * 模块 App 代发（:ui 失联 / launcher 本地 startShortcut 失败时的兜底）。
     * bind 保活（避免 SmartPower 5s 冻结把 su 冻死），bind 不可用才回退旧广播。
     */
    private fun relayShortcutToModuleApp(
        appCtx: Context,
        shortcut: ShortcutAction,
        token: String?,
        useFreeform: Boolean = false
    ) {
        val outcome = ShortcutRelayBridge.launchBlocking(appCtx, shortcut, token)
        if (outcome == null) {
            HLog.w(TAG, "shortcut bind unavailable, fallback broadcast: id=${shortcut.id}")
            sendToRelay(appCtx, "shortcut id=${shortcut.id}") {
                putExtra(PrefKeys.FAN_EXTRA_SHORTCUT, shortcut.toJson().toString())
                putExtra(PrefKeys.FAN_EXTRA_FREEFORM_MODE, useFreeform)
            }
            return
        }
        onRelayResult?.invoke(true, "shortcut id=${shortcut.id}")
        // timeout 只说明没等到回执，服务可能仍在跑；未明确失败不 toast，避免误报。
        if (!outcome.handled) {
            HLog.w(TAG, "shortcut relay no reply yet: ${outcome.reason}")
            return
        }
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val text = if (outcome.ok) {
                    "已启动：${shortcut.label}"
                } else {
                    "无法启动：${shortcut.label}（${outcome.reason.take(80)}）"
                }
                Toast.makeText(appCtx, text, Toast.LENGTH_LONG).show()
            }.onFailure { HLog.w(TAG, "shortcut toast failed: ${it.message}") }
        }
    }

    override fun openNativePanel(context: Context) {
        // 面板打开经 :ui 的 FreeformRelayHook 转发到 DirectLaunchStrategy.openNativePanel
        sendToRelay(context, "openPanel") { putExtra(PrefKeys.FAN_EXTRA_OPEN_PANEL, true) }
    }

    /**
     * 有序广播转发给 :ui，并按回执判定执行端是否存活。
     *
     * @param onDead 广播未被投递（:ui 死/接收器未注册）时的兜底；null = 只提示
     *               （快捷方式走自己的模块 App 兜底，别在这里 toast 误导用户）
     *
     * 非 inline（2026-11-26）：`onDead` 要在匿名接收器内部调用，`crossinline` 形参
     * 没法在嵌套 lambda 里用，索性去掉 inline——调用点没变。
     */
    private fun sendToRelay(
        context: Context,
        what: String,
        onDead: (() -> Unit)? = null,
        configure: Intent.() -> Unit
    ) {
        if (shouldSimulateRelayDead()) {
            HLog.w(TAG, "relay blackholed (debug switch): $what")
            if (onDead != null) onDead() else handleRelayDead(context, what)
            return
        }
        val intent = Intent(launchAction).apply {
            setPackage(HostPackages.UI_HOST)
            configure()
            // 链路追踪（util/Trace）：单次呼出的 id 随 relay 过 :ui，日志按 id 串全链
            Trace.current?.let { putExtra(Trace.EXTRA, it) }
            RelayToken.attach(this, relayToken())
        }
        context.sendOrderedBroadcast(
            intent,
            null,
            object : BroadcastReceiver() {
                override fun onReceive(c: Context, result: Intent?) {
                    val code = resultCode
                    if (code == PrefKeys.PROBE_CODE_TOKEN_MISMATCH) {
                        // 令牌拒绝 ≠ 执行端死亡（M05）：单独提示，不进熔断计数。
                        HLog.w(TAG, "relay token mismatch: $what（不计 dead）")
                        onRelayResult?.invoke(true, what)
                        runCatching {
                            Toast.makeText(
                                c,
                                "配置令牌不同步，请重启安全中心或手机",
                                Toast.LENGTH_LONG
                            ).show()
                        }.onFailure { HLog.w(TAG, "token mismatch toast failed: ${it.message}") }
                        return
                    }
                    if (code != 0) {
                        HLog.i(TAG, "relay alive: $what delivered")
                        onRelayResult?.invoke(true, what)
                        return
                    }
                    HLog.e(TAG, "relay DEAD: $what not delivered (result code untouched)")
                    if (onDead != null) onDead() else handleRelayDead(c, what)
                }
            },
            Handler(Looper.getMainLooper()),
            0, null, null
        )
        HLog.i(TAG, "relay broadcast sent (ordered): $what")
    }

    private fun handleRelayDead(context: Context, what: String) {
        onRelayResult?.invoke(false, what)
        runCatching {
            // PRD §9.4 字面措辞
            Toast.makeText(
                context,
                "服务不可用，请检查侧边栏开关",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
