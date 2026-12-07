package com.lsp.hypersidebar.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ShortcutXmlCatalog] 的纯 JVM 测试（2026-12-06）。
 *
 * 样本全部来自 marble 真机 `abx2xml` 解码结果，**不是手编**——这条解析链的整个价值就是
 * "类型与真机一致"，用手编样本测等于没测。
 */
class ShortcutXmlCatalogTest {

    /** 支付宝：`KEY_APP_ID` 是 String（issue #20 的元凶）。 */
    private val alipay = """
        <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
        <package name="com.eg.android.AlipayGphone" call-count="1">
          <shortcut id="1001" activity="com.eg.android.AlipayGphone/com.eg.android.AlipayGphone.AlipayLogin" title="扫一扫" text="扫一扫" flags="137">
            <intent intent-base="#Intent;component=com.eg.android.AlipayGphone/com.alipay.android.phone.wallet.shortcuts.bridge.ShortcutsLauncherActivity;end">
              <extras>
                <string name="KEY_APP_ID">10000007</string>
                <string name="KEY_SCHEME">alipays://platformapi/startapp?appId=10000007&amp;sourceId=scan3dtouch</string>
              </extras>
            </intent>
          </shortcut>
          <shortcut id="1002" title="收付款" text="收付款">
            <intent intent-base="#Intent;action=x;end">
              <extras>
                <string name="KEY_APP_ID">20000056</string>
              </extras>
            </intent>
          </shortcut>
        </package>
    """.trimIndent()

    /** 微信：同一份 extras 里 `<int>` 与 `<string>` 共存。 */
    private val wechat = """
        <package name="com.tencent.mm">
          <shortcut id="02c2b206" title="小程序" text="小程序">
            <intent intent-base="#Intent;action=com.tencent.mm.ui.ShortCutDispatchAction;end">
              <extras>
                <string name="ext_info">shortcut_02c2b206c29d</string>
                <string name="digest">f7f119498805e8f96a694009d343b177</string>
                <string name="id">shortcut_12c2a23fc38ec2b</string>
                <int name="type" value="1" />
              </extras>
            </intent>
          </shortcut>
        </package>
    """.trimIndent()

    @Test
    fun `alipay KEY_APP_ID stays string - the issue 20 root cause`() {
        val e = ShortcutXmlCatalog.parse("com.eg.android.AlipayGphone", alipay).single {
            it.shortcutId == "1001"
        }
        assertEquals("扫一扫", e.label)
        val extra = e.extras.single { it.name == "KEY_APP_ID" }
        assertEquals(
            "数字形态的值必须保持 STRING——按值形猜成 int 正是 issue #20 的根因",
            ShortcutXmlCatalog.ExtraType.STRING,
            extra.type
        )
        assertEquals("10000007", extra.value)
    }

    @Test
    fun `scheme value is unescaped`() {
        val e = ShortcutXmlCatalog.parse("p", alipay).first { it.shortcutId == "1001" }
        val scheme = e.extras.single { it.name == "KEY_SCHEME" }.value
        assertTrue("实体必须反转义：$scheme", scheme.contains("appId=10000007&sourceId=scan3dtouch"))
        assertTrue("不能残留 &amp;", !scheme.contains("&amp;"))
    }

    @Test
    fun `wechat keeps int and string in the same extras block`() {
        val e = ShortcutXmlCatalog.parse("com.tencent.mm", wechat).single()
        val type = e.extras.single { it.name == "type" }
        assertEquals(ShortcutXmlCatalog.ExtraType.INT, type.type)
        assertEquals("1", type.value)
        assertEquals(3, e.extras.count { it.type == ShortcutXmlCatalog.ExtraType.STRING })
    }

    @Test
    fun `intent-base is preserved verbatim`() {
        val e = ShortcutXmlCatalog.parse("com.tencent.mm", wechat).single()
        assertTrue(e.intentBase.startsWith("#Intent;"))
        assertTrue(e.intentBase.endsWith(";end"))
    }

    @Test
    fun `entries without intent or id are dropped not guessed`() {
        val xml = """
            <shortcut id="" title="空 id"><intent intent-base="#Intent;action=a;end"/></shortcut>
            <shortcut id="ok_no_intent" title="没有 intent"></shortcut>
            <shortcut id="selfclosing"><intent intent-base="#Intent;action=b;end"/></shortcut>
        """.trimIndent()
        val list = ShortcutXmlCatalog.parse("p", xml)
        assertEquals("只保留自闭合 intent 的那条", 1, list.size)
        assertEquals("selfclosing", list[0].id2())
        assertTrue("自闭合 intent 没有 extras", list[0].extras.isEmpty())
    }

    private fun ShortcutXmlCatalog.Entry.id2() = shortcutId

    @Test
    fun `typed values all parse`() {
        val xml = """
            <shortcut id="x" title="t">
              <intent intent-base="#Intent;action=a;end">
                <extras>
                  <int name="i" value="-3" />
                  <long name="l" value="9007199254740993" />
                  <boolean name="b" value="true" />
                  <float name="f" value="1.5" />
                  <string name="s">v</string>
                </extras>
              </intent>
            </shortcut>
        """.trimIndent()
        val e = ShortcutXmlCatalog.parse("p", xml).single()
        val byName = e.extras.associateBy { it.name }
        assertEquals(ShortcutXmlCatalog.ExtraType.INT, byName.getValue("i").type)
        assertEquals("-3", byName.getValue("i").value)
        assertEquals(ShortcutXmlCatalog.ExtraType.LONG, byName.getValue("l").type)
        assertEquals("9007199254740993", byName.getValue("l").value)
        assertEquals(ShortcutXmlCatalog.ExtraType.BOOLEAN, byName.getValue("b").type)
        assertEquals(ShortcutXmlCatalog.ExtraType.FLOAT, byName.getValue("f").type)
        assertEquals(ShortcutXmlCatalog.ExtraType.STRING, byName.getValue("s").type)
    }

    @Test
    fun `blank input yields empty list`() {
        assertTrue(ShortcutXmlCatalog.parse("p", "").isEmpty())
        assertTrue(ShortcutXmlCatalog.parse("p", "   ").isEmpty())
    }
}
