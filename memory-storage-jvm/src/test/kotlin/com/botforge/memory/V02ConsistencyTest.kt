package com.botforge.memory

import com.botforge.memory.storage.jvm.SqliteMemoryDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

private fun sk(chat: String = "u1", type: ChatType = ChatType.PRIVATE, bot: String = "bot1", platform: String = "qq") =
    SessionKey(platform, bot, type, chat)

private fun sjson(conv: String = "摘要"): String = Json.stringify(
    StructuredSummaryJson.toMap(
        StructuredSummary(
            conversationSummary = conv, userFacts = listOf("f"), userPreferences = listOf("p"),
            importantEvents = listOf("e"), decisions = listOf("d"), activeTasks = listOf("t"),
            pendingQuestions = emptyList(), importantEntities = listOf("en"), recentContext = "r",
        )
    )
)

private class FixedGenerator(var text: String?) : SummaryGenerator {
    var calls = 0
    var failOnCall = -1
    override suspend fun generate(input: SummaryInput): String? {
        calls++
        if (failOnCall == calls) throw IllegalStateException("boom")
        return text
    }
}

private fun msg(id: String, content: String, role: MessageRole = MessageRole.USER) =
    MemoryMessage(role = role, content = content, messageId = id)

class V02ConsistencyTest {

    @Test
    fun extractionWatermarkOnlyAdvancesAfterAllWritesSucceed() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = sk("wm1")
        val first = object : MemoryExtractor {
            override suspend fun extract(input: ExtractionInput) = listOf(
                MemoryCandidate(MemoryCategory.FACT, "ok", "正常记忆", 0.6, SourceType.EXPLICIT_USER, listOf(input.messages.first().messageId)),
                MemoryCandidate(MemoryCategory.FACT, "bad", "会失败", 0.6, SourceType.EXPLICIT_USER, listOf(input.messages.first().messageId)),
            )
        }
        var failBad = true
        val txDao = object : MemoryDao by dao {
            override fun <T> transaction(block: (MemoryDao) -> T): T = dao.transaction { tx ->
                block(FlakyDao(tx, { failBad }))
            }
        }
        val e2 = MemoryOrchestrator(txDao, EngineConfig(modelId = "m"), null, first, null)
        e2.appendMessage(s, msg("m1", "记住 正常记忆"))
        e2.appendMessage(s, msg("m2", "记住 会失败"))
        val report = e2.extractMemoriesDetailed(s, "m")
        assertEquals(ExtractionStatus.PARTIAL_FAILURE, report.status)
        assertTrue(report.records.isEmpty())
        assertEquals(0L, e2.extractionWatermark(s))
        assertTrue(e2.getMemories(s).isEmpty())

        failBad = false
        val retry = e2.extractMemoriesDetailed(s, "m")
        assertEquals(ExtractionStatus.EXTRACTED, retry.status)
        assertEquals(2, retry.records.size)
        assertEquals(2L, retry.watermark)
        assertEquals(2L, e2.extractionWatermark(s))
        assertEquals(2, e2.getMemories(s).size)

        val again = e2.extractMemoriesDetailed(s, "m")
        assertEquals(ExtractionStatus.EMPTY, again.status)
        assertEquals(2, e2.getMemories(s).size)
    }

    @Test
    fun extractorFailureKeepsWatermarkForRetry() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = sk("wm2")
        var fail = true
        val extractor = object : MemoryExtractor {
            override suspend fun extract(input: ExtractionInput): List<MemoryCandidate> {
                if (fail) throw IllegalStateException("model down")
                return input.messages.map {
                    MemoryCandidate(MemoryCategory.FACT, it.messageId, it.content, 0.5, SourceType.EXPLICIT_USER, listOf(it.messageId))
                }
            }
        }
        val engine = MemoryOrchestrator(dao, EngineConfig(modelId = "m"), null, extractor, null)
        val s0 = sk("wm2b")
        engine.appendMessage(s, msg("m1", "记住 第一"))
        assertEquals(ExtractionStatus.RETRYABLE_FAILURE, engine.extractMemoriesDetailed(s, "m").status)
        assertEquals(0L, engine.extractionWatermark(s))
        fail = false
        val ok = engine.extractMemoriesDetailed(s, "m")
        assertEquals(ExtractionStatus.EXTRACTED, ok.status)
        assertEquals(1L, ok.watermark)
        assertEquals(1, engine.getMemories(s).size)
    }

    @Test
    fun idempotentWriteAndDuplicateSuppression() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = sk("idem")
        val extractor = object : MemoryExtractor {
            override suspend fun extract(input: ExtractionInput) = input.messages.map {
                MemoryCandidate(MemoryCategory.FACT, "城市", "用户住在上海", 0.8, SourceType.EXPLICIT_USER, listOf(it.messageId))
            }
        }
        val engine = MemoryOrchestrator(dao, EngineConfig(modelId = "m"), null, extractor, null)
        engine.appendMessage(s, msg("m1", "我住在上海"))
        assertEquals(1, engine.extractMemories(s).size)
        engine.appendMessage(s, msg("m2", "我住在上海"))
        val second = engine.extractMemories(s)
        assertEquals(1, second.size)
        val all = engine.getMemories(s)
        assertEquals(1, all.size)
        assertEquals(listOf("m1", "m2"), all[0].sourceMessageIds)
        assertEquals(2, all[0].version)
        assertTrue(all[0].dedupKey.isNotBlank())

        val manual = engine.extractMemories(s)
        assertTrue(manual.isEmpty() || manual.size <= 1)
        assertEquals(1, engine.getMemories(s).size)
    }

    @Test
    fun duplicateMessageIdIsIdempotentButContentStillProcessed() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val engine = MemoryOrchestrator(dao, EngineConfig(modelId = "m"), null, RuleBasedMemoryExtractor(), null)
        val s = sk("dupmsg")
        val first = engine.appendMessage(s, msg("same", "记住 我喜欢蓝色"))
        val second = engine.appendMessage(s, msg("same", "记住 我喜欢蓝色"))
        assertEquals(first.id, second.id)
        assertEquals(1, engine.getMessages(s).size)
        assertEquals(1, engine.extractMemories(s).size)
    }

    @Test
    fun compactionTargetsTokenBudgetNotFixedMessageCount() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val gen = FixedGenerator(sjson("摘要"))
        val s = sk("target")
        val engine = MemoryOrchestrator(
            dao,
            EngineConfig(modelContextWindow = 400, maxOutputTokens = 80, compactThreshold = 0.60, targetUsageAfterCompact = 0.38, keepRecentMessages = 50, modelId = "m"),
            gen, null, null,
        )
        for (i in 1..12) engine.appendMessage(s, msg("m$i", "消息" + "x".repeat(60)))
        val ctx = engine.buildContext(
            ContextRequest(session = s, currentUserMessage = "hi", modelContextWindow = 400, maxOutputTokens = 80, compactThreshold = 0.60, targetUsageAfterCompact = 0.38, keepRecentMessages = 50, modelId = "m")
        )
        assertTrue(ctx.compactionTriggered)
        assertEquals(1, ctx.activeSummaryVersion)
        assertTrue(ctx.contextUsage <= 0.40, "压缩后使用率应在 35%-40% 左右，实际 ${ctx.contextUsage}")
        assertTrue(ctx.contextUsage >= 0.0)
        val kept = ctx.blocks.firstOrNull { it.type == ContextBlockType.RECENT_MESSAGES }?.sourceIds ?: emptyList()
        assertTrue(kept.size < 12, "应按预算而不是按消息数保留：${kept.size}")
        assertTrue(kept.contains("m12"))
        assertEquals(12, engine.getMessages(s).size)
    }

    @Test
    fun summaryIsTrimmedWhenOverBudgetAndFailedCompactionRollsBack() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val huge = StructuredSummary(
            conversationSummary = "很长".repeat(400), userFacts = List(50) { "fact$it" },
            userPreferences = List(30) { "pref$it" }, importantEvents = List(30) { "event$it" },
            decisions = List(20) { "d$it" }, activeTasks = List(10) { "t$it" },
        )
        val gen = FixedGenerator(Json.stringify(StructuredSummaryJson.toMap(huge)))
        val s = sk("trim")
        val engine = MemoryOrchestrator(
            dao, EngineConfig(modelContextWindow = 300, maxOutputTokens = 50, targetUsageAfterCompact = 0.38, keepRecentMessages = 2, modelId = "m"), gen, null, null,
        )
        for (i in 1..6) engine.appendMessage(s, msg("m$i", "内容内容" + i))
        val r = engine.compactContext(s)
        assertTrue(r.succeeded)
        val hist = engine.getSummaryHistory(s).single()
        assertTrue(hist.tokenEstimate <= (300 * 0.38).toInt())
        assertNotNull(hist.renderedText)

        gen.text = "{broken"
        for (i in 7..12) engine.appendMessage(s, msg("m$i", "内容内容" + i))
        val failed = engine.compactContext(s)
        assertEquals(CompactionStatus.FAILED, failed.status)
        assertEquals(1, engine.getSummaryHistory(s).size)
        assertTrue(engine.getSummaryHistory(s).single().isActive)
    }

    @Test
    fun currentUserMessageNeverDuplicatedInContext() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = sk("dupctx")
        val engine = MemoryOrchestrator(dao, EngineConfig(modelId = "m"), null, RuleBasedMemoryExtractor(), null)
        engine.appendMessage(s, msg("m1", "你好"))
        engine.appendMessage(s, msg("m2", "现在几点了"))
        val ctx = engine.buildContext(ContextRequest(session = s, currentUserMessage = "现在几点了", modelContextWindow = 8192, maxOutputTokens = 256, modelId = "m"))
        val currentBlocks = ctx.blocks.filter { it.type == ContextBlockType.CURRENT_USER_MESSAGE }
        assertEquals(1, currentBlocks.size)
        val recent = ctx.blocks.first { it.type == ContextBlockType.RECENT_MESSAGES }
        assertFalse(recent.sourceIds.contains("m2"), "当前消息不应作为历史重复注入")
        assertTrue(ctx.currentUserMessageInjectedOnce)
        assertEquals(1, ctx.renderedPrompt.split("现在几点了").size - 1)

        val persist = engine.buildContext(
            ContextRequest(session = s, currentUserMessage = "新问题", modelContextWindow = 8192, maxOutputTokens = 256, persistCurrentUserMessage = true, modelId = "m")
        )
        assertEquals(1, persist.blocks.count { it.type == ContextBlockType.CURRENT_USER_MESSAGE })
        assertEquals(1, persist.renderedPrompt.split("新问题").size - 1)
        val again = engine.buildContext(ContextRequest(session = s, currentUserMessage = "新问题", modelContextWindow = 8192, maxOutputTokens = 256, modelId = "m"))
        assertEquals(1, again.renderedPrompt.split("新问题").size - 1)
        assertFalse(again.blocks.first { it.type == ContextBlockType.RECENT_MESSAGES }.sourceIds.contains(again.blocks.last().sourceIds.firstOrNull() ?: ""))
    }

    @Test
    fun differentTokenizersProduceDifferentBudgets() = runBlocking {
        val charCounter = object : TokenCounter {
            override val name = "char"
            override fun count(text: String): Int = text.length
        }
        TokenizerRegistry.register(charCounter)
        TokenizerRegistry.registerForModel("model-char", charCounter)
        try {
            val dao = SqliteMemoryDao(":memory:")
            val s = sk("tok")
            val engine = MemoryOrchestrator(dao, EngineConfig(modelId = "model-char", keepRecentMessages = 2), FixedGenerator(sjson()), null, null)
            for (i in 1..5) engine.appendMessage(s, msg("m$i", "abcdefghij" + i))
            val ctxChar = engine.buildContext(ContextRequest(session = s, currentUserMessage = "hello world", modelContextWindow = 100000, maxOutputTokens = 100, modelId = "model-char", tokenizer = "char"))
            assertEquals("char", ctxChar.tokenizer)
            val ctxConservative = engine.buildContext(ContextRequest(session = s, currentUserMessage = "hello world", modelContextWindow = 100000, maxOutputTokens = 100, modelId = "other-model", tokenizer = "conservative"))
            assertEquals("conservative", ctxConservative.tokenizer)
            assertTrue(ctxChar.estimatedRequestTokens > ctxConservative.estimatedRequestTokens)
            assertEquals(charCounter, TokenizerRegistry.forModel("model-char", "conservative"))
            assertEquals("conservative", TokenizerRegistry.forModel("unknown-model", "conservative").name)
        } finally {
            TokenizerRegistry.unregister("char")
        }
    }

    @Test
    fun toolCallHistoryPreservedThroughCompaction() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = sk("tools")
        val engine = MemoryOrchestrator(dao, EngineConfig(modelId = "m", keepRecentMessages = 1), FixedGenerator(sjson()), null, null)
        engine.appendMessage(s, msg("m1", "开始"))
        engine.appendMessage(
            s,
            MemoryMessage(
                role = MessageRole.ASSISTANT, type = MessageType.TOOL_CALL, content = "查天气", messageId = "m2",
                toolName = "weather", toolCallId = "call-1", toolArguments = "{\"city\":\"Shanghai\"}", toolStatus = ToolExecutionStatus.PENDING,
            ),
        )
        engine.appendMessage(
            s,
            MemoryMessage(
                role = MessageRole.TOOL, type = MessageType.TOOL_RESULT, content = "晴 26 摄氏度", messageId = "m3",
                toolName = "weather", toolCallId = "call-1", toolStatus = ToolExecutionStatus.SUCCESS, toolResultRef = "blob:w1",
            ),
        )
        engine.updateTaskContext(s, TaskContextRecord(sessionId = s.stableId(), goal = "查天气", currentStep = "读结果", toolStates = mapOf("weather" to "SUCCESS")))
        for (i in 4..7) engine.appendMessage(s, msg("m$i", "后续$i"))
        val r = engine.compactContext(s)
        assertTrue(r.succeeded)
        val all = engine.getMessages(s)
        assertEquals(7, all.size)
        val call = all.first { it.messageId == "m2" }
        assertEquals("weather", call.toolName)
        assertEquals("call-1", call.toolCallId)
        assertEquals("{\"city\":\"Shanghai\"}", call.toolArguments)
        assertEquals(ToolExecutionStatus.PENDING, call.toolStatus)
        val result = all.first { it.messageId == "m3" }
        assertEquals(ToolExecutionStatus.SUCCESS, result.toolStatus)
        assertEquals("blob:w1", result.toolResultRef)
        assertEquals("SUCCESS", engine.getTaskContext(s)?.toolStates?.get("weather"))
        val ctx = engine.buildContext(ContextRequest(session = s, currentUserMessage = "天气怎么样", modelContextWindow = 8192, maxOutputTokens = 256, keepRecentMessages = 1, modelId = "m"))
        assertTrue(ctx.blocks.any { it.type == ContextBlockType.TASK_CONTEXT && it.text.contains("weather=SUCCESS") })
    }

    @Test
    fun multiSessionConcurrentIsolation() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val engine = MemoryOrchestrator(dao, EngineConfig(modelId = "m"), null, RuleBasedMemoryExtractor(), null)
        val sessions = listOf(
            sk("g1", ChatType.GROUP, "bot1"), sk("g1", ChatType.PRIVATE, "bot1"),
            sk("g2", ChatType.GROUP, "bot1"), sk("g1", ChatType.GROUP, "bot2"),
        )
        (0..39).map { i ->
            async(Dispatchers.Default) {
                val session = sessions[i % sessions.size]
                engine.appendMessage(session, msg("msg-$i", "记住 会话${i % 4} 内容$i"))
                engine.extractMemories(session)
            }
        }.awaitAll()
        val totals = sessions.map { engine.getMemories(it).size }
        assertEquals(40, totals.sum())
        assertTrue(totals.all { it == 10 })
        for (session in sessions) {
            val mems = engine.getMemories(session)
            assertTrue(mems.all { it.sessionId == session.stableId() })
            val firstId = mems.first().title.substringAfterLast("内容").toInt()
            assertTrue(mems.all { it.title.substringAfterLast("内容").toInt() % 4 == firstId % 4 })
        }
    }

    @Test
    fun databaseTransactionRollsBackOnFailure() {
        val dao = SqliteMemoryDao(":memory:")
        dao.ensureSession(sk("tx"), 1L)
        dao.insertMessage("${sk("tx").stableId()}", msg("m1", "a"))
        val before = dao.countMemories()
        try {
            dao.transaction { tx ->
                tx.insertMemory(
                    MemoryRecord("mem-tx", MemoryScope.SESSION, sk("tx").stableId(), MemoryCategory.FACT, "t", "c", 0.5, 0.5, SourceType.EXPLICIT_USER, listOf("m1"), MemoryStatus.ACTIVE, 1, null, null, sk("tx").stableId(), "", 1L, 1L)
                )
                throw IllegalStateException("boom")
            }
        } catch (_: IllegalStateException) {
        }
        assertEquals(before, dao.countMemories())
        assertEquals(0L, dao.extractionWatermark(sk("tx").stableId()))
        val committed = dao.transaction { tx ->
            tx.compareAndSetExtractionWatermark(sk("tx").stableId(), 0L, 1L)
        }
        assertTrue(committed)
        assertEquals(1L, dao.extractionWatermark(sk("tx").stableId()))
        assertFalse(dao.compareAndSetExtractionWatermark(sk("tx").stableId(), 0L, 2L))
        assertEquals(1L, dao.extractionWatermark(sk("tx").stableId()))
        dao.close()
    }

    @Test
    fun dedupUniqueConstraintAndMigration() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = sk("mig")
        val engine = MemoryOrchestrator(dao, EngineConfig(modelId = "m"), null, KeywordOnlyExtractor(), null)
        engine.appendMessage(s, msg("m1", "记住 喜欢深色模式"))
        assertEquals(1, engine.extractMemories(s).size)
        val mem = engine.getMemories(s).single()
        assertTrue(mem.dedupKey.isNotBlank())
        kotlinx.coroutines.runBlocking {
            val again = MemoryManager(dao).ingest(
                s,
                MemoryCandidate(MemoryCategory.FACT, "喜欢深色模式", "喜欢深色模式", 0.9, SourceType.EXPLICIT_USER, listOf("m2")),
                null,
            )
            assertNotNull(again)
            assertEquals(mem.memoryId, again!!.memoryId)
            assertEquals(2, again.version)
            assertEquals(1, engine.getMemories(s).size)
        }
        dao.close()
    }

    @Test
    fun sameSessionDifferentAgentAndBotIsolation() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val engine = MemoryOrchestrator(dao, EngineConfig(modelId = "m"), null, RuleBasedMemoryExtractor(), null)
        val base = sk("same-chat", ChatType.GROUP, "botA")
        val otherBot = sk("same-chat", ChatType.GROUP, "botB")
        val otherPlatform = sk("same-chat", ChatType.GROUP, "botA", "telegram")
        engine.appendMessage(base, MemoryMessage(role = MessageRole.USER, content = "记住 我喜欢咖啡", messageId = "m1", agentId = "agent-1"))
        engine.extractMemories(base)
        engine.appendMessage(base, MemoryMessage(role = MessageRole.USER, content = "继续", messageId = "m2", agentId = "agent-2"))
        assertEquals(1, engine.getMemories(base).size)
        assertTrue(engine.getMemories(otherBot).isEmpty())
        assertTrue(engine.getMemories(otherPlatform).isEmpty())
        assertEquals(listOf("agent-1", "agent-2"), engine.getMessages(base).map { it.agentId })
    }
}

private class FlakyDao(
    private val delegate: MemoryDao,
    private val fail: () -> Boolean,
) : MemoryDao by delegate {
    override fun insertMemory(memory: MemoryRecord): MemoryRecord {
        if (fail() && memory.title == "bad") throw IllegalStateException("disk full")
        return delegate.insertMemory(memory)
    }
    override fun <T> transaction(block: (MemoryDao) -> T): T = delegate.transaction { block(this) }
}

private class KeywordOnlyExtractor : MemoryExtractor {
    override suspend fun extract(input: ExtractionInput): List<MemoryCandidate> = input.messages
        .filter { it.role == MessageRole.USER && it.content.startsWith("记住") }
        .map { m ->
            val body = m.content.removePrefix("记住").trim()
            MemoryCandidate(MemoryCategory.FACT, body, body, 0.7, SourceType.EXPLICIT_USER, listOf(m.messageId))
        }
}
