package com.lsp.hypersidebar.util

import android.os.Process
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap

/**
 * `shortcuts.xml` 的 root 读取胶水（2026-12-06，issue #20 主路径）。
 *
 * 源文件是 **ABX 二进制 XML**：`/data/system_ce/<userId>/shortcut_service/packages/<pkg>.xml`。
 * 系统自带 `/system/bin/abx2xml <src> <out>` 可解码（实测不支持 stdout，必须给输出文件），
 * 解码后交给纯逻辑 [ShortcutXmlCatalog] 解析。
 *
 * 选它而不是 `cmd shortcut get-shortcuts` 的唯一理由：**类型保真**。dump 文本里
 * `KEY_APP_ID=10000007` 看不出是 String 还是 int，而 XML 里写着 `<string>` / `<int>`。
 * 也不用 ShortcutService 反射（隐藏 API、binder、额外进程），这条路只要 root + 一次 shell。
 *
 * ## 缓存
 * 按包缓存解析结果 [TTL_MS]；未命中目标 id 时**强制刷新一次**（新装/新推的快捷方式可能
 * 刚写入）。刷新失败不影响已缓存数据——只有真正读不到时才返回 null，由调用方明确报错。
 */
object ShortcutXmlSource {

    private const val TAG = "ShortcutXmlSource"
    private const val TTL_MS = 30_000L

    private class CacheEntry(
        val entries: List<ShortcutXmlCatalog.Entry>,
        val atMs: Long,
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    /**
     * 找目标快捷方式。
     * @return 命中条目；null = 读不到源文件或解析不出该 id（调用方必须报失败，不得猜类型）。
     */
    fun find(packageName: String, shortcutId: String): ShortcutXmlCatalog.Entry? {
        cached(packageName)?.firstOrNull { it.shortcutId == shortcutId }?.let { return it }
        // 未命中：可能是新写入的快捷方式 ⇒ 绕过 TTL 重读一次
        val fresh = load(packageName) ?: return null
        return fresh.firstOrNull { it.shortcutId == shortcutId }
    }

    /** 整个包的条目（供选择器复用；不命中时不额外重读）。 */
    fun entries(packageName: String): List<ShortcutXmlCatalog.Entry> =
        cached(packageName) ?: load(packageName).orEmpty()

    private fun cached(pkg: String): List<ShortcutXmlCatalog.Entry>? {
        val c = cache[pkg] ?: return null
        if (System.currentTimeMillis() - c.atMs > TTL_MS) return null
        return c.entries
    }

    private fun load(pkg: String): List<ShortcutXmlCatalog.Entry>? {
        val raw = readDecoded(pkg)
        if (raw == null) {
            HLog.w(TAG, "load($pkg): abx2xml/cat failed")
            return null
        }
        val entries = runCatching { ShortcutXmlCatalog.parse(pkg, raw) }
            .onFailure { HLog.w(TAG, "load($pkg): parse failed: ${it.message}") }
            .getOrNull()
            ?: return null
        cache[pkg] = CacheEntry(entries, System.currentTimeMillis())
        HLog.i(TAG, "load($pkg): ${entries.size} entries (window=${raw.length}B)")
        return entries
    }

    /** `su -c 'abx2xml <src> <tmp> && cat <tmp>'`，stdout 即解码后的 XML 文本。 */
    private fun readDecoded(pkg: String): String? {
        if (!PKG_RE.matches(pkg)) return null   // 防注入：包名只允许常规字符
        // userId = uid / 100000（Android uid 布局的稳定约定：userId*100000 + appId）。
        // 不能用 UserHandle.hashCode()——那是 uid；UserHandle.getUserId() 是 @hide，编译期不可见。
        val user = Process.myUid() / 100_000
        val src = "/data/system_ce/$user/shortcut_service/packages/$pkg.xml"
        val tmp = "/data/local/tmp/hsb_shortcut_$pkg.xml"
        val script = "/system/bin/abx2xml ${shellQuote(src)} ${shellQuote(tmp)} && cat ${shellQuote(tmp)}"
        return try {
            val p = ProcessBuilder(listOf("su", "-c", script)).start()
            try {
                val out = BufferedReader(InputStreamReader(p.inputStream)).use { it.readText() }
                val exit = p.waitFor()
                if (exit != 0 || out.isBlank()) {
                    HLog.w(TAG, "abx2xml exit=$exit out=${out.length}B")
                    null
                } else out
            } finally {
                p.destroy()
            }
        } catch (e: Exception) {
            HLog.w(TAG, "abx2xml exec failed: ${e.message}")
            null
        }
    }

    private val PKG_RE = Regex("^[A-Za-z0-9._]+$")

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
