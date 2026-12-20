package com.lsp.hypersidebar.util

/**
 * 条件式推荐排序核心（纯 JVM，2026-10-24 计划 §A1 定案）。
 *
 * 口径（§0 三代反编译实证）：ROM 侧 score = 近一周总启动次数 + 10 × 小窗时间戳数
 * （含原生侧边栏行为）；本排序在其上叠 `weight × min(当前来源→目标的计数, cap)`——
 * **有意叠加而非替代**：ROM 那份时间戳包含原生侧边栏/最近任务的小窗启动，我们只认
 * 自己的上下文记录。自有记录不可用时调用方传 source=null（或 weight=0），自然退回
 * ROM 原序，**不得**退化成"数 ROM 时间戳 ×N"的口径。
 *
 * 排序键 `final desc → romScore desc → userId asc → packageName asc`：末位消除 Map
 * 迭代序导致的同分抖动，保证同一输入输出确定（A1 验收：×1000 一致）。
 */
object SuggestionRanker {

    /**
     * @param candidates    当前生效基础清单 C；返回集合必须与它完全相同
     * @param romScores      ROM 准入列表的分数（calFreeformSuggestionList 产物，可为空=未就绪）
     * @param contextCounts  source → target wire key → 7 天内启动次数（ContextLaunchLog 内存剪枝后）
     * @param currentSource  本次呼出冻结的前台应用；null/未知/launcher/模块自身由调用方
     *                       归一为 null ⇒ boost=0
     * @param weight         每次上下文启动的加权（LayoutDefaults.REC_CTX_WEIGHT）
     * @param cap            单目标计数封顶（LayoutDefaults.REC_CTX_CAP）
     * @return 仅包含 [candidates] 的有序 AppKey；上下文只加权，不新增成员
     */
    fun rank(
        candidates: Collection<AppKey>,
        romScores: Map<String, Int>,
        contextCounts: Map<String, out Map<String, Int>>,
        currentSource: String?,
        weight: Int,
        cap: Int
    ): List<AppKey> {
        if (candidates.isEmpty()) return emptyList()
        val boost = if (currentSource == null) emptyMap() else contextCounts[currentSource].orEmpty()

        fun finalScore(key: AppKey): Int {
            val rom = romScores[key.packageName] ?: 0
            val cnt = (boost[key.wire] ?: 0).coerceIn(0, cap.coerceAtLeast(0))
            return rom + weight * cnt
        }

        return candidates.distinct().sortedWith(
            compareByDescending<AppKey> { finalScore(it) }
                .thenByDescending { romScores[it.packageName] ?: 0 }
                .thenBy { it.userId }
                .thenBy { it.packageName }
        )
    }

    /**
     * 兼容旧调用方：候选只有 ROM 分数键，上下文同样只加权。
     * 该重载不保留历史上的 `romScores.keys + contextCounts.keys` 联合语义。
     */
    fun rank(
        romScores: Map<String, Int>,
        contextCounts: Map<String, out Map<String, Int>>,
        currentSource: String?,
        weight: Int,
        cap: Int
    ): List<String> = rank(
        candidates = romScores.keys.map { AppKey(it, AppKey.MAIN_USER_ID) },
        romScores = romScores,
        contextCounts = contextCounts,
        currentSource = currentSource,
        weight = weight,
        cap = cap
    ).map { it.packageName }
}
