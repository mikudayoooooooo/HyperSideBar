package com.lsp.hypersidebar.ui.fan

import com.lsp.hypersidebar.util.AppKey
import org.junit.Assert.assertEquals
import org.junit.Test

class FanAppInfoTest {

    @Test
    fun `default user is main and key keeps true package name`() {
        val app = FanAppInfo(packageName = "com.target", appName = "Target")
        assertEquals(0, app.userId)
        assertEquals(AppKey("com.target", 0), app.key)
    }

    @Test
    fun `old positional constructor remains source compatible`() {
        val app = FanAppInfo("com.target", "Target", null, null, null)
        assertEquals(0, app.userId)
        assertEquals("com.target", app.key.wire)
    }

    @Test
    fun `new trailing user id produces clone identity`() {
        val app = FanAppInfo("com.target", "Target", null, null, null, 999)
        assertEquals(999, app.userId)
        assertEquals(AppKey("com.target", 999), app.key)
        assertEquals("com.target,,user999", app.key.wire)
    }
}
