package com.lsp.hypersidebar.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppKeyTest {

    @Test
    fun `canonical wire keys round trip`() {
        listOf("com.target", "com.target,,user999").forEach { raw ->
            val key = AppKey.parse(raw)
            assertTrue("规范 key 应合法：$raw", AppKey.isValid(raw))
            assertEquals(raw, key.wire)
            assertEquals(raw, AppKey.format(key))
            assertEquals(raw, AppKey.normalize(raw))
        }
    }

    @Test
    fun `explicit user zero is parsed but not canonical`() {
        assertEquals(AppKey("com.target", 0), AppKey.parse("com.target,,user0"))
        assertEquals("com.target", AppKey.normalize("com.target,,user0"))
        assertFalse(AppKey.isValid("com.target,,user0"))
    }

    @Test
    fun `numeric rom uid is not interpreted as module user id`() {
        assertEquals(AppKey("com.target,,999", 0), AppKey.parse("com.target,,999"))
        assertFalse(AppKey.isValid("com.target,,999"))
    }

    @Test
    fun `invalid input falls back to original string and user zero`() {
        val invalid = listOf(
            "com.target,,user0999",
            "com.target,,user1000",
            "com.target,,user999,,extra",
            "com..target",
            "bad key",
            ""
        )
        invalid.forEach { raw ->
            assertEquals("坏输入应原样回退：$raw", AppKey(raw, 0), AppKey.parse(raw))
            assertFalse("坏输入不应合法：$raw", AppKey.isValid(raw))
        }
        assertFalse(AppKey.isValid(null))
    }

    @Test
    fun `rom parser treats second segment as uid and divides by user offset`() {
        assertEquals(AppKey("com.target", 999), AppKey.parseRomKey("com.target,,99900000"))
        assertEquals(AppKey("com.target", 0), AppKey.parseRomKey("com.target,,999"))
        assertEquals(AppKey("com.target", 0), AppKey.parseRomKey("com.target,,0"))
        assertEquals(AppKey("com.target,,user999", 0), AppKey.parseRomKey("com.target,,user999"))
        assertEquals(AppKey("com.target,,1000000", 0), AppKey.parseRomKey("com.target,,1000000"))
    }

    @Test
    fun `supported users are limited to main and xspace`() {
        assertEquals(0, AppKey.CURRENT_USER_ID)
        assertEquals(AppKey.CURRENT_USER_ID, AppKey.MAIN_USER_ID)
        assertEquals(999, AppKey.XSPACE_USER_ID)
        assertEquals(setOf(0, 999), AppKey.SUPPORTED_USER_IDS)
        assertTrue(AppKey.isSupported(0))
        assertTrue(AppKey.isSupported(AppKey("com.target", 999)))
        assertFalse(AppKey.isSupported(10))
    }
}
