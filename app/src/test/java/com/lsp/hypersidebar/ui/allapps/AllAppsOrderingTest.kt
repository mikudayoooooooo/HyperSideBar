package com.lsp.hypersidebar.ui.allapps

import com.lsp.hypersidebar.util.AppEntry
import com.lsp.hypersidebar.util.AppKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AllAppsOrderingTest {

    private fun entry(packageName: String, label: String, userId: Int = 0): AppEntry =
        AppEntry(AppKey(packageName, userId), label, isSystem = false)

    @Test
    fun letterGroupsKeepMainAndXSpaceAdjacent() {
        val main = entry("com.alpha", "Alpha")
        val xSpace = entry("com.alpha", "Alpha", userId = 999)
        val alpine = entry("com.alpine", "Alpine")
        val beta = entry("com.beta", "beta")

        val (groups, _) = buildGroups(
            items = listOf(beta, xSpace, alpine, main),
            knownLetters = emptyMap()
        )

        assertEquals(listOf("A", "B"), groups.map { it.letter })
        assertEquals(listOf(main, xSpace, alpine), groups[0].items)
        assertEquals(listOf(beta), groups[1].items)
    }

    @Test
    fun sameLabelFallsBackToUserThenPackage() {
        val mainZ = entry("com.zeta", "Same")
        val mainA = entry("com.alpha", "Same")
        val xSpaceZ = entry("com.zeta", "Same", userId = 999)
        val xSpaceA = entry("com.alpha", "Same", userId = 999)

        val (groups, _) = buildGroups(
            items = listOf(xSpaceZ, mainZ, xSpaceA, mainA),
            knownLetters = emptyMap()
        )

        assertEquals(listOf(mainA, mainZ, xSpaceA, xSpaceZ), groups.single().items)
    }

    @Test
    fun fixedOrderKeepsUserOrderAndAppendsMissingStably() {
        val fixed = setOf(
            "com.alpha,,user999",
            "com.beta",
            "com.alpha",
            "com.gamma",
            "com.delta"
        )
        val order = listOf("com.beta", "com.alpha,,user999", "com.alpha")
        val labels = mapOf(
            "com.alpha" to "Same",
            "com.beta" to "Beta",
            "com.gamma" to "Gamma",
            "com.delta" to "Delta"
        )

        val sorted = sortFixed(fixed, order, labels)

        assertEquals(
            listOf("com.beta", "com.alpha,,user999", "com.alpha", "com.delta", "com.gamma"),
            sorted.map { it.key.wire }
        )
    }

    @Test
    fun stableKeysDistinguishSectionAndUser() {
        val main = AppKey("com.alpha", 0)
        val xSpace = AppKey("com.alpha", 999)
        val labels = mapOf("com.alpha" to "Alpha")

        val built = buildEntries(
            allKeys = listOf(main, xSpace),
            fixed = listOf(
                AppEntry(main, "Alpha", isSystem = false),
                AppEntry(xSpace, "Alpha", isSystem = false)
            ),
            labels = labels,
            fixedHeader = "已添加",
            knownLetters = emptyMap()
        )

        val appKeys = built.entries.filterIsInstance<GridEntry.App>().map { it.key }
        assertEquals(4, appKeys.size)
        assertEquals(4, appKeys.toSet().size)
        assertTrue(appKeys.containsAll(listOf("fixed:com.alpha", "fixed:com.alpha,,user999")))
        assertTrue(appKeys.containsAll(listOf("all:com.alpha", "all:com.alpha,,user999")))
    }

    @Test
    fun fixedProjectionDoesNotAddMissingKeyToCatalogGroups() {
        val main = AppKey("com.alpha", 0)
        val xSpace = AppKey("com.alpha", 999)
        val built = buildEntries(
            allKeys = listOf(main),
            fixed = listOf(AppEntry(xSpace, "Alpha", isSystem = false)),
            labels = mapOf("com.alpha" to "Alpha"),
            fixedHeader = "已添加",
            knownLetters = emptyMap()
        )

        val allSectionKeys = built.entries
            .filterIsInstance<GridEntry.App>()
            .filter { it.section == "all" }
            .map { it.appKey }
        assertEquals(listOf(main), allSectionKeys)
    }
}
