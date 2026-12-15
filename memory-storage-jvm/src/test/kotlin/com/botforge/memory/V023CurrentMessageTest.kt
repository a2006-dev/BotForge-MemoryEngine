package com.botforge.memory

import com.botforge.memory.storage.jvm.SqliteMemoryDao
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private fun v23key(chat: String = "u1") = SessionKey("qq", "bot1", ChatType.PRIVATE, chat)

private fun v23msg(id: String, content: String) = MemoryMessage(role = MessageRole.USER, content = content, messageId = id)

private fun v23summaryJson(conv: String = "历史摘要"): String = Json.stringify(
    StructuredSummaryJson.toMap(StructuredSummary(conversationSummary = conv))
)

private class V23Generator(var text: String?) : SummaryGenerator {
    var calls = 0
    var lastInput: SummaryInput? = null
    override suspend fun generate(input: SummaryInput): String? {
        calls++
        lastInput = input
        return text
    }
}

class V023CurrentMessageTest {

    private val currentText = "独一无二的当前问题QWERTY"

    private fun cfg(keepRecent: Int) = EngineConfig(
        modelContextWindow = 300, maxOutputTokens = 60, keepRecentMessages = keepRecent,
        compactThreshold = 0.60, targetUsageAfterCompact = 0.38, modelId = "mock",
    )

    private suspend fun seedHistory(h: MemoryEngine, s: SessionKey, count: Int) {
        for (i in 1..count) h.appendMessage(s, v23msg("m$i", "x".repeat(80)))
    }

    private fun occurrences(text: String, needle: String): Int {
        var count = 0
        var idx = text.indexOf(needle)
        while (idx >= 0) {
            count++
            idx = text.indexOf(needle, idx + needle.length)
        }
        return count
    }

    @Test
    fun persistedCurrentMessageNotDuplicatedByCompactionWithKeepZero() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = v23key("dup0")
        val gen = V23Generator(v23summaryJson())
        val engine = MemoryOrchestrator(dao, cfg(0), gen, null, null)
        seedHistory(engine, s, 8)

        val ctx = engine.buildContext(
            ContextRequest(
                session = s, currentUserMessage = currentText, modelContextWindow = 300, maxOutputTokens = 60,
                keepRecentMessages = 0, compactThreshold = 0.60, targetUsageAfterCompact = 0.38,
                modelId = "mock", persistCurrentUserMessage = true,
            )
        )

        assertTrue(ctx.compactionTriggered)
        assertEquals(1, gen.calls)
        val currentBlocks = ctx.blocks.filter { it.type == ContextBlockType.CURRENT_USER_MESSAGE }
        assertEquals(1, currentBlocks.size)
        assertEquals(1, occurrences(ctx.renderedPrompt, currentText))
        assertTrue(ctx.currentUserMessageInjectedOnce)

        val summary = dao.activeSummary(s.stableId())
        assertNotNull(summary)
        val persisted = dao.messages(s.stableId(), 0, 100).last()
        assertTrue(persisted.messageId.startsWith("cur:"))
        assertEquals(currentText, persisted.content)
        assertTrue(
            summary!!.coveredUntilMessageId < persisted.id,
            "摘要不得覆盖当前消息: coveredUntil=${summary.coveredUntilMessageId} current=${persisted.id}",
        )
        assertFalse(summary.renderedText.contains(currentText))
        assertFalse(summary.summary.conversationSummary.contains(currentText))
    }

    @Test
    fun persistedCurrentMessageNotDuplicatedWithKeepRecentOne() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = v23key("dup1")
        val gen = V23Generator(v23summaryJson())
        val engine = MemoryOrchestrator(dao, cfg(1), gen, null, null)
        seedHistory(engine, s, 8)

        val ctx = engine.buildContext(
            ContextRequest(
                session = s, currentUserMessage = currentText, modelContextWindow = 300, maxOutputTokens = 60,
                keepRecentMessages = 1, compactThreshold = 0.60, targetUsageAfterCompact = 0.38,
                modelId = "mock", persistCurrentUserMessage = true,
            )
        )

        assertEquals(1, occurrences(ctx.renderedPrompt, currentText))
        assertTrue(ctx.currentUserMessageInjectedOnce)
        val persisted = dao.messages(s.stableId(), 0, 100).last()
        val summary = dao.activeSummary(s.stableId())
        if (summary != null) {
            assertTrue(summary.coveredUntilMessageId < persisted.id)
            assertFalse(summary.renderedText.contains(currentText))
        }
    }

    @Test
    fun historyStillCompactedWhenCurrentMessageExcluded() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = v23key("hist")
        val gen = V23Generator(v23summaryJson())
        val engine = MemoryOrchestrator(dao, cfg(0), gen, null, null)
        seedHistory(engine, s, 8)

        val ctx = engine.buildContext(
            ContextRequest(
                session = s, currentUserMessage = currentText, modelContextWindow = 300, maxOutputTokens = 60,
                keepRecentMessages = 0, compactThreshold = 0.60, targetUsageAfterCompact = 0.38,
                modelId = "mock", persistCurrentUserMessage = true,
            )
        )

        assertTrue(ctx.compactionApplied)
        val summary = dao.activeSummary(s.stableId())!!
        assertEquals(1L, summary.coveredFromMessageId)
        assertEquals(8L, summary.coveredUntilMessageId)
        assertEquals(9, dao.messages(s.stableId(), 0, 100).size)
        assertTrue(ctx.blocks.any { it.type == ContextBlockType.SUMMARY })
    }

    @Test
    fun notPersistedCurrentMessageKeepsLegacyBehaviour() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = v23key("nopersist")
        val gen = V23Generator(v23summaryJson())
        val engine = MemoryOrchestrator(dao, cfg(0), gen, null, null)
        seedHistory(engine, s, 8)

        val ctx = engine.buildContext(
            ContextRequest(
                session = s, currentUserMessage = currentText, modelContextWindow = 300, maxOutputTokens = 60,
                keepRecentMessages = 0, compactThreshold = 0.60, targetUsageAfterCompact = 0.38,
                modelId = "mock", persistCurrentUserMessage = false,
            )
        )

        assertEquals(8, dao.messages(s.stableId(), 0, 100).size)
        assertEquals(1, occurrences(ctx.renderedPrompt, currentText))
        assertTrue(ctx.currentUserMessageInjectedOnce)
        assertTrue(ctx.compactionApplied)
        val summary = dao.activeSummary(s.stableId())!!
        assertEquals(8L, summary.coveredUntilMessageId)
        assertFalse(summary.renderedText.contains(currentText))
    }

    @Test
    fun explicitCompactContextStillCoversWholeHistory() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = v23key("explicit")
        val gen = V23Generator(v23summaryJson())
        val engine = MemoryOrchestrator(dao, cfg(0), gen, null, null)
        seedHistory(engine, s, 8)

        val result = engine.compactContext(s)
        assertTrue(result.succeeded)
        assertEquals(8L, result.coveredUntilMessageId)
        assertEquals(1, dao.summaryHistory(s.stableId()).size)
    }

    @Test
    fun excludedTrailingMessageDoesNotBlockCompactionOfHistory() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = v23key("excl")
        val gen = V23Generator(v23summaryJson())
        val engine = MemoryOrchestrator(dao, cfg(0), gen, null, null)
        seedHistory(engine, s, 6)
        val excluded = engine.appendMessage(s, v23msg("skip-me", "被排除的尾部消息"))

        val ctx = engine.buildContext(
            ContextRequest(
                session = s, currentUserMessage = currentText, modelContextWindow = 300, maxOutputTokens = 60,
                keepRecentMessages = 0, compactThreshold = 0.60, targetUsageAfterCompact = 0.38,
                modelId = "mock", excludeMessageIds = setOf("skip-me"),
            )
        )

        assertEquals(1, occurrences(ctx.renderedPrompt, currentText))
        val summary = dao.activeSummary(s.stableId())
        assertNotNull(summary)
        assertTrue(summary!!.coveredUntilMessageId < excluded.id)
        assertFalse(summary.renderedText.contains("被排除的尾部消息"))
        assertFalse(ctx.renderedPrompt.contains("被排除的尾部消息"))
    }
}
