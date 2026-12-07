package com.lsp.hypersidebar.util

/**
 * Intent URI 形态规范化（2026-12-06）。
 *
 * ## 为什么需要
 * 同一段"Intent"在现实里有三种写法，`Intent.parseUri(…, URI_INTENT_SCHEME)` 只认其中
 * 带 `intent:` 前缀的完整形态：
 *
 * ```
 * intent://…#Intent;…;end        ← 浏览器/文档常见
 * intent:#Intent;…;end           ← adb shell am start '…' 里最常见（issue 现场）
 * #Intent;…;end                  ← AOSP 内部 toUri() 产出
 * ```
 *
 * 旧实现只判前两种，第三种与 `intent:#Intent;` 都掉进"普通 URI → ACTION_VIEW"分支，
 * 于是粘进来的 Intent 被当成一个网址去打开（表现为无反应或弹"打开方式"）。
 *
 * 本函数只做**形态判断**，不解析内容——解析仍交给 `Intent.parseUri`，保持单一来源。
 * 非 Intent 形态（`weixin://`、`alipays://`、`https://…`）返回 null，由调用方按
 * ACTION_VIEW 处理。
 */
object IntentUriSpec {

    /**
     * @return 可直接交给 `Intent.parseUri(…, URI_INTENT_SCHEME)` 的字符串；
     *         null = 不是 Intent 形态（应按普通 URI 处理）。
     */
    fun toIntentUriScheme(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        return when {
            // 已经是完整形态
            s.startsWith("intent:") -> s
            // AOSP toUri() 产出：补前缀
            s.startsWith("#Intent;") -> "intent:$s"
            else -> null
        }
    }

    /**
     * 解析结果是否"有目标"：只有 extras/flag 没有 action/component/data 的 Intent
     * 发给 `am` 只会得到默认 VIEW（进而弹选择器），应当判失败而不是猜。
     */
    fun hasTarget(action: String?, component: String?, data: String?): Boolean =
        action != null || component != null || data != null
}
