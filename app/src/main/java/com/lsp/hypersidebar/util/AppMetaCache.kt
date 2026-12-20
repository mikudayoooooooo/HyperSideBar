package com.lsp.hypersidebar.util

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import com.lsp.hypersidebar.prefs.PrefsFiles
import com.lsp.hypersidebar.util.HLog

/**
 * 应用标签缓存（pkg → label）：消灭扇形呼出时逐应用的主线程 PackageManager binder 调用。
 * 首次呼出填充，进程内复用；预热（Phase 6）会把首次填充也挪出关键路径。
 *
 * 落盘镜像（2026-09-05 AllApps 实测：冷进程组装段 769ms=222 次冷 PM binder，label 变化
 * 极慢——全量快照写模块本地 prefs，冷启动 [warmFromDisk] 盘灌顶住，热路径 LruCache
 * 命中不受影响；[persistToDisk] 没变化不写，实际写盘趋近于零）。镜像文件与 AllApps
 * fallbackPrefs（hyperSidebar_prefs）同库，keys 见 PrefKeys.CACHED_LABELS。
 */
object AppMetaCache {

    private const val TAG = "AppMetaCache"
    private const val MIRROR_PREFS = PrefsFiles.APP_LOCAL

    private val labels = LruCache<String, String>(256)

    @Volatile private var diskLabels: Map<String, String>? = null

    /**
     * 只查缓存/盘灌镜像，**不碰 PackageManager**（零 binder）。
     *
     * AllApps 用它做"先出列表、后补标签"的第一段发布（2026-10-31）：整表等 PM 回来才有
     * 内容可看是首屏慢的主因；miss 的项先显示包名，第二段再覆盖。
     */
    fun peek(pkg: String?): String? {
        val packageName = normalizePackage(pkg)
        return labels.get(packageName) ?: diskLabels?.get(packageName)
    }

    fun label(context: Context, pkg: String?): String {
        val packageName = normalizePackage(pkg)
        if (packageName.isBlank()) return packageName
        labels.get(packageName)?.let { return it }
        diskLabels?.get(packageName)?.let {
            labels.put(packageName, it)
            return it
        }
        val label = runCatching {
            context.packageManager.getApplicationLabel(
                context.packageManager.getApplicationInfo(packageName, 0)
            ).toString()
        }.getOrDefault(packageName)
        labels.put(packageName, label)
        return label
    }

    /**
     * 批量预热标签（2026-11-05）：AllApps 的 219 项目标此前逐包
     * `getApplicationInfo` + `getApplicationLabel`，冷启动实测秒级。
     * 改成一次 `getInstalledApplications` 拿全量 ApplicationInfo，再在本地 `loadLabel`；
     * 失败或包不在列表时由调用方回落逐包 [label]。
     *
     * 必须在 IO 线程调用。
     */
    fun warmAll(context: Context, pkgs: Collection<String>) {
        if (pkgs.isEmpty()) return
        val targets = pkgs.asSequence()
            .map { normalizePackage(it) }
            .filter { it.isNotBlank() }
            .filter { labels.get(it) == null && diskLabels?.get(it) == null }
            .distinct()
            .toList()
        if (targets.isEmpty()) return

        val t0 = SystemClock.elapsedRealtime()
        runCatching {
            val pm = context.packageManager
            val byPkg = pm.getInstalledApplications(0).associateBy { it.packageName }
            for (pkg in targets) {
                val label = byPkg[pkg]?.let {
                    runCatching { it.loadLabel(pm).toString() }.getOrNull()
                } ?: runCatching {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                }.getOrNull() ?: pkg
                labels.put(pkg, label)
            }
        }.onFailure { HLog.w(TAG, "warmAll failed: ${it.message}") }

        val cost = SystemClock.elapsedRealtime() - t0
        if (cost >= 800) HLog.w(TAG, "warmAll slow: ${targets.size} labels in ${cost}ms")
        else HLog.i(TAG, "warmAll: ${targets.size} labels in ${cost}ms")
    }

    /** 盘灌（IO 线程、每进程一次）：冷启动组装前调用，miss 先落盘值兜底再回 PM。 */
    fun warmFromDisk(context: Context) {
        if (diskLabels != null) return
        runCatching {
            val json = context.getSharedPreferences(MIRROR_PREFS, Context.MODE_PRIVATE)
                .getString(com.lsp.hypersidebar.prefs.PrefKeys.CACHED_LABELS, null) ?: return
            val obj = org.json.JSONObject(json)
            val map = mutableMapOf<String, String>()
            for (key in obj.keys()) map[normalizePackage(key)] = obj.optString(key)
            diskLabels = map
            HLog.i(TAG, "warmFromDisk: ${map.size} labels")
        }.onFailure { HLog.w(TAG, "warmFromDisk failed: ${it.message}") }
    }

    /** 全量快照写回（IO 线程）：没变化不写。 */
    fun persistToDisk(context: Context, snapshot: Map<String, String>) {
        if (snapshot.isEmpty()) return
        runCatching {
            val normalized = snapshot.entries.associate { (raw, label) ->
                normalizePackage(raw) to label
            }
            val prefs = context.getSharedPreferences(MIRROR_PREFS, Context.MODE_PRIVATE)
            val json = org.json.JSONObject(normalized).toString()
            if (prefs.getString(com.lsp.hypersidebar.prefs.PrefKeys.CACHED_LABELS, null) != json) {
                prefs.edit()
                    .putString(com.lsp.hypersidebar.prefs.PrefKeys.CACHED_LABELS, json)
                    .apply()
                HLog.i(TAG, "persistToDisk: ${normalized.size} labels")
            }
        }.onFailure { HLog.w(TAG, "persistToDisk failed: ${it.message}") }
    }

    /** label 缓存始终按真包名共享；wire key 先规范化为 packageName。 */
    private fun normalizePackage(raw: String?): String = AppKey.parse(raw).packageName
}
