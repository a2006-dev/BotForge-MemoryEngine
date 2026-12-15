package com.botforge.memory

import com.botforge.memory.storage.jvm.SqliteMemoryDao
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private fun v24key(chat: String = "u1", bot: String = "bot1", platform: String = "qq") =
    SessionKey(platform, bot, ChatType.PRIVATE, chat)

private fun v24summaryJson(conv: String = "历史摘要"): String = Json.stringify(
    StructuredSummaryJson.toMap(StructuredSummary(conversationSummary = conv))
)

private class V24Generator(var text: String?) : SummaryGenerator {
    var calls = 0
    override suspend fun generate(input: SummaryInput): String? {
        calls++
        return text
    }
}

class V024CurrentMessageIdTest {

    private val repeated = "重复的同一句话ABCD"

    private fun request(
        s: SessionKey,
        text: String = repeated,
        keep: Int = 8,
        persist: Boolean = true,
        window: Int = 8192,
        maxOut: Int = 256,
    ) = ContextRequest(
        session = s, currentUserMessage = text, modelContextWindow = window, maxOutputTokens = maxOut,
        keepRecentMessages = keep, persistCurrentUserMessage = persist, modelId = "mock",
    )

    private fun currentMessages(engine: MemoryEngine, s: SessionKey): List<MessageRecord> = runBlocking {
        engine.getMessages(s).filter { it.messageId.startsWith("cur:") }
    }

    @Test
    fun identicalContentMessagesGetDistinctIdsAndBothPersist() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = v24key("dupmsg")
        val engine = MemoryOrchestrator(dao, EngineConfig(modelId = "mock"), null, null, null)

        engine.buildContext(request(s))
        engine.buildContext(request(s))
        engine.buildContext(request(s))

        val persisted = engine.getMessages(s)
        assertEquals(3, persisted.size, "三条内容相同的消息都必须持久化")
        assertEquals(3, persisted.map { it.messageId }.toSet().size, "每条消息的 ID 必须唯一")
        assertTrue(persisted.all { it.content == repeated })
        assertTrue(persisted.all { it.messageId.startsWith("cur:") })
    }

    @Test
    fun explicitMessageIdRemainsIdempotent() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = v24key("explicit")
        val engine = MemoryOrchestrator(dao, EngineConfig(modelId = "mock"), null, null, null)

        val first = engine.buildContext(request(s).copy(currentUserMessageId = "fixed-id"))
        val second = engine.buildContext(request(s).copy(currentUserMessageId = "fixed-id"))
        val persisted = engine.getMessages(s)

        assertEquals(1, persisted.size, "显式传入相同 messageId 时保持幂等")
        assertEquals("fixed-id", persisted[0].messageId)
        assertEquals(1, first.blocks.count { it.type == ContextBlockType.CURRENT_USER_MESSAGE })
        assertEquals(1, second.blocks.count { it.type == ContextBlockType.CURRENT_USER_MESSAGE })
        assertEquals(1, occurrences(second.renderedPrompt, repeated))
    }

    @Test
    fun identicalContentStillExcludedFromAutoCompaction() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = v24key("compact")
        val gen = V24Generator(v24summaryJson())
        val engine = MemoryOrchestrator(
            dao,
            EngineConfig(modelContextWindow = 300, maxOutputTokens = 60, keepRecentMessages = 0, modelId = "mock"),
            gen, null, null,
        )
        for (i in 1..8) engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "x".repeat(80), messageId = "m$i"))

        val ctx = engine.buildContext(request(s, keep = 0, window = 300, maxOut = 60))
        assertTrue(ctx.compactionTriggered)
        assertEquals(1, gen.calls)
        assertEquals(1, ctx.blocks.count { it.type == ContextBlockType.CURRENT_USER_MESSAGE })
        assertEquals(1, occurrences(ctx.renderedPrompt, repeated))
        assertTrue(ctx.currentUserMessageInjectedOnce)

        val persisted = engine.getMessages(s)
        val current = persisted.last()
        assertTrue(current.messageId.startsWith("cur:"))
        val summary = dao.activeSummary(s.stableId())!!
        assertEquals(8L, summary.coveredUntilMessageId)
        assertTrue(summary.coveredUntilMessageId < current.id)
        assertFalse(summary.renderedText.contains(repeated))

        engine.buildContext(request(s, keep = 0, window = 300, maxOut = 60))
        val currents = engine.getMessages(s).filter { it.messageId.startsWith("cur:") }
        assertEquals(2, currents.size)
        assertEquals(2, currents.map { it.messageId }.toSet().size)
    }

    @Test
    fun sessionIsolationStillHolds() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val a = v24key("chatA")
        val b = v24key("chatB")
        val engine = MemoryOrchestrator(dao, EngineConfig(modelId = "mock"), null, null, null)

        engine.buildContext(request(a))
        engine.buildContext(request(b))

        val inA = engine.getMessages(a)
        val inB = engine.getMessages(b)
        assertEquals(1, inA.size)
        assertEquals(1, inB.size)
        assertNotEquals(inA[0].messageId, inB[0].messageId)
        assertEquals(inA[0].sessionId, a.stableId())
        assertEquals(inB[0].sessionId, b.stableId())
    }

    @Test
    fun notPersistedMessagesAreNeverWritten() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val s = v24key("nopersist")
        val engine = MemoryOrchestrator(dao, EngineConfig(modelId = "mock"), null, null, null)

        engine.buildContext(request(s, persist = false))
        engine.buildContext(request(s, persist = false))

        assertTrue(engine.getMessages(s).isEmpty())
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
}
