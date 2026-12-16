package com.lsp.hypersidebar.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** QS 磁贴 spec 解析/分类的 JVM 单测（下拉菜单栏磁贴 2026-12-15）。 */
class QsTileSpecsTest {

    @Test
    fun parseCustom_expandsShortClassAndKeepsFullClass() {
        assertEquals(
            "com.Badnng.moe" to "com.Badnng.moe.service.CaptureTileService",
            QsTileSpecs.parseCustom("custom(com.Badnng.moe/.service.CaptureTileService)")
        )
        assertEquals(
            "com.github.metacubex.clash.meta" to "com.github.metacubex.clash.meta.TileService",
            QsTileSpecs.parseCustom(
                "custom(com.github.metacubex.clash.meta/com.github.metacubex.clash.meta.TileService)"
            )
        )
    }

    @Test
    fun parseCustom_rejectsMalformedOrNonCustom() {
        assertNull(QsTileSpecs.parseCustom("flashlight"))
        assertNull(QsTileSpecs.parseCustom("custom(com.foo)"))
        assertNull(QsTileSpecs.parseCustom("custom(/com.foo.Svc)"))
        assertNull(QsTileSpecs.parseCustom("custom(com.foo/)"))
        assertNull(QsTileSpecs.parseCustom("custom()"))
    }

    @Test
    fun classifiesSystemSpecsAndPlaceholder() {
        assertTrue(QsTileSpecs.isSystemSpec("flashlight"))
        assertTrue(QsTileSpecs.isSystemSpec("custom_SUN"))
        assertTrue(QsTileSpecs.isSystemSpec("reduce_brightness"))
        assertFalse(QsTileSpecs.isSystemSpec("custom(com.foo/.Svc)"))
        assertFalse(QsTileSpecs.isSystemSpec("edit"))
        assertTrue(QsTileSpecs.isPlaceholder("edit"))
        assertFalse(QsTileSpecs.isPlaceholder("flashlight"))
    }

    @Test
    fun clickTarget_componentVsRawSpec() {
        assertEquals("com.foo/com.foo.Svc", QsTileSpecs.clickTarget("com.foo", ".Svc"))
        assertEquals("com.foo/com.foo.Svc", QsTileSpecs.clickTarget("com.foo", "com.foo.Svc"))
        assertEquals("flashlight", QsTileSpecs.clickTarget(null, "flashlight"))
        assertEquals("flashlight", QsTileSpecs.clickTarget("", "flashlight"))
        assertNull(QsTileSpecs.clickTarget("com.foo", null))
        assertNull(QsTileSpecs.clickTarget("com.foo", "  "))
    }

    @Test
    fun parsePanelJson_roundTripAndMalformed() {
        val json = """[{"s":"wifi","l":"WLAN","i":"iVBORw0KGgo="},{"s":"edit","l":""},{"s":"custom(com.foo/.Svc)","l":"测试"}]"""
        val list = QsTileSpecs.parsePanelJson(json)
        assertEquals(3, list!!.size)
        assertEquals("wifi", list[0].spec)
        assertEquals("WLAN", list[0].label)
        assertEquals("iVBORw0KGgo=", list[0].iconPng)
        assertEquals("edit", list[1].spec)
        assertEquals(null, list[1].iconPng)
        assertEquals("测试", list[2].label)
        assertEquals(emptyList<QsPanelTile>(), QsTileSpecs.parsePanelJson("[]"))
        assertNull(QsTileSpecs.parsePanelJson("not-json"))
    }
}
