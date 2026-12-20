package com.lsp.hypersidebar.util

import android.content.Context
import android.content.SharedPreferences
import com.lsp.hypersidebar.prefs.PrefKeys

/**
 * fan 呼出预热器（2026-09-07 方案 2：bind 唤醒 relay + prebind，无 kill）。
 *
 * **两层冻结必须分清**（勿再混淆）：
 * - 目标 App（磁贴宿主，如 quickpay/clash）被冻结 → 发往它的 oneway onClick 积压不
 *   执行 = 磁贴点不动的**直接原因**；本类处理的就是这一层。
 * - 模块 App 被冻结 → 收不到 :ui 的广播（旧 broadcast relay 的死因）→ 只破坏
 *   **relay 自身**。现 relay 走 bind（UnfreezeRelayService）：bind 经 AMS/SmartPower
 *   uid 1000 服务调用规则触发 THAW / 冷启动，模块无须保活——解冻的执行者是系统。
 *
 * 唤醒目标进程的手段=模块 su 直写 freeze=0（UnfreezeBridge → UnfreezeRelayService），
 * 不杀任何进程，目标 App 状态零损失（kill 预热制已按用户要求退役）。
 *
 * 预热位：fan 呼出后 ~150ms 对快捷栏内 QS_TILE 目标逐个「su 解冻 + 预 bind（只 prime
 * 不点击）」——AMS 拉起/解冻全新进程、TileService 连接就绪，用户点击时直连零延迟。
 * 3s 内解冻过（UnfreezeBridge 节流）则跳过 su，只补 prebind。
 * 局限：freezer 数十秒后重冻，预热窗口只覆盖「呼出→点击」几秒；超窗由点击时
 * DirectLaunchStrategy 里的 unfreezeBlocking 兜底（同一节流表）。
 */
object FanPrewarmer {

    private const val TAG = "FanPrewarm"

    /** fan 展开动画首帧之后再触发，规避 fork/Application init 的 CPU 尖峰干扰动画 */
    private const val PREWARM_DELAY_MS = 150L

    /** AllApps 图标预灌数量（首屏 + 余量；全量预灌由 AllAppsActivity 打开后自己继续） */
    private const val ICON_PRELOAD_COUNT = 24

    private val executor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "FanPrewarmer").apply { isDaemon = true }
    }

    /**
     * fan 呼出后预热入口（仅 :ui 的 DirectLaunchStrategy 调用，主线程安全立即返回）。
     * @param tileTargets QS_TILE 项的 (目标包名, 扁平组件名"pkg/cls") 对（去重后）——
     *   解冻按包名、预 bind 按组件名（hook 接收端 unflattenFromString 对裸包名返回 null）
     * @param fanApps 扇形+快捷栏图标身份（不含 ALL_APPS 哨兵；快捷栏宿主由调用方并入），
     *   用于图标缓存预灌，主/双开不能合并
     * @param token      remotePrefs 令牌（relay 防伪，与点击同款）
     */

    /** 热重载释放（2026-10-18）：旧代的线程池跨代存活（守护线程不会自己退），
     *  钉死旧 classloader；新代是全新 object 自带新池。未起过 = 空操作。 */
    fun releaseForReload() {
        runCatching { executor.shutdownNow() }
            .onFailure { HLog.w(TAG, "executor shutdown failed: ${it.message}") }
        runCatching { HLog.i(TAG, "releaseForReload: done") }
    }
    fun onFanShown(context: Context, tileTargets: List<Pair<String, String>>, fanApps: List<AppKey>, token: String?) {
        val appCtx = context.applicationContext
        // 图标预热：只灌本进程会画的那批（扇形固定应用+快捷栏宿主）。旧实现并把
        // DataLoader.loadApps() 的结果也灌进来（注释说是"AllApps 首屏"）——但 AppIconCache
        // 是**进程级 object**，而 AllApps 面板跑在模块进程（AndroidManifest 无 android:process），
        // :ui 灌的这份对面板完全不可见 ⇒ 纯浪费（2026-10-31 核实后删）。
        AppIconCache.preload(appCtx, fanApps.distinct().take(ICON_PRELOAD_COUNT))
        if (tileTargets.isEmpty()) return
        executor.execute {
            runCatching {
                Thread.sleep(PREWARM_DELAY_MS)
                tileTargets.forEach { (pkg, cn) -> prewarmTile(appCtx, pkg, cn, token) }
            }.onFailure { HLog.w(TAG, "prewarm loop failed: ${it.message}") }
        }
    }

    /** 旧裸包名入口规范化为 user 0；Collection 重载避免 List<AppKey> 的 JVM 签名冲突。 */
    fun onFanShown(
        context: Context,
        tileTargets: List<Pair<String, String>>,
        fanAppPkgs: Collection<String>,
        token: String?
    ) = onFanShown(context, tileTargets, fanAppPkgs.map { AppKey.parse(it) }, token)

    /** 空闲预热装配延迟（图标预灌先行，错开 boot CPU 尖峰） */
    const val WARMUP_ASSEMBLY_DELAY_MS = 1500L

    /**
     * hook init 时的图标预灌（2026-09-13，两宿主 onReady 回调共用）：固定应用+快捷栏宿主
     * +推荐区前 [ICON_PRELOAD_COUNT] 一次灌进 AppIconCache——进程冷启首呼出图标零占位。
     * 顺带 label 预热（盘灌+固定项 PM 拉取）：呼出主线程 AppMetaCache.label 恒命中——
     * 此前盘灌只有 AllApps 进程在做，hook 进程首呼出逐包主线程 binder。
     * 调用方须在后台线程（prewarmWithRetry onReady 与 DataLoader 刷新同池串行，prewarm
     * 先入队 ⇒ 此刻推荐列表已就绪或刷新失败，拿不到只灌固定项，不等待）。
     */
    fun preloadConfiguredFanIcons(context: Context, prefs: SharedPreferences) {
        // 有效图标包名（C5，计划 §B1）：iconPackageName ?: packageName——修复既有缺口
        // （借用图标而 packageName 为空的条目预载不到）；组子项拍平并入（拼贴三格需要）
        val shortcuts = runCatching { ShortcutStore.loadUserShortcuts(prefs) }.getOrDefault(emptyList())
        val base = buildList {
            addAll(
                runCatching { prefs.getStringSet(PrefKeys.CUSTOM_APPS, emptySet()) ?: emptySet() }
                    .getOrDefault(emptySet())
            )
            shortcuts.forEach { sa ->
                // 单个条目=宿主包名（扇形渲染源，与 assembleFanData 同口径）；
                // 组=借用图标包名（B2）+ 子项有效图标包名（拼贴成员）
                if (sa.kind == ShortcutKind.GROUP) {
                    sa.iconPackageName?.let { add(it) }
                    sa.children.orEmpty().forEach { c ->
                        (c.iconPackageName ?: c.packageName)?.let { add(it) }
                    }
                } else {
                    sa.packageName?.let { add(it) }
                }
            }
        }.filter { it.isNotBlank() }
            .map { AppKey.parse(it) }
            .distinct()
        val recommended = runCatching { DataLoader.loadApps(context) }.getOrDefault(emptyList())
            .map { AppKey.parse(it) }
            .distinct()
        val targets = (base + recommended.take(ICON_PRELOAD_COUNT)).distinct()
        if (targets.isNotEmpty()) AppIconCache.preload(context, targets)
        runCatching { AppMetaCache.warmFromDisk(context) }
        base.map { it.packageName }.distinct().forEach { runCatching { AppMetaCache.label(context, it) } }
        HLog.i(
            TAG,
            "init preload: icons=${targets.size} labels(base)=${base.map { it.packageName }.distinct().size} " +
                "recommended≤$ICON_PRELOAD_COUNT"
        )
    }

    /** 单磁贴预热：su 解冻（30s 节流内跳过）→ 预 bind（只 prime 不点击）。后台线程调用。 */
    private fun prewarmTile(context: Context, pkg: String, cn: String, token: String?) {
        UnfreezeBridge.unfreezeBlocking(context, pkg, token)
        val served = QsTileClickBridge.sendPrebindBlocking(context, cn, token)
        HLog.i(TAG, "prewarm: pkg=$pkg cn=$cn prebind=$served")
    }
}
