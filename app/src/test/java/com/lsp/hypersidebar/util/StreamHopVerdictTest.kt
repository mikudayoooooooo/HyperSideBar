package com.lsp.hypersidebar.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 触发链判定阶梯（2026-11-26，issue #18）。
 *
 * 为什么值得单测：这条阶梯是"用户导出一份报告 → 我们一句话定性"的唯一出口，
 * 一旦某个分支的顺序被后来的改动打乱（例如把 H3 的判断挪到 uid 之前），
 * **结果仍然是一个合理的字符串**，没有任何编译期或运行期信号 —— 只会把排障带偏。
 * 这里的六个用例就是那份判定表的可执行版本。
 *
 * 载荷格式与 `RelayGestureSink.statusLine()` / `SystemUiInputSpy.statusLine()` 一致：
 * `k=v;k=v`，值内无分号。
 */
class StreamHopVerdictTest {

    private fun ui(
        build: String = "ui-2026112602",
        sink: String = "on",
        rxIntent: Long = 1,
        accepted: Long = 1,
        rejToken: Long = 0,
        rejGate: Long = 0,
        lagMax: Long = 10,
        gate: String = "isOs4=1 mod=1 brk=0 dead=0",
    ): Map<String, String> = SelfCheck.parseStatus(
        "build=$build;sink=$sink;exported=1;rxIntent=$rxIntent;rxEvent=$rxIntent;" +
            "rxDown=$rxIntent;accepted=$accepted;rejToken=$rejToken;rejGate=$rejGate;" +
            "nullPayload=0;ownerNull=0;rxUp=$rxIntent;lastDt=10818923;lastZone=strip;land=0;" +
            "lagFirst=8;lagMax=$lagMax;gate=$gate"
    )

    private fun sys(
        sameUid: Int = 1,
        enq: Long = 81,
        bc: Long = 81,
        fail: Long = 0,
    ): Map<String, String> = SelfCheck.parseStatus(
        "build=spy-2026112602;spy=on;os4=1;selfUid=1000;targetUid=1000;sameUid=$sameUid;" +
            "enq=$enq;bc=$bc;fail=$fail;drainNull=0;moveDrop=0;sendWaitMax=3;" +
            "lastSent=81;lastDropped=0;lastUpSent=1;tracks=0"
    )

    @Test
    fun parseStatus_splitsKeyValues_evenWithSpacesInGate() {
        val m = SelfCheck.parseStatus("build=ui-2026112602;gate=isOs4=1 mod=1 brk=0 dead=0")

        assertEquals("ui-2026112602", m["build"])
        assertEquals("isOs4=1 mod=1 brk=0 dead=0", m["gate"]) // 值里等号只取第一个 ⇒ 不切坏
    }

    @Test
    fun oldCode_uiWithoutStatus_isNotJudged() {
        val v = SelfCheck.verdictStreamHop(sys(), emptyMap())

        assertTrue("旧代码/无应答必须落在'无法判定'，实际=$v", v.startsWith("【无法判定】"))
    }

    @Test
    fun differentUid_isH1() {
        val v = SelfCheck.verdictStreamHop(sys(sameUid = 0), ui())

        assertTrue("两端 uid 不同必须是 H1，实际=$v", v.startsWith("【H1 实锤】"))
        assertTrue("要带出两端 uid 便于复核，实际=$v", v.contains("1000"))
    }

    @Test
    fun sentButZeroReceive_isNotH1BlamedOnGate() {
        val v = SelfCheck.verdictStreamHop(sys(enq = 81, bc = 81), ui(rxIntent = 0))

        assertTrue("已发但零接收 ⇒ 归投递，不是门，实际=$v", v.startsWith("【H1/H2】"))
    }

    @Test
    fun rejectedByGate_isH3_andQuotesGateBreakdown() {
        val v = SelfCheck.verdictStreamHop(
            sys(),
            ui(accepted = 0, rejGate = 3, gate = "isOs4=1 mod=0 brk=0 dead=0")
        )

        assertTrue("门拦必须是 H3，实际=$v", v.startsWith("【H3】"))
        assertTrue("必须把四项分解带出来（否则还要再问一轮），实际=$v", v.contains("mod=0"))
    }

    @Test
    fun rejectedByToken_isH4() {
        val v = SelfCheck.verdictStreamHop(sys(), ui(accepted = 0, rejToken = 81))

        assertTrue("令牌拒绝必须是 H4（且优先于门/延迟），实际=$v", v.startsWith("【H4】"))
    }

    @Test
    fun lateDelivery_isH2_evenWhenAccepted() {
        val v = SelfCheck.verdictStreamHop(sys(), ui(lagMax = 620))

        assertTrue("延迟 >300ms 必须报 H2，实际=$v", v.startsWith("【H2 实锤】"))
    }

    @Test
    fun acceptedWithSmallLag_pointsAtStateMachine() {
        val v = SelfCheck.verdictStreamHop(sys(), ui(accepted = 2, lagMax = 12))

        assertTrue("投递与门都正常时不许再甩给投递层，实际=$v", v.startsWith("【投递与门都正常】"))
        assertTrue("要指向状态机的 reason= 行，实际=$v", v.contains("reason="))
    }

    @Test
    fun sinkNotRegistered_isCalledOutBeforeAnythingElse() {
        val v = SelfCheck.verdictStreamHop(sys(sameUid = 0), ui(sink = "off"))

        assertTrue("sink 没装上时 uid 差异不是首因，实际=$v", v.startsWith("【H5'】"))
    }
}
