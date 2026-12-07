package com.lsp.hypersidebar.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PackageInference] 的纯 JVM 测试（2026-12-07）。
 *
 * 规则的关键是**不猜**：只要有多个候选就必须交回 `Ambiguous`，
 * 因为"随便挑一个"会让用户点开别的应用（且通常是静默的）。
 */
class PackageInferenceTest {

    @Test
    fun `component package wins over everything`() {
        val r = PackageInference.decide(
            componentPkg = "com.android.settings",
            intentPkg = "com.other",
            resolved = listOf("a", "b"),
        )
        assertEquals(
            PackageInference.Result.Unique("com.android.settings", PackageInference.Source.COMPONENT),
            r
        )
    }

    @Test
    fun `explicit package wins over resolve`() {
        val r = PackageInference.decide(
            componentPkg = null,
            intentPkg = "com.tencent.mm",
            resolved = listOf("x", "y"),
        )
        assertEquals(
            PackageInference.Result.Unique("com.tencent.mm", PackageInference.Source.PACKAGE),
            r
        )
    }

    @Test
    fun `single resolve result is unique`() {
        val r = PackageInference.decide(null, null, listOf("com.example.app", "com.example.app"))
        assertEquals(
            PackageInference.Result.Unique("com.example.app", PackageInference.Source.RESOLVE),
            r
        )
    }

    @Test
    fun `multiple resolve results are ambiguous and sorted`() {
        val r = PackageInference.decide(null, null, listOf("z.app", "a.app", "z.app"))
        assertTrue(r is PackageInference.Result.Ambiguous)
        assertEquals(listOf("a.app", "z.app"), (r as PackageInference.Result.Ambiguous).candidates)
    }

    @Test
    fun `no clue yields none`() {
        assertEquals(PackageInference.Result.None, PackageInference.decide(null, null, emptyList()))
        assertEquals(PackageInference.Result.None, PackageInference.decide("", "  ", listOf("")))
    }
}
