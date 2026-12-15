package com.botforge.memory

import com.botforge.memory.storage.jvm.SqliteMemoryDao

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

private fun key(platform: String = "qq", bot: String = "bot1", type: ChatType = ChatType.PRIVATE, chat: String = "u1") =
    SessionKey(platform, bot, type, chat)

private fun summary(conv: String = "摘要内容"): StructuredSummary = StructuredSummary(
    conversationSummary = conv, userFacts = listOf("fact"), userPreferences = listOf("pref"),
    importantEvents = listOf("event"), decisions = listOf("decision"), activeTasks = listOf("task"),
    pendingQuestions = emptyList(), importantEntities = listOf("entity"), recentContext = "recent",
    unresolvedConflicts = emptyList(),
)

private fun summaryJson(conv: String = "摘要内容"): String =
    Json.stringify(StructuredSummaryJson.toMap(summary(conv)))

private class MockInvoker(private val responder: suspend (ModelRequest) -> String) : ModelInvoker {
    val calls = ArrayList<ModelRequest>()
    override suspend fun invoke(request: ModelRequest): ModelResponse {
        calls.add(request)
        return ModelResponse(responder(request), request.modelId)
    }
}

private class ConstantGenerator(var text: String?) : SummaryGenerator {
    var calls = 0
    var throwOnCall = false
    override suspend fun generate(input: SummaryInput): String? {
        calls++
        if (throwOnCall) throw IllegalStateException("model down")
        return text
    }
}

private class KeywordExtractor(
    private val fixedTitle: String? = null,
    private val scope: MemoryScope = MemoryScope.SESSION,
    private val sourceType: SourceType = SourceType.EXPLICIT_USER,
) : MemoryExtractor {
    override suspend fun extract(input: ExtractionInput): List<MemoryCandidate> = input.messages
        .filter { it.role == MessageRole.USER && it.content.startsWith("记住") }
        .map { m ->
            val body = m.content.removePrefix("记住").trim()
            MemoryCandidate(
                category = MemoryCategory.FACT,
                title = fixedTitle ?: body.take(24),
                content = body,
                importance = 0.7,
                sourceType = sourceType,
                sourceMessageIds = listOf(m.messageId),
                scope = scope,
            )
        }
}

private class Harness(
    generator: SummaryGenerator? = null,
    config: EngineConfig = EngineConfig(modelId = "mock"),
    extractor: MemoryExtractor? = KeywordExtractor(),
    resolver: MemoryConflictResolver? = null,
    allowGlobalWrite: Boolean = false,
) {
    val dao = SqliteMemoryDao(":memory:")
    val engine: MemoryEngine = MemoryOrchestrator(dao, config, generator, extractor, resolver, allowGlobalWrite)
}

class MemoryEngineTest {

    @Test
    fun sessionKeyUniqueness() {
        val base = key()
        val variants = listOf(
            base, key(platform = "discord"), key(bot = "bot2"), key(type = ChatType.GROUP), key(chat = "u2"),
        )
        assertEquals(5, variants.map { it.stableId() }.toSet().size)
        val tricky = SessionKey("qq", "bot|1", ChatType.GROUP, "g|%|42")
        assertEquals(tricky, SessionKey.parse(tricky.stableId()))
        assertNotEquals(tricky.stableId(), SessionKey("qq", "bot", ChatType.GROUP, "1|g|%|42").stableId())
    }

    private suspend fun remember(h: Harness, session: SessionKey, text: String, messageId: String) {
        h.engine.appendMessage(session, MemoryMessage(role = MessageRole.USER, content = "记住 $text", messageId = messageId))
        h.engine.extractMemories(session)
    }

    @Test
    fun privateAndGroupChatIsolated() = runBlocking {
        val h = Harness()
        val priv = key(type = ChatType.PRIVATE, chat = "u1")
        val group = key(type = ChatType.GROUP, chat = "u1")
        remember(h, priv, "我叫张三", "m1")
        assertEquals(1, h.engine.retrieve(MemoryQuery(priv, "张三")).size)
        assertTrue(h.engine.retrieve(MemoryQuery(group, "张三")).isEmpty())
        assertEquals(1, h.engine.getMemories(priv).size)
        assertTrue(h.engine.getMemories(group).isEmpty())
    }

    @Test
    fun differentGroupChatsIsolated() = runBlocking {
        val h = Harness()
        val g1 = key(type = ChatType.GROUP, chat = "g1")
        val g2 = key(type = ChatType.GROUP, chat = "g2")
        remember(h, g1, "群一是项目Alpha", "m1")
        assertEquals(1, h.engine.retrieve(MemoryQuery(g1, "Alpha")).size)
        assertTrue(h.engine.retrieve(MemoryQuery(g2, "Alpha")).isEmpty())
    }

    @Test
    fun sameSessionDifferentAgentKeepsMemory() = runBlocking {
        val h = Harness()
        val s = key()
        h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "记住 我的偏好是深色模式", messageId = "m1", agentId = "agent-A"))
        h.engine.extractMemories(s)
        h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "你好", messageId = "m2", agentId = "agent-B"))
        val found = h.engine.retrieve(MemoryQuery(s, "深色模式"))
        assertEquals(1, found.size)
        val msgs = h.engine.getMessages(s)
        assertEquals(listOf("agent-A", "agent-B"), msgs.map { it.agentId })
        val ctx = h.engine.buildContext(ContextRequest(
            session = s, currentUserMessage = "还记得我的偏好吗", agentId = "agent-B",
            modelContextWindow = 4096, maxOutputTokens = 256,
        ))
        assertTrue(ctx.injectedMemoryIds.contains(found[0].record.memoryId))
        assertTrue(ctx.renderedPrompt.contains("深色模式"))
    }

    @Test
    fun messagePersistenceAcrossCompaction() = runBlocking {
        val h = Harness(ConstantGenerator(summaryJson()), EngineConfig(modelId = "mock", keepRecentMessages = 2))
        val s = key()
        for (i in 1..6) h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "消息$i", messageId = "m$i"))
        h.engine.appendMessage(s, MemoryMessage(
            role = MessageRole.TOOL, type = MessageType.TOOL_CALL, content = "调用搜索",
            messageId = "m7", toolName = "search", toolCallId = "c1", toolArguments = "{\"q\":\"kotlin\"}",
            toolStatus = ToolExecutionStatus.SUCCESS, toolResultRef = "blob:r1",
        ))
        val r = h.engine.compactContext(s)
        assertTrue(r.succeeded)
        assertEquals(5L, r.coveredUntilMessageId)
        val msgs = h.engine.getMessages(s)
        assertEquals(7, msgs.size)
        val tool = msgs.first { it.messageId == "m7" }
        assertEquals("search", tool.toolName)
        assertEquals("{\"q\":\"kotlin\"}", tool.toolArguments)
        assertEquals(ToolExecutionStatus.SUCCESS, tool.toolStatus)
        assertEquals("blob:r1", tool.toolResultRef)
    }

    @Test
    fun longTermMemoryCrud() = runBlocking {
        val h = Harness()
        val s = key()
        remember(h, s, "我叫李四", "m1")
        val added = h.engine.getMemories(s).single()
        assertEquals(1, added.version)
        assertEquals(SourceType.EXPLICIT_USER, added.sourceType)
        val before = h.engine.retrieve(MemoryQuery(s, "李四"))
        assertEquals(1, before.size)

        val updated = h.engine.updateMemory(added.copy(content = "我叫李四，后端工程师", importance = 0.9))
        assertEquals(2, updated.version)
        assertEquals(0.9, updated.importance, 1e-9)
        assertEquals("我叫李四，后端工程师", h.engine.getMemories(s).single().content)

        assertTrue(h.engine.deleteMemory(added.memoryId))
        assertFalse(h.engine.deleteMemory("not-exists"))
        assertTrue(h.engine.getMemories(s).isEmpty())
        assertTrue(h.engine.retrieve(MemoryQuery(s, "李四")).isEmpty())
    }

    @Test
    fun summaryVersionManagement() = runBlocking {
        val gen = ConstantGenerator(summaryJson())
        val h = Harness(gen, EngineConfig(modelId = "mock", keepRecentMessages = 2), NoneExtractor)
        val s = key()
        for (i in 1..5) h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "消息$i", messageId = "m$i"))
        val r1 = h.engine.compactContext(s)
        assertTrue(r1.succeeded)
        assertEquals(1, r1.newVersion)
        assertEquals(3L, r1.coveredUntilMessageId)

        for (i in 6..9) h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "消息$i", messageId = "m$i"))
        val r2 = h.engine.compactContext(s)
        assertTrue(r2.succeeded)
        assertEquals(2, r2.newVersion)
        assertEquals(7L, r2.coveredUntilMessageId)

        val r3 = h.engine.compactContext(s)
        assertEquals(CompactionStatus.SKIPPED, r3.status)
        assertEquals(2, gen.calls)

        val history = h.engine.getSummaryHistory(s)
        assertEquals(listOf(1, 2), history.map { it.version })
        assertEquals(listOf(false, true), history.map { it.isActive })
        assertEquals(1L, history[0].coveredFromMessageId)
        assertEquals(4L, history[1].coveredFromMessageId)
        assertTrue(history[1].tokenEstimate > 0)
        assertEquals("摘要内容", history[1].summary.conversationSummary)
    }

    @Test
    fun compactionTriggersAtThreshold() = runBlocking {
        val gen = ConstantGenerator(summaryJson())
        val h = Harness(
            gen,
            EngineConfig(modelContextWindow = 300, maxOutputTokens = 60, keepRecentMessages = 2, compactThreshold = 0.60, modelId = "mock"),
            NoneExtractor,
        )
        val s = key()
        h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "hi", messageId = "m0"))
        val req = ContextRequest(session = s, currentUserMessage = "hi", modelContextWindow = 300, maxOutputTokens = 60, keepRecentMessages = 2)
        val small = h.engine.buildContext(req)
        assertFalse(small.compactionTriggered)
        assertNull(small.activeSummaryVersion)
        assertEquals(0, gen.calls)
        assertTrue(small.contextUsage < 0.60)

        for (i in 1..8) h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "x".repeat(80), messageId = "m$i"))
        val big = h.engine.buildContext(req)
        assertTrue(big.compactionTriggered)
        assertEquals(1, big.activeSummaryVersion)
        assertEquals(1, gen.calls)
        assertEquals(7L, big.coveredUntilMessageId)
        assertTrue(big.contextUsage < 0.60, "压缩后应回落到阈值以下，实际 ${big.contextUsage}")
        assertTrue(big.contextUsage > 0.0)
    }

    @Test
    fun contextRebuiltAfterCompaction() = runBlocking {
        val h = Harness(ConstantGenerator(summaryJson("会话摘要ABC")), EngineConfig(modelId = "mock", keepRecentMessages = 2), NoneExtractor)
        val s = key()
        for (i in 1..5) h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "msg$i", messageId = "m$i"))
        val first = h.engine.buildContext(ContextRequest(
            session = s, currentUserMessage = "继续", modelContextWindow = 8192, maxOutputTokens = 256,
            keepRecentMessages = 2, autoCompact = false,
        ))
        assertFalse(first.compactionTriggered)
        val firstBlocks = first.blocks
        assertEquals(listOf("m1", "m2", "m3", "m4", "m5"), firstBlocks.first { it.type == ContextBlockType.RECENT_MESSAGES }.sourceIds)

        val r = h.engine.compactContext(s)
        assertTrue(r.succeeded)
        val ctx = h.engine.buildContext(ContextRequest(session = s, currentUserMessage = "继续", modelContextWindow = 8192, maxOutputTokens = 256, keepRecentMessages = 2))
        assertFalse(ctx.compactionTriggered)
        assertEquals(1, ctx.activeSummaryVersion)
        assertEquals(3L, ctx.coveredUntilMessageId)
        val summaryBlock = ctx.blocks.first { it.type == ContextBlockType.SUMMARY }
        assertTrue(summaryBlock.text.contains("会话摘要ABC"))
        val recent = ctx.blocks.first { it.type == ContextBlockType.RECENT_MESSAGES }
        assertEquals(listOf("m4", "m5"), recent.sourceIds)
        assertTrue(recent.text.contains("msg4") && !recent.text.contains("msg1"))
        assertEquals("继续", ctx.blocks.last().text)
        assertTrue(ctx.renderedPrompt.contains("继续"))
    }

    @Test
    fun failedCompactionKeepsOldSummary() = runBlocking {
        val gen = ConstantGenerator(summaryJson("第一版"))
        val h = Harness(gen, EngineConfig(modelId = "mock", keepRecentMessages = 2), NoneExtractor)
        val s = key()
        for (i in 1..5) h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "a$i", messageId = "m$i"))
        assertTrue(h.engine.compactContext(s).succeeded)
        val before = h.engine.getSummaryHistory(s).single()

        for (i in 6..10) h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "b$i", messageId = "m$i"))

        gen.text = "这不是 JSON"
        val bad1 = h.engine.compactContext(s)
        assertEquals(CompactionStatus.FAILED, bad1.status)
        assertNotNull(bad1.error)

        gen.text = "{\"conversation_summary\":\"只有这一个键\"}"
        assertEquals(CompactionStatus.FAILED, h.engine.compactContext(s).status)

        gen.text = "{not valid json"
        assertEquals(CompactionStatus.FAILED, h.engine.compactContext(s).status)

        gen.throwOnCall = true
        assertEquals(CompactionStatus.FAILED, h.engine.compactContext(s).status)
        gen.throwOnCall = false

        val after = h.engine.getSummaryHistory(s).single()
        assertEquals(before.version, after.version)
        assertEquals(before.coveredUntilMessageId, after.coveredUntilMessageId)
        assertEquals("第一版", after.summary.conversationSummary)
        assertTrue(after.isActive)

        gen.text = summaryJson("重试成功")
        val retry = h.engine.compactContext(s)
        assertTrue(retry.succeeded)
        assertEquals(2, retry.newVersion)
        assertEquals(8L, retry.coveredUntilMessageId)
        assertEquals("重试成功", h.engine.getSummaryHistory(s).last().summary.conversationSummary)
    }

    @Test
    fun newMessagesDuringCompactionNotLost() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val gen = object : SummaryGenerator {
            override suspend fun generate(input: SummaryInput): String {
                entered.complete(Unit)
                gate.await()
                return summaryJson()
            }
        }
        val h = Harness(gen, EngineConfig(modelId = "mock", keepRecentMessages = 2), NoneExtractor)
        val s = key()
        for (i in 1..5) h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "old$i", messageId = "m$i"))
        val job = async(Dispatchers.Default) { h.engine.compactContext(s) }
        entered.await()
        h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "压缩期间的新消息A", messageId = "new-a"))
        h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "压缩期间的新消息B", messageId = "new-b"))
        gate.complete(Unit)
        val result = job.await()
        assertTrue(result.succeeded)
        assertEquals(3L, result.coveredUntilMessageId)
        val all = h.engine.getMessages(s)
        assertEquals(7, all.size)
        assertTrue(all.any { it.messageId == "new-a" })
        assertTrue(all.any { it.messageId == "new-b" })
        val active = h.engine.getSummaryHistory(s).last()
        assertEquals(3L, active.coveredUntilMessageId)
        assertTrue(active.isActive)
    }

    @Test
    fun concurrentCompactionAndAppendSafe() = runBlocking {
        val calls = AtomicInteger()
        val gen = object : SummaryGenerator {
            override suspend fun generate(input: SummaryInput): String {
                calls.incrementAndGet()
                yield()
                return summaryJson()
            }
        }
        val h = Harness(gen, EngineConfig(modelId = "mock", keepRecentMessages = 2), NoneExtractor)
        val s = key()
        for (i in 1..6) h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "c$i", messageId = "m$i"))
        val results = listOf(
            async(Dispatchers.Default) { h.engine.compactContext(s) },
            async(Dispatchers.Default) { h.engine.compactContext(s) },
            async(Dispatchers.Default) { h.engine.compactContext(s) },
        ).awaitAll()
        assertEquals(1, results.count { it.succeeded })
        assertEquals(2, results.count { it.status == CompactionStatus.SKIPPED })
        assertEquals(1, calls.get())
        assertEquals(1, h.engine.getSummaryHistory(s).size)

        val s2 = key(chat = "u2")
        (1..20).map { i ->
            async(Dispatchers.Default) {
                h.engine.appendMessage(s2, MemoryMessage(role = MessageRole.USER, content = "parallel$i", messageId = "p$i"))
            }
        }.awaitAll()
        val all = h.engine.getMessages(s2)
        assertEquals(20, all.size)
        assertEquals((1..20).map { "p$it" }.toSet(), all.map { it.messageId }.toSet())
    }

    @Test
    fun fts5RetrievalAndFilters() = runBlocking {
        val h = Harness(extractor = RuleBasedMemoryExtractor())
        val s = key()
        h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "记住 我喜欢喝美式咖啡", messageId = "m1"))
        h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "记住 我住在上海浦东", messageId = "m2"))
        h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "记住 我的项目叫 BotForge 引擎", messageId = "m3"))
        h.engine.extractMemories(s)
        assertEquals(3, h.engine.getMemories(s).size)

        val cn = h.engine.retrieve(MemoryQuery(s, "咖啡"))
        assertEquals(1, cn.size)
        assertTrue(cn[0].record.content.contains("美式咖啡"))
        assertTrue(cn[0].relevance > 0.0)

        val en = h.engine.retrieve(MemoryQuery(s, "botforge"))
        assertEquals(1, en.size)
        assertTrue(en[0].record.title.contains("BotForge"))

        val both = h.engine.retrieve(MemoryQuery(s, "上海 咖啡"))
        assertEquals(2, both.size)
        assertTrue(both[0].score >= both[1].score)

        val prefsOnly = h.engine.retrieve(MemoryQuery(s, "", categories = setOf(MemoryCategory.PREFERENCE)))
        assertEquals(1, prefsOnly.size)
        assertTrue(h.engine.retrieve(MemoryQuery(s, "咖啡", minImportance = 0.99)).isEmpty())
        val future = System.currentTimeMillis() + 86_400_000L
        assertTrue(h.engine.retrieve(MemoryQuery(s, "咖啡", fromTime = future)).isEmpty())
        assertEquals(3, h.engine.retrieve(MemoryQuery(s, "", limit = 10)).size)
        assertTrue(h.engine.retrieve(MemoryQuery(s, "不存在的关键词xyz")).isEmpty())
    }

    @Test
    fun retrievalScoreFormula() = runBlocking {
        val h = Harness()
        val s = key()
        h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "记住 关键参数是 42", messageId = "m1"))
        h.engine.extractMemories(s)
        val mem = h.engine.getMemories(s).single()
        val scored = h.engine.retrieve(MemoryQuery(s, "关键参数", now = mem.updatedAt + 30L * 86_400_000L, recencyHalfLifeDays = 30.0)).single()
        val r = scored.relevance
        assertEquals(0.35 * r + 0.25 * mem.importance + 0.20 * 0.5 + 0.20 * mem.confidence, scored.score, 0.02)
        assertTrue(r > 0.0 && r < 1.0)
        val fresh = h.engine.retrieve(MemoryQuery(s, "关键参数", now = mem.updatedAt, recencyHalfLifeDays = 30.0)).single()
        assertEquals(1.0, fresh.recency, 1e-6)
        assertTrue(fresh.score > scored.score)
    }

    @Test
    fun sourceTraceability() = runBlocking {
        val h = Harness()
        val s = key()
        h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "记住 生日是5月1日", messageId = "src-001"))
        h.engine.extractMemories(s)
        val mem = h.engine.getMemories(s).single()
        assertEquals(listOf("src-001"), mem.sourceMessageIds)
        assertEquals(SourceType.EXPLICIT_USER, mem.sourceType)
        assertTrue(mem.confidence >= SourceType.EXPLICIT_USER.baseConfidence)
        val ctx = h.engine.buildContext(ContextRequest(session = s, currentUserMessage = "我生日是什么时候", modelContextWindow = 4096, maxOutputTokens = 128))
        val block = ctx.blocks.first { it.type == ContextBlockType.LONG_TERM_MEMORY }
        assertEquals(listOf(mem.memoryId), block.sourceIds)
        assertTrue(block.text.contains("EXPLICIT_USER"))
        assertTrue(ctx.renderedPrompt.contains("5月1日"))
    }

    @Test
    fun crossSessionNoCrossoverAndGlobalGating() = runBlocking {
        val dao = SqliteMemoryDao(":memory:")
        val writer = MemoryOrchestrator(dao, EngineConfig(modelId = "mock"), null, KeywordExtractor(scope = MemoryScope.GLOBAL), null, allowGlobalMemoryWrite = true)
        val reader = MemoryOrchestrator(dao, EngineConfig(modelId = "mock"), null, KeywordExtractor(), null, false)
        val writerSession = key(chat = "writer")
        writer.appendMessage(writerSession, MemoryMessage(role = MessageRole.USER, content = "记住 整理我的城市信息", messageId = "w1"))
        val globalWritten = writer.extractMemories(writerSession)
        assertEquals(1, globalWritten.size)
        assertEquals(MemoryScope.GLOBAL, globalWritten[0].scope)
        assertEquals(GLOBAL_SCOPE_ID, globalWritten[0].scopeId)

        val sessionA = key(chat = "A")
        val sessionB = key(chat = "B")
        reader.appendMessage(sessionA, MemoryMessage(role = MessageRole.USER, content = "记住 我A的秘密是芒果", messageId = "a1"))
        reader.extractMemories(sessionA)
        assertEquals(1, reader.retrieve(MemoryQuery(sessionA, "芒果")).size)
        assertTrue(reader.retrieve(MemoryQuery(sessionB, "芒果")).isEmpty())
        assertTrue(reader.getMemories(sessionB).isEmpty())

        assertTrue(reader.retrieve(MemoryQuery(sessionB, "城市信息")).isEmpty())
        assertTrue(reader.getMemories(sessionA).none { it.scope == MemoryScope.GLOBAL })

        val authorized = reader.retrieve(MemoryQuery(sessionA, "城市信息", includeGlobal = true))
        assertEquals(1, authorized.size)
        assertTrue(authorized[0].record.content.contains("整理我的城市信息"))
        assertTrue(reader.retrieve(MemoryQuery(sessionB, "芒果", includeGlobal = true)).none { it.record.content.contains("芒果") })

        val rogue = MemoryOrchestrator(dao, EngineConfig(modelId = "mock"), null, KeywordExtractor(scope = MemoryScope.GLOBAL), null, false)
        rogue.appendMessage(sessionB, MemoryMessage(role = MessageRole.USER, content = "记住 偷偷全局", messageId = "b1"))
        assertTrue(rogue.extractMemories(sessionB).isEmpty())
        assertEquals(2, dao.countMemories())
    }

    @Test
    fun secretGuardBlocksCredentials() = runBlocking {
        val h = Harness()
        val s = key()
        h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "记住 我的 api_key=sk-1234567890abcdefXYZ", messageId = "m1"))
        assertTrue(h.engine.extractMemories(s).isEmpty())
        assertTrue(h.engine.getMemories(s).isEmpty())

        val candidateExtractor = object : MemoryExtractor {
            override suspend fun extract(input: ExtractionInput) = listOf(
                MemoryCandidate(MemoryCategory.FACT, "api key", "我的密钥是 ghp_ABCDEFGHIJKLMNOPQRSTUVWXYZ123456", 0.9, SourceType.EXPLICIT_USER, listOf("m1")),
                MemoryCandidate(MemoryCategory.FACT, "password", "password: hunter2secret", 0.9, SourceType.EXPLICIT_USER, listOf("m1")),
                MemoryCandidate(MemoryCategory.FACT, "安全事实", "用户喜欢用 Kotlin", 0.6, SourceType.EXPLICIT_USER, listOf("m1")),
            )
        }
        val h2 = Harness(extractor = candidateExtractor)
        h2.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "随便", messageId = "m1"))
        val written = h2.engine.extractMemories(s)
        assertEquals(listOf("安全事实"), written.map { it.title })
        assertEquals(1, h2.engine.getMemories(s).size)

        assertTrue(SecretGuard.containsSecret("Authorization: Bearer abcdef123456"))
        assertFalse(SecretGuard.redact("ghp_ABCDEFGHIJKLMNOPQRSTUVWXYZ123456").contains("ghp_"))
        assertTrue(SecretGuard.forLog("x".repeat(200)).length <= 81)
    }

    @Test
    fun conflictResolutionKeepsHistory() = runBlocking {
        val h = Harness(extractor = KeywordExtractor(fixedTitle = "用户所在城市"))
        val s = key()
        remember(h, s, "我住在北京", "m1")
        remember(h, s, "我住在上海", "m2")
        val all = h.engine.getMemories(s)
        assertEquals(2, all.size)
        val v1 = all.first { it.content == "我住在北京" }
        val v2 = all.first { it.content == "我住在上海" }
        assertEquals(MemoryStatus.ACTIVE, v1.status)
        assertEquals(MemoryStatus.PENDING_CONFIRM, v2.status)
        assertNotNull(v1.conflictGroup)
        assertEquals(v1.conflictGroup, v2.conflictGroup)
        assertTrue(h.engine.retrieve(MemoryQuery(s, "北京")).any { it.record.memoryId == v1.memoryId })

        remember(h, s, "我住在北京", "m3")
        assertEquals(2, h.engine.getMemories(s).size)
        val merged = h.engine.getMemories(s).first { it.content == "我住在北京" }
        assertEquals(listOf("m1", "m3"), merged.sourceMessageIds)
        assertEquals(2, merged.version)

        val resolver = object : MemoryConflictResolver {
            override suspend fun resolve(existing: MemoryRecord, candidate: MemoryCandidate) = ConflictDecision.SUPERSEDE
        }
        val h2 = Harness(extractor = KeywordExtractor(fixedTitle = "用户喜欢的饮品"), resolver = resolver)
        val s2 = key(chat = "c2")
        remember(h2, s2, "我喜欢咖啡", "m1")
        remember(h2, s2, "我喜欢茶", "m2")
        val records = h2.engine.getMemories(s2)
        assertEquals(2, records.size)
        val old = records.first { it.content == "我喜欢咖啡" }
        val new = records.first { it.content == "我喜欢茶" }
        assertEquals(MemoryStatus.SUPERSEDED, old.status)
        assertEquals(MemoryStatus.ACTIVE, new.status)
        assertEquals(old.memoryId, new.supersedesId)
    }

    @Test
    fun modelAbstractionFailureAndAdapter() = runBlocking {
        val s = key()
        val failing = MockInvoker { throw java.io.IOException("timeout") }
        val dao = SqliteMemoryDao(":memory:")
        val cfg = EngineConfig(modelId = "m1", keepRecentMessages = 2)
        val engine: MemoryEngine = MemoryOrchestrator(
            dao, cfg, PromptSummaryGenerator(failing, timeoutMs = 100),
            PromptMemoryExtractor(failing, timeoutMs = 100), PromptConflictResolver(failing),
        )
        engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "记住 我喜欢蓝色", messageId = "m1"))
        assertTrue(engine.extractMemories(s).isEmpty())
        assertTrue(engine.getMemories(s).isEmpty())
        for (i in 2..5) engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "msg$i", messageId = "m$i"))
        val r = engine.compactContext(s)
        assertEquals(CompactionStatus.FAILED, r.status)
        assertTrue(engine.getSummaryHistory(s).isEmpty())
        assertEquals(5, engine.getMessages(s).size)

        val okInvoker = MockInvoker { req ->
            if (req.modelId == "extract") {
                """[{"category":"PREFERENCE","title":"喜欢蓝色","content":"用户喜欢蓝色","importance":0.8,"sourceType":"EXPLICIT_USER","sourceMessageIds":["m1"],"scope":"SESSION"}]"""
            } else summaryJson("模型摘要")
        }
        val engine2: MemoryEngine = MemoryOrchestrator(
            dao, cfg, PromptSummaryGenerator(okInvoker), PromptMemoryExtractor(okInvoker), null,
        )
        val s2 = key(chat = "u-ok")
        engine2.appendMessage(s2, MemoryMessage(role = MessageRole.USER, content = "我喜欢蓝色", messageId = "m1"))
        val extracted = engine2.extractMemories(s2, modelId = "extract")
        assertEquals(1, extracted.size)
        assertEquals("喜欢蓝色", extracted[0].title)
        assertEquals(listOf("m1"), extracted[0].sourceMessageIds)
        for (i in 2..5) engine2.appendMessage(s2, MemoryMessage(role = MessageRole.USER, content = "msg$i", messageId = "m$i"))
        val ok = engine2.compactContext(s2)
        assertTrue(ok.succeeded)
        assertEquals("模型摘要", engine2.getSummaryHistory(s2).last().summary.conversationSummary)
        assertTrue(okInvoker.calls.any { it.modelId == "extract" })
    }

    @Test
    fun tokenCounterIsNotStringLength() {
        val c = TokenizerRegistry.get("conservative")
        assertEquals(0, c.count(""))
        assertEquals(4, c.count("你好世界"))
        assertEquals(2, c.count("abcdefgh"))
        assertEquals(20, c.count("我".repeat(20)))
        assertNotEquals("abcdefgh".length, c.count("abcdefgh"))
        assertEquals("conservative", c.name)
        val unknown = TokenizerRegistry.get("custom-model-tokenizer")
        assertNotEquals(0, unknown.count("abc"))
    }

    @Test
    fun taskContextPersistedSeparately() = runBlocking {
        val h = Harness(ConstantGenerator(summaryJson()), EngineConfig(modelId = "mock", keepRecentMessages = 2), NoneExtractor)
        val s = key()
        val other = key(chat = "other")
        val ctx = TaskContextRecord(
            sessionId = "ignored", goal = "发布 v0.1", completedSteps = listOf("写代码"), currentStep = "跑测试",
            decisions = listOf("使用 FTS5"), pendingQuestions = listOf("CI 是否开启？"),
            toolStates = mapOf("gradle" to "done"), status = "ACTIVE",
        )
        val saved = h.engine.updateTaskContext(s, ctx)
        assertEquals(s.stableId(), saved.sessionId)
        assertEquals("发布 v0.1", h.engine.getTaskContext(s)?.goal)
        assertNull(h.engine.getTaskContext(other))
        for (i in 1..5) h.engine.appendMessage(s, MemoryMessage(role = MessageRole.USER, content = "msg$i", messageId = "m$i"))
        h.engine.compactContext(s)
        val built = h.engine.buildContext(ContextRequest(session = s, currentUserMessage = "下一步", modelContextWindow = 8192, maxOutputTokens = 256, keepRecentMessages = 2))
        assertTrue(built.blocks.any { it.type == ContextBlockType.TASK_CONTEXT && it.text.contains("current_step: 跑测试") })
        assertTrue(built.blocks.any { it.type == ContextBlockType.SUMMARY })
        assertEquals("跑测试", h.engine.getTaskContext(s)?.currentStep)
    }

    private companion object {
        val NoneExtractor = object : MemoryExtractor {
            override suspend fun extract(input: ExtractionInput): List<MemoryCandidate> = emptyList()
        }
    }
}
