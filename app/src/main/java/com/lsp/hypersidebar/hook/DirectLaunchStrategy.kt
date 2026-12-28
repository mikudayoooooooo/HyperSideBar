package com.lsp.hypersidebar.hook

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.lsp.hypersidebar.ShortcutRelayReceiver
import com.lsp.hypersidebar.prefs.HostPackages
import com.lsp.hypersidebar.prefs.PrefKeys
import com.lsp.hypersidebar.ui.fan.FanLaunchStrategy
import com.lsp.hypersidebar.util.AppKey
import com.lsp.hypersidebar.util.FailureReason
import com.lsp.hypersidebar.util.FanPrewarmer
import com.lsp.hypersidebar.util.FreeformLauncher
import com.lsp.hypersidebar.util.LaunchResult
import com.lsp.hypersidebar.util.NativeGateBridge
import com.lsp.hypersidebar.util.QsTileClickBridge
import com.lsp.hypersidebar.util.QsTileSpecs
import com.lsp.hypersidebar.util.UnfreezeBridge
import com.lsp.hypersidebar.util.RelayToken
import com.lsp.hypersidebar.util.Trace
import com.lsp.hypersidebar.util.ShortcutAction
import com.lsp.hypersidebar.util.LaunchModePolicy
import com.lsp.hypersidebar.util.ShortcutKind
import com.lsp.hypersidebar.util.ShortcutLauncher
import com.lsp.hypersidebar.util.ShortcutRelayBridge
import com.lsp.hypersidebar.util.SystemLaunchStrategy
import com.lsp.hypersidebar.util.HLog

private const val TAG = "FanLaunch"

/**
 * securitycenter:ui 进程的直调策略。
 *
 * 打开原生面板只发 PANNEL_OPEN 广播（:ui 平台签名特权转发给安全中心）。
 * 原先还配套"置 PanelHideState 5s → 由 hookDockLayoutVisibility 隐藏 dock"，该功能已删除：
 * dock 子系统（com.miui.dock.* / DockWindowManagerService）里没有声明 setVisibility 的容器，
 * 唯一结构候选又是"被打开的面板"本身 —— 依据 docs/adaptation/dock-layout-semantics-verdict.md。
 */
class DirectLaunchStrategy(
    /** :ui 的 remotePrefs（只读）：取模块下发的跨进程防伪令牌 */
    private val remotePrefs: SharedPreferences
) : FanLaunchStrategy {

    override fun launchFreeform(
        context: Context, pkg: String, source: String?, userId: Int, useFreeform: Boolean
    ) {
        // 打开方式已由上层解析（总开关/子开关/悬停翻转）：useFreeform=false 时全屏直启
        if (useFreeform) {
            FreeformLauncher.launch(context, pkg, source, userId)
        } else {
            FreeformLauncher.launchFullscreen(context, pkg, source, userId)
        }
    }

    override fun launchAllApps(context: Context, source: String?, useFreeform: Boolean) {
        // 资格名单“下一次打开更新”（2026-11-05）：本次启动用旧缓存，后台刷新供下次使用。
        // 必须在启动路径之外完成——ROM 反射约 0.7–1s，主线程等不起。
        com.lsp.hypersidebar.util.FreeformEligibility.refreshAsync(context)
        // 面板数据在启动时经 intent 传递：:ui 平台签名特权不受 hidden API 限制，getFreeformSuggestionList
        // 反射可用；模块进程是普通 App，被 hidden API blocklist 拒绝（实测 denied），
        // 面板进程内的 DataLoader 永远拿不到建议列表
        val list = ArrayList(com.lsp.hypersidebar.util.DataLoader.loadApps(context))
        val configure: (Intent) -> Unit = { intent ->
            intent.putStringArrayListExtra(
                com.lsp.hypersidebar.ui.allapps.AllAppsActivity.EXTRA_SUGGESTIONS, list
            )
            // source 三跳第一跳（fan→面板）：面板内选择后回传广播到记录点
            source?.let { intent.putExtra(PrefKeys.FAN_EXTRA_SOURCE, it) }
            // 2026-10-18 体检 P1：面板是 exported 组件，**必须**带跨进程防伪令牌
            // （接收端 AllAppsActivity 校验；令牌未下发时按 verifyFan 的宽松语义放行）
            com.lsp.hypersidebar.util.RelayToken.attach(
                intent, com.lsp.hypersidebar.util.RelayToken.read(remotePrefs)
            )
        }
        val panelActivity = com.lsp.hypersidebar.ui.allapps.AllAppsActivity::class.java
        if (useFreeform) {
            FreeformLauncher.launchSelfFreeform(context, panelActivity, configure)
        } else {
            FreeformLauncher.launchSelfFullscreen(context, panelActivity, configure)
        }
    }

    override fun openNativePanel(context: Context) {
        val intent = Intent("com.miui.gamebooster.PANNEL_OPEN").apply {
            setPackage(HostPackages.UI_HOST)
        }
        context.sendBroadcast(intent, "com.miui.gamebooster.permission.PANNEL_OPEN")
        HLog.i(TAG, "openNativePanel: broadcast sent")
    }

    override fun launchShortcut(context: Context, shortcut: ShortcutAction, useFreeform: Boolean) {
        // QS_TILE 首选 SystemUI hook 直点（数据层 QSTile.click，无面板状态门禁、
        // 零可见动作；2026-09-05 源码定位+真机测试矩阵定案）。hook 不在（未加作用域/
        // ROM 漂移）或磁贴不在当前 QS → 回退模块 App root 代发（expand-settings 三连，
        // QS 闪现，仅兜底）。后台线程执行避免阻塞接收器主线程。
        if (shortcut.kind == ShortcutKind.QS_TILE) {
            val pkg = shortcut.packageName ?: ""
            val cls = shortcut.serviceName ?: ""
            // 2026-12-15：目标串两种形态——应用磁贴 "pkg/类名"；下拉菜单栏内建磁贴=裸 spec
            val target = QsTileSpecs.clickTarget(pkg, cls)
            if (target != null) {
                val appCtx = context.applicationContext
                Thread {
                    // 冻结防线（2026-09-07 方案 2 bind 唤醒 relay）：bind 模块 App 的
                    // UnfreezeRelayService——bind 本身唤醒冻结/已死的模块进程（uid 1000
                    // 服务调用 → SmartPower THAW / 冷启动），连上后模块 su 解冻磁贴宿主，
                    // 回执后 :ui 再发点击。解冻失败（无 su/超时）不阻塞点击——目标未必
                    // 冻结，此步只是防线；3s 节流内跳过（tobg 重冻以秒计，relay 常开换确定性）。
                    // 退役记录：广播 relay（冻结进程收不到广播，靠白名单续命）→
                    // kill 预热（误伤目标进程状态）→ 现方案（su 直写 freeze=0，状态零损失）。
                    // 内建磁贴无宿主应用包（pkg 为空），跳过解冻。
                    if (pkg.isNotEmpty()) {
                        UnfreezeBridge.unfreezeBlocking(
                            appCtx, pkg, RelayToken.read(remotePrefs), Trace.current
                        )
                    }
                    val viaHook = QsTileClickBridge.sendBlocking(
                        appCtx, target, RelayToken.read(remotePrefs)
                    )
                    if (!viaHook) {
                        relayLaunchToModule(appCtx, shortcut)
                    }
                    Handler(Looper.getMainLooper()).post {
                        runCatching {
                            val msg = if (viaHook) "已触发磁贴：${shortcut.label}"
                            else "已发送磁贴指令：${shortcut.label}"
                            Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                        }.onFailure { HLog.w(TAG, "qs toast failed: ${it.message}") }
                    }
                }.start()
                return
            }
        }

        // SHORTCUT_ID（动态/固定快捷方式，2026-09-08）：目标 intent 对非桌面不可见，
        // validate 无从谈起；本进程无桌面角色——launcher 进程桥 startShortcut 代发。
        // 小窗模式时本进程先取 ROM options bundle（pkg 由 ShortcutInfo.activity 给出），
        // 随广播透传给 launcher 桥；取不到（无资格/不可缩放）则按全屏桥，OS4 走 root 时
        // 由模块进程按 --windowingMode 5 落小窗（模式经 relay 的 useFreeform 穿线）。
        if (shortcut.kind == ShortcutKind.SHORTCUT_ID) {
            val appCtx0 = context.applicationContext
            Thread {
                // 桥失败后的 root 兜底必须模块 App 代发：本进程（:ui）无 su 授权，
                // root 反查在此落空（2026-10-05 实测：测试页=模块 App 可行、fan 不行）。
                // 本进程只试桥（allowRootFallback=false 跳过 su 探测），失败即转发
                // relay（与 QS_TILE 磁贴回退同通道）；OS3 桥永远成功，relay 不触发。
                val token = RelayToken.read(remotePrefs)
                val freeformBundle = if (useFreeform &&
                    LaunchModePolicy.canAttemptFreeform(shortcut.kind)
                ) {
                    shortcut.packageName?.let { pkg ->
                        FreeformLauncher.getFreeformOptionsBundle(appCtx0, pkg)
                    }
                } else null
                val result = ShortcutLauncher.launchShortcutId(
                    appCtx0, shortcut, token, allowRootFallback = false,
                    launcherBridgeAbsent = launcherBridgeAbsent(),
                    useFreeform = useFreeform,
                    freeformOptions = freeformBundle
                )
                // 2026-11-12：root 代发改 bind（bind 保活模块 App，避免 SmartPower 5s 冻结
                // 把 su 冻死）；bind 不可用才回退旧广播。
                var outcome: ShortcutRelayBridge.Outcome? = null
                var relayed = false
                if (result is LaunchResult.Failure) {
                    outcome = ShortcutRelayBridge.launchBlocking(
                        appCtx0, shortcut, token, useFreeform = useFreeform
                    )
                    if (outcome == null) relayed = relayLaunchToModule(appCtx0, shortcut, useFreeform)
                }
                Handler(Looper.getMainLooper()).post {
                    runCatching {
                        // timeout（arrived=false）只说明客户端没等到回执，服务很可能仍在跑；
                        // 2026-11-12 真机：SmartPower 把 FGS 启动排队 20s，25s 超时后误报
                        // "relay timeout"，而快捷方式其实已经拉起。未收到明确失败结果时不 toast。
                        val text: String? = when {
                            result is LaunchResult.Success -> "已启动：${shortcut.label}"
                            outcome?.ok == true -> "已启动：${shortcut.label}"
                            outcome?.handled == true ->
                                "无法启动：${shortcut.label}（${outcome.reason.take(80)}）"
                            outcome != null -> null
                            relayed -> "已转发启动：${shortcut.label}"
                            else -> "无法启动：${shortcut.label}"
                        }
                        text?.let { Toast.makeText(appCtx0, it, Toast.LENGTH_LONG).show() }
                    }.onFailure { HLog.w(TAG, "shortcut toast failed: ${it.message}") }
                }
            }.start()
            return
        }

        // 非导出预检 + SystemLaunchStrategy + root 降级可能同步跑 su（首探 10s）；
        // 这些分支此前在 :ui 接收器主线程上执行（M09）。统一挪到后台线程，
        // toast 回主线程；relay 广播可从后台线程发。
        val appCtx = context.applicationContext
        Thread { launchShortcutDirect(appCtx, shortcut, useFreeform) }.start()
    }

    /** [launchShortcut] 的非 QS/非 SHORTCUT_ID 路径（后台线程；M09 主线程 su 隔离）。 */
    private fun launchShortcutDirect(
        context: Context, shortcut: ShortcutAction, useFreeform: Boolean
    ) {
        // 非 exported 目标预检失败时直接转发模块 App 代发（§2.4 实测定案）：
        // 本进程（:ui，平台签名特权；uid=1000/system，0918 ps+dumpsys 定案）startActivityAsUser 对启动不了的目标静默假成功
        // （不抛异常、实际不启动，无法靠异常触发 root 回退），且本进程无 su 授权；
        // 模块 App 进程持 root，其 validate→直试→ANF→su 链路已被编辑页测试验证。
        if (shortcut.kind != ShortcutKind.SERVICE && shortcut.kind != ShortcutKind.SHORTCUT_ID) {
            val check = ShortcutLauncher.validate(context, shortcut)
            if (check is LaunchResult.Failure &&
                (check.reason == FailureReason.ACTIVITY_NOT_FOUND ||
                    check.reason == FailureReason.NOT_EXPORTED)
            ) {
                // 2026-11-12：走 bind 代发（bind 保活模块 App，避免 SmartPower 5s 冻结
                // 把 su 冻死）；bind 不可用才回退旧广播。
                val outcome = ShortcutRelayBridge.launchBlocking(
                    context, shortcut, RelayToken.read(remotePrefs)
                )
                if (outcome?.ok == true) return
                if (outcome == null && relayLaunchToModule(context, shortcut)) return
                HLog.w(TAG, "relay launch to module app failed, falling back to local launch")
            }
        }

        // useFreeform 已含总开关/子开关/悬停翻转的解析；此处只做类型资格复核（活动类才尝试小窗）
        val freeformEnabled = useFreeform && LaunchModePolicy.canAttemptFreeform(shortcut.kind)
        val result = ShortcutLauncher.launch(
            context, shortcut, SystemLaunchStrategy(), freeformEnabled = freeformEnabled
        )
        // service 拉起无界面反馈，toast 显式提醒（PRD §7.3.2）
        if (shortcut.kind == ShortcutKind.SERVICE && result is LaunchResult.Success) {
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    Toast.makeText(context, "已拉起服务：${shortcut.label}", Toast.LENGTH_SHORT).show()
                }.onFailure { HLog.w(TAG, "service toast failed: ${it.message}") }
            }
        } else if (result is LaunchResult.Failure) {
            // PRD §9.4：非编辑页场景启动失败 toast 兜底（编辑页测试启动自带原因展示）。
            // 2026-11-26：OS2/3 的快捷方式也改由本进程执行后，这里是它唯一的失败回执，
            // 因此带上 label 与原字样面保留在 label 为空时的分支——否则用户只看到
            // "某处失败了"。成功保持静默（与 OS4 一致；也避免再造一次无证据的"已启动"，
            // 那正是 issue #17 第 2 条里"提示运行成功但实际未成功"的来源）。
            val detail = "${result.reason}: ${result.detail}"
            val text = if (shortcut.label.isNotEmpty()) {
                "无法启动：${shortcut.label}（${detail.take(60)}）"
            } else {
                "activity/Service无法正常启动"
            }
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    Toast.makeText(context, text, Toast.LENGTH_LONG).show()
                }.onFailure { HLog.w(TAG, "failure toast failed: ${it.message}") }
            }
        }
    }

    /** OS4 纯 native 桌面没有 Java launcher 桥（MiuiHome 无 dex）；OS2/3 恒 false。 */
    private fun launcherBridgeAbsent(): Boolean =
        runCatching { NativeGateBridge.isOs4NativeLauncher() }.getOrDefault(false)

    /** fan 呼出预热（2026-09-07 预热制，替代 unfreeze relay 的免 root 方案）：
     *  ① QS_TILE 目标包：呼出后 ~150ms kill 冻结进程 + 方案 B 预 bind（只 prime 不点击），
     *     AMS 拉全新进程（不在 frozen cgroup），点击时 TileService 已连接直连零延迟；
     *  ② 图标缓存预灌（扇形固定应用 + AllApps 首屏），面板打开无图标闪现。 */
    override fun onFanShown(
        context: Context,
        quickActions: List<ShortcutAction>,
        fanApps: List<AppKey>
    ) {
        // 预 bind 走 SystemUI hook，cn 必须是扁平组件名（unflattenFromString 对裸包名
        // 返回 null → 接收端早退，预热静默空转）——与点击路径 sendBlocking 的 "$pkg/$full" 同构
        val tileTargets = quickActions
            .filter {
                it.kind == ShortcutKind.QS_TILE &&
                    !it.packageName.isNullOrEmpty() && !it.serviceName.isNullOrEmpty()
            }
            .map { sa ->
                val pkg = sa.packageName!!
                val cls = sa.serviceName!!
                val full = if (cls.startsWith(".")) "$pkg$cls" else cls
                pkg to "$pkg/$full"
            }
            .distinctBy { it.second }
        FanPrewarmer.onFanShown(
            context,
            tileTargets,
            // 图标预灌覆盖快捷栏宿主（此前只灌扇形包名，快捷栏图标冷呼出占位）
            fanApps + quickActions.mapNotNull { sa ->
                sa.packageName?.let { pkg -> AppKey(pkg, AppKey.MAIN_USER_ID) }
            },
            RelayToken.read(remotePrefs)
        )
    }

    /** :ui → 模块 App root 代发：完整 ShortcutAction JSON 随广播携带（接收端无需读 prefs）。
     *  显式组件寻址（接收端无 intent-filter，action 寻址匹配不上会被静默丢弃）。 */
    private fun relayLaunchToModule(
        context: Context, shortcut: ShortcutAction, useFreeform: Boolean = false
    ): Boolean {
        return runCatching {
            val intent = Intent(PrefKeys.RELAY_LAUNCH_ACTION).apply {
                // 包名=applicationId（迭代五已迁 io.github.mikudayoooooooo.hypersidebar），
                // 类路径=源码 namespace（未随 applicationId 迁移），两者分别取常量/类引用，
                // 杜绝再出现拼死字符串导致的寻址漂移
                setClassName(
                    FreeformLauncher.MODULE_PACKAGE,
                    ShortcutRelayReceiver::class.java.name
                )
                putExtra(
                    PrefKeys.RELAY_LAUNCH_EXTRA_SHORTCUT,
                    shortcut.toJson().toString()
                )
                putExtra(com.lsp.hypersidebar.util.Trace.EXTRA, com.lsp.hypersidebar.util.Trace.current)
                putExtra(PrefKeys.RELAY_LAUNCH_EXTRA_NO_BRIDGE, launcherBridgeAbsent())
                putExtra(PrefKeys.RELAY_LAUNCH_EXTRA_FREEFORM, useFreeform)
                RelayToken.attach(this, RelayToken.read(remotePrefs))
            }
            context.sendBroadcast(intent)
            HLog.i(TAG, "[${Trace.current ?: "-"}] relay launch to module app sent: id=${shortcut.id} kind=${shortcut.kind}")
            true
        }.getOrElse {
            HLog.e(TAG, "relay launch to module app failed", it)
            false
        }
    }
}
