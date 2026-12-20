package com.lsp.hypersidebar.ui.fan

import android.graphics.drawable.Drawable
import androidx.compose.ui.graphics.Color
import com.lsp.hypersidebar.util.AppKey

/** 深色下选中板透明度：改用 primary 系低透明度，避免亮板在暗底过曝。 */
private const val SELECTION_PLATE_ALPHA_DARK = 0.30f

data class FanAppInfo(
    val packageName: String,
    val appName: String = "",
    val actionHandle: ((android.content.Context) -> Unit)? = null,
    /**
     * 组条目（C7，计划 §B0）：非 null = 快捷组。组本身无 actionHandle（扇形层展开
     * 而非启动）；children 各自带 actionHandle（按单条路径装配——子项启动/统计零特殊化）。
     * packageName = iconPackageName ?: ""（纯图标源：借用图标走 AppIconCache，拼贴时空）。
     */
    val group: List<FanAppInfo>? = null,
    /** 随快捷方式保存的图标（base64 PNG，2026-12-16）：优先于按包名取图标 */
    val iconPng: String? = null,
    /** 追加到末尾，兼容既有位置参数构造；0=主实例，999=XSpace 双开。 */
    val userId: Int = 0
) {
    val isAction: Boolean get() = actionHandle != null
    val key: AppKey get() = AppKey(packageName, userId)
}

data class FanConfig(
    val iconSizeDp: Float = 48f,
    // 快捷栏图标无独立尺寸：恒跟随扇形图标生效尺寸（FanGeometry quickIconSizeDpEff，
    // PRD §9.5"与扇形应用图标大小一致，跟随"）——旧 quickIconSizeDp 字段是死值已删
    val innerRadiusDp: Float = 110f,
    val outerRadiusDp: Float = 150f,
    val defaultSpanAngle: Float = 150f,
    val landscapeSpanAngle: Float = 75f,
    val deadZoneDp: Float = 12f,
    val useDualRing: Boolean = true,
    val minRadiusDp: Float = 60f,
    val maxAppsOuter: Int = 7,
    val maxAppsInner: Int = 4,
    val landscapeIconSizeDp: Float = 48f,
    val landscapeMaxAppsOuter: Int = 5,
    val landscapeMaxAppsInner: Int = 3,
    val landscapeInnerRadiusDp: Float = 110f,
    val landscapeOuterRadiusDp: Float = 150f,
    // 底角斜滑专用样式（N1，仅竖屏）：半径独立放大（仿 Flyme 大半径朝上弧），图标/数量=竖屏值
    val cornerIconSizeDp: Float = 48f,
    val cornerInnerRadiusDp: Float = 270f,
    val cornerOuterRadiusDp: Float = 380f,
    val cornerMaxAppsOuter: Int = 7,
    val cornerMaxAppsInner: Int = 4
)

data class FanThemeColors(
    val primary: Color,
    val onPrimary: Color,
    val primaryContainer: Color,
    val onPrimaryContainer: Color,
    val surface: Color,
    val surfaceContainer: Color,
    val surfaceContainerHigh: Color,
    val onSurface: Color,
    val onSurfaceVariant: Color,
    val outline: Color,
    val background: Color,
    val isDark: Boolean
) {
    /**
     * 选中高亮板填充：浅色 = primaryContainer@0.9；深色下 primaryContainer 仍偏浅，
     * 90% 铺在暗底上就是一块刺眼亮板（2026-11-03 走查"深色不适配"）⇒ 深色改用低透明度 primary。
     */
    val selectionPlateColor: Color
        get() = if (isDark) {
            primary.copy(alpha = SELECTION_PLATE_ALPHA_DARK)
        } else {
            primaryContainer.copy(alpha = FanVisuals.SELECTION_PLATE_ALPHA)
        }

    companion object {
        fun default(isDark: Boolean = false): FanThemeColors = FanThemeColors(
            primary = Color(0xFF3482FF),
            onPrimary = Color.White,
            primaryContainer = Color(0xFFEAF2FF),
            onPrimaryContainer = Color(0xFF3482FF),
            surface = if (isDark) Color(0xFF000000) else Color(0xFFF7F7F7),
            surfaceContainer = if (isDark) Color(0xFF242424) else Color.White,
            surfaceContainerHigh = if (isDark) Color(0xFF2D2D2D) else Color(0xFFE8E8E8),
            onSurface = if (isDark) Color(0xFFF2F2F2) else Color.Black,
            onSurfaceVariant = if (isDark) Color(0xFF737373) else Color(0xFF959595),
            outline = if (isDark) Color(0xFF404040) else Color(0xFFD9D9D9),
            background = if (isDark) Color(0xFF242424) else Color.White,
            isDark = isDark
        )
    }
}

internal data class AppIcon(
    val app: FanAppInfo,
    val drawable: Drawable?,
    val fallbackColor: Int
)
