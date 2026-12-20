package com.lsp.hypersidebar.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AppCatalogTest {

    @Test
    fun `build intersects xspace with rom and deduplicates app keys`() {
        val keys = AppCatalog.build(
            romPackages = listOf("com.b", "com.a", "com.a"),
            xSpacePackages = listOf("com.a", "com.xspace.only", "com.a")
        )
        assertEquals(
            listOf(
                AppKey("com.b", 0),
                AppKey("com.a", 0),
                AppKey("com.a", 999)
            ),
            keys
        )
        assertEquals(3, AppCatalog.count(keys))
        assertFalse(keys.contains(AppKey("com.xspace.only", 999)))
    }

    @Test
    fun `parse keys normalizes user zero and preserves first occurrence order`() {
        assertEquals(
            listOf(
                AppKey("com.b", 0),
                AppKey("com.a", 999),
                AppKey("com.a", 0)
            ),
            AppCatalog.parseKeys(
                listOf("com.b", "com.a,,user999", "com.a", "com.a,,user0", "com.a,,user999")
            )
        )
    }

    @Test
    fun `entries share label and system flag by true package name`() {
        val entries = AppCatalog.entries(
            listOf(AppKey("com.target", 0), AppKey("com.target", 999)),
            labelOf = { "Target" },
            isSystemOf = { true }
        )
        assertEquals(
            listOf(
                AppEntry(AppKey("com.target", 0), "Target", true),
                AppEntry(AppKey("com.target", 999), "Target", true)
            ),
            entries
        )
    }

    @Test
    fun `sort entries uses root lowercase label then user then package`() {
        val entries = listOf(
            AppEntry(AppKey("com.z", 0), "alpha", false),
            AppEntry(AppKey("com.a", 999), "Alpha", false),
            AppEntry(AppKey("com.a", 0), "alpha", false),
            AppEntry(AppKey("com.b", 0), "Beta", true),
            AppEntry(AppKey("com.c", 0), "中文", false)
        )
        assertEquals(
            listOf(
                AppEntry(AppKey("com.a", 0), "alpha", false),
                AppEntry(AppKey("com.z", 0), "alpha", false),
                AppEntry(AppKey("com.a", 999), "Alpha", false),
                AppEntry(AppKey("com.b", 0), "Beta", true),
                AppEntry(AppKey("com.c", 0), "中文", false)
            ),
            AppCatalog.sortEntries(entries)
        )
    }

    @Test
    fun `letter key returns A through Z or hash`() {
        assertEquals("A", AppCatalog.letterKey("apple"))
        assertEquals("B", AppCatalog.letterKey("Beta"))
        assertEquals("#", AppCatalog.letterKey("中文"))
        assertEquals("#", AppCatalog.letterKey(""))
    }

    @Test
    fun `stable key includes section and full wire identity`() {
        val main = AppKey("com.target", 0)
        val clone = AppKey("com.target", 999)
        assertEquals("fixed:com.target", AppCatalog.stableKey("fixed", main))
        assertEquals("fixed:com.target,,user999", AppCatalog.stableKey("fixed", clone))
        assertFalse(AppCatalog.stableKey("fixed", main) == AppCatalog.stableKey("fixed", clone))
    }

    @Test
    fun `fixed projection does not change base key set`() {
        val base = AppCatalog.build(listOf("com.target"), listOf("com.target"))
        val baseEntries = AppCatalog.entries(base, { "Target" }, { false })
        val projected = baseEntries + AppEntry(AppKey("com.fixed.missing", 0), "Fixed", false)

        assertEquals(setOf(AppKey("com.target", 0), AppKey("com.target", 999)), AppCatalog.keys(baseEntries))
        assertEquals(3, projected.size)
        assertEquals(2, AppCatalog.countEntries(baseEntries))
    }
}
