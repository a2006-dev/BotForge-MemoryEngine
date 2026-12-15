package com.botforge.memory.storage.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.botforge.memory.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class AndroidMemoryDaoTest {

    private lateinit var context: Context
    private lateinit var dao: AndroidMemoryDao

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("test_memory.db")
        dao = AndroidMemoryDao(context, "test_memory.db")
    }

    @After
    fun tearDown() {
        dao.close()
        context.deleteDatabase("test_memory.db")
    }

    private fun session(chat: String = "u1", type: ChatType = ChatType.PRIVATE) =
        SessionKey("qq", "bot1", type, chat)

    private fun msg(id: String, content: String) = MemoryMessage(role = MessageRole.USER, content = content, messageId = id)

    private fun summaryJson(conv: String = "摘要"): String = Json.stringify(
        StructuredSummaryJson.toMap(StructuredSummary(conversationSummary = conv, userFacts = listOf("f"), recentContext = "r"))
    )

    @Test
    fun messagesPersistAndAreIdempotent() {
        val s = session()
        dao.ensureSession(s, 1L)
        val first = dao.insertMessage(s.stableId(), msg("m1", "你好"))
        val second = dao.insertMessage(s.stableId(), msg("m1", "你好"))
        assertEquals(first.id, second.id)
        assertEquals(1, dao.messages(s.stableId(), 0, 100).size)
        assertEquals(1, dao.messageCount(s.stableId(), 0, 10))
        assertEquals("你好", dao.messageById(s.stableId(), "m1")?.content)
    }

    @Test
    fun memoriesCrudAndScopeIsolation() {
        val s = session("u1")
        val other = session("g1", ChatType.GROUP)
        dao.ensureSession(s, 1L)
        dao.ensureSession(other, 1L)
        val record = MemoryRecord(
            "mem1", MemoryScope.SESSION, s.stableId(), MemoryCategory.FACT, "城市", "上海", 0.8, 0.9,
            SourceType.EXPLICIT_USER, listOf("m1"), MemoryStatus.ACTIVE, 1, null, null, s.stableId(), "", 1L, 1L,
        )
        val inserted = dao.insertMemory(record)
        assertEquals("mem1", inserted.memoryId)
        assertTrue(inserted.dedupKey.isNotBlank())
        assertEquals(1, dao.memoriesInScope(s.stableId(), false).size)
        assertTrue(dao.memoriesInScope(other.stableId(), false).isEmpty())
        assertTrue(dao.memoriesInScope(other.stableId(), true).isEmpty())

        val updated = inserted.copy(content = "北京", version = 2, updatedAt = 2L)
        assertTrue(dao.updateMemory(updated))
        assertEquals("北京", dao.getMemory("mem1")?.content)
        assertNotNull(dao.findMemoryByDedupKey(inserted.dedupKey))

        val deleted = updated.copy(status = MemoryStatus.DELETED, updatedAt = 3L)
        assertTrue(dao.updateMemory(deleted))
        assertTrue(dao.memoriesInScope(s.stableId(), false).isEmpty())
    }

    @Test
    fun fts5ChineseAndEnglishSearch() {
        val s = session("fts")
        dao.ensureSession(s, 1L)
        dao.insertMemory(
            MemoryRecord("m1", MemoryScope.SESSION, s.stableId(), MemoryCategory.PREFERENCE, "咖啡偏好", "我喜欢喝美式咖啡", 0.7, 0.9, SourceType.EXPLICIT_USER, listOf("x"), MemoryStatus.ACTIVE, 1, null, null, s.stableId(), "", 1L, 1L)
        )
        dao.insertMemory(
            MemoryRecord("m2", MemoryScope.SESSION, s.stableId(), MemoryCategory.PROJECT, "项目名", "项目叫 BotForge 引擎", 0.7, 0.9, SourceType.EXPLICIT_USER, listOf("x"), MemoryStatus.ACTIVE, 1, null, null, s.stableId(), "", 1L, 1L)
        )
        val cn = dao.ftsSearch(listOf("m1", "m2"), "咖啡")
        assertTrue("fts search should hit m1 for 咖啡, got $cn", cn.containsKey("m1"))
        assertFalse(cn.containsKey("m2"))
        val en = dao.ftsSearch(listOf("m1", "m2"), "botforge")
        assertTrue(en.containsKey("m2"))
        val ids = dao.memoriesInScope(s.stableId(), false).map { it.memoryId }
        assertEquals(setOf("m1", "m2"), ids.toSet())
    }

    @Test
    fun transactionRollbackAndCommit() {
        val s = session("tx")
        dao.ensureSession(s, 1L)
        dao.insertMessage(s.stableId(), msg("m1", "a"))
        try {
            dao.transaction { tx ->
                tx.insertMemory(
                    MemoryRecord("txmem", MemoryScope.SESSION, s.stableId(), MemoryCategory.FACT, "t", "c", 0.5, 0.5, SourceType.EXPLICIT_USER, listOf("m1"), MemoryStatus.ACTIVE, 1, null, null, s.stableId(), "", 1L, 1L)
                )
                throw IllegalStateException("boom")
            }
        } catch (_: IllegalStateException) {
        }
        assertEquals(0, dao.countMemories())
        assertTrue(dao.transaction { tx -> tx.compareAndSetExtractionWatermark(s.stableId(), 0L, 1L) })
        assertEquals(1L, dao.extractionWatermark(s.stableId()))
        assertFalse(dao.compareAndSetExtractionWatermark(s.stableId(), 0L, 2L))
        assertEquals(1L, dao.extractionWatermark(s.stableId()))
    }

    @Test
    fun summariesVersionsAndTaskContext() {
        val s = session("sum")
        dao.ensureSession(s, 1L)
        val summary = StructuredSummary(conversationSummary = "第一版", decisions = listOf("d"), recentContext = "r")
        val first = dao.insertSummary(
            SessionSummaryRecord(0, s.stableId(), 0, 1, 5, summary, StructuredSummaryJson.render(summary), 12, true, "mock", 1L)
        )
        assertEquals(1, first.version)
        assertTrue(first.isActive)
        val second = dao.insertSummary(
            SessionSummaryRecord(0, s.stableId(), 0, 6, 9, summary, StructuredSummaryJson.render(summary), 12, true, "mock", 2L)
        )
        assertEquals(2, second.version)
        val hist = dao.summaryHistory(s.stableId())
        assertEquals(listOf(1, 2), hist.map { it.version })
        assertEquals(listOf(false, true), hist.map { it.isActive })
        assertEquals(2, dao.activeSummary(s.stableId())?.version)

        val ctx = TaskContextRecord(s.stableId(), goal = "目标", completedSteps = listOf("a"), currentStep = "b", decisions = listOf("c"), pendingQuestions = listOf("q"), toolStates = mapOf("t" to "ok"))
        dao.upsertTaskContext(ctx)
        val loaded = dao.taskContext(s.stableId())
        assertEquals("目标", loaded?.goal)
        assertEquals(mapOf("t" to "ok"), loaded?.toolStates)
    }

    @Test
    fun staleSummaryInsertIsRejectedWithoutOverwriting() {
        val s = session("stale")
        dao.ensureSession(s, 1L)
        val summary = StructuredSummary(conversationSummary = "第一版")
        val first = dao.insertSummary(
            SessionSummaryRecord(0, s.stableId(), 0, 1, 5, summary, StructuredSummaryJson.render(summary), 12, true, "mock", 1L)
        )
        val stale = SessionSummaryRecord(0, s.stableId(), 0, 1, 99, StructuredSummary("旧摘要"), "旧", 1, true, "mock", 1L)
        assertNull(dao.insertSummary(stale, 0, 5))
        assertNull(dao.insertSummary(stale, 1, 6))
        assertEquals("版本或覆盖水位不匹配时不得写入", 1, dao.summaryHistory(s.stableId()).size)
        assertEquals(first.version, dao.activeSummary(s.stableId())?.version)
        val ok = dao.insertSummary(
            SessionSummaryRecord(0, s.stableId(), 0, 6, 9, StructuredSummary("第二版"), "第二版", 3, true, "mock", 2L),
            first.version,
            5,
        )
        assertNotNull(ok)
        assertEquals(2, ok!!.version)
        assertEquals("第二版", dao.activeSummary(s.stableId())?.summary?.conversationSummary)
    }

    @Test
    fun identicalContentMessagesPersistWithDistinctIds() = runBlocking {
        val s = session("dupmsg")
        val gen = object : SummaryGenerator {
            override suspend fun generate(input: SummaryInput): String = summaryJson()
        }
        val engine = MemoryOrchestrator(dao, EngineConfig(modelId = "mock"), gen, null, null)
        val req = ContextRequest(
            session = s, currentUserMessage = "重复的同一句话", modelContextWindow = 8192,
            maxOutputTokens = 256, persistCurrentUserMessage = true, modelId = "mock",
        )
        engine.buildContext(req)
        engine.buildContext(req)
        engine.buildContext(req)
        val persisted = engine.getMessages(s)
        assertEquals("三条内容相同的消息都必须持久化", 3, persisted.size)
        assertEquals("每条消息 ID 必须唯一", 3, persisted.map { it.messageId }.toSet().size)
        assertTrue(persisted.all { it.messageId.startsWith("cur:") })

        engine.buildContext(req.copy(currentUserMessageId = "fixed-id"))
        engine.buildContext(req.copy(currentUserMessageId = "fixed-id"))
        val all = engine.getMessages(s)
        assertEquals("显式 messageId 仍保持幂等", 4, all.size)
        assertEquals(1, all.count { it.messageId == "fixed-id" })
    }

    @Test
    fun identicalContentExcludedFromAutoCompactionOnAndroid() = runBlocking {
        val s = session("compactdup")
        val gen = object : SummaryGenerator {
            override suspend fun generate(input: SummaryInput): String = summaryJson()
        }
        val engine = MemoryOrchestrator(
            dao,
            EngineConfig(modelContextWindow = 300, maxOutputTokens = 60, keepRecentMessages = 0, modelId = "mock"),
            gen, null, null,
        )
        for (i in 1..8) engine.appendMessage(s, msg("m$i", "x".repeat(80)))
        val ctx = engine.buildContext(
            ContextRequest(
                session = s, currentUserMessage = "重复的同一句话", modelContextWindow = 300,
                maxOutputTokens = 60, keepRecentMessages = 0, persistCurrentUserMessage = true, modelId = "mock",
            )
        )
        assertTrue(ctx.compactionTriggered)
        assertEquals(1, ctx.blocks.count { it.type == ContextBlockType.CURRENT_USER_MESSAGE })
        assertTrue(ctx.currentUserMessageInjectedOnce)
        val current = engine.getMessages(s).last()
        assertTrue(current.messageId.startsWith("cur:"))
        val summary = dao.activeSummary(s.stableId())
        assertNotNull(summary)
        assertEquals(8L, summary!!.coveredUntilMessageId)
        assertTrue("摘要不得覆盖当前消息", summary.coveredUntilMessageId < current.id)
        assertFalse(summary.renderedText.contains("重复的同一句话"))
    }

    @Test
    fun schemaMigrationFromVersion1() {
        val dbName = "legacy_memory.db"
        context.deleteDatabase(dbName)
        val legacy = context.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        legacy.execSQL("CREATE TABLE sessions (session_id TEXT PRIMARY KEY, platform TEXT NOT NULL, bot_account_id TEXT NOT NULL, chat_type TEXT NOT NULL, chat_id TEXT NOT NULL, created_at INTEGER NOT NULL, last_active_at INTEGER NOT NULL)")
        legacy.execSQL("CREATE TABLE memories (memory_id TEXT PRIMARY KEY, scope TEXT NOT NULL, scope_id TEXT NOT NULL, session_id TEXT NOT NULL, category TEXT NOT NULL, title TEXT NOT NULL, content TEXT NOT NULL, importance REAL NOT NULL, confidence REAL NOT NULL, source_type TEXT NOT NULL, source_message_ids TEXT NOT NULL, status TEXT NOT NULL, version INTEGER NOT NULL, supersedes_id TEXT, conflict_group TEXT, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)")
        val sessionId = session("legacy").stableId()
        legacy.execSQL("INSERT INTO sessions VALUES (?,?,?,?,?,?,?)", arrayOf(sessionId, "qq", "bot1", "PRIVATE", "legacy", 1L, 1L))
        legacy.execSQL("INSERT INTO memories VALUES ('old1','SESSION',?,?,'FACT','城市','北京',0.8,0.9,'EXPLICIT_USER','[\"m1\"]','ACTIVE',1,NULL,NULL,1,1)", arrayOf(sessionId, sessionId))
        legacy.version = 1
        legacy.close()

        var migrated: Pair<Int, Int>? = null
        val migratedDao = AndroidMemoryDao(context, dbName) { from, to -> migrated = from to to }
        assertEquals(1 to 3, migrated)
        val old = migratedDao.getMemory("old1")
        assertNotNull(old)
        assertTrue(old!!.dedupKey.isNotBlank())
        assertNull(migratedDao.findMemoryByDedupKey("nonexistent"))
        migratedDao.ensureSession(session("legacy"), 2L)
        assertEquals(0L, migratedDao.extractionWatermark(sessionId))
        migratedDao.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun engineWorksOnAndroidStorage() = runBlocking {
        val s = session("engine")
        val gen = object : SummaryGenerator {
            override suspend fun generate(input: SummaryInput): String = summaryJson("安卓摘要")
        }
        val engine = MemoryOrchestrator(dao, EngineConfig(modelContextWindow = 8192, maxOutputTokens = 256, keepRecentMessages = 1, modelId = "m"), gen, RuleBasedMemoryExtractor(), null)
        engine.appendMessage(s, msg("m1", "记住 我喜欢蓝色"))
        val extracted = engine.extractMemories(s)
        assertEquals(1, extracted.size)
        assertEquals(1, engine.retrieve(MemoryQuery(s, "蓝色")).size)
        for (i in 2..4) engine.appendMessage(s, msg("m$i", "消息$i"))
        val r = engine.compactContext(s)
        assertTrue(r.succeeded)
        assertEquals(4, engine.getMessages(s).size)
        val ctx = engine.buildContext(ContextRequest(session = s, currentUserMessage = "继续", modelContextWindow = 8192, maxOutputTokens = 256, keepRecentMessages = 1, modelId = "m"))
        assertEquals("安卓摘要", ctx.blocks.first { it.type == ContextBlockType.SUMMARY }.text.substringAfter("conversation_summary: ").substringBefore("\n"))
    }
    @Test
    fun freshInstallEnforcesDedupUniqueIndex() {
        val s = session("dedup")
        dao.ensureSession(s, 1L)
        val inserted = dao.insertMemory(
            MemoryRecord(
                "d1", MemoryScope.SESSION, s.stableId(), MemoryCategory.FACT, "城市", "上海", 0.8, 0.9,
                SourceType.EXPLICIT_USER, listOf("m1"), MemoryStatus.ACTIVE, 1, null, null, s.stableId(), "", 1L, 1L,
            )
        )
        assertEquals("d1", inserted.memoryId)
        val duplicate = dao.insertMemory(
            MemoryRecord(
                "d2", MemoryScope.SESSION, s.stableId(), MemoryCategory.FACT, "城市", "上海", 0.8, 0.9,
                SourceType.EXPLICIT_USER, listOf("m2"), MemoryStatus.ACTIVE, 1, null, null, s.stableId(), "", 2L, 2L,
            )
        )
        assertEquals("d1", duplicate.memoryId)
        assertEquals(1, dao.memoriesInScope(s.stableId(), false).size)

        val raw = context.openOrCreateDatabase("test_memory.db", Context.MODE_PRIVATE, null)
        var hasUniqueIndex = false
        raw.rawQuery("SELECT name, sql FROM sqlite_master WHERE type='index' AND tbl_name='memories'", null).use { c ->
            while (c.moveToNext()) {
                if (c.getString(0) == "idx_memories_dedup_live") {
                    hasUniqueIndex = true
                    assertTrue("去重索引必须是唯一索引: ${c.getString(1)}", c.getString(1).contains("UNIQUE", ignoreCase = true))
                }
            }
        }
        assertTrue("新库应创建 idx_memories_dedup_live 唯一索引", hasUniqueIndex)
        var rejected = false
        try {
            raw.execSQL(
                "INSERT INTO memories(memory_id, scope, scope_id, session_id, category, title, content, importance, confidence, source_type, source_message_ids, status, version, created_at, updated_at, dedup_key) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                arrayOf("d3", "SESSION", s.stableId(), s.stableId(), "FACT", "城市", "上海", 0.8, 0.9, "EXPLICIT_USER", "[]", "ACTIVE", 1, 3L, 3L, inserted.dedupKey),
            )
        } catch (_: Exception) {
            rejected = true
        }
        assertTrue("数据库层必须拒绝重复的活跃 dedup_key", rejected)
        raw.close()
    }

    @Test
    fun migrationHandlesHistoricalDuplicatesWithoutInconsistentState() {
        val dbName = "dup_legacy.db"
        context.deleteDatabase(dbName)
        val legacy = context.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        legacy.execSQL("CREATE TABLE sessions (session_id TEXT PRIMARY KEY, platform TEXT NOT NULL, bot_account_id TEXT NOT NULL, chat_type TEXT NOT NULL, chat_id TEXT NOT NULL, created_at INTEGER NOT NULL, last_active_at INTEGER NOT NULL, extraction_watermark INTEGER NOT NULL DEFAULT 0)")
        legacy.execSQL("CREATE TABLE memories (memory_id TEXT PRIMARY KEY, scope TEXT NOT NULL, scope_id TEXT NOT NULL, session_id TEXT NOT NULL, category TEXT NOT NULL, title TEXT NOT NULL, content TEXT NOT NULL, importance REAL NOT NULL, confidence REAL NOT NULL, source_type TEXT NOT NULL, source_message_ids TEXT NOT NULL, status TEXT NOT NULL, version INTEGER NOT NULL, supersedes_id TEXT, conflict_group TEXT, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, dedup_key TEXT NOT NULL DEFAULT '')")
        val sessionId = session("duplegacy").stableId()
        legacy.execSQL("INSERT INTO sessions VALUES (?,?,?,?,?,?,?,0)", arrayOf(sessionId, "qq", "bot1", "PRIVATE", "duplegacy", 1L, 1L))
        legacy.execSQL("INSERT INTO memories VALUES ('a1','SESSION',?,?,'FACT','城市','上海',0.8,0.9,'EXPLICIT_USER','[]','ACTIVE',1,NULL,NULL,1,10,'')", arrayOf(sessionId, sessionId))
        legacy.execSQL("INSERT INTO memories VALUES ('a2','SESSION',?,?,'FACT','城市','上海',0.8,0.9,'EXPLICIT_USER','[]','ACTIVE',1,NULL,NULL,2,20,'')", arrayOf(sessionId, sessionId))
        legacy.execSQL("INSERT INTO memories VALUES ('a3','SESSION',?,?,'FACT','城市','北京',0.8,0.9,'EXPLICIT_USER','[]','ACTIVE',1,NULL,NULL,3,30,'')", arrayOf(sessionId, sessionId))
        legacy.version = 2
        legacy.close()

        var migrated: Pair<Int, Int>? = null
        val migratedDao = AndroidMemoryDao(context, dbName) { from, to -> migrated = from to to }
        assertEquals(2 to 3, migrated)
        val raw = context.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        raw.rawQuery("SELECT memory_id, status, dedup_key FROM memories ORDER BY memory_id", null).use { c ->
            val status = HashMap<String, String>()
            while (c.moveToNext()) {
                status[c.getString(0)] = c.getString(1)
                assertTrue("迁移后历史行的 dedup_key 应已回填", c.getString(2).isNotBlank())
            }
            assertEquals("较旧重复记录应降级为 SUPERSEDED: $status", "SUPERSEDED", status["a1"])
            assertEquals("ACTIVE", status["a2"])
            assertEquals("ACTIVE", status["a3"])
        }
        raw.rawQuery("SELECT name, sql FROM sqlite_master WHERE type='index' AND name='idx_memories_dedup_live'", null).use { c ->
            assertTrue("v2->v3 迁移应最终建成唯一索引", c.moveToFirst())
            assertTrue(c.getString(1).contains("UNIQUE", ignoreCase = true))
        }
        raw.close()
        val active = migratedDao.memoriesInScope(sessionId, false).filter { it.status == MemoryStatus.ACTIVE }
        assertEquals(setOf("a2", "a3"), active.map { it.memoryId }.toSet())
        migratedDao.close()
        context.deleteDatabase(dbName)
    }

    private fun forceFtsMode(mode: Int) {
        val raw = context.openOrCreateDatabase("test_memory.db", Context.MODE_PRIVATE, null)
        raw.execSQL("INSERT OR REPLACE INTO memory_meta(key, value) VALUES('fts_mode', '$mode')")
        raw.close()
    }

    @Test
    fun ftsRuntimeFailureFallsBackAndRebuildsPlainIndex() {
        val s = session("fallback")
        dao.ensureSession(s, 1L)
        dao.insertMemory(
            MemoryRecord("m1", MemoryScope.SESSION, s.stableId(), MemoryCategory.PREFERENCE, "咖啡偏好", "我喜欢喝美式咖啡", 0.7, 0.9, SourceType.EXPLICIT_USER, listOf("x"), MemoryStatus.ACTIVE, 1, null, null, s.stableId(), "", 1L, 1L)
        )
        dao.insertMemory(
            MemoryRecord("m2", MemoryScope.SESSION, s.stableId(), MemoryCategory.PROJECT, "项目名", "项目叫 BotForge 引擎", 0.7, 0.9, SourceType.EXPLICIT_USER, listOf("x"), MemoryStatus.ACTIVE, 1, null, null, s.stableId(), "", 1L, 1L)
        )
        forceFtsMode(AndroidMemoryDao.FTS_FTS5)
        val afterFailure = dao.ftsSearch(listOf("m1", "m2"), "咖啡")
        assertTrue("FTS 运行时故障降级后旧记忆必须可检索: $afterFailure", afterFailure.containsKey("m1"))
        assertTrue(dao.ftsSearch(listOf("m1", "m2"), "botforge").containsKey("m2"))

        dao.insertMemory(
            MemoryRecord("m3", MemoryScope.SESSION, s.stableId(), MemoryCategory.FACT, "新记忆", "新记忆里也有咖啡和奶茶", 0.7, 0.9, SourceType.EXPLICIT_USER, listOf("y"), MemoryStatus.ACTIVE, 1, null, null, s.stableId(), "", 3L, 3L)
        )
        val all = dao.ftsSearch(listOf("m1", "m2", "m3"), "咖啡")
        assertTrue("降级后旧记忆与新记忆都应可检索: $all", all.containsKey("m1") && all.containsKey("m3"))
        val raw = context.openOrCreateDatabase("test_memory.db", Context.MODE_PRIVATE, null)
        raw.rawQuery("SELECT COUNT(*) FROM memory_index", null).use { c ->
            c.moveToFirst()
            assertEquals("memory_index 应完整重建并包含全部活跃记忆", 3, c.getInt(0))
        }
        raw.close()
    }

    @Test
    fun ftsWriteFailureFallsBackAndKeepsAllMemorySearchable() {
        val s = session("writefail")
        dao.ensureSession(s, 1L)
        dao.insertMemory(
            MemoryRecord("w1", MemoryScope.SESSION, s.stableId(), MemoryCategory.PREFERENCE, "饮品", "我喜欢绿茶拿铁", 0.7, 0.9, SourceType.EXPLICIT_USER, listOf("x"), MemoryStatus.ACTIVE, 1, null, null, s.stableId(), "", 1L, 1L)
        )
        forceFtsMode(AndroidMemoryDao.FTS_FTS5)
        dao.ftsFailuresRemaining = 1
        dao.insertMemory(
            MemoryRecord("w2", MemoryScope.SESSION, s.stableId(), MemoryCategory.FACT, "新饮品", "也喜欢抹茶拿铁", 0.7, 0.9, SourceType.EXPLICIT_USER, listOf("y"), MemoryStatus.ACTIVE, 1, null, null, s.stableId(), "", 2L, 2L)
        )
        val hitsOld = dao.ftsSearch(listOf("w1", "w2"), "绿茶")
        assertTrue("写失败降级后旧记忆必须可检索: $hitsOld", hitsOld.containsKey("w1"))
        val hitsNew = dao.ftsSearch(listOf("w1", "w2"), "抹茶")
        assertTrue("写失败降级后新记忆必须可检索: $hitsNew", hitsNew.containsKey("w2"))
    }
}
