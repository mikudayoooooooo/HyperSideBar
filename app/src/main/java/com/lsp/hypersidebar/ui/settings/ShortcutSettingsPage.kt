package com.lsp.hypersidebar.ui.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.lsp.hypersidebar.util.AppIconCache
import com.lsp.hypersidebar.util.IconPng
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

// 快捷方式入口状态机已随 nav3 迁移（§2.1）解散进 SettingsKey 栈：
// 列表（ShortcutList）/ 编辑-添加（ShortcutEdit）/ 选择器（ShortcutPicker）三级
// 见 Screen.kt 与 MainScreen.kt 的 entryProvider。本文件只承载跨文件共享的图标组件。

/**
 * 设置页专用的应用图标组件。与扇形/AllApps 共用进程级 [AppIconCache]（pkg → 128px Bitmap）：
 * 首帧主线程只查缓存（无 binder），miss 才去 IO 线程加载，回滑零成本。
 */
@Composable
internal fun SettingsAppIcon(
    packageName: String,
    appName: String,
    size: Float
) {
    val context = LocalContext.current
    // 空包名（下拉菜单栏内建磁贴）没有应用图标，直接走字首回退，避免无谓的 getApplicationIcon 查询
    var bitmap by remember(packageName) {
        mutableStateOf(if (packageName.isBlank()) null else AppIconCache.peek(packageName))
    }
    LaunchedEffect(packageName) {
        if (packageName.isNotBlank() && bitmap == null) {
            bitmap = AppIconCache.load(context, packageName)
        }
    }
    val bmp = bitmap
    if (bmp != null) {
        Image(
            painter = BitmapPainter(bmp.asImageBitmap()),
            contentDescription = appName,
            modifier = Modifier.size(size.dp)
        )
    } else {
        FallbackSettingsIcon(appName, size)
    }
}

/**
 * 快捷方式图标：优先随存的 base64 PNG（内建 QS 磁贴没有应用包名），否则按包名取应用图标，
 * 都拿不到时由 [SettingsAppIcon] 走字首色块回退。
 */
@Composable
internal fun ShortcutIconView(
    iconPng: String?,
    packageName: String,
    appName: String,
    size: Float
) {
    val bmp = remember(iconPng) { IconPng.decode(iconPng) }
    if (bmp != null) {
        Image(
            painter = BitmapPainter(bmp.asImageBitmap()),
            contentDescription = appName,
            modifier = Modifier.size(size.dp)
        )
    } else {
        SettingsAppIcon(packageName = packageName, appName = appName, size = size)
    }
}

@Composable
private fun FallbackSettingsIcon(appName: String, size: Float) {
    val text = appName.take(1).ifEmpty { "?" }
    val colors = listOf(0xFF5C6BC0, 0xFF26A69A, 0xFFEF5350, 0xFFFF7043, 0xFFAB47BC)
    val colorIndex = remember(appName) { (appName.hashCode() and 0x7FFFFFFF) % colors.size }
    Box(
        modifier = Modifier
            .size(size.dp)
            .clip(RoundedCornerShape((size * 0.25f).dp))
            .background(Color(colors[colorIndex])),
        contentAlignment = androidx.compose.ui.Alignment.Center
    ) {
        Text(
            text = text,
            color = Color.White,
            style = MiuixTheme.textStyles.body1
        )
    }
}
