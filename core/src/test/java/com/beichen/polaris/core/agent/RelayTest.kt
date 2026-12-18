package com.beichen.polaris.core.agent

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「人机接力」纯口径（§11.19.2 ②）。
 *
 * 每条对应一种「安静地坏掉」的错法：
 * - 校验放过空 need：模型交出一张没有主句子的卡，用户不知道要做什么；
 * - 交回时不提醒看屏：模型拿着用户操作前的旧画面继续推理；
 * - 超时按「按假设继续」：对着一张没填的验证码页往下点（与 ask_user 的语义相反）；
 * - 第二张卡顶掉第一张：两个交接互相覆盖；
 * - 旧卡 id 能交回：残留的卡片误触把新的交接关掉。
 */
class RelayTest {

    @After
    fun tearDown() {
        RelayBroker.reset()
    }

    private suspend fun awaitCard(): RelayBroker.Card {
        repeat(10_000) {
            RelayBroker.pending.value?.let { return it }
            yield()
        }
        throw AssertionError("接力卡一直没有出现")
    }

    @Test
    fun `校验：need 必填、长度有上限、doing 与 then 可空`() {
        assertNotNull("空 need 必须拒绝", Relay.validate("", "", ""))
        assertNotNull("need 超过上限要拒绝", Relay.validate("", "a".repeat(Relay.MAX_NEED + 1), ""))
        assertNull("need 恰在上限应通过", Relay.validate("", "a".repeat(Relay.MAX_NEED), ""))
        assertNotNull("doing 超长要拒绝", Relay.validate("a".repeat(Relay.MAX_SIDE + 1), "ok", ""))
        assertNotNull("then 超长要拒绝", Relay.validate("", "ok", "a".repeat(Relay.MAX_SIDE + 1)))
        assertNull("只有 need 也能通过", Relay.validate("", "输入验证码", ""))
    }

    @Test
    fun `文案：交回后先说看屏、再说别重做`() {
        val s = Relay.handedBack()
        assertTrue("交回后必须让模型先看当前屏幕：$s", "看一眼当前屏幕" in s)
        assertTrue("交回后必须说别重做已完成步骤：$s", "不要重做" in s)
    }

    @Test
    fun `文案：超时与 ask_user 相反——明说不要自己继续`() {
        val t = Relay.timeout(300)
        assertTrue("要带秒数：$t", "300" in t)
        assertTrue("必须明说不要自己继续：$t", "不要自己继续" in t)
        assertTrue("要告诉模型停下来并说明：$t", "停下" in t)
        assertFalse("不能出现 ask_user 那句按假设继续：$t", "按最合理的默认假设继续" in t)
    }

    @Test
    fun `挂起后交回：拿到 Back，卡片出现再消失`() = runBlocking {
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            RelayBroker.handOff("已打开登录页", "输入验证码", "点确认")
        }
        val card = awaitCard()
        assertEquals("做到哪应保留", "已打开登录页", card.doing)
        assertEquals("请你应保留", "输入验证码", card.need)
        assertEquals("交回后应保留", "点确认", card.then)
        assertTrue("交回应成功", RelayBroker.handBack(card.id))
        assertEquals("交回的结局应是 Back", RelayBroker.Outcome.Back, job.await())
        assertNull("交回后卡片应消失", RelayBroker.pending.value)
    }

    @Test
    fun `超时：用户没回来，结局是 Timeout 且卡片收走`() = runBlocking {
        val r = RelayBroker.handOff("", "输入验证码", "", timeoutSec = 0)
        assertEquals("应超时", RelayBroker.Outcome.Timeout, r)
        assertNull("超时后卡片应消失", RelayBroker.pending.value)
    }

    @Test
    fun `并发提交返回 Busy，不顶掉前一张卡`() = runBlocking {
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            RelayBroker.handOff("", "第一件事", "")
        }
        val card = awaitCard()
        val second = RelayBroker.handOff("", "第二件事", "")
        assertEquals("第二张卡应被拒", RelayBroker.Outcome.Busy, second)
        assertEquals("第一张卡不能被顶掉", "第一件事", RelayBroker.pending.value?.need)
        RelayBroker.handBack(card.id)
        assertEquals(RelayBroker.Outcome.Back, job.await())
    }

    @Test
    fun `旧卡 id 不匹配不能交回；cancel 结局是 Cancelled`() = runBlocking {
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            RelayBroker.handOff("", "做事", "")
        }
        val card = awaitCard()
        assertFalse("错 id 应返回 false", RelayBroker.handBack("wrong-id"))
        assertEquals("错 id 不该清掉卡片", card.id, RelayBroker.pending.value?.id)
        assertTrue("cancel 应成功", RelayBroker.cancel())
        assertEquals("cancel 的结局应是 Cancelled", RelayBroker.Outcome.Cancelled, job.await())
        assertNull("cancel 后卡片应消失", RelayBroker.pending.value)
    }

    @Test
    fun `reset 清掉待交接卡片且不留下悬挂状态`() = runBlocking {
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            RelayBroker.handOff("", "做事", "")
        }
        awaitCard()
        RelayBroker.reset()
        assertNull("reset 后卡片应消失", RelayBroker.pending.value)
        runCatching { job.await() }
        assertFalse("reset 后旧 id 也交不回", RelayBroker.handBack("anything"))
    }
}
