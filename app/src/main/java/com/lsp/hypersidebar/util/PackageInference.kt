package com.lsp.hypersidebar.util

/**
 * Intent → 目标包名的推导规则（2026-12-07）。
 *
 * ## 为什么需要
 * 「Intent URI」这条路径里，包名是**可选**的；但它决定了：
 * - `setPackage()` 的解析范围（不填时可能命中多个应用）；
 * - 图标来源（`iconPackageName`）；
 * - 编辑页上"这一条到底指向谁"的可读性。
 *
 * 用户从别处粘来的一条 Intent 往往不带包名（或只在 component 里带），手填容易错。
 *
 * ## 优先级（确定性从高到低）
 * 1. `component` 里带的包名——Intent 已经点名了类，最可靠；
 * 2. `intent.package`——显式限定；
 * 3. `resolveActivity` 的唯一结果；
 * 4. 多个候选 ⇒ 交给用户选（**不猜**）；零候选 ⇒ 无解。
 *
 * 纯逻辑：候选列表由调用方（持有 PackageManager）注入，本类只做判定，便于单测。
 */
object PackageInference {

    /** 推导来源，用于 UI 文案与日志（让用户知道这个包名是"查到"的还是"点名的"）。 */
    enum class Source {
        COMPONENT,  // component 里显式带的包名
        PACKAGE,    // Intent.setPackage
        RESOLVE,    // resolveActivity 唯一命中
    }

    sealed interface Result {
        /** 唯一确定的包名。 */
        data class Unique(val packageName: String, val source: Source) : Result

        /** 多个候选：必须让用户选，不能替用户决定。 */
        data class Ambiguous(val candidates: List<String>) : Result

        /** 推不出来：URI 里没线索，系统也解析不到。 */
        data object None : Result
    }

    /**
     * @param componentPkg component 的包名部分（无 component 传 null）
     * @param intentPkg `Intent.getPackage()`
     * @param resolved 调用方用 `queryIntentActivities` 得到的包名列表（可含重复）
     */
    fun decide(
        componentPkg: String?,
        intentPkg: String?,
        resolved: List<String>,
    ): Result {
        componentPkg?.takeIf { it.isNotBlank() }?.let {
            return Result.Unique(it, Source.COMPONENT)
        }
        intentPkg?.takeIf { it.isNotBlank() }?.let {
            return Result.Unique(it, Source.PACKAGE)
        }
        val distinct = resolved.filter { it.isNotBlank() }.distinct()
        return when (distinct.size) {
            0 -> Result.None
            1 -> Result.Unique(distinct[0], Source.RESOLVE)
            else -> Result.Ambiguous(distinct.sorted())
        }
    }
}
