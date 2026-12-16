package com.lsp.hypersidebar.util

import org.json.JSONArray

/** 下拉菜单栏中的一条磁贴（spec 为 SystemUI 原始标识，label 可能为空串；iconPng 为 base64 PNG）。 */
data class QsPanelTile(
    val spec: String,
    val label: String,
    val iconPng: String? = null
)

/**
 * QS 磁贴 spec 的纯解析/分类逻辑（JVM 可测，不依赖 Android）。
 *
 * 下拉菜单栏返回的 spec 有两种形态（真机 `settings get secure sysui_qs_tiles` 实证）：
 * - `custom(pkg/cls)`：应用 TileService，对应 `CustomTile.toSpec(ComponentName)` 的产物；
 *   类名可能是短名（`.service.X`，`flattenToShortString` 的缩写规则）或完整类名。
 * - 其它 token（`wifi`/`flashlight`/`reduce_brightness`/`custom_SUN` …）：SystemUI 内建磁贴，
 *   没有组件名，只能以裸 spec 走 hook 数据层直点。
 *
 * 另有面板清单末尾的 `edit` 占位项，不是可触发磁贴。
 */
object QsTileSpecs {

    const val CUSTOM_PREFIX = "custom("
    private const val CUSTOM_SUFFIX = ")"
    /** MIUI 面板清单里的「编辑」占位项 */
    const val PLACEHOLDER_EDIT = "edit"

    /** SystemUI 回包 JSON 字段：spec / 标签 / 图标（base64 PNG，可缺省） */
    const val PANEL_JSON_SPEC = "s"
    const val PANEL_JSON_LABEL = "l"
    const val PANEL_JSON_ICON = "i"

    fun isCustomSpec(spec: String): Boolean =
        spec.length > CUSTOM_PREFIX.length + CUSTOM_SUFFIX.length &&
            spec.startsWith(CUSTOM_PREFIX) && spec.endsWith(CUSTOM_SUFFIX)

    fun isPlaceholder(spec: String): Boolean = spec == PLACEHOLDER_EDIT

    /** `custom(pkg/cls)` → `(pkg, 绝对类名)`；不可解析返回 null。 */
    fun parseCustom(spec: String): Pair<String, String>? {
        if (!isCustomSpec(spec)) return null
        val inner = spec.substring(CUSTOM_PREFIX.length, spec.length - CUSTOM_SUFFIX.length)
        val slash = inner.indexOf('/')
        if (slash <= 0 || slash >= inner.length - 1) return null
        val pkg = inner.substring(0, slash)
        val rawCls = inner.substring(slash + 1)
        val cls = if (rawCls.startsWith(".")) pkg + rawCls else rawCls
        if (pkg.isBlank() || cls.isBlank()) return null
        return pkg to cls
    }

    /**
     * QS_TILE 动作的点击目标串：
     * - 有包名 → `pkg/完整类名`（沿用旧协议，hook 端 `ComponentName.unflattenFromString` 可解）；
     * - 无包名（下拉菜单栏内建磁贴）→ 裸 spec（hook 端按 spec 直接定位/创建）。
     */
    fun clickTarget(packageName: String?, serviceName: String?): String? {
        val svc = serviceName?.trim().orEmpty()
        if (svc.isEmpty()) return null
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty()) return svc
        val full = if (svc.startsWith(".")) pkg + svc else svc
        return "$pkg/$full"
    }

    /** 内建（非 custom(...) 且非占位）spec：不支持 root 兜底，必须走 SystemUI hook。 */
    fun isSystemSpec(spec: String): Boolean = !isCustomSpec(spec) && !isPlaceholder(spec)

    /** SystemUI 有序广播回包 JSON（`[{s,l}]`）→ 列表；解析失败返回 null（区别于「成功但空」）。 */
    fun parsePanelJson(json: String): List<QsPanelTile>? = runCatching {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { i ->
            val ob = arr.optJSONObject(i) ?: return@mapNotNull null
            val spec = ob.optString(PANEL_JSON_SPEC).trim()
            if (spec.isEmpty()) return@mapNotNull null
            QsPanelTile(
                spec = spec,
                label = ob.optString(PANEL_JSON_LABEL),
                iconPng = ob.optString(PANEL_JSON_ICON).ifEmpty { null }
            )
        }
    }.getOrNull()
}
