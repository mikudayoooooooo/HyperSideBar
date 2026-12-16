package com.lsp.hypersidebar.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 快捷方式去重判等（2026-12-15，真机重复添加「静音」磁贴事故的回归钉子）。
 * 判等按功能目标而非 id/label/enabled，覆盖 QS 内建 spec、应用磁贴、组件/服务/URI/shortcutId/组成员。
 */
class ShortcutDedupTest {

    private val mute = ShortcutAction(
        id = "a",
        kind = ShortcutKind.QS_TILE,
        label = "静音",
        serviceName = "mute"
    )

    @Test
    fun `same qs panel tile duplicates regardless of label id or enabled`() {
        val other = mute.copy(id = "b", label = "改个名", enabled = false)
        assertNotNull(ShortcutDedup.findDuplicate(other, listOf(mute)))
        // 自己不算重复（编辑页排除自身 id）
        assertNull(ShortcutDedup.findDuplicate(mute, listOf(mute)))
    }

    @Test
    fun `app tile class normalized short vs full equals`() {
        val shortForm = ShortcutAction(
            id = "x", kind = ShortcutKind.QS_TILE, label = "截图",
            packageName = "com.foo", serviceName = ".service.CaptureTileService"
        )
        val fullForm = shortForm.copy(
            id = "y", label = "截图识别",
            serviceName = "com.foo.service.CaptureTileService"
        )
        assertEquals(ShortcutDedup.keyOf(shortForm), ShortcutDedup.keyOf(fullForm))
        assertNotNull(ShortcutDedup.findDuplicate(fullForm, listOf(shortForm)))
    }

    @Test
    fun `system qs spec and app tile do not collide`() {
        val system = ShortcutAction(id = "s", kind = ShortcutKind.QS_TILE, label = "静音", serviceName = "mute")
        val component = ShortcutAction(
            id = "c", kind = ShortcutKind.COMPONENT, label = "静音",
            packageName = "com.foo", activityName = "com.foo.MuteActivity"
        )
        assertNull(ShortcutDedup.findDuplicate(component, listOf(system)))
    }

    @Test
    fun `component and activity with same target are duplicates`() {
        val comp = ShortcutAction(
            id = "c", kind = ShortcutKind.COMPONENT, label = "A",
            packageName = "com.foo", activityName = "com.foo.Main"
        )
        val act = ShortcutAction(
            id = "d", kind = ShortcutKind.ACTIVITY, label = "B",
            packageName = "com.foo", activityName = "com.foo.Main"
        )
        assertNotNull(ShortcutDedup.findDuplicate(act, listOf(comp)))
    }

    @Test
    fun `component action and extras distinguish targets`() {
        val base = ShortcutAction(
            id = "c", kind = ShortcutKind.COMPONENT, label = "小爱识屏",
            packageName = "com.xiaomi.ai", activityName = ".Service",
            action = "android.intent.action.ASSIST"
        )
        val diffAction = base.copy(action = "android.intent.action.VIEW")
        val diffExtras = base.copy(extras = mapOf("k" to "v"))
        assertNull(ShortcutDedup.findDuplicate(diffAction, listOf(base)))
        assertNull(ShortcutDedup.findDuplicate(diffExtras, listOf(base)))
        assertNotNull(ShortcutDedup.findDuplicate(base.copy(id = "e"), listOf(base)))
    }

    @Test
    fun `service vs qs tile stay distinct kinds`() {
        val svc = ShortcutAction(
            id = "s", kind = ShortcutKind.SERVICE, label = "服务",
            packageName = "com.foo", serviceName = "com.foo.Svc"
        )
        val tile = ShortcutAction(
            id = "t", kind = ShortcutKind.QS_TILE, label = "磁贴",
            packageName = "com.foo", serviceName = "com.foo.Svc"
        )
        assertNull(ShortcutDedup.findDuplicate(tile, listOf(svc)))
    }

    @Test
    fun `shortcut id and intent uri compare their own payload`() {
        val idShortcut = ShortcutAction(
            id = "1", kind = ShortcutKind.SHORTCUT_ID, label = "微信扫一扫",
            packageName = "com.tencent.mm", shortcutId = "scan"
        )
        assertNotNull(ShortcutDedup.findDuplicate(idShortcut.copy(id = "2"), listOf(idShortcut)))
        assertNull(ShortcutDedup.findDuplicate(idShortcut.copy(id = "2", shortcutId = "pay"), listOf(idShortcut)))

        val uri = ShortcutAction(
            id = "3", kind = ShortcutKind.INTENT_URI, label = "设置",
            intentUri = "android.settings.SETTINGS"
        )
        assertNotNull(ShortcutDedup.findDuplicate(uri.copy(id = "4", label = "设置2"), listOf(uri)))
        assertNull(ShortcutDedup.findDuplicate(uri.copy(id = "4", intentUri = "android.settings.WIFI"), listOf(uri)))
    }

    @Test
    fun `group members participate but groups and toolbox do not`() {
        val member = ShortcutAction(
            id = "m", kind = ShortcutKind.QS_TILE, label = "静音", serviceName = "mute"
        )
        val group = ShortcutAction(
            id = "g", kind = ShortcutKind.GROUP, label = "组",
            children = listOf(
                member,
                ShortcutAction(id = "m2", kind = ShortcutKind.QS_TILE, label = "蓝牙", serviceName = "bt")
            )
        )
        val incoming = ShortcutAction(id = "new", kind = ShortcutKind.QS_TILE, label = "静音", serviceName = "mute")
        assertEquals(member.id, ShortcutDedup.findDuplicate(incoming, listOf(group))?.id)

        val groupKey = ShortcutAction(id = "g2", kind = ShortcutKind.GROUP, label = "另一个组")
        assertNull(ShortcutDedup.keyOf(groupKey))
        assertNull(ShortcutDedup.findDuplicate(groupKey, listOf(group)))

        val toolbox = ShortcutAction(id = "tb", kind = ShortcutKind.TOOLBOX, label = "工具箱")
        assertNull(ShortcutDedup.keyOf(toolbox))
    }

    @Test
    fun `decideAdd rejects duplicate before capacity checks`() {
        val d = ShortcutStore.decideAdd(
            candidate = mute.copy(id = "new"),
            enabledCount = 0,
            storageUnits = 0,
            existing = listOf(mute)
        )
        assertEquals(ShortcutStore.AddDecision.RejectedDuplicate, d)
    }
}
