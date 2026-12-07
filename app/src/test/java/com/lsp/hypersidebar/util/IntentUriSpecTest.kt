package com.lsp.hypersidebar.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [IntentUriSpec] 的纯 JVM 测试（2026-12-06）。
 *
 * 三种写法里最容易踩的是 `intent:#Intent;…`（命令行里最常见）——旧实现把它当普通 URI
 * 走了 ACTION_VIEW，用户看到的是"没反应/打开方式选择器"。
 */
class IntentUriSpecTest {

    private val body = "#Intent;action=android.intent.action.ASSIST;" +
        "component=com.miui.voiceassist/com.xiaomi.voiceassistant.VoiceService;" +
        "S.voice_assist_start_from_key=long_press_fullscreen_gesture_line;end"

    @Test
    fun `adb style intent hash form is normalized`() {
        val out = IntentUriSpec.toIntentUriScheme("intent:$body")
        assertEquals("intent:$body", out)
    }

    @Test
    fun `bare hash intent gets prefix`() {
        val out = IntentUriSpec.toIntentUriScheme(body)
        assertEquals("intent:$body", out)
    }

    @Test
    fun `intent scheme url stays as is`() {
        val u = "intent://scan/#Intent;scheme=zxing;package=com.example;end"
        assertEquals(u, IntentUriSpec.toIntentUriScheme(u))
    }

    @Test
    fun `plain schemes are not intent`() {
        assertNull(IntentUriSpec.toIntentUriScheme("weixin://"))
        assertNull(IntentUriSpec.toIntentUriScheme("alipays://platformapi/startapp?appId=1"))
        assertNull(IntentUriSpec.toIntentUriScheme("https://example.com"))
        assertNull(IntentUriSpec.toIntentUriScheme(""))
        assertNull(IntentUriSpec.toIntentUriScheme(null))
    }

    @Test
    fun `surrounding whitespace is tolerated`() {
        // 从聊天/文档复制常带换行与缩进
        assertEquals("intent:$body", IntentUriSpec.toIntentUriScheme("  \n $body \n "))
    }

    @Test
    fun `has target requires action component or data`() {
        assertTrue(IntentUriSpec.hasTarget("android.intent.action.VIEW", null, null))
        assertTrue(IntentUriSpec.hasTarget(null, "pkg/cls", null))
        assertTrue(IntentUriSpec.hasTarget(null, null, "weixin://"))
        assertFalse("只有 extras/flag 的 Intent 不能算有目标", IntentUriSpec.hasTarget(null, null, null))
    }
}
