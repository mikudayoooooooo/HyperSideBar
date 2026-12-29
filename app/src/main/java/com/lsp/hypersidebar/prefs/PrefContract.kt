package com.lsp.hypersidebar.prefs

import android.content.SharedPreferences

/**
 * prefs wire 协议契约：跨进程（设置 App ↔ hook 宿主）的唯一 key 与默认值定义。
 * 两侧读写必须引用本文件，禁止散落字面量；新增 key 先加这里。
 */

object PrefKeys {
    const val ENABLED = "enabled"
    const val THEME_MODE = "themeMode"

    const val ICON_SIZE = "iconSize"
    const val INNER_RADIUS = "innerRadius"
    const val OUTER_RADIUS_MAX = "outerRadiusMax"
    const val MAX_APPS_OUTER = "maxAppsOuter"
    const val MAX_APPS_INNER = "maxAppsInner"

    const val LANDSCAPE_ICON_SIZE = "landscapeIconSize"
    const val LANDSCAPE_MAX_APPS_OUTER = "landscapeMaxAppsOuter"
    const val LANDSCAPE_MAX_APPS_INNER = "landscapeMaxAppsInner"
    const val LANDSCAPE_INNER_RADIUS = "landscapeInnerRadius"
    const val LANDSCAPE_OUTER_RADIUS = "landscapeOuterRadius"

    const val DEAD_ZONE = "deadZone"
    const val TRIGGER_DWELL_MS = "triggerDwellMs"

    /** 底角"斜滑独占"（抑制系统同时响应）：开关（默认开），推 `persist.hsb.corner.supp`（2026-10-17）。 */
    const val CORNER_SUPPRESS_ENABLED = "cornerSuppressEnabled"

    /**
     * "点空白时吞掉触摸（不穿透）"：**默认开**（2026-10-17 用户要求）。
     * 安全性靠"边收边转 + 注入被拒即自动关"两条（见 `SystemUiInputSpy` 的 takeover 段注释）：
     * 轻点=吞掉；一旦变拖动/多指=把手势实时还回去；注入被拒=永久关掉接管。
     */
    const val FREEFORM_BLANK_TAP_TAKEOVER = "freeformBlankTapTakeover"

    /**
     * 底角斜滑兜底（2026-10-31 用户拍板）：**默认关**。
     *
     * **导航栏被收起**的场景（游戏/全屏）里 launcher 的 `NavStubView` 不在，底角斜滑无人接收；
     * 开启后改由 SystemUI 输入面（`SystemUiInputSpy`）识别底角并把事件转发给 `:ui` 的
     * `TurboLayout`。生效条件 =「开关开 && 底栏当前已收起」（`cornerFallbackActive()`），
     * 底栏在屏时不接管——那时 launcher/系统手势链路本来就在。
     * OS4 侧栏宿主另有 b2 转发路径（`b2Enabled()`），本开关只对非 OS4 宿主起作用。
     */
    const val CORNER_SPY_FALLBACK = "cornerSpyFallback"

    /** 底角斜滑触发开关（N1，仅竖屏）：默认关（opt-in）。开=底部两角斜向内上滑呼出扇形。 */
    const val CORNER_SWIPE_ENABLED = "cornerSwipeEnabled"

    /** 常驻扇形（呼出后松手不收起，13.1 同批新增）：开=松手后扇形停留，点图标启动、
     *  点空白收起（吞点击）、10s 无操作看门狗自动收起；关=现状（未预选松手立即收起）。
     *  同时是 OS4 R1-J（securitycenter 侧改道点选模式）的交互地基。 */
    const val FAN_PERSISTENT_ON_RELEASE = "fanPersistentOnRelease"

    /** 小窗「点击空白处缩小/关闭」（2026-10-16，三代 ROM 通用）。
     *  检测走 SystemUiInputSpy 的全局 monitor 通道（它无条件启动），动作层按 ROM 分化；
     *  默认关（opt-in）——这是"系统没有的行为"，装完模块不该悄悄改变点空白的结果。 */
    const val FREEFORM_BLANK_TAP_ENABLED = "freeformBlankTapEnabled"

    /**
     * 悬停切换打开方式 · 总开关（2026-12-23 拍板，默认关；取代 12-20 的快捷方式小窗单开关——
     * 该键从未发布，直接改名换义，不留迁移）：
     * 开启后，扇形选中项在图标上停留超过 [HOVER_MODE_SWITCH_MS] 后松开，改用与子开关基础模式
     * 相反的方式打开（小窗↔全屏），选中框与标题在翻转成立时变色提示。总开关关 = 旧行为：
     * 应用小窗、快捷方式全屏（两个子开关均不生效）。
     */
    const val HOVER_MODE_SWITCH_ENABLED = "hoverModeSwitchEnabled"

    /** 应用（扇形环）基础打开方式：true=小窗（默认），false=全屏。长悬停翻转取反。 */
    const val APP_DEFAULT_FREEFORM = "appDefaultFreeform"

    /** 快捷方式（快捷栏）基础打开方式：true=小窗，false=全屏（默认）。长悬停翻转取反。 */
    const val SHORTCUT_DEFAULT_FREEFORM = "shortcutDefaultFreeform"

    /** 悬停翻转判定时间（ms）：自选中项高亮起计时，到时翻转成立（独立可调，与呼出 dwell 无关）。 */
    const val HOVER_MODE_SWITCH_MS = "hoverModeSwitchMs"

    /** 命中后的动作档：取值见下方 FREEFORM_BLANK_TAP_MODE_*；默认 mini（缩小/最小化）。
     *  为何默认 mini：mini 三代同名同签名（`fromFreeformToMini(I)V`）最可移植，且语义是
     *  "挂起"而不是"关掉"；close 在 OS2 没有单任务关闭 API，会退化成 minimizeTask（=退出小窗）。 */
    const val FREEFORM_BLANK_TAP_MODE = "freeformBlankTapMode"
    const val FREEFORM_BLANK_TAP_MODE_MINI = "mini"
    const val FREEFORM_BLANK_TAP_MODE_CLOSE = "close"
    /** 图标档（2026-10-18）：缩成**钉在屏幕边缘的应用图标**（ROM 的 pinAllFreeForm）——
     *  与 mini 档（缩成边缘小窗挂起）是两个不同的 ROM 状态（isInPinMode vs isMiniState）。 */
    const val FREEFORM_BLANK_TAP_MODE_PIN = "pin"

    /** 小窗状态广播（**ROM 的**契约，不是我们自己的——三代 SystemUI 都监听它）。
     *  用途：动作降级路径——没有"关闭单个小窗"API 的 ROM（OS2）用 `state=toHome` 触发
     *  `allFreeformFromFreeformToMini()`（≈缩小全部小窗）。实测三代均可用
     *  （OS3/OS4 由 `MiuiFreeformModeSettingsObserver` 动态注册；OS2 是
     *  `MiuiFreeformModeObserver.FreeFormBroadcastReceiver`）。 */
    const val FREEFORM_STATE_ACTION = "com.miui.fullscreen_state_change"
    const val FREEFORM_STATE_EXTRA = "state"
    const val FREEFORM_STATE_TO_HOME = "toHome"

    // ===== 系统表面状态（2026-12-06，OS3/launcher 路径）=====
    /** SystemUI → launcher：QS/通知栏/锁屏/bouncer 是否正压在顶层。
     *
     *  为什么需要：OS3 竖屏扇形由 **launcher** 的 `EdgeGestureHook` 触发，而读 shade 状态的
     *  反射实现只在 SystemUI 进程可用（Dagger → NotificationShadeWindowController）。launcher
     *  拿不到就在 QS 上照样弹扇（真机 2026-12-06 确认）。
     *  SystemUI 每 2s 轮询一次状态：变化即发；`blocked=true` 期间额外发心跳（接收方有 TTL，
     *  不刷就会过期放行）。OS4 走 [com.lsp.hypersidebar.hook.SystemUiInputSpy] 自己的同步闸，
     *  不依赖本通道。 */
    const val SYSTEM_SURFACE_STATE = "com.lsp.hypersidebar.SYSTEM_SURFACE_STATE"
    const val SYSTEM_SURFACE_EXTRA_BLOCKED = "blocked"
    /** launcher → SystemUI：主动问一次当前状态（有序广播，resultData = "1"/"0"/""）。
     *
     *  为什么需要：只靠 2s 轮询时，"下拉面板后立刻侧滑"会撞上还停在 `blocked=false` 的
     *  旧值 ⇒ 扇形先出来、下一次轮询再被收掉（真机 2026-12-06 反馈的闪一下）。手势 DOWN
     *  时补一次查询，等到 dwell 成立（≥250ms）时答案早已回来。 */
    const val SYSTEM_SURFACE_QUERY = "com.lsp.hypersidebar.action.SURFACE_QUERY"

    // ===== B 路线跨进程通道（sys spy ⇄ :ui 状态机，2026-10-05）=====
    /** spy→:ui 带内手势事件转发（每事件一播，MotionEvent 直塞 extra） */
    const val SPY_STREAM_ACTION = "com.lsp.hypersidebar.action.SPY_GESTURE_EVENT"
    /** :ui→sys 抢占指令（2026-10-13 起**只服务底角线**：底角 SHOW → 五要素匹配才 pilfer） */
    const val SPY_PILFER_ACTION = "com.lsp.hypersidebar.action.SPY_GESTURE_PILFER"
    /** 转发 extra：MotionEvent 本体（framework Parcelable） */
    const val SPY_EXTRA_EVENT = "ev"
    /** 转发 extra：横竖屏（转发方计算，:ui 免依赖 View） */
    const val SPY_EXTRA_LANDSCAPE = "land"
    /** 转发 extra：流区域（转发方在 DOWN 处判定，单源；:ui 据此路由条上/底角状态机） */
    const val SPY_EXTRA_ZONE = "zone"
    /** zone 值：侧带触发带（条上停顿状态机，os4-trigger-final-plan §7） */
    const val SPY_ZONE_STRIP = 0
    /** zone 值：底角三角（CornerTrigger 反向接管，os4-trigger-final-plan §14） */
    const val SPY_ZONE_CORNER = 1
    /** 抢占/转发 extra：手势五要素（downTime/deviceId/source/edgeFlags/pointerId）+令牌 */
    const val SPY_EXTRA_DOWN_TIME = "downTime"
    const val SPY_EXTRA_DEVICE_ID = "deviceId"
    const val SPY_EXTRA_SOURCE = "source"
    const val SPY_EXTRA_EDGE_FLAGS = "edgeFlags"
    const val SPY_EXTRA_POINTER_ID = "pointerId"
    /** 底角流专用：SystemUI 侧已自行判定并 pilfer（:ui 收到即**不要**再发抢占指令，
     *  否则只会打出 identity mismatch 噪声——2a 同进程 pilfer 已经抢先）。 */
    const val SPY_EXTRA_SYS_PILFERED = "sysPilfered"

    /** 底角斜滑扇形独立样式（N1，仅竖屏）：默认值=竖屏布局值，故开箱与竖屏效果一致、可独立微调。 */
    const val CORNER_ICON_SIZE = "cornerIconSize"
    const val CORNER_INNER_RADIUS = "cornerInnerRadius"
    const val CORNER_OUTER_RADIUS = "cornerOuterRadius"
    const val CORNER_MAX_APPS_OUTER = "cornerMaxAppsOuter"
    const val CORNER_MAX_APPS_INNER = "cornerMaxAppsInner"

    /** 板材质浓度（0~0.70）：统一驱动 miuix 板材质的「主题混色 + Screen 提亮 + 噪点抖动」，
     *  0=只剩弧线与图标。键名沿用旧雾化键，保用户已调数值 */
    const val FAN_FOG_INTENSITY = "fanFogIntensity"
    /** 呼出扇形时全屏压暗开关（Compose scrim 24% 黑，与菜单同步淡入） */
    const val FAN_DIM_ENABLED = "fanDimEnabled"
    /** 背景模糊来源（0915 Route D 定稿：单项下拉，取代旧三开关）。
     *  取值见下方 FAN_BLUR_SOURCE_*；acrylic = 不取背后内容，板自身即材质（默认档） */
    const val FAN_BLUR_SOURCE = "fanBlurSource"
    /**
     * 亚克力：不取背后内容、也不透出背后画面——板自身就是材质（主题混色 + 提亮 + 颗粒），
     * 深浅由「材质浓度」决定。这是默认档，也是旧 `auto`/`off` 的合并去处
     *（旧 `off` 与亚克力在本包里本就是同一条渲染路径）。
     */
    const val FAN_BLUR_SOURCE_ACRYLIC = "acrylic"
    /** 采样壁纸：取壁纸位图当 backdrop，miuix 板材质完整生效（暗色主题下会被混色拉回主题色域）。 */
    const val FAN_BLUR_SOURCE_WALLPAPER = "wallpaper"
    /**
     * 透明：不取背后内容、也不加板材质，只剩弧线与图标（原有的「系统裁剪模糊」已退役——
     * AOSP 背景模糊区域恒等于窗口矩形，与楔形板形必然打架，一个圆角大矩形不可接受；
     * 旧 key `dialog` 因此落到默认档）
     */
    const val FAN_BLUR_SOURCE_TRANSPARENT = "transparent"

    const val CUSTOM_APPS = "customApps"
    // 已选固定应用的拖动排序（JSON 数组字符串，仅含已选包名；StringSet 不保序，
    // 扇形/面板按此键排序，缺失项排尾部）
    const val CUSTOM_APPS_ORDER = "customAppsOrder"
    const val SHORTCUT_ACTIONS = "shortcut_actions"   // 用户快捷方式 JSON（权威 key）

    /** 用户资产键（丢失需用户重设）：写走同步 commit；空集走 remove+回填两段（见 SettingsRepository.commitUserAsset）。 */
    val USER_ASSET_KEYS = setOf(CUSTOM_APPS, CUSTOM_APPS_ORDER, SHORTCUT_ACTIONS)

    /** 配置恢复通道（ConfigRestoreReceiver）：请求 action 与 extras（2026-10-19 数据事故后新增）。 */
    const val ACTION_CONFIG_RESTORE = "io.github.mikudayoooooooo.hypersidebar.ACTION_CONFIG_RESTORE"
    const val RESTORE_EXTRA_KEY = "restoreKey"
    const val RESTORE_EXTRA_VALUE = "restoreValue"
    const val RESTORE_EXTRA_PATH = "restoreValuePath"

    /** 穿透失效自动降级状态（1C：:ui 写入，设置页读出标注；非用户设置） */
    const val PASSTHROUGH_DEGRADED = "passthroughDegraded"

    /** 熔断状态（1C 轮二）：按进程分键——一端重启只清自己的键，另一端状态不被误清 */
    const val CIRCUIT_OPEN_HOME = "circuitOpen.home"
    const val CIRCUIT_OPEN_UI = "circuitOpen.ui"

    /** 设置页"手动重试"时间戳：hook 侧比较 resetAt > 本端熔断时刻即解除 */
    const val CIRCUIT_RESET_AT = "circuitResetAt"

    /** 调试开关：模拟 :ui 执行端失联（熔断链路验证用；:ui 自然死亡窗口太短无法实测） */
    const val DEBUG_RELAY_BLACKHOLE = "debugRelayBlackhole"

    /** 运行时调试开关：逐手势高频明细日志（g#N/s#N 系列；默认关、release 可开，§11.2）。
     *  赋值链=各进程 hook init 读一次 + ConfigSync.applySync 随全量配置刷新 */
    const val DEBUG_VERBOSE_LOGS = "debugVerboseLogs"

    // ===== 结构化锚点解析（adapt/anchor-resolver）：L2 结构扫描总闸 =====
    /**
     * L2（DexKit 结构扫描）总闸，默认开。置 false 即**免重新构建**退回 L0/L1 快路径
     * （候选名 + 反射指纹校验）：宿主里 native 出问题时可远程关闭，代价是丢失"名字漂移自愈"能力。
     */
    const val ANCHOR_STRUCTURAL_SCAN = "anchorStructuralScan"

    // ===== 运行日志拉取通道（迭代六 §11.2）：模块 App 请求 hook 进程回传 HLog 环形缓冲 =====
    // 与 manifest 快捷方式桥同模式（REQUEST 广播 → 各进程回 REPLY；模块 App 前台=活进程必收）
    const val LOG_DUMP_REQUEST = "com.lsp.hypersidebar.action.LOG_DUMP_REQUEST"
    const val LOG_DUMP_REPLY = "com.lsp.hypersidebar.action.LOG_DUMP_REPLY"
    /** 回传 extra：进程短名（launcher/ui/app） */
    const val LOG_DUMP_EXTRA_PROC = "proc"
    /** 回传 extra：HLog.dumpJson 产物（JSON 数组字符串） */
    const val LOG_DUMP_EXTRA_LOGS = "logs"
    /** 回传 extra：进程状态快照（CircuitBreaker 等，JSON 对象字符串，可缺省） */
    const val LOG_DUMP_EXTRA_STATUS = "status"
    /** 回传 extra：StatsRecorder 全量聚合 JSON（§11.3，可缺省） */
    const val LOG_DUMP_EXTRA_STATS = "stats"

    // ===== 日志分块回传协议（2026-10-04 P0-2：全量 1000 条 ≈150KB 逼近 binder 1MB
    // 事务上限，且 status/stats 同包时更挤——logs 按 200 条/块拆分多发）=====
    /** 本块序号（0 起） */
    const val LOG_DUMP_EXTRA_CHUNK_SEQ = "chunkSeq"
    /** 总块数（=1 时与旧协议等价，单包直收） */
    const val LOG_DUMP_EXTRA_CHUNK_TOTAL = "chunkTotal"
    /** 轮次 id（请求方生成、回传方原样带回；采集端只认当前轮，防上一轮迟到块串包） */
    const val LOG_DUMP_EXTRA_ROUND = "roundId"
    /** 进程元信息 JSON（entries/dropped/verbose/upMs——判读"没某行"是没发生还是被滚掉） */
    const val LOG_DUMP_EXTRA_META = "meta"

    // ===== :ui → 模块 App 的快捷方式 root 代发通道（§2.4 实测定案） =====
    // :ui（平台签名特权，非 uid 1000）对非 exported 目标 startActivityAsUser 静默假成功且无 su 授权；
    // 模块 App 进程持 root（su am start 可启动非导出组件，编辑页测试已验证）。
    // :ui 预检失败时把完整 ShortcutAction JSON 广播给模块 App 代发。
    const val RELAY_LAUNCH_ACTION = "com.lsp.hypersidebar.action.RELAY_LAUNCH_SHORTCUT"
    const val RELAY_LAUNCH_EXTRA_SHORTCUT = "shortcut"
    const val RELAY_LAUNCH_EXTRA_TOKEN = "token"
    /**
     * 能力位（2026-11-06）：发送方判定 **launcher 的 Java 层桥结构性缺席**（OS4 原生桌面，
     * com.miui.home 无 dex ⇒ startShortcut 代发接收器不存在）。带上后接收端跳过
     * `SHORTCUT_ID_REPLY_TIMEOUT_MS`（3s）的必然超时等待，直接进 root 兜底。
     * 缺省 false = 旧行为（先试桥），OS2/OS3 零变化。
     */
    const val RELAY_LAUNCH_EXTRA_NO_BRIDGE = "noBridge"
    /** root 代发打开方式（同 SHORTCUT_ID_LAUNCH_EXTRA_FREEFORM 口径，Binder Bundle 独立键） */
    const val RELAY_LAUNCH_EXTRA_FREEFORM = "freeform"

    /** root 代发结果回告（模块 App → :ui，失败 toast 前台；内容同时落 LAST_RELAY_RESULT 供自检报告） */
    const val ACTION_RELAY_RESULT = "com.lsp.hypersidebar.action.RELAY_RESULT"
    /** 上次 root 代发结果（模块 App 写 remotePrefs）：trace|label|ok|reason|ts */
    const val LAST_RELAY_RESULT = "lastRelayResult"

    /** 跨进程广播防伪令牌（运行期随机生成，存 remotePrefs，见 util/RelayToken）。
     *  原硬编码常量 RELAY_LAUNCH_TOKEN 已废止——反编译即可读出，等同零校验。 */
    const val RELAY_TOKEN = "relayToken"

    // ===== FAN relay（launcher/AllApps → :ui）extra 键（0912 收口：此前裸字符串三方配对）=====
    // 注意 FAN_EXTRA_SHORTCUT/FAN_EXTRA_PKG 与 RELAY_LAUNCH_EXTRA_SHORTCUT/
    // SHORTCUT_ID_LAUNCH_EXTRA_PKG 值相同纯属两个通道取了同一个词——语义不同，勿合并常量
    const val FAN_EXTRA_PKG = "pkg"
    /** 双开应用启动身份；缺省 user 0，只允许 0/999（wire 格式见 AppKey）。 */
    const val FAN_EXTRA_USER_ID = "userId"
    /** ROM 游戏加速器跨用户启动契约；仅 user 999 的目标 Intent 携带。 */
    const val LAUNCH_EXTRA_AUTH_TO_CALL_XSPACE = "android.intent.extra.auth_to_call_xspace"
    const val FAN_EXTRA_ALL_APPS = "allApps"
    const val FAN_EXTRA_SHORTCUT = "shortcut"
    const val FAN_EXTRA_OPEN_PANEL = "openPanel"
    /** 呼出扇形时的前台应用（C3 source 穿线；缺省=未知，:ui 侧不记上下文） */
    const val FAN_EXTRA_SOURCE = "source"
    /** 打开方式（悬停翻转后解析出的有效模式随 relay 穿线；缺省=true=既有小窗口径） */
    const val FAN_EXTRA_FREEFORM_MODE = "freeformMode"

    // ===== root 代发结果回告（模块 App → :ui）extra 键（ShortcutRelayReceiver 写、FreeformRelayHook 读）=====
    const val RELAY_RESULT_EXTRA_OK = "ok"
    const val RELAY_RESULT_EXTRA_LABEL = "label"
    const val RELAY_RESULT_EXTRA_REASON = "reason"

    // ===== 解冻 relay（:ui → 模块 App Messenger）data 键（UnfreezeBridge 写、UnfreezeRelayService 读）=====
    const val UNFREEZE_EXTRA_PKG = "pkg"
    const val UNFREEZE_EXTRA_TOKEN = "token"

    /** 配置拉取应答（模块 App → hook 宿主 Messenger）data 键（ConfigPullService 写、ConfigPullBridge 读） */
    const val CONFIG_PULL_EXTRA_MAP = "map"

    // ===== 条件式推荐上下文记录（2026-10-24 计划 §A3）=====
    /** Settings.Secure 自建键：source→target→时间戳（7 天窗）。:ui 单写
     *  （WRITE_SECURE_SETTINGS 平台签名特权），全进程只读。扁平命名空间 hsb_ 前缀
     *  防撞（与 persist.hsb.* 属性约定对齐）。禁入 ConfigSync（运行时记录非配置）。 */
    const val SECURE_CONTEXT_LAUNCH_LOG = "hsb_context_launch_log"

    // ===== manifest 快捷方式 launcher 桥（批次 3）=====
    // 背景（2026-09-05 实锤）：LauncherApps.getShortcuts 对非默认桌面应用抛
    // SecurityException（Caller can't access shortcut information）——模块 App 无法直查。
    // 而 hook 的 com.miui.home 恰是默认桌面（有 shortcut 访问权）→ 请求/应答桥：
    // 设置页发 REQUEST，launcher 进程 hook 接收器查询后把 JSON 清单应答给模块 App。
    const val MANIFEST_SHORTCUTS_REQUEST = "com.lsp.hypersidebar.action.MANIFEST_SHORTCUTS_REQUEST"
    const val MANIFEST_SHORTCUTS_REPLY = "com.lsp.hypersidebar.action.MANIFEST_SHORTCUTS_REPLY"
    const val MANIFEST_SHORTCUTS_EXTRA = "list"

    // 快捷方式 :ui 直查（2026-10-25 免 root 化）：OS4 桌面无 Java ⇒ launcher 桥结构性缺席，
    // 清单此前只能 su 反查（ShortcutRootCatalog）。:ui（uid 1000，system_app 域已实证）能否
    // 过 LauncherApps 的"默认桌面"检查是唯一变数——查询端（FreeformRelayHook）成败各打一行
    // 判词日志；成功则按 MANIFEST_SHORTCUTS_REPLY 同款 JSON 回带（复用 ShortcutRelayReceiver
    // → ManifestShortcutsBridge.onReply 整条管线，模块侧零改动）。无 extra：全量查询。
    const val SHORTCUT_QUERY_UI_ACTION = "com.lsp.hypersidebar.action.SHORTCUT_QUERY_UI"

    // 动态/固定快捷方式代发（2026-09-08）：startShortcut 仅默认桌面可调——launcher 进程
    // 桥代发（EdgeGestureHook 内 LauncherApps.startShortcut），有序广播回执 resultCode 1/0。
    // 调用方=模块 App（编辑页测试）与 :ui（fan 点击），令牌沿用 RELAY_LAUNCH_EXTRA_TOKEN
    const val SHORTCUT_ID_LAUNCH_REQUEST = "com.lsp.hypersidebar.action.SHORTCUT_ID_LAUNCH"
    const val SHORTCUT_ID_LAUNCH_EXTRA_PKG = "pkg"
    const val SHORTCUT_ID_LAUNCH_EXTRA_ID = "sid"
    /** 代发打开方式：true=小窗（:ui 已取好的 ActivityOptions bundle 随本广播透传） */
    const val SHORTCUT_ID_LAUNCH_EXTRA_FREEFORM = "freeform"
    const val SHORTCUT_ID_LAUNCH_EXTRA_OPTIONS = "optionsBundle"
    /** 代发目标=hook 宿主（默认桌面进程） */
    const val SHORTCUT_ID_LAUNCH_TARGET = HostPackages.HOME

    // ===== QS 磁贴 SystemUI 直点桥（批次 3，SystemUiHook）=====
    // click-tile 门禁在 CommandQueue 回调层（控制中心样式早退），QSTile.click 无约束——
    // 有序广播进 SystemUI 进程按 spec 从数据层直点；resultCode 1=已点击 0=未就绪/未找到
    const val QS_TILE_CLICK_ACTION = "com.lsp.hypersidebar.action.QS_TILE_CLICK"
    const val QS_TILE_CLICK_EXTRA = "cn"
    /** 预热模式标记（2026-09-07 fan 呼出预热制）：true=SystemUI 侧只 prime 绑定/listening/
     *  豁免、不投递点击（fan 呼出时 FanPrewarmer 发出），点击本身仍由用户触发 */
    const val QS_TILE_PREBIND_EXTRA = "prebind"

    // ===== 下拉菜单栏磁贴清单（2026-12-15，SystemUI 侧读取）=====
    // 背景：模块 App（targetSdk 36）直接读 Settings.Secure 的 sysui_qs_tiles 被系统拒绝
    // （真机实测 SecurityException：仅 targetSdk<=33 可读）⇒ 清单由 SystemUI 进程的
    // 有序广播回带（令牌校验同点击桥），JSON 字段见 util/QsTileSpecs。
    const val QS_TILE_LIST_ACTION = "com.lsp.hypersidebar.action.QS_TILE_LIST"
    /** resultExtras 里的清单 JSON：`[{s:spec,l:label}]`（面板顺序） */
    const val QS_TILE_LIST_EXTRA = "tiles"
    /** 清单回执 resultCode：1=已回带 */
    const val QS_TILE_LIST_CODE_OK = 1

    // ===== hook 状态探针（§2.5.4：设置页打开时有序 ping，hook 侧接收器回 resultCode） =====
    // 背景（1C 实测实锤）：hook 进程的 remotePrefs 只读（写抛 "Read only implementation"），
    // 熔断/降级状态经 prefs 回写设置页的旧通路是死路——改为接收器应答时直读进程内状态。
    /** 触发端（com.miui.home）探针 action：EdgeGestureHook 经 Application.attach 注册的接收器应答 */
    const val PROBE_ACTION_HOME = "com.lsp.hypersidebar.action.PROBE_HOME"
    /** SystemUI 探针 action（2026-11-26，issue #18）：SystemUiHook 的接收器应答，
     *  回带 spy 的跨进程事实（两端 uid / 转发计数 / 队列等待）——这条流"发没发出去、
     *  发得对不对"第一次可以被自检直接问出来，不必让用户敲 adb。 */
    const val PROBE_ACTION_SYSTEMUI = "com.lsp.hypersidebar.action.PROBE_SYSTEMUI"
    /** 探针标记 extra：:ui 侧 FreeformRelayHook 收到后短路在一切动作分支之前（只应答不执行） */
    const val PROBE_EXTRA = "probe"

    /**
     * 探针 resultExtras 里的状态载荷键（2026-11-26，issue #18 免 adb 取证）。
     *
     * 格式：`k=v;k=v`（无嵌套、无引号、值内不含分号/等号）。约定各进程只填自己知道的项，
     * 读端按需取，缺项即"该进程没跑这版代码"——这本身就是排障信息（陈旧 dex 判据）。
     */
    const val PROBE_EXTRA_STATUS = "status"

    /** 探针 resultCode：无应答（进程死/接收器未注册/宿主 hook 未初始化） */
    const val PROBE_CODE_DEAD = 0
    const val PROBE_CODE_OK = 1
    /** 仅 :ui（穿透失效自动降级） */
    const val PROBE_CODE_DEGRADED = 2
    const val PROBE_CODE_CIRCUIT = 3
    /** 双端（推荐数据源死亡停摆，迭代四 §1.3）：扇形已停用、hook 让位原生，重启恢复 */
    const val PROBE_CODE_DATA_DEAD = 4
    /** 仅 :ui（自检报告令牌握手，2026-09-05）：probe 附带发送端令牌且校验不通过——
     *  区分 ":ui 进程死" 与 ":ui 活但持有旧令牌快照拒收" 这对同症（都表现为 relay dead） */
    const val PROBE_CODE_TOKEN_MISMATCH = 5

    // ===== 统一准入清单（设置页/AllApps/扇形共享，设置页 ← :ui 有序广播） =====
    // 清单项是 AppKey.wire：user 0 为裸包名，双开为 pkg,,user999。模块进程被
    // hidden API blocklist 拒绝，只能向 :ui（特权宿主）要；无应答时读缓存或
    /* 旧方案记录（已废弃，2026-12-17）：只能向 :ui（特权宿主）要。模块侧自建落库缓存，
    // :ui 死时读"之前的"，首次且无应答才回退 PM 全列表。 */
    // ROM user 0 降级快照，不回退 PM 全列表。
    /** 设置页 → :ui 的准入列表请求 action（有序广播，resultExtras 回带） */
    const val ACTION_REQUEST_SUGGESTIONS = "com.lsp.hypersidebar.action.REQUEST_SUGGESTIONS"
    /** 统一清单三态回执：失败/有清单/合法空清单。 */
    const val SUGGESTION_CODE_DEAD = 0
    const val SUGGESTION_CODE_OK = 1
    const val SUGGESTION_CODE_EMPTY = 2
    /** 回带 extra：StringArrayList<AppKey.wire>（与 AllAppsActivity.EXTRA_SUGGESTIONS 同语义） */
    const val EXTRA_SUGGESTION_LIST = "suggestions"
    /** 统一清单 C 的 JSON 数组缓存；模块写 remotePrefs，经 ConfigSync 推给 hook 进程。 */
    const val CACHED_SUGGESTIONS = "cachedSuggestions"
    /** 模块本地 label 镜像键（AppMetaCache 落盘快照，JSON 对象 pkg→label，冷启动组装免逐包 PM binder） */
    const val CACHED_LABELS = "cachedLabels"
    /** 模块本地分区分组键（label→首字母，JSON 对象；避免冷进程反复跑 ICU 转写） */
    const val CACHED_SECTION_LETTERS = "cachedSectionLetters"
}

// channelMode（EDGE/HANDLE）已废弃（1B：EDGE 为唯一产品形态，HANDLE 遗留调试通道代码
// 一并移除）；activeZone 已废弃（运行时唯一用途是 1A 拆除的距离门控——正是"完全没有
// 选中反馈"的根因，选中语义由死区/内外取消区派生即可）。旧 key 残留在 prefs 文件中无害。

/**
 * hook 宿主包名与进程名（0912 审查收口）：此前 ~20 处裸字面量散落在广播寻址/
 * uid ACL/进程判定里，此处为唯一来源，改宿主名/加宿主只改这里。
 */
object HostPackages {
    /** 执行端宿主：fan 直启 / root 代发请求方 / QS 磁贴点击接收方（:ui 进程） */
    const val UI_HOST = "com.miui.securitycenter"
    /** 触发端宿主：边缘手势 + manifest 清单桥 + startShortcut 代发（默认桌面） */
    const val HOME = "com.miui.home"
    /** QS 磁贴数据层直点桥宿主（主进程） */
    const val SYSTEM_UI = "com.android.systemui"
    /** 执行端子进程名后缀（XposedInit 进程判定 / HLog 短名判定共用） */
    const val UI_PROCESS_SUFFIX = ":ui"
}

/** prefs 文件名（0912 审查收口）：跨进程/跨文件共用名的唯一来源。 */
object PrefsFiles {
    /** LSPosed remotePrefs——wire 契约：XposedInit 与 RemotePrefsBridge 必须同源，
     *  写错=hook 进程读到另一份空配置（模块静默失联级） */
    const val REMOTE = "hyperSidebar"
    /** 模块 App 本地 prefs（AllApps fallback + label 镜像 + manifest 快捷方式缓存） */
    const val APP_LOCAL = "hyperSidebar_prefs"
    /** hook 进程推荐列表落盘（DataLoader） */
    const val DATA = "hyperSidebar_data"
    /** 使用数据落盘（StatsRecorder，各 hook 进程本地） */
    const val STATS = "hyperSidebar_stats"
}

/** 跨进程系统属性名（native/宿主/模块 App 三方共用；只搬字面量，值一个都不改）。
 *  `persist.hsb.*` 不在此处——它们在各自的 bridge 对象里（与 native `#define` 镜像配对）。 */
object PropNames {
    const val CORNER_SYSJUDGE = "debug.hsb.corner.sysjudge"
    const val TAKEOVER = "debug.hsb.takeover"
    const val BGPROBE = "debug.hsb.bgprobe"
    const val B0_VISIBLE = "debug.hsb.b0.visible"
    const val NATIVE_STRICT = "debug.hsb.native.strict"
    /** 系统手势门总闸（默认开；'0' = 退回"自判即呼出"，诊断用，见 TurboLayout.sysGateEnabled）。 */
    const val STRIP_SYSGATE = "debug.hsb.strip.sysgate"
    const val NATIVE_HOOK = "debug.hsb.native.hook"

    /**
     * 角滑"要不要 pilfer"开关（2026-11-09 定案：**默认关**，只有显式 `1` 才回到旧行为）。
     *
     * 实证动机：`:ui` 一在 SHOW 时发 pilfer，8602 立刻回
     * `HomeEventDispatchHelper request_redirect: from=home_not_pilfered`
     * 并把监视器流收掉（`sys-corner … NO_MOVE`，扇形随即 CANCEL 消失）。
     * 不发 pilfer 时同一条手势：`dur=1500ms moves=180 fwd=88`，拖选 `sel change` 后
     * `UP commit` 正常启动应用，且**没有任何 request_redirect**；独占仍由 native 的
     * `should_handle_event` 抑制（`action SUPPRESS … rv=1->0`）保证。
     */
    const val CORNER_PILFER = "debug.hsb.corner.pilfer"
    val EVOKE_PROPS = arrayOf(
        "debug.hsb.evoke", "sys.hsb.evoke", "vendor.hsb.evoke",
        "persist.sys.hsb.evoke", "persist.hsb.evoke",
    )
}

/** 布局与交互参数默认值（竖屏/横屏独立），与 PRD 参数表对齐。 */
object LayoutDefaults {
    // 0922 用户定档：三形态图标统一 32dp。只影响新装与关于页「恢复默认值」，已落盘配置不动
    const val ICON_SIZE = 32f
    const val INNER_RADIUS = 110f       // 实测轮六：150→110（双圈过大）
    const val OUTER_RADIUS_MAX = 160f   // 0922：150→160（32dp 图标下外圈容得下 9 个）
    const val MAX_APPS_OUTER = 9
    const val MAX_APPS_INNER = 6

    const val LANDSCAPE_ICON_SIZE = 32f
    const val LANDSCAPE_MAX_APPS_OUTER = 6
    const val LANDSCAPE_MAX_APPS_INNER = 5
    const val LANDSCAPE_INNER_RADIUS = 130f   // 0922：110→130
    const val LANDSCAPE_OUTER_RADIUS = 180f   // 0922：150→180

    const val QUICK_ICON_SIZE = 36f

    const val DEAD_ZONE = 12f
    const val TRIGGER_DWELL_MS = 250

    /**
     * 条件式推荐加权参数（2026-10-24 计划 §A1 定案，非用户设置项——不进 layoutKeys、
     * 不暴露设置页）：boost = weight × min(当前来源→目标的 7 天启动次数, cap)。
     * 30 ≈ 3 次原生小窗启动的权重（ROM 侧 timestamps.size()×10，三代实证），一对来源
     * 启动即可把目标顶过普通使用频次（launchCount 本身是近一周窗口，同窗叠加语义干净）。
     */
    const val REC_CTX_WEIGHT = 30
    const val REC_CTX_CAP = 5

    /** 底角斜滑触发默认开关（N1）：默认关，用户显式开启后才接管底角手势。 */
    const val CORNER_SWIPE_ENABLED = false

    /** 常驻扇形默认开关：默认关=现状交互（未预选松手立即收起）。 */
    const val FAN_PERSISTENT_ON_RELEASE = false

    /** 小窗「点击空白处」默认值（2026-10-16）：开关默认关（opt-in，不改系统既有行为）；
     *  动作默认 mini（缩小/挂起）——三代同名同签名，比 close 可移植，语义也不是"关掉"。 */
    const val FREEFORM_BLANK_TAP_ENABLED = false
    const val FREEFORM_BLANK_TAP_MODE_DEFAULT = PrefKeys.FREEFORM_BLANK_TAP_MODE_MINI

    /** 悬停切换打开方式默认值：总开关关（opt-in）；子开关默认 = 旧行为（应用小窗、快捷全屏）。 */
    const val HOVER_MODE_SWITCH_ENABLED = false
    const val APP_DEFAULT_FREEFORM = true
    const val SHORTCUT_DEFAULT_FREEFORM = false
    /** 悬停翻转默认 500ms（issue #19 建议值）；滑条量程单一来源，UI 禁止内联。 */
    const val HOVER_MODE_SWITCH_MS = 500
    const val HOVER_MODE_SWITCH_MIN_MS = 250
    const val HOVER_MODE_SWITCH_MAX_MS = 2000
    const val HOVER_MODE_SWITCH_STEP_MS = 50

    /**
     * 非点选态拖选启动停顿（ms，固定阈值不暴露设置项）：当前高亮项需连续停留够久，
     * 松手才启动应用/快捷项；点选态（呼出后常驻 / 组弹层）豁免，始终点按即开。
     * 2026-12-28：修 OS4 侧边中带快速扫过即误开应用。
     */
    const val SELECT_COMMIT_DWELL_MS = 80

    /** 动作档取值顺序 = 设置页下拉的下标映射（**不得在 UI 里内联**该顺序）。 */
    val FREEFORM_BLANK_TAP_MODE_VALUES = listOf(
        PrefKeys.FREEFORM_BLANK_TAP_MODE_MINI,
        PrefKeys.FREEFORM_BLANK_TAP_MODE_PIN,
        PrefKeys.FREEFORM_BLANK_TAP_MODE_CLOSE
    )

    /** 底角斜滑扇形样式默认值：图标沿用竖屏（32dp），半径与数量独立定档（仿 Flyme 大半径
     *  四分之一弧，双环 13 图标不挤在小弧上）。0922 起数量不再跟竖屏联动。
     *  可在底角布局 sheet 独立微调。 */
    const val CORNER_ICON_SIZE = ICON_SIZE

    const val CORNER_INNER_RADIUS = 216f   // 0922：270→216（恰为外圈 80% 上限）
    const val CORNER_OUTER_RADIUS = 270f   // 0922：380→270
    const val CORNER_MAX_APPS_OUTER = 8
    const val CORNER_MAX_APPS_INNER = 5

    /* 底角触发参数（角窗宽度 / 角度锥 / 热区高度）2026-10-16 起不再是设置项：实测证明它们
     * 不是瓶颈（系统在自己的热区之外照样 pilfer 抢流），滑条已删，常量搬到 hook 侧
     * GestureThresholds（OS2/3 同源同值）。这里不要再放一份，避免两处漂移。 */

    /** B 路线停顿触发带（默认参数，2026-10-13 起不再设置项化——用户 m03028 删滑条）：
     *  带=[(H−H×33%)×50%, 同值+H×33%] = 现役 [H/3, 2H/3]；半宽 32dp=官方条宽。
     *  消费方=SystemUiInputSpy（spy 命中判定）+ CornerGeomBridge（推 native 几何）——单源。 */
    const val BAND_HEIGHT_PERCENT = 33
    const val BAND_POSITION_PERCENT = 50
    const val BAND_WIDTH_DP = 32

    // ===== 滑条量程契约（0913 用户拍板：量程/步进与默认值同源定义，UI 禁止内联数字）=====
    // 2026-10-31：滑动距离滑条已删（用户走查"调到最大也没什么区别"——OS2/3 底角通道本来
    // 就不读该值，OS4 底角用 12dp 常量）。呼出确认线固定为 GestureThresholds.SWIPE_CONFIRM_DP，
    // 底角通道由角锥 CORNER_INWARD_MIN_DP 隐含 ⇒ 这里不再保留量程/钳制函数。

    /** 呼出停顿滑条（ms）：min / max / 步进（D2 定稿档位）。默认值=上方 TRIGGER_DWELL_MS */
    const val TRIGGER_DWELL_MIN_MS = 150
    const val TRIGGER_DWELL_MAX_MS = 350
    const val TRIGGER_DWELL_STEP_MS = 50
    /** 扇形雾化滑条：min / max / 步进。默认值=下方 FAN_FOG_INTENSITY */
    const val FAN_FOG_MIN = 0f
    const val FAN_FOG_MAX = 0.70f
    const val FAN_FOG_STEP = 0.05f

    /**
     * 图标尺寸滑条量程上限：用户"请求"的最大值。**实际可达上限还要受环上弦长约束**
     * （见 LayoutBottomSheet 的动态量程），所以这只是请求上限，不是生效上限。
     */
    const val ICON_SIZE_UI_MAX = 80f

    /**
     * 图标尺寸几何硬下限——与 `FanGeometry.fitIconSize()` 的钳制下限**同源**，禁止内联。
     * 滑条量程下限必须取它而非另写一个更大的值：弦长收缩后的生效尺寸可以低于任何
     * UI 下限（实测外圈 10 个图标时上限仅 31.5dp，曾因滑条下限写死 32dp 而使整条滑条落进死区）。
     */
    const val ICON_SIZE_HARD_MIN = 24f

    // 呼出确认线见 hook/GestureThresholds.SWIPE_CONFIRM_DP（2026-10-31 起唯一来源，
    // 不再有设置项与盘上键；底角通道由角锥 CORNER_INWARD_MIN_DP 隐含）

    // 扇形背景视觉（路线 C）：雾化默认 0.55（弧缘 100% → 锚点 35% 反向渐变，2026-09-06
    // 用户拍板：暗色主题下正向渐变的密度落在屏边不可见区，观感"没区别"）；压暗默认关
    // （opt-in 开关），压暗量固定不做成滑条
    const val FAN_FOG_INTENSITY = 0.55f
    const val FAN_DIM_ENABLED = false
    const val FAN_DIM_AMOUNT = 0.24f

    /**
     * 底角"斜滑独占"默认**开**（2026-10-17 用户拍板）：底角斜滑时让系统（Home/recents）不再同时响应，
     * 只出我们的扇形。关闭后回到"系统与模块同时判"的旧行为。推 `persist.hsb.corner.supp`。
     */
    const val CORNER_SUPPRESS_ENABLED = true

    /** 底角斜滑兜底默认关（2026-10-31 用户拍板）：装完模块不该悄悄改变系统角区手势；
     *  三键导航用户可显式开启，由 SystemUI 输入面接管底角（见 PrefKeys.CORNER_SPY_FALLBACK）。 */
    const val CORNER_SPY_FALLBACK = false

    /**
     * "点空白时吞掉触摸（不穿透）"：**默认开**（2026-10-17 用户要求"点空白不能穿透"）。
     *
     * 安全性靠两条机制保证（都在 `SystemUiInputSpy`）：
     * ① **边收边转**：手势一旦越过"轻点"阈值（位移/时长/多指）立刻把缓冲按序注入并转入**实时转发**
     *    ⇒ 拖动/滚动在原时长内送达，不会像"等抬手整条重放"那样被还原成一次点击；
     * ② **注入被拒即自动关**：`injectInputEvent` 返回 false ⇒ 立刻永久关掉接管（避免整机被吞）。
     * 手动回退：`debug.hsb.takeover=0`（或设置里关掉本开关 + 重启 SystemUI）。
     */
    const val FREEFORM_BLANK_TAP_TAKEOVER = true

    // ===== 板材质（Route D，0915 重构：板材质与「背后像素来源」解耦）=====
    // 板 = miuix textureBlur 单条管线：采样 backdrop（壁纸 / 空）→ 高斯模糊 → 主题混色
    // → Screen 白提亮 → 噪点抖动，按板形（扇形饼∪快捷栏胶囊）裁剪。
    // 浓度滑条（FAN_FOG_INTENSITY）统一驱动「混色+提亮+噪点」，各来源按比例缩放：
    //   · 采样壁纸——有真像素可糊，板要淡，否则闷死模糊
    //   · 系统跨窗模糊 / 后方屏幕模糊——像素在窗口层，板再浓就盖死系统模糊，只出一层淡色保底可见
    //   · 无来源——板自身承担全部材质，浓度直通
    /** 内层模糊半径（px，机械口径）：miuix 0.9.1 起 `textureBlur.blurRadius` 改按 dp 解释
     *  （内部自动 ×density）。此常量沿用 0.9.0 时代的 px 物理量（120px@440dpi≈43.6dp），
     *  调用处除以 density 还原，保证跨设备观感与旧版一致。AOSP/miuix 文档上限 150dp */
    const val FAN_BOARD_BLUR_RADIUS_PX = 120f

    /**
     * 噪点抗条带系数基数。
     *
     * 2026-10-31：0.0045 → 0.006。miuix 的 `NOISE_GRAIN_THRESHOLD = 0.005` 会让
     * noise ≤ 0.005 的回调走"低噪点硬阈值"分支，而快捷栏胶囊恒走全分辨率噪声 ⇒
     * 浓度≈1.7% 以下时板与胶囊的颗粒路径不同（观感=两端颜色断层）。抬到阈值之上即统一路径。
     */
    const val FAN_BOARD_NOISE_BASE = 0.006f
    /** 噪点系数随浓度的增量（亚克力颗粒感来源） */
    const val FAN_BOARD_NOISE_SCALE = 0.030f
    /** 板底混色浓度缩放：采样壁纸。壁纸常是亮色而主题可能是暗色，不压一层主题色就会得到
     *  一块亮晃晃的板（真机 0915 反馈）——混色即「把背后真像素拉回主题色域」的主要手段 */
    const val FAN_BOARD_VEIL_SCALE_WALLPAPER = 0.80f
    /** 板底混色浓度缩放：无来源——混色即板的底色本身，故远大于前者 */
    const val FAN_BOARD_VEIL_SCALE_PLAIN = 1.30f
    /** 板底混色浓度下限：保证 backdrop 图层恒非空，miuix 混色/噪点管线有像素可依 */
    const val FAN_BOARD_VEIL_MIN = 0.02f
    /** 板底混色浓度上限 */
    const val FAN_BOARD_VEIL_MAX = 0.92f

    // ===== 组竖向弹层（2026-10-31 用户走查后拍板"竖向弹出"）=====
    /** 子项图标相对快捷栏图标的缩放：0.9 让"子项 < 组图标"一眼可见层级，又不至于点到手抖 */
    const val GROUP_POPUP_ICON_SCALE = 0.9f
    /** 子项间距（相对子项图标）：紧一点才像一个整体 */
    const val GROUP_POPUP_GAP_RATIO = 0.15f
    /** 背板内衬（相对子项图标）：背板把子项"包起来"，是层级的主要视觉线索 */
    const val GROUP_POPUP_PAD_RATIO = 0.25f
    /** 入场时长（ms）：与扇形自身 140ms 量级同档，过快看不出"从组图标长出来" */
    const val GROUP_POPUP_ENTER_MS = 160
    /**
     * 悬停展开组的等待（ms）：手指在组图标上停住这么久就展开弹层，**不用松手**
     * （2026-10-31 用户反馈"悬停选中不能展开，需要松手"⇒ 恢复悬停展开）。
     * 取 150 = 旧的悬停门（`QuickExpandMachine` 的 dwell），手感与之一致；
     * 点击（DOWN→UP 极短）仍由松手路径展开，两条路都能出。
     */
    const val GROUP_HOVER_OPEN_MS = 150L
    /** 弹层背板圆角（dp）：材质层与描边层共用同一个值。 */
    const val GROUP_POPUP_CORNER_DP = 18f
    /**
     * 弹层背板的**兜底底色** alpha（2026-11-01）：真机上第二次 miuix blur 曾整块不出材质
     * ⇒ 只剩描边，看着像"透明档"。材质层之前垫一层同主题色低 alpha：材质正常时几乎不可见，
     * 材质缺席时仍是一块像样的板，不会再出现"透空"。
     */
    const val GROUP_POPUP_FALLBACK_ALPHA = 0.35f
    /** Screen 白提亮随浓度的缩放：有背后内容（同混色，宁淡勿浓） */
    const val FAN_BOARD_SHEEN_SCALE_BLURRED = 0.06f
    /** Screen 白提亮随浓度的缩放：无来源（板自身即材质） */
    const val FAN_BOARD_SHEEN_SCALE_PLAIN = 0.15f
    /** 亮度补偿（[−1,1]）：只给无来源的板用——自绘底色需要按主题微调；
     *  有背后真像素时不额外提亮/压暗，否则亮壁纸会被推得更亮 */
    const val FAN_BOARD_BRIGHTNESS_DARK = 0.04f
    /** 亮色主题下的亮度补偿（白板易过曝，轻微下压） */
    const val FAN_BOARD_BRIGHTNESS_LIGHT = -0.02f
    /** 采样饱和度增益（玻璃质感） */
    const val FAN_BOARD_SATURATION = 1.15f

    /** 背景模糊来源默认值：亚克力（不取背后内容，板自身即材质；2026-10-25 用户走查后拍板，
     *  原默认是「关闭」，撤掉 auto/behind/off 三档）；
     *  非法取值的回落与「恢复默认」都引用本常量，改默认只改这里 */
    const val FAN_BLUR_SOURCE_DEFAULT = PrefKeys.FAN_BLUR_SOURCE_ACRYLIC

    /** 背景模糊来源下拉的取值顺序——设置页下标 ↔ 契约字符串的唯一映射（UI 禁止内联）。
     *  旧值 auto/behind/off/dialog 不在表内 ⇒ `SettingsRepository.fanBlurSource()` 回落默认档。 */
    val FAN_BLUR_SOURCE_VALUES = listOf(
        PrefKeys.FAN_BLUR_SOURCE_ACRYLIC,
        PrefKeys.FAN_BLUR_SOURCE_WALLPAPER,
        PrefKeys.FAN_BLUR_SOURCE_TRANSPARENT
    )

    /** 所有布局相关键。恢复默认时批量写回。 */
    val layoutKeys = listOf(
        PrefKeys.ICON_SIZE,
        PrefKeys.INNER_RADIUS,
        PrefKeys.OUTER_RADIUS_MAX,
        PrefKeys.MAX_APPS_OUTER,
        PrefKeys.MAX_APPS_INNER,
        PrefKeys.LANDSCAPE_ICON_SIZE,
        PrefKeys.LANDSCAPE_MAX_APPS_OUTER,
        PrefKeys.LANDSCAPE_MAX_APPS_INNER,
        PrefKeys.LANDSCAPE_INNER_RADIUS,
        PrefKeys.LANDSCAPE_OUTER_RADIUS,
        PrefKeys.CORNER_ICON_SIZE,
        PrefKeys.CORNER_INNER_RADIUS,
        PrefKeys.CORNER_OUTER_RADIUS,
        PrefKeys.CORNER_MAX_APPS_OUTER,
        PrefKeys.CORNER_MAX_APPS_INNER,
        PrefKeys.FAN_FOG_INTENSITY,
        PrefKeys.FAN_DIM_ENABLED,
        PrefKeys.FAN_BLUR_SOURCE
    )
}
