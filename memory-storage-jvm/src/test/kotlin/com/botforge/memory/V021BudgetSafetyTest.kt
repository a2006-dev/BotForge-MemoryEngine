package com.botforge.memory

import com.botforge.memory.storage.jvm.SqliteMemoryDao
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private fun bkey(chat: String = "u1") = SessionKey("qq", "bot1", ChatType.PRIVATE, chat)

private fun bmsg(id: String, content: String, role: MessageRole = MessageRole.USER) =
    MemoryMessage(role = role, content = content, messageId = id)

private class BudgetSummaryGenerator(var text: String?) : SummaryGenerator {
    var calls = 0
    override suspend fun generate(input: SummaryInput): String? {
        calls++
        return text
    }
}

private fun bsummaryJson(conv: String = "摘要"): String = Json.stringify(
    StructuredSummaryJson.toMap(StructuredSummary(conversationSummary = conv))
)

class V021BudgetSafetyTest {

    @Test
    fun longSystemPromptAndManyToolsCauseBudgetInsufficient() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = bkey("sys")
        val engine = MemoryOrchestrator(dao, EngineConfig(modelContextWindow = 512, maxOutputTokens = 64, modelId = "m"), null, null, null)
        val ctx = engine.buildContext(
            ContextRequest(
                session = s,
                currentUserMessage = "hi",
                systemPrompt = "系统提示".repeat(300),
                toolDefinitions = List(40) { i -> "tool_$i: " + "定义".repeat(40) },
                modelContextWindow = 512,
                maxOutputTokens = 64,
                modelId = "m",
            )
        )
        assertEquals(ContextStatus.BUDGET_INSUFFICIENT, ctx.status)
        assertTrue(ctx.budgetExceededByTokens > 0)
        assertTrue(ctx.estimatedRequestTokens > 0)
        assertTrue(ctx.blocks.any { it.type == ContextBlockType.CURRENT_USER_MESSAGE })
        assertTrue(ctx.blocks.none { it.type == ContextBlockType.RECENT_MESSAGES || it.type == ContextBlockType.LONG_TERM_MEMORY || it.type == ContextBlockType.SUMMARY })
    }

    @Test
    fun longTermMemoryIsTrimmedToBudget() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = bkey("mem")
        val engine = MemoryOrchestrator(dao, EngineConfig(modelContextWindow = 1200, maxOutputTokens = 100, modelId = "m"), null, RuleBasedMemoryExtractor(), null)
        for (i in 1..6) {
            engine.appendMessage(s, bmsg("m$i", "记住 我的偏好是第${i}种方案 " + "很长的记忆内容".repeat(30)))
            engine.extractMemories(s)
        }
        val ctx = engine.buildContext(
            ContextRequest(
                session = s, currentUserMessage = "回想一下我的偏好",
                modelContextWindow = 1200, maxOutputTokens = 100, modelId = "m",
            )
        )
        assertTrue(ctx.status != ContextStatus.BUDGET_INSUFFICIENT)
        assertTrue(ctx.estimatedRequestTokens <= 1200)
        val memBlock = ctx.blocks.firstOrNull { it.type == ContextBlockType.LONG_TERM_MEMORY }
        assertNotNull(memBlock)
        assertTrue(memBlock!!.tokenCount <= ctx.budget.longTermMemoryTokens + 2)
        assertTrue(memBlock.tokenCount < tokenizerCount(engine.getMemories(s).joinToString("\n") { it.content }))
    }

    private fun tokenizerCount(text: String): Int = TokenizerRegistry.get().count(text)

    @Test
    fun taskContextIsTrimmedToBudget() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = bkey("task")
        val engine = MemoryOrchestrator(dao, EngineConfig(modelContextWindow = 600, maxOutputTokens = 60, modelId = "m"), null, null, null)
        engine.updateTaskContext(
            s,
            TaskContextRecord(
                sessionId = "ignored",
                goal = "目标任务",
                completedSteps = List(30) { "step-$it " + "步骤说明".repeat(15) },
                currentStep = "当前步骤 " + "细节".repeat(60),
                decisions = List(20) { "decision-$it " + "决策内容".repeat(10) },
                pendingQuestions = List(10) { "question-$it " + "问题".repeat(10) },
                toolStates = mapOf("t1" to "ok"),
            ),
        )
        val ctx = engine.buildContext(
            ContextRequest(
                session = s, currentUserMessage = "下一步",
                modelContextWindow = 600, maxOutputTokens = 60, modelId = "m",
            )
        )
        assertTrue(ctx.status != ContextStatus.BUDGET_INSUFFICIENT)
        assertTrue(ctx.estimatedRequestTokens <= 600)
        val taskBlock = ctx.blocks.firstOrNull { it.type == ContextBlockType.TASK_CONTEXT }
        assertNotNull(taskBlock)
        assertTrue(taskBlock!!.tokenCount < 100, "任务上下文应被裁剪到预算内，实际 ${taskBlock.tokenCount}")
    }

    @Test
    fun zeroTargetHistoryTokensTrimsSummaryAndNeverClaimsOverBudgetSuccess() = runBlocking {
        val zeroGen = BudgetSummaryGenerator(bsummaryJson("很长的摘要".repeat(200)))
        val zeroEngine = MemoryOrchestrator(
            dao = SqliteMemoryDao(":memory:"),
            config = EngineConfig(modelContextWindow = 300, maxOutputTokens = 50, targetUsageAfterCompact = 0.0, modelId = "m"),
            summaryGenerator = zeroGen, memoryExtractor = null, conflictResolver = null,
        )
        val s = bkey("zero")
        for (i in 1..5) zeroEngine.appendMessage(s, bmsg("m$i", "消息内容$i"))
        val r = zeroEngine.compactContext(s)
        assertEquals(0, r.targetTokens)
        assertFalse(r.succeeded, "target=0 时摘要无法压到 0，不能标记成功")
        assertTrue(zeroEngine.getSummaryHistory(s).isEmpty(), "失败时不应保存超预算摘要")
        val ctx = zeroEngine.buildContext(
            ContextRequest(session = s, currentUserMessage = "继续", modelContextWindow = 300, maxOutputTokens = 50, modelId = "m")
        )
        assertTrue(ctx.estimatedRequestTokens <= 300)

        val smallGen = BudgetSummaryGenerator(bsummaryJson("摘要".repeat(200)))
        val smallEngine = MemoryOrchestrator(
            dao = SqliteMemoryDao(":memory:"),
            config = EngineConfig(modelContextWindow = 400, maxOutputTokens = 50, targetUsageAfterCompact = 0.20, modelId = "m"),
            summaryGenerator = smallGen, memoryExtractor = null, conflictResolver = null,
        )
        val s2 = bkey("small")
        for (i in 1..5) smallEngine.appendMessage(s2, bmsg("m$i", "内容内容$i" + "补充".repeat(20)))
        val r2 = smallEngine.compactContext(s2)
        assertTrue(r2.targetTokens > 0 && r2.targetTokens <= 80)
        assertTrue(r2.succeeded, "小目标下应裁剪摘要并成功: ${r2.error}")
        assertTrue(r2.tokensAfter <= r2.targetTokens)
        val hist = smallEngine.getSummaryHistory(s2).single()
        assertTrue(hist.tokenEstimate <= r2.targetTokens)
        assertTrue(hist.tokenEstimate < smallGen.text!!.length, "摘要应被 SummaryTrimmer 裁剪过")
    }

    @Test
    fun extremeLongMessageAndSummaryTrimNeverExceedsBudget() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = bkey("extreme")
        val gen = BudgetSummaryGenerator(bsummaryJson("摘要".repeat(500)))
        val engine = MemoryOrchestrator(dao, EngineConfig(modelContextWindow = 256, maxOutputTokens = 32, modelId = "m"), gen, null, null)
        engine.appendMessage(s, bmsg("m1", "巨大历史消息 ".repeat(500)))
        engine.appendMessage(s, bmsg("m2", "较短消息"))
        val ctx = engine.buildContext(
            ContextRequest(session = s, currentUserMessage = "当前问题", modelContextWindow = 256, maxOutputTokens = 32, modelId = "m")
        )
        assertTrue(ctx.estimatedRequestTokens <= 256, "最终上下文不应超过窗口: ${ctx.estimatedRequestTokens}")
        assertTrue(ctx.status == ContextStatus.TRIMMED || ctx.status == ContextStatus.OK)
        assertTrue(ctx.contextUsage <= 1.0)

        val compacted = engine.compactContext(s)
        assertTrue(compacted.tokensAfter <= compacted.targetTokens)
    }

    @Test
    fun tokenBudgetCapsModelContextWindow() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = bkey("cap")
        val engine = MemoryOrchestrator(dao, EngineConfig(modelContextWindow = 8192, maxOutputTokens = 64, modelId = "m"), null, null, null)
        for (i in 1..5) engine.appendMessage(s, bmsg("m$i", "消息" + "x".repeat(100)))
        val ctx = engine.buildContext(
            ContextRequest(
                session = s, currentUserMessage = "hi", modelContextWindow = 8192,
                maxOutputTokens = 64, tokenBudget = 400, modelId = "m",
            )
        )
        assertEquals(400, ctx.budget.contextWindow)
        assertTrue(ctx.estimatedRequestTokens <= 400)
        val defaultCtx = engine.buildContext(
            ContextRequest(session = s, currentUserMessage = "hi", modelContextWindow = 8192, maxOutputTokens = 64, modelId = "m")
        )
        assertEquals(8192, defaultCtx.budget.contextWindow)
    }
}
