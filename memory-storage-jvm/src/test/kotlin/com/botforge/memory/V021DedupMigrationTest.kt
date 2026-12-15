package com.botforge.memory

import com.botforge.memory.storage.jvm.SqliteMemoryDao
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.sql.DriverManager

class V021DedupMigrationTest {

    @Test
    fun freshDatabaseCreatesUniqueDedupIndexAndRejectsDuplicates() {
        val dao = SqliteMemoryDao(":memory:")
        val s = SessionKey("qq", "bot1", ChatType.PRIVATE, "dedup")
        dao.ensureSession(s, 1L)
        val first = dao.insertMemory(
            MemoryRecord(
                "d1", MemoryScope.SESSION, s.stableId(), MemoryCategory.FACT, "城市", "上海", 0.8, 0.9,
                SourceType.EXPLICIT_USER, listOf("m1"), MemoryStatus.ACTIVE, 1, null, null, s.stableId(), "", 1L, 1L,
            )
        )
        val second = dao.insertMemory(
            MemoryRecord(
                "d2", MemoryScope.SESSION, s.stableId(), MemoryCategory.FACT, "城市", "上海", 0.8, 0.9,
                SourceType.EXPLICIT_USER, listOf("m2"), MemoryStatus.ACTIVE, 1, null, null, s.stableId(), "", 2L, 2L,
            )
        )
        assertEquals(first.memoryId, second.memoryId)
        assertEquals(1, dao.countMemories())
    }

    @Test
    fun v2DatabaseWithHistoricalDuplicatesMigratesCleanly() {
        val file = File.createTempFile("memengine_v2", ".db")
        file.delete()
        try {
            val conn = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")
            conn.createStatement().use { st ->
                st.executeUpdate("CREATE TABLE sessions (session_id TEXT PRIMARY KEY, platform TEXT NOT NULL, bot_account_id TEXT NOT NULL, chat_type TEXT NOT NULL, chat_id TEXT NOT NULL, created_at INTEGER NOT NULL, last_active_at INTEGER NOT NULL, extraction_watermark INTEGER NOT NULL DEFAULT 0)")
                st.executeUpdate("CREATE TABLE memories (memory_id TEXT PRIMARY KEY, scope TEXT NOT NULL, scope_id TEXT NOT NULL, session_id TEXT NOT NULL, category TEXT NOT NULL, title TEXT NOT NULL, content TEXT NOT NULL, importance REAL NOT NULL, confidence REAL NOT NULL, source_type TEXT NOT NULL, source_message_ids TEXT NOT NULL, status TEXT NOT NULL, version INTEGER NOT NULL, supersedes_id TEXT, conflict_group TEXT, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, dedup_key TEXT NOT NULL DEFAULT '')")
                val sessionId = SessionKey("qq", "bot1", ChatType.PRIVATE, "v2dup").stableId()
                st.executeUpdate("INSERT INTO sessions VALUES ('$sessionId','qq','bot1','PRIVATE','v2dup',1,1,0)")
                st.executeUpdate("INSERT INTO memories VALUES ('a1','SESSION','$sessionId','$sessionId','FACT','城市','上海',0.8,0.9,'EXPLICIT_USER','[]','ACTIVE',1,NULL,NULL,1,10,'')")
                st.executeUpdate("INSERT INTO memories VALUES ('a2','SESSION','$sessionId','$sessionId','FACT','城市','上海',0.8,0.9,'EXPLICIT_USER','[]','ACTIVE',1,NULL,NULL,2,20,'')")
                st.executeUpdate("INSERT INTO memories VALUES ('a3','SESSION','$sessionId','$sessionId','FACT','城市','北京',0.8,0.9,'EXPLICIT_USER','[]','ACTIVE',1,NULL,NULL,3,30,'')")
                st.execute("PRAGMA user_version = 2")
            }
            conn.close()

            var migrated: Pair<Int, Int>? = null
            val dao = SqliteMemoryDao(file.absolutePath) { from, to -> migrated = from to to }
            assertEquals(2 to 3, migrated)
            val s = SessionKey("qq", "bot1", ChatType.PRIVATE, "v2dup")
            val all = dao.memoriesInScope(s.stableId(), false).associateBy { it.memoryId }
            assertEquals(setOf("a2", "a3"), all.values.filter { it.status == MemoryStatus.ACTIVE }.map { it.memoryId }.toSet())
            assertEquals(MemoryStatus.SUPERSEDED, all["a1"]?.status)
            assertTrue(dao.getMemory("a1")?.dedupKey?.isNotBlank() == true)
            dao.close()

            val conn2 = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")
            conn2.createStatement().use { st ->
                st.executeQuery("SELECT name FROM sqlite_master WHERE type='index' AND name='idx_memories_dedup_live'").use { rs ->
                    assertTrue(rs.next(), "迁移后应存在唯一去重索引")
                }
            }
            conn2.close()
        } finally {
            file.delete()
        }
    }
}
