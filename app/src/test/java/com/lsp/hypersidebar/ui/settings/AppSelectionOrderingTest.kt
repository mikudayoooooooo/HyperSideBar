package com.lsp.hypersidebar.ui.settings

import com.lsp.hypersidebar.util.AppEntry
import com.lsp.hypersidebar.util.AppKey
import org.junit.Assert.assertEquals
import org.junit.Test

class AppSelectionOrderingTest {

    private fun entry(
        packageName: String,
        label: String,
        userId: Int = 0,
        isSystem: Boolean = false
    ): AppEntry = AppEntry(AppKey(packageName, userId), label, isSystem)

    @Test
    fun selectedOrderUsesWireAndUnavailableStaysSeparate() {
        val main = entry("com.alpha", "Alpha")
        val xSpace = entry("com.alpha", "Alpha", userId = 999)
        val beta = entry("com.beta", "Beta")
        val system = entry("com.system", "System", isSystem = true)
        val missing = entry("com.missing", "Missing", userId = 999)

        val sections = buildAppSelectionSections(
            apps = listOf(main, xSpace, beta, system),
            unavailable = listOf(missing),
            selected = setOf("com.beta", "com.alpha,,user999", "com.missing,,user999"),
            selectedOrder = listOf("com.beta", "com.alpha,,user999", "com.missing,,user999"),
            query = ""
        )

        assertEquals(
            listOf(AppSectionKind.Selected, AppSectionKind.Unavailable, AppSectionKind.User, AppSectionKind.System),
            sections.map { it.kind }
        )
        assertEquals(listOf(beta, xSpace), sections[0].items)
        assertEquals(listOf(missing), sections[1].items)
        assertEquals(listOf(main), sections[2].items)
        assertEquals(listOf(system), sections[3].items)
    }

    @Test
    fun unselectedGroupsSortByLabelUserAndPackage() {
        val mainZ = entry("com.zeta", "Same")
        val mainA = entry("com.alpha", "Same")
        val xSpaceZ = entry("com.zeta", "Same", userId = 999)
        val xSpaceA = entry("com.alpha", "Same", userId = 999)
        val system = entry("com.system", "Aardvark", isSystem = true)

        val sections = buildAppSelectionSections(
            apps = listOf(xSpaceZ, system, mainZ, xSpaceA, mainA),
            unavailable = emptyList(),
            selected = emptySet(),
            selectedOrder = emptyList(),
            query = ""
        )

        assertEquals(listOf(AppSectionKind.User, AppSectionKind.System), sections.map { it.kind })
        assertEquals(listOf(mainA, mainZ, xSpaceA, xSpaceZ), sections[0].items)
        assertEquals(listOf(system), sections[1].items)
    }

    @Test
    fun searchDoubleMatchesUserIdRegardlessOfVisibleLabel() {
        val main = entry("com.alpha", "Alpha")
        val xSpace = entry("com.alpha", "Alpha", userId = 999)

        val sections = buildAppSelectionSections(
            apps = listOf(main, xSpace),
            unavailable = emptyList(),
            selected = emptySet(),
            selectedOrder = emptyList(),
            query = "双开"
        )

        assertEquals(listOf(xSpace), sections.single().items)
    }

    @Test
    fun missingOrderEntriesAppendAfterStoredSelection() {
        val main = entry("com.alpha", "Alpha")
        val xSpace = entry("com.alpha", "Alpha", userId = 999)

        val sections = buildAppSelectionSections(
            apps = listOf(main, xSpace),
            unavailable = emptyList(),
            selected = setOf(main.key.wire, xSpace.key.wire),
            selectedOrder = listOf(xSpace.key.wire),
            query = ""
        )

        assertEquals(listOf(xSpace, main), sections.single().items)
    }

    @Test
    fun nonCanonicalUserZeroNormalizesForSelectionIdentity() {
        val main = entry("com.alpha", "Alpha")

        val sections = buildAppSelectionSections(
            apps = listOf(main),
            unavailable = emptyList(),
            selected = setOf("com.alpha,,user0"),
            selectedOrder = listOf("com.alpha,,user0"),
            query = ""
        )

        assertEquals(listOf(main), sections.single().items)
    }
}
