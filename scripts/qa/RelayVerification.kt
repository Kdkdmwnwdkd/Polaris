/**
 * 「人机接力」harness（§11.19.2 ②，纯 JVM）。
 *
 * 单测钉每个函数的边界；这里钉**整条链路**与「代码在、接线不在」：
 *  - 行为：挂起 → 卡片出现 → 交回 / 超时 / Busy / 取消 / 旧 id 误触 / reset；
 *  - 接线：工具注册进装配器与目录、对话页挂卡片、ViewModel 能交回、停止与销毁会取消；
 *  - 边界：core 零 Android；「超时不要自己继续」「交回后先看屏」两句必须在文案里。
 */
import com.beichen.polaris.core.agent.Relay
import com.beichen.polaris.core.agent.RelayBroker
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.io.File

private var pass = 0
private var fail = 0

private fun check(name: String, body: () -> Unit) {
    try {
        body()
        pass++
        println("  PASS  $name")
    } catch (t: Throwable) {
        fail++
        println("  FAIL  $name → ${t.message}")
    }
}

private fun assertTrue(msg: String, cond: Boolean) {
    if (!cond) throw AssertionError(msg)
}

private fun assertEquals(expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("期望 $expected，实际 $actual")
}

private fun assertEquals(msg: String, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$msg：期望 $expected，实际 $actual")
}

private fun assertNull(msg: String, value: Any?) {
    if (value != null) throw AssertionError("$msg：期望 null，实际 $value")
}

private fun assertNotNull(msg: String, value: Any?) {
    if (value == null) throw AssertionError("$msg：期望非 null，实际 null")
}

private fun assertFalse(msg: String, cond: Boolean) {
    if (cond) throw AssertionError(msg)
}

private fun read(path: String): String = File(path).readText()

private suspend fun awaitCard(): RelayBroker.Card {
    repeat(10_000) {
        RelayBroker.pending.value?.let { return it }
        yield()
    }
    throw AssertionError("接力卡一直没有出现")
}

fun main() {
    RelayBroker.reset()

    // ---------------------------------------------------------------- 行为
    println("--- 行为 ---")

    check("RL-01 校验：need 必填、长度上限、doing/then 可空") {
        assertNotNull("空 need 应拒绝", Relay.validate("", "", ""))
        assertNotNull("need 超长应拒绝", Relay.validate("", "a".repeat(Relay.MAX_NEED + 1), ""))
        assertNull("need 恰在上限应通过", Relay.validate("", "a".repeat(Relay.MAX_NEED), ""))
        assertNotNull("doing 超长应拒绝", Relay.validate("a".repeat(Relay.MAX_SIDE + 1), "ok", ""))
        assertNotNull("then 超长应拒绝", Relay.validate("", "ok", "a".repeat(Relay.MAX_SIDE + 1)))
        assertNull("只有 need 应通过", Relay.validate("", "输入验证码", ""))
    }

    check("RL-02 挂起→交回：Outcome.Back，卡片出现再消失") {
        runBlocking {
            val job = async(start = CoroutineStart.UNDISPATCHED) {
                RelayBroker.handOff("已打开登录页", "输入验证码", "点确认")
            }
            val card = awaitCard()
            assertEquals("做到哪应保留", "已打开登录页", card.doing)
            assertEquals("请你应保留", "输入验证码", card.need)
            assertTrue("交回应成功", RelayBroker.handBack(card.id))
            assertEquals("交回结局应是 Back", RelayBroker.Outcome.Back, job.await())
            assertNull("交回后卡片应消失", RelayBroker.pending.value)
        }
    }

    check("RL-03 超时：Outcome.Timeout 且卡片收走") {
        runBlocking {
            val r = RelayBroker.handOff("", "输入验证码", "", timeoutSec = 0)
            assertEquals("应超时", RelayBroker.Outcome.Timeout, r)
            assertNull("超时后卡片应消失", RelayBroker.pending.value)
        }
    }

    check("RL-04 并发提交返回 Busy，不顶掉前一张卡") {
        runBlocking {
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
    }

    check("RL-05 旧卡 id 不匹配不能交回；cancel 结局是 Cancelled") {
        runBlocking {
            val job = async(start = CoroutineStart.UNDISPATCHED) {
                RelayBroker.handOff("", "做事", "")
            }
            val card = awaitCard()
            assertFalse("错 id 应返回 false", RelayBroker.handBack("wrong-id"))
            assertEquals("错 id 不该清掉卡片", card.id, RelayBroker.pending.value?.id)
            assertTrue("cancel 应成功", RelayBroker.cancel())
            assertEquals("cancel 结局应是 Cancelled", RelayBroker.Outcome.Cancelled, job.await())
            assertNull("cancel 后卡片应消失", RelayBroker.pending.value)
        }
    }

    check("RL-06 reset 清掉待交接卡片且不留下悬挂状态") {
        runBlocking {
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

    check("RL-07 文案：交回后先说看屏、再说别重做；超时明说不要自己继续") {
        val back = Relay.handedBack()
        assertTrue("交回后必须让模型先看当前屏幕：$back", "看一眼当前屏幕" in back)
        assertTrue("交回后必须说别重做已完成步骤：$back", "不要重做" in back)
        val t = Relay.timeout(300)
        assertTrue("要带秒数：$t", "300" in t)
        assertTrue("超时必须明说不要自己继续：$t", "不要自己继续" in t)
        assertTrue("要告诉模型停下来：$t", "停下" in t)
        assertFalse("不能出现 ask_user 那句按假设继续：$t", "按最合理的默认假设继续" in t)
    }

    // ---------------------------------------------------------------- 接线（源码）
    println("\n--- 接线（源码）---")
    val tool = "app/src/main/java/com/beichen/polaris/tools/HandOffTool.kt"
    val asm = "app/src/main/java/com/beichen/polaris/tools/ToolAssembler.kt"
    val catalog = "core/src/main/java/com/beichen/polaris/core/tool/ToolCatalog.kt"
    val vm = "app/src/main/java/com/beichen/polaris/ui/ChatViewModel.kt"
    val screen = "app/src/main/java/com/beichen/polaris/ui/ChatScreen.kt"
    val card = "app/src/main/java/com/beichen/polaris/ui/RelayCard.kt"
    val graph = "app/src/main/java/com/beichen/polaris/AppGraph.kt"
    val contracts = "app/src/main/java/com/beichen/polaris/ui/contract/ChatContracts.kt"
    val echo = "core/src/main/java/com/beichen/polaris/core/agent/IntentEcho.kt"
    val mcp = "core/src/main/java/com/beichen/polaris/core/mcp/server/McpTier.kt"
    val relay = "core/src/main/java/com/beichen/polaris/core/agent/Relay.kt"
    val broker = "core/src/main/java/com/beichen/polaris/core/agent/RelayBroker.kt"

    check("L-01 HandOffTool：名字、等用户、只读、调 broker 与校验、四种结局") {
        val t = read(tool)
        assertTrue("缺 name", "override val name = \"hand_off\"" in t)
        assertTrue("必须 awaitsUser（等用户不算卡死）", "override val awaitsUser = true" in t)
        assertTrue("必须 readOnly（交回本身无副作用）", "override val readOnly = true" in t)
        assertTrue("缺校验调用", "Relay.validate(doing, need, then)" in t)
        assertTrue("缺 broker 挂起调用", "broker.handOff(doing, need, then, timeoutSec)" in t)
        for (o in listOf("Back", "Timeout", "Busy", "Cancelled")) {
            assertTrue("缺结局分支 $o", "RelayBroker.Outcome.$o" in t)
        }
    }

    check("L-02 装配器注册了 HandOffTool；目录里有 hand_off 条目") {
        assertTrue("装配器没注册", "register(HandOffTool())" in read(asm))
        assertTrue(
            "目录缺 hand_off 条目",
            "CatalogTool(\"hand_off\", \"agent\", Capability.SAFE)" in read(catalog)
        )
    }

    check("L-03 契约与 ViewModel：两个成员都有 override，停止与销毁都取消") {
        val c = read(contracts)
        assertTrue("契约缺 relayPending", "val relayPending: StateFlow<RelayBroker.Card?>" in c)
        assertTrue("契约缺 handBackRelay", "fun handBackRelay(cardId: String)" in c)
        val v = read(vm)
        assertTrue("ViewModel 缺 relayPending override",
            "override val relayPending: StateFlow<RelayBroker.Card?> = RelayBroker.pending" in v)
        assertTrue("ViewModel 缺 handBackRelay override",
            "override fun handBackRelay(cardId: String) { RelayBroker.handBack(cardId) }" in v)
        assertTrue("stop 与 onCleared 都要取消接力（两处）",
            v.split("PlanBroker.cancel(); RelayBroker.cancel()").size - 1 >= 2)
    }

    check("L-04 ChatScreen 挂了接力卡；卡片按钮是「我处理好了，交回」") {
        val s = read(screen)
        assertTrue("没收 collect relayPending", "vm.relayPending.collectAsStateWithLifecycle().value?.let" in s)
        assertTrue("没挂 RelayCard", "RelayCard(card = card, onHandBack = { vm.handBackRelay(card.id) })" in s)
        assertTrue("卡片缺交回按钮", "我处理好了，交回" in read(card))
    }

    check("L-05 AppGraph 登记了 RelayBroker 并能在 resetAll 里复位") {
        val g = read(graph)
        assertTrue("AppGraph 缺 RelayBroker 登记", "name = \"RelayBroker\"" in g)
        assertTrue("AppGraph 缺 reset", "reset = { RelayBroker.reset() }" in g)
        assertTrue("AppGraph 缺 import", "import com.beichen.polaris.core.agent.RelayBroker" in g)
    }

    check("L-06 等用户的工具三处名单都含 hand_off（意图回声静音、MCP 永不暴露）") {
        assertTrue("IntentEcho 静音名单缺 hand_off", "\"hand_off\"" in read(echo))
        assertTrue("McpTier 永不暴露名单缺 hand_off", "\"hand_off\"" in read(mcp))
    }

    check("L-07 core 零 Android：Relay / RelayBroker 不得引 Android") {
        for (p in listOf(relay, broker)) {
            val src = read(p)
            assertTrue("$p 引了 Android", "import android" !in src && "import androidx" !in src)
        }
    }

    println("\nRESULT PASS=$pass FAIL=$fail")
    if (fail > 0) kotlin.system.exitProcess(1)
}
