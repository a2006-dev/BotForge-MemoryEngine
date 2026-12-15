package com.botforge.memory

import com.botforge.memory.storage.jvm.SqliteMemoryDao
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private fun v22key(chat: String = "u1") = SessionKey("qq", "bot1", ChatType.PRIVATE, chat)

private fun v22msg(id: String, content: String) = MemoryMessage(role = MessageRole.USER, content = content, messageId = id)

private fun v22summaryJson(conv: String = "摘要"): String = Json.stringify(
    StructuredSummaryJson.toMap(StructuredSummary(conversationSummary = conv))
)

private class V22Generator(var text: String?) : SummaryGenerator {
    var calls = 0
    override suspend fun generate(input: SummaryInput): String? {
        calls++
        return text
    }
}

class V022StabilityFixTest {

    @Test
    fun extractionInvalidOutputDoesNotAdvanceWatermark() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = v22key("badextract")
        var reply = "抱歉，我无法提取记忆。"
        val invoker = object : ModelInvoker {
            override suspend fun invoke(request: ModelRequest): ModelResponse = ModelResponse(reply, request.modelId)
        }
        val engine = MemoryOrchestrator(dao, EngineConfig(modelId = "m"), null, PromptMemoryExtractor(invoker), null)
        engine.appendMessage(s, v22msg("m1", "我叫张三"))

        val noArray = engine.extractMemoriesDetailed(s, "m")
        assertEquals(ExtractionStatus.RETRYABLE_FAILURE, noArray.status)
        assertNotNull(noArray.error)
        assertEquals(0L, engine.extractionWatermark(s))

        reply = "[not valid json"
        val invalidJson = engine.extractMemoriesDetailed(s, "m")
        assertEquals(ExtractionStatus.RETRYABLE_FAILURE, invalidJson.status)
        assertEquals(0L, engine.extractionWatermark(s))

        reply = "{\"category\":\"FACT\"}"
        val notArray = engine.extractMemoriesDetailed(s, "m")
        assertEquals(ExtractionStatus.RETRYABLE_FAILURE, notArray.status)
        assertEquals(0L, engine.extractionWatermark(s))

        reply = "[{\"category\":\"NOPE\"},{\"title\":\"\",\"content\":\"\"}]"
        val allInvalid = engine.extractMemoriesDetailed(s, "m")
        assertEquals(ExtractionStatus.RETRYABLE_FAILURE, allInvalid.status)
        assertEquals(0L, engine.extractionWatermark(s))
        assertTrue(engine.getMemories(s).isEmpty())

        reply = "[]"
        val empty = engine.extractMemoriesDetailed(s, "m")
        assertEquals(ExtractionStatus.EMPTY, empty.status)
        assertEquals(1L, engine.extractionWatermark(s))

        engine.appendMessage(s, v22msg("m2", "我住在上海"))
        reply = "[{\"category\":\"FACT\",\"title\":\"城市\",\"content\":\"用户住在上海\",\"importance\":0.8,\"sourceType\":\"EXPLICIT_USER\",\"sourceMessageIds\":[\"m2\"],\"scope\":\"SESSION\"}]"
        val ok = engine.extractMemoriesDetailed(s, "m")
        assertEquals(ExtractionStatus.EXTRACTED, ok.status)
        assertEquals(2L, ok.watermark)
        assertEquals(1, engine.getMemories(s).size)
    }

    @Test
    fun retrieveExcludesNonActiveMemories() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = v22key("status")
        val engine = MemoryOrchestrator(dao, EngineConfig(modelId = "m"), null, null, null)
        engine.appendMessage(s, v22msg("m1", "seed"))
        repeat(4) { i ->
            val mid = "mem-$i"
            dao.insertMemory(
                MemoryRecord(
                    memoryId = mid, scope = MemoryScope.SESSION, scopeId = s.stableId(), category = MemoryCategory.FACT,
                    title = "标题$i", content = "用户喜欢上海$i", importance = 0.5, confidence = 0.5,
                    sourceType = SourceType.EXPLICIT_USER, sourceMessageIds = listOf("m1"), status = MemoryStatus.ACTIVE,
                    version = 1, sessionId = s.stableId(), dedupKey = "", createdAt = 1L, updatedAt = 1L,
                )
            )
        }
        val active = engine.retrieve(MemoryQuery(s, "上海", limit = 10))
        assertEquals(4, active.size)

        val statuses = listOf(MemoryStatus.PENDING_CONFIRM, MemoryStatus.CONFLICT, MemoryStatus.SUPERSEDED, MemoryStatus.DELETED)
        statuses.forEachIndexed { i, st ->
            val rec = dao.getMemory("mem-$i")!!
            dao.updateMemory(rec.copy(status = st))
            val hits = engine.retrieve(MemoryQuery(s, "上海", limit = 10))
            assertEquals(3 - i, hits.size)
            assertTrue(hits.none { it.record.memoryId == "mem-$i" })
        }
        assertTrue(engine.retrieve(MemoryQuery(s, "上海", limit = 10)).isEmpty())
    }

    @Test
    fun compactionUsesSameTokenizerAsContext() = runBlocking {
        val charCounter = object : TokenCounter {
            override val name = "char"
            override fun count(text: String): Int = text.length
        }
        TokenizerRegistry.register(charCounter)
        TokenizerRegistry.registerForModel("model-char-ctx", charCounter)
        try {
            val dao = SqliteMemoryDao(":memory:")
            val s = v22key("tokctx")
            val gen = V22Generator(v22summaryJson("模型摘要"))
            val engine = MemoryOrchestrator(
                dao,
                EngineConfig(modelId = "model-char-ctx", modelContextWindow = 300, maxOutputTokens = 60, keepRecentMessages = 1, compactThreshold = 0.30, targetUsageAfterCompact = 0.38),
                gen, null, null,
            )
            for (i in 1..6) engine.appendMessage(s, v22msg("m$i", "x".repeat(60)))
            val ctx = engine.buildContext(
                ContextRequest(
                    session = s, currentUserMessage = "hi", modelContextWindow = 300, maxOutputTokens = 60,
                    keepRecentMessages = 1, compactThreshold = 0.30, targetUsageAfterCompact = 0.38,
                    modelId = "model-char-ctx",
                )
            )
            assertEquals("char", ctx.tokenizer)
            assertTrue(ctx.compactionTriggered)
            assertTrue(ctx.compactionApplied)
            val summary = engine.getSummaryHistory(s).last()
            val rendered = summary.renderedText
            assertEquals(charCounter.count(rendered), summary.tokenEstimate)
            assertTrue(summary.tokenEstimate > TokenizerRegistry.get("conservative").count(rendered))
        } finally {
            TokenizerRegistry.unregister("char")
        }
    }

    @Test
    fun staleSummaryInsertIsRejectedWithoutOverwriting() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = v22key("stale")
        val cfg = EngineConfig(modelId = "m", modelContextWindow = 300, maxOutputTokens = 60, keepRecentMessages = 1, targetUsageAfterCompact = 0.38)
        val engine = MemoryOrchestrator(dao, cfg, V22Generator(v22summaryJson("摘要")), null, null)
        for (i in 1..4) engine.appendMessage(s, v22msg("m$i", "a$i" + "x".repeat(60)))
        val first = engine.compactContext(s)
        assertTrue(first.succeeded)
        val active = dao.activeSummary(s.stableId())!!
        val stale = SessionSummaryRecord(
            id = 0, sessionId = s.stableId(), version = 0, coveredFromMessageId = 1, coveredUntilMessageId = 999,
            summary = StructuredSummary("旧摘要"), renderedText = "旧", tokenEstimate = 1, isActive = true, generatorModel = "m", createdAt = 1L,
        )
        assertNull(dao.insertSummary(stale, expectedActiveVersion = active.version - 1, expectedCoveredUntil = active.coveredUntilMessageId))
        assertNull(dao.insertSummary(stale, expectedActiveVersion = active.version, expectedCoveredUntil = active.coveredUntilMessageId + 5))
        assertEquals(1, dao.summaryHistory(s.stableId()).size)
        assertEquals(active.version, dao.activeSummary(s.stableId())!!.version)

        for (i in 5..8) engine.appendMessage(s, v22msg("m$i", "b$i" + "y".repeat(60)))
        val oldCovered = dao.activeSummary(s.stableId())!!.coveredUntilMessageId
        val otherEngine = MemoryOrchestrator(dao, cfg, V22Generator(v22summaryJson("另一个实例摘要")), null, null)
        val r = otherEngine.compactContext(s)
        assertTrue(r.succeeded)
        val history = dao.summaryHistory(s.stableId())
        assertEquals(2, history.size)
        assertTrue(history.last().coveredUntilMessageId > oldCovered)
    }

    @Test
    fun compactionFailsWhenActiveSummaryChangesConcurrently() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = v22key("race")
        var injected = false
        val racyDao = object : MemoryDao by dao {
            override fun insertSummary(
                summary: SessionSummaryRecord,
                expectedActiveVersion: Int?,
                expectedCoveredUntil: Long?,
            ): SessionSummaryRecord? {
                if (!injected) {
                    injected = true
                    dao.insertSummary(
                        SessionSummaryRecord(
                            id = 0, sessionId = summary.sessionId, version = 0, coveredFromMessageId = 1,
                            coveredUntilMessageId = 1, summary = StructuredSummary("并发摘要"), renderedText = "r",
                            tokenEstimate = 1, isActive = true, generatorModel = "other", createdAt = 1L,
                        )
                    )
                }
                return dao.insertSummary(summary, expectedActiveVersion, expectedCoveredUntil)
            }
        }
        val cfg = EngineConfig(modelId = "m", modelContextWindow = 300, maxOutputTokens = 60, keepRecentMessages = 1, targetUsageAfterCompact = 0.38)
        val engine = MemoryOrchestrator(racyDao, cfg, V22Generator(v22summaryJson("我的摘要")), null, null)
        for (i in 1..4) engine.appendMessage(s, v22msg("m$i", "a$i" + "x".repeat(60)))
        val r = engine.compactContext(s)
        assertEquals(CompactionStatus.FAILED, r.status)
        assertNotNull(r.error)
        assertTrue(r.error!!.contains("concurrent summary update"))
        assertEquals(1, dao.summaryHistory(s.stableId()).size)
        assertEquals("并发摘要", dao.activeSummary(s.stableId())!!.summary.conversationSummary)
    }

}
