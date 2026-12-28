package com.lsp.hypersidebar.util

/**
 * 打开方式（小窗/全屏）解析的纯策略（可 JVM 单测，不依赖 Android 运行时）。
 *
 * 功能形态（2026-12-23 拍板，见 issue #19）：一个总开关下设两个子开关——
 * - 应用（扇形环）：子开关基础模式默认**小窗**，历史行为（总开关关）也是小窗；
 * - 快捷方式（快捷栏）：子开关基础模式默认**全屏**，历史行为（总开关关）也是全屏。
 * 总开关开启时，选中项在图标上停留超过设定时间（[PrefKeys.HOVER_MODE_SWITCH_MS]）后松开，
 * 改用与子开关基础模式相反的方式打开；停留不足则用基础模式。总开关关时子开关不生效，
 * 一律走历史行为。
 */
object LaunchModePolicy {

    /**
     * 可尝试小窗的快捷方式类型：活动类三类 + 动态/固定快捷方式。
     * - [ShortcutKind.ACTIVITY]：显式 Activity；
     * - [ShortcutKind.COMPONENT]：编辑期未定类型，运行时探测为 Activity 才走活动管线；
     * - [ShortcutKind.INTENT_URI]：解析到 Activity 才走活动管线；
     * - [ShortcutKind.SHORTCUT_ID]：微信扫一扫/收付款、支付宝扫一扫等动态快捷方式——
     *   intent 本身仍不可见，但目标 Activity（微信 LauncherUI、支付宝
     *   ShortcutsLauncherActivity）可由 ShortcutInfo 的 activity 字段得到；OS2/3 经
     *   launcher 桥把 options bundle 传给 `LauncherApps.startShortcut`（服务端透传已离线坐实），
     *   OS4 经 root 反查——两者到 `:ui` 侧都用同一个 pkg 取 options。
     * 其余类型不进小窗分支：
     * - [ShortcutKind.SERVICE] / [ShortcutKind.QS_TILE] / [ShortcutKind.TOOLBOX] 结构性无界面；
     * - [ShortcutKind.GROUP] 不单独启动，子项各自判定。
     */
    fun canAttemptFreeform(kind: ShortcutKind): Boolean = when (kind) {
        ShortcutKind.ACTIVITY, ShortcutKind.COMPONENT, ShortcutKind.INTENT_URI,
        ShortcutKind.SHORTCUT_ID -> true
        else -> false
    }

    /**
     * 解析本次打开的有效模式（true=小窗，false=全屏）。
     *
     * @param masterEnabled 悬停切换总开关
     * @param subDefaultFreeform 对应类别子开关的基础模式（true=小窗）
     * @param legacyFreeform 总开关关时的历史行为（应用=true、快捷方式=false）
     * @param flipped 本次选中是否已被悬停翻转（停留达阈值且未换项）
     */
    fun effectiveFreeform(
        masterEnabled: Boolean,
        subDefaultFreeform: Boolean,
        legacyFreeform: Boolean,
        flipped: Boolean
    ): Boolean = if (!masterEnabled) {
        legacyFreeform
    } else if (flipped) {
        !subDefaultFreeform
    } else {
        subDefaultFreeform
    }
}
