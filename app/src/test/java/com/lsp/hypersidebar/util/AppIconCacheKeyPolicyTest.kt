package com.lsp.hypersidebar.util

import org.junit.Assert.assertEquals
import org.junit.Test

class AppIconCacheKeyPolicyTest {

    @Test
    fun firstScreenKeysKeepsMainAndXSpaceSeparate() {
        val main = AppKey("com.example.app", AppKey.MAIN_USER_ID)
        val xspace = AppKey("com.example.app", AppKey.XSPACE_USER_ID)
        assertEquals(
            listOf(main, xspace),
            IconLoadPolicy.firstScreenKeys(listOf(main, xspace, main), max = 10)
        )
    }

    @Test
    fun firstScreenKeysSkipsBlankAndCapsAfterDedupe() {
        val first = AppKey("com.example.first", AppKey.MAIN_USER_ID)
        val second = AppKey("com.example.second", AppKey.XSPACE_USER_ID)
        assertEquals(
            listOf(first, second),
            IconLoadPolicy.firstScreenKeys(
                listOf(AppKey("", 0), first, first, second),
                max = 2
            )
        )
        assertEquals(emptyList<AppKey>(), IconLoadPolicy.firstScreenKeys(listOf(first), max = 0))
    }
}
