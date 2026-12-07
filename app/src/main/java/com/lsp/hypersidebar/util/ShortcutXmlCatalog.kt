package com.lsp.hypersidebar.util

/**
 * `shortcuts.xml`（ABX 解码后）解析器 —— 动态/固定快捷方式的**类型保真**数据源。
 *
 * ## 为什么需要它（issue #20 根因）
 * 旧路径走 `cmd shortcut get-shortcuts` 的文本 dump，`PersistableBundle.toString()` 不带类型信息，
 * 只能按值形猜（纯数字→`--ei`）。支付宝扫一扫的 `KEY_APP_ID=10000007` 是 **String**，被猜成 int
 * 后目标读不到、静默 finish，而 `am` 仍 exit=0 ⇒ 用户看到"测试成功但打不开"。
 *
 * 真机（marble / OS4）解码 `/data/system_ce/0/shortcut_service/packages/<pkg>.xml` 后确认：
 * extras 在 XML 里**带类型标签**：
 * ```
 * <extras>
 *   <string name="KEY_APP_ID">10000007</string>   ← 支付宝：String
 *   <int name="type" value="1" />                  ← 微信：Int
 * </extras>
 * ```
 * 于是"类型"可以原样读出，不需要任何猜测。
 *
 * ## 为什么手写解析而不是 XmlPullParser
 * 单测跑在纯 JVM 上（android.jar 只是桩），`XmlPullParser` 不可用；仓库既有
 * [ShortcutRootCatalog] 也是同一套"文本解析 + 单测"风格。这里只认 AOSP
 * `ShortcutPackage.saveToXml` 写出的固定形态，输入异常一律丢弃该条目，绝不猜。
 *
 * ## 已知边界
 * - 一个 shortcut 可能有多个 `<intent>`：只取**第一个**（与系统默认启动行为一致）。
 * - 标签取 `title` → `text` → 空（两者都是中文短名，见真机样本）。
 * - 源文件是 ABX 二进制，本类只吃 `abx2xml` 解码后的文本（见 `ShortcutXmlSource`）。
 */
object ShortcutXmlCatalog {

    enum class ExtraType { STRING, INT, LONG, BOOLEAN, FLOAT }

    /** 一条带类型的 extra（值保持 XML 里的字面量，交给构建端转换）。 */
    data class TypedExtra(val name: String, val type: ExtraType, val value: String)

    /** 一条快捷方式的可启动描述。 */
    data class Entry(
        val packageName: String,
        val shortcutId: String,
        val label: String,
        /** `intent-base` 原文（通常是 `#Intent;…;end`，可直接交给 `Intent.parseUri`）。 */
        val intentBase: String,
        val extras: List<TypedExtra>,
    )

    /**
     * 解析整个包的 XML 文本。任何不完整/异常条目被跳过（不产出半条），保证"要么能启动、要么不出现"。
     */
    fun parse(packageName: String, xml: String): List<Entry> {
        if (xml.isBlank()) return emptyList()
        val out = ArrayList<Entry>()
        var idx = xml.indexOf("<shortcut ")
        while (idx >= 0) {
            val end = xml.indexOf("</shortcut>", idx)
            if (end < 0) break
            parseShortcut(packageName, xml.substring(idx, end))?.let { out.add(it) }
            idx = xml.indexOf("<shortcut ", end)
        }
        return out
    }

    /** 单条 `<shortcut …> … </shortcut>` 块解析；缺 id 或缺 intent 一律放弃。 */
    private fun parseShortcut(packageName: String, block: String): Entry? {
        val openEnd = block.indexOf('>')
        if (openEnd < 0) return null
        val openTag = block.substring(0, openEnd + 1)
        val id = attr(openTag, "id") ?: return null
        if (id.isEmpty()) return null
        val label = attr(openTag, "title")?.takeIf { it.isNotBlank() }
            ?: attr(openTag, "text").orEmpty()
        val intent = parseFirstIntent(block) ?: return null
        return Entry(packageName, id, label, intent.first, intent.second)
    }

    /** 第一个 `<intent>` 的 (intent-base, extras)。自闭合也认（无 extras）。 */
    private fun parseFirstIntent(block: String): Pair<String, List<TypedExtra>>? {
        val start = block.indexOf("<intent ")
        if (start < 0) return null
        val tagEnd = block.indexOf('>', start)
        if (tagEnd < 0) return null
        val openTag = block.substring(start, tagEnd + 1)
        val base = attr(openTag, "intent-base") ?: return null
        if (base.isEmpty()) return null
        // 自闭合 `<intent … />`：没有 extras 子树
        if (openTag.trimEnd().endsWith("/>")) return base to emptyList()
        val close = block.indexOf("</intent>", tagEnd)
        val body = if (close < 0) "" else block.substring(tagEnd + 1, close)
        return base to parseExtras(body)
    }

    /** `<extras> … </extras>` 子节点：只认 AOSP 的五种标量类型。 */
    private fun parseExtras(intentBody: String): List<TypedExtra> {
        val exStart = intentBody.indexOf("<extras>")
        if (exStart < 0) return emptyList()
        val exEnd = intentBody.indexOf("</extras>", exStart)
        if (exEnd < 0) return emptyList()
        val body = intentBody.substring(exStart + "<extras>".length, exEnd)

        val out = ArrayList<TypedExtra>()
        for (m in EXTRA_TAG.findAll(body)) {
            val tag = m.groupValues[1]
            val chunk = m.value
            val name = attr(chunk, "name") ?: continue
            val type = when (tag) {
                "string" -> ExtraType.STRING
                "int" -> ExtraType.INT
                "long" -> ExtraType.LONG
                "boolean" -> ExtraType.BOOLEAN
                "float" -> ExtraType.FLOAT
                else -> continue
            }
            val value = readExtraValue(tag, chunk) ?: continue
            out.add(TypedExtra(name, type, value))
        }
        return out
    }

    /**
     * 值有两种形态：
     * - 带 `value="…"` 属性的自闭合标签（int/long/boolean/float 的常见写法）；
     * - 文本内容形态 `<string name="k">v</string>`。
     */
    private fun readExtraValue(tag: String, chunk: String): String? {
        attr(chunk, "value")?.let { return unescapeXml(it) }
        if (chunk.trimEnd().endsWith("/>")) return null
        val open = chunk.indexOf('>')
        val close = chunk.lastIndexOf("</$tag>")
        if (open < 0 || close <= open) return null
        return unescapeXml(chunk.substring(open + 1, close))
    }

    /** 取属性值（已反转义）：属性名后紧跟 `="`，值到下一个引号为止。 */
    private fun attr(tag: String, name: String): String? {
        val needle = "$name=\""
        var from = 0
        while (true) {
            val i = tag.indexOf(needle, from)
            if (i < 0) return null
            // 必须落在属性名边界上（避免 intent-base 命中 base 之类的子串）
            val prev = if (i == 0) ' ' else tag[i - 1]
            if (prev == ' ' || prev == '\t' || prev == '\n' || prev == '<') {
                val vStart = i + needle.length
                val vEnd = tag.indexOf('"', vStart)
                if (vEnd < 0) return null
                return unescapeXml(tag.substring(vStart, vEnd))
            }
            from = i + 1
        }
    }

    private val EXTRA_TAG = Regex(
        "<(string|int|long|boolean|float)\\s+name=\"[^\"]*\"[^>]*(?:/>|>.*?</\\1>)",
        RegexOption.DOT_MATCHES_ALL
    )

    /** XML 最小反转义（AOSP 序列化器只会产出这五个实体 + 数字实体）。 */
    internal fun unescapeXml(s: String): String {
        if (s.indexOf('&') < 0) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '&') {
                sb.append(c); i++; continue
            }
            val semi = s.indexOf(';', i)
            if (semi < 0) { sb.append(c); i++; continue }
            val ent = s.substring(i + 1, semi)
            when {
                ent == "amp" -> sb.append('&')
                ent == "lt" -> sb.append('<')
                ent == "gt" -> sb.append('>')
                ent == "quot" -> sb.append('"')
                ent == "apos" -> sb.append('\'')
                ent.startsWith("#x") -> {
                    val cp = ent.substring(2).toIntOrNull(16)
                    if (cp == null) sb.append("&$ent;") else sb.appendCodePoint(cp)
                }
                ent.startsWith("#") -> {
                    val cp = ent.substring(1).toIntOrNull()
                    if (cp == null) sb.append("&$ent;") else sb.appendCodePoint(cp)
                }
                else -> sb.append("&$ent;")
            }
            i = semi + 1
        }
        return sb.toString()
    }
}
