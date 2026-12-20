package com.lsp.hypersidebar.util

import java.util.Locale

/** 设置页、全部应用面板和清单构建共用的纯值模型。 */
data class AppEntry(
    val key: AppKey,
    val label: String,
    val isSystem: Boolean
)

/** 统一基础清单 C 的纯函数；固定项是上层投影，不参与本对象的集合构建。 */
object AppCatalog {

    /**
     * ROM 准入包 R 全部产出 user 0；只有同时出现在 XSpace 可启动集合中的包才产出 user 999。
     * 返回顺序确定为主/双开成对出现，调用方需要显示顺序时再调用 [sorted]。
     */
    fun build(
        romPackages: Collection<String>,
        xSpacePackages: Collection<String> = emptySet()
    ): List<AppKey> {
        val xSpace = xSpacePackages.toSet()
        val out = LinkedHashSet<AppKey>()
        romPackages.forEach { packageName ->
            val main = AppKey(packageName, AppKey.MAIN_USER_ID)
            out.add(main)
            if (packageName in xSpace) {
                out.add(AppKey(packageName, AppKey.XSPACE_USER_ID))
            }
        }
        return out.toList()
    }

    /** 解析 wire key 列表并按 AppKey 去重，保留首次出现顺序。 */
    fun parseKeys(raw: Collection<String>): List<AppKey> =
        raw.map { AppKey.parse(it) }.distinct()

    fun keys(entries: Collection<AppEntry>): Set<AppKey> = entries.mapTo(LinkedHashSet()) { it.key }

    fun count(keys: Collection<AppKey>): Int = keys.distinct().size

    fun countEntries(entries: Collection<AppEntry>): Int = keys(entries).size

    /** label 按真包名读取，因此主/双开共享 label 和系统应用标记。 */
    fun entries(
        keys: Collection<AppKey>,
        labelOf: (String) -> String,
        isSystemOf: (String) -> Boolean
    ): List<AppEntry> = keys.distinct().map { key ->
        AppEntry(
            key = key,
            label = labelOf(key.packageName),
            isSystem = isSystemOf(key.packageName)
        )
    }

    /** 全部应用字母区及设置页组内排序：label → userId → packageName。 */
    fun sorted(entries: Collection<AppEntry>): List<AppEntry> = entries.sortedWith(
        compareBy<AppEntry>({ it.label.lowercase(Locale.ROOT) }, { it.key.userId }, { it.key.packageName })
    )

    /** 与 [sorted] 同义，供偏好显式动词的调用方使用。 */
    fun sortEntries(entries: Collection<AppEntry>): List<AppEntry> = sorted(entries)

    /** A–Z 归入对应字母，其余（含中文与小写开头）归入 #。 */
    fun letterKey(label: String): String {
        val first = label.trim().firstOrNull()?.uppercaseChar() ?: return "#"
        return if (first in 'A'..'Z') first.toString() else "#"
    }

    fun letterKey(entry: AppEntry): String = letterKey(entry.label)

    /** 列表稳定 key；section 区分固定区与字母区，wire 区分主/双开。 */
    fun stableKey(section: String, key: AppKey): String = "$section:${key.wire}"
}
