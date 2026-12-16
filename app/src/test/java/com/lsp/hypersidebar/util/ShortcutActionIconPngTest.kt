package com.lsp.hypersidebar.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 随快捷方式保存的磁贴图标（2026-12-16）：JSON 往返与判重不参与比较。 */
class ShortcutActionIconPngTest {

    @Test
    fun `iconPng round trips through json`() {
        val a = ShortcutAction(
            id = "1",
            kind = ShortcutKind.QS_TILE,
            label = "手电筒",
            serviceName = "flashlight",
            iconPng = "iVBORw0KGgo="
        )
        val b = ShortcutAction.fromJson(a.toJson())
        assertEquals("iVBORw0KGgo=", b.iconPng)
        assertNull(a.copy(iconPng = null).toJson().optString("iconPng").ifEmpty { null })
        assertNull(ShortcutAction.fromJson(ShortcutAction(id = "2", kind = ShortcutKind.QS_TILE, label = "x", serviceName = "mute").toJson()).iconPng)
    }

    @Test
    fun `iconPng does not affect dedup identity`() {
        val a = ShortcutAction(
            id = "1", kind = ShortcutKind.QS_TILE, label = "手电筒",
            serviceName = "flashlight", iconPng = "AAA"
        )
        val b = a.copy(id = "2", label = "改个名", iconPng = "BBB")
        assertEquals(a.copy(iconPng = null).toJson().getString("kind"), b.toJson().getString("kind"))
        org.junit.Assert.assertNotNull(ShortcutDedup.findDuplicate(b, listOf(a)))
    }
}
