package com.botforge.memory

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

interface MemoryDao {
    fun ensureSession(session: SessionKey, now: Long)
    fun insertMessage(sessionId: String, message: MemoryMessage): MessageRecord
    fun messages(sessionId: String, afterId: Long, limit: Int): List<MessageRecord>
    fun messagesUpTo(sessionId: String, afterId: Long, untilId: Long, limit: Int): List<MessageRecord>
    fun messageCount(sessionId: String, afterId: Long, untilId: Long): Int
    fun lastMessageId(sessionId: String): Long
    fun extractionWatermark(sessionId: String): Long
    fun setExtractionWatermark(sessionId: String, messageId: Long)

    fun insertMemory(memory: MemoryRecord)
    fun updateMemory(memory: MemoryRecord): Boolean
    fun getMemory(memoryId: String): MemoryRecord?
    fun memoriesInScope(sessionId: String, includeGlobal: Boolean): List<MemoryRecord>
    fun ftsSearch(scopedIds: Collection<String>, queryText: String): Map<String, Double>
    fun countMemories(): Int

    fun insertSummary(summary: SessionSummaryRecord): SessionSummaryRecord
    fun activeSummary(sessionId: String): SessionSummaryRecord?
    fun summaryHistory(sessionId: String): List<SessionSummaryRecord>

    fun upsertTaskContext(context: TaskContextRecord): TaskContextRecord
    fun taskContext(sessionId: String): TaskContextRecord?

    fun <T> transaction(block: () -> T): T
    fun close()
}

object FtsTokenizer {
    fun segment(text: String): String {
        val sb = StringBuilder(text.length + 16)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (isCjk(cp)) {
                sb.append(' ').appendCodePoint(cp).append(' ')
            } else {
                sb.appendCodePoint(cp)
            }
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }

    fun isCjk(cp: Int): Boolean =
        cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF || cp in 0x3040..0x30FF || cp in 0xAC00..0xD7AF || cp in 0xF900..0xFAFF

    fun buildMatchQuery(queryText: String): String? {
        val terms = ArrayList<String>()
        val current = StringBuilder()
        fun flushCjk() {
            if (current.isEmpty()) return
            val chars = current.toString().toCharArray().joinToString(" ")
            terms.add("\"$chars\"")
            current.clear()
        }
        var i = 0
        while (i < queryText.length) {
            val cp = queryText.codePointAt(i)
            i += Character.charCount(cp)
            if (isCjk(cp)) {
                current.appendCodePoint(cp)
            } else if (Character.isLetterOrDigit(cp) || cp == '_'.code) {
                flushCjk()
                val word = StringBuilder().appendCodePoint(cp)
                while (i < queryText.length) {
                    val n = queryText.codePointAt(i)
                    if (isCjk(n) || !(Character.isLetterOrDigit(n) || n == '_'.code)) break
                    word.appendCodePoint(n)
                    i += Character.charCount(n)
                }
                if (word.isNotEmpty()) terms.add("\"" + word.toString().lowercase() + "\"")
            } else {
                flushCjk()
            }
        }
        flushCjk()
        if (terms.isEmpty()) return null

        return terms.take(12).joinToString(" OR ")
    }
}

class SqliteMemoryDao(dbPath: String = ":memory:") : MemoryDao {
    private val lock = Any()
    private val connection: Connection

    init {
        Class.forName("org.sqlite.JDBC")
        if (dbPath != ":memory:") File(dbPath).parentFile?.mkdirs()
        connection = DriverManager.getConnection("jdbc:sqlite:$dbPath")
        connection.createStatement().use { st ->
            st.execute("PRAGMA journal_mode=WAL")
            st.execute("PRAGMA foreign_keys=ON")
            st.execute("PRAGMA busy_timeout=5000")
        }
        createSchema()
    }

    private fun createSchema() {
        connection.createStatement().use { st ->
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS sessions (
                    session_id TEXT PRIMARY KEY,
                    platform TEXT NOT NULL,
                    bot_account_id TEXT NOT NULL,
                    chat_type TEXT NOT NULL,
                    chat_id TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    last_active_at INTEGER NOT NULL,
                    extraction_watermark INTEGER NOT NULL DEFAULT 0
                )
            """.trimIndent())
            try {
                st.executeUpdate("ALTER TABLE sessions ADD COLUMN extraction_watermark INTEGER NOT NULL DEFAULT 0")
            } catch (_: Exception) {

            }
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS messages (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    session_id TEXT NOT NULL,
                    message_id TEXT NOT NULL,
                    role TEXT NOT NULL,
                    type TEXT NOT NULL,
                    content TEXT NOT NULL,
                    tool_name TEXT,
                    tool_call_id TEXT,
                    tool_arguments TEXT,
                    tool_status TEXT,
                    tool_result_ref TEXT,
                    agent_id TEXT,
                    created_at INTEGER NOT NULL,
                    UNIQUE(session_id, message_id)
                )
            """.trimIndent())
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_messages_session ON messages(session_id, id)")
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS memories (
                    memory_id TEXT PRIMARY KEY,
                    scope TEXT NOT NULL,
                    scope_id TEXT NOT NULL,
                    session_id TEXT NOT NULL,
                    category TEXT NOT NULL,
                    title TEXT NOT NULL,
                    content TEXT NOT NULL,
                    importance REAL NOT NULL,
                    confidence REAL NOT NULL,
                    source_type TEXT NOT NULL,
                    source_message_ids TEXT NOT NULL,
                    status TEXT NOT NULL,
                    version INTEGER NOT NULL,
                    supersedes_id TEXT,
                    conflict_group TEXT,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )
            """.trimIndent())
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_memories_scope ON memories(scope, scope_id, status)")
            st.executeUpdate("""
                CREATE VIRTUAL TABLE IF NOT EXISTS memory_fts USING fts5(
                    memory_id UNINDEXED,
                    title,
                    content,
                    tokenize = 'unicode61 remove_diacritics 2'
                )
            """.trimIndent())
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS session_summaries (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    session_id TEXT NOT NULL,
                    version INTEGER NOT NULL,
                    covered_from_message_id INTEGER NOT NULL,
                    covered_until_message_id INTEGER NOT NULL,
                    summary_json TEXT NOT NULL,
                    rendered_text TEXT NOT NULL,
                    token_estimate INTEGER NOT NULL,
                    is_active INTEGER NOT NULL,
                    generator_model TEXT,
                    created_at INTEGER NOT NULL,
                    UNIQUE(session_id, version)
                )
            """.trimIndent())
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_summaries_session ON session_summaries(session_id, version)")
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS task_contexts (
                    session_id TEXT PRIMARY KEY,
                    goal TEXT,
                    completed_steps TEXT NOT NULL,
                    current_step TEXT,
                    decisions TEXT NOT NULL,
                    pending_questions TEXT NOT NULL,
                    tool_states TEXT NOT NULL,
                    status TEXT NOT NULL,
                    updated_at INTEGER NOT NULL
                )
            """.trimIndent())
        }
    }

    private fun <T> locked(block: () -> T): T = synchronized(lock) { block() }

    override fun ensureSession(session: SessionKey, now: Long) {
        locked {
        connection.prepareStatement(
            """INSERT INTO sessions(session_id, platform, bot_account_id, chat_type, chat_id, created_at, last_active_at)
               VALUES(?,?,?,?,?,?,?)
               ON CONFLICT(session_id) DO UPDATE SET last_active_at = excluded.last_active_at"""
        ).use { ps ->
            ps.setString(1, session.stableId()); ps.setString(2, session.platform); ps.setString(3, session.botAccountId)
            ps.setString(4, session.chatType.name); ps.setString(5, session.chatId); ps.setLong(6, now); ps.setLong(7, now)
            ps.executeUpdate()
        }
        }
    }

    override fun insertMessage(sessionId: String, message: MemoryMessage): MessageRecord = locked {
        connection.prepareStatement(
            """INSERT OR IGNORE INTO messages(session_id, message_id, role, type, content, tool_name, tool_call_id,
               tool_arguments, tool_status, tool_result_ref, agent_id, created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)"""
        ).use { ps ->
            ps.setString(1, sessionId); ps.setString(2, message.messageId); ps.setString(3, message.role.name)
            ps.setString(4, message.type.name); ps.setString(5, message.content); ps.setString(6, message.toolName)
            ps.setString(7, message.toolCallId); ps.setString(8, message.toolArguments); ps.setString(9, message.toolStatus?.name)
            ps.setString(10, message.toolResultRef); ps.setString(11, message.agentId); ps.setLong(12, message.createdAt)
            ps.executeUpdate()
        }
        connection.prepareStatement("SELECT * FROM messages WHERE session_id=? AND message_id=?").use { ps ->
            ps.setString(1, sessionId); ps.setString(2, message.messageId)
            ps.executeQuery().use { rs -> rs.next(); mapMessage(rs) }
        }
    }

    override fun messages(sessionId: String, afterId: Long, limit: Int): List<MessageRecord> = locked {
        connection.prepareStatement("SELECT * FROM messages WHERE session_id=? AND id>? ORDER BY id ASC LIMIT ?").use { ps ->
            ps.setString(1, sessionId); ps.setLong(2, afterId); ps.setInt(3, limit.coerceAtLeast(1))
            readMessages(ps.executeQuery())
        }
    }

    override fun messagesUpTo(sessionId: String, afterId: Long, untilId: Long, limit: Int): List<MessageRecord> = locked {
        connection.prepareStatement(
            "SELECT * FROM messages WHERE session_id=? AND id>? AND id<=? ORDER BY id ASC LIMIT ?"
        ).use { ps ->
            ps.setString(1, sessionId); ps.setLong(2, afterId); ps.setLong(3, untilId); ps.setInt(4, limit.coerceAtLeast(1))
            readMessages(ps.executeQuery())
        }
    }

    private fun readMessages(rs: ResultSet): List<MessageRecord> {
        val out = ArrayList<MessageRecord>()
        rs.use { while (it.next()) out.add(mapMessage(it)) }
        return out
    }

    private fun mapMessage(rs: ResultSet): MessageRecord {
        val session = SessionKey.parse(rs.getString("session_id"))
        return MessageRecord(
            id = rs.getLong("id"), sessionId = rs.getString("session_id"), session = session,
            messageId = rs.getString("message_id"), role = MessageRole.valueOf(rs.getString("role")),
            type = MessageType.valueOf(rs.getString("type")), content = rs.getString("content"),
            toolName = rs.getString("tool_name"), toolCallId = rs.getString("tool_call_id"),
            toolArguments = rs.getString("tool_arguments"),
            toolStatus = rs.getString("tool_status")?.let { ToolExecutionStatus.valueOf(it) },
            toolResultRef = rs.getString("tool_result_ref"), agentId = rs.getString("agent_id"),
            createdAt = rs.getLong("created_at"),
        )
    }

    override fun messageCount(sessionId: String, afterId: Long, untilId: Long): Int = locked {
        connection.prepareStatement("SELECT COUNT(*) FROM messages WHERE session_id=? AND id>? AND id<=?").use { ps ->
            ps.setString(1, sessionId); ps.setLong(2, afterId); ps.setLong(3, untilId)
            ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }
    }

    override fun lastMessageId(sessionId: String): Long = locked {
        connection.prepareStatement("SELECT COALESCE(MAX(id), 0) FROM messages WHERE session_id=?").use { ps ->
            ps.setString(1, sessionId); ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }
    }

    override fun extractionWatermark(sessionId: String): Long = locked {
        connection.prepareStatement("SELECT extraction_watermark FROM sessions WHERE session_id=?").use { ps ->
            ps.setString(1, sessionId); ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
    }

    override fun setExtractionWatermark(sessionId: String, messageId: Long) {
        locked {
            connection.prepareStatement("UPDATE sessions SET extraction_watermark=? WHERE session_id=?").use { ps ->
                ps.setLong(1, messageId); ps.setString(2, sessionId); ps.executeUpdate()
            }
        }
    }

    override fun insertMemory(memory: MemoryRecord) = locked {
        inTransaction {
            connection.prepareStatement(
                """INSERT INTO memories(memory_id, scope, scope_id, session_id, category, title, content, importance,
                   confidence, source_type, source_message_ids, status, version, supersedes_id, conflict_group,
                   created_at, updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"""
            ).use { ps ->
                ps.setString(1, memory.memoryId); ps.setString(2, memory.scope.name); ps.setString(3, memory.scopeId)
                ps.setString(4, memory.sessionId); ps.setString(5, memory.category.name); ps.setString(6, memory.title)
                ps.setString(7, memory.content); ps.setDouble(8, memory.importance); ps.setDouble(9, memory.confidence)
                ps.setString(10, memory.sourceType.name); ps.setString(11, memory.sourceMessageIds.toJsonArray())
                ps.setString(12, memory.status.name); ps.setInt(13, memory.version)
                ps.setString(14, memory.supersedesId); ps.setString(15, memory.conflictGroup)
                ps.setLong(16, memory.createdAt); ps.setLong(17, memory.updatedAt)
                ps.executeUpdate()
            }
            indexMemory(memory)
        }
    }

    private fun indexMemory(memory: MemoryRecord) {
        connection.prepareStatement("DELETE FROM memory_fts WHERE memory_id=?").use { ps ->
            ps.setString(1, memory.memoryId); ps.executeUpdate()
        }
        if (memory.status == MemoryStatus.DELETED) return
        connection.prepareStatement("INSERT INTO memory_fts(memory_id, title, content) VALUES(?,?,?)").use { ps ->
            ps.setString(1, memory.memoryId)
            ps.setString(2, FtsTokenizer.segment(memory.title))
            ps.setString(3, FtsTokenizer.segment(memory.content))
            ps.executeUpdate()
        }
    }

    override fun updateMemory(memory: MemoryRecord): Boolean = locked {
        inTransaction {
            val updated = connection.prepareStatement(
                """UPDATE memories SET scope=?, scope_id=?, category=?, title=?, content=?, importance=?, confidence=?,
                   source_type=?, source_message_ids=?, status=?, version=?, supersedes_id=?, conflict_group=?,
                   updated_at=? WHERE memory_id=?"""
            ).use { ps ->
                ps.setString(1, memory.scope.name); ps.setString(2, memory.scopeId); ps.setString(3, memory.category.name)
                ps.setString(4, memory.title); ps.setString(5, memory.content); ps.setDouble(6, memory.importance)
                ps.setDouble(7, memory.confidence); ps.setString(8, memory.sourceType.name)
                ps.setString(9, memory.sourceMessageIds.toJsonArray()); ps.setString(10, memory.status.name)
                ps.setInt(11, memory.version); ps.setString(12, memory.supersedesId); ps.setString(13, memory.conflictGroup)
                ps.setLong(14, memory.updatedAt); ps.setString(15, memory.memoryId)
                ps.executeUpdate() > 0
            }
            if (updated) indexMemory(memory)
            updated
        }
    }

    override fun getMemory(memoryId: String): MemoryRecord? = locked {
        connection.prepareStatement("SELECT * FROM memories WHERE memory_id=?").use { ps ->
            ps.setString(1, memoryId); ps.executeQuery().use { rs -> if (rs.next()) mapMemory(rs) else null }
        }
    }

    override fun memoriesInScope(sessionId: String, includeGlobal: Boolean): List<MemoryRecord> = locked {
        val sql = if (includeGlobal) {
            "SELECT * FROM memories WHERE status != 'DELETED' AND ((scope='SESSION' AND scope_id=?) OR scope='GLOBAL') ORDER BY updated_at DESC"
        } else {
            "SELECT * FROM memories WHERE status != 'DELETED' AND scope='SESSION' AND scope_id=? ORDER BY updated_at DESC"
        }
        connection.prepareStatement(sql).use { ps ->
            ps.setString(1, sessionId)
            ps.executeQuery().use { rs ->
                val out = ArrayList<MemoryRecord>()
                while (rs.next()) out.add(mapMemory(rs))
                out
            }
        }
    }

    private fun mapMemory(rs: ResultSet): MemoryRecord = MemoryRecord(
        memoryId = rs.getString("memory_id"), scope = MemoryScope.valueOf(rs.getString("scope")),
        scopeId = rs.getString("scope_id"), category = MemoryCategory.valueOf(rs.getString("category")),
        title = rs.getString("title"), content = rs.getString("content"), importance = rs.getDouble("importance"),
        confidence = rs.getDouble("confidence"), sourceType = SourceType.valueOf(rs.getString("source_type")),
        sourceMessageIds = parseStringList(rs.getString("source_message_ids")),
        status = MemoryStatus.valueOf(rs.getString("status")), version = rs.getInt("version"),
        supersedesId = rs.getString("supersedes_id"), conflictGroup = rs.getString("conflict_group"),
        sessionId = rs.getString("session_id"), createdAt = rs.getLong("created_at"), updatedAt = rs.getLong("updated_at"),
    )

    override fun ftsSearch(scopedIds: Collection<String>, queryText: String): Map<String, Double> {
        return locked {
            if (scopedIds.isEmpty()) {
                emptyMap()
            } else {
                val match = FtsTokenizer.buildMatchQuery(queryText)
                if (match == null) {
                    emptyMap()
                } else {
                    val out = HashMap<String, Double>()
                    connection.prepareStatement(
                        "SELECT memory_id, bm25(memory_fts, 0.0, 2.0, 1.0) AS rank FROM memory_fts WHERE memory_fts MATCH ?"
                    ).use { ps ->
                        ps.setString(1, match)
                        ps.executeQuery().use { rs ->
                            while (rs.next()) {
                                val id = rs.getString("memory_id")
                                if (id !in scopedIds) continue
                                val rank = rs.getDouble("rank")
                                val raw = -rank
                                out[id] = if (raw <= 0) 0.0 else raw / (raw + 1.0)
                            }
                        }
                    }
                    out
                }
            }
        }
    }

    override fun countMemories(): Int = locked {
        connection.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM memories").use { rs -> rs.next(); rs.getInt(1) } }
    }

    override fun insertSummary(summary: SessionSummaryRecord): SessionSummaryRecord = locked {
        inTransaction {
            val nextVersion = connection.prepareStatement(
                "SELECT COALESCE(MAX(version), 0) FROM session_summaries WHERE session_id=?"
            ).use { ps -> ps.setString(1, summary.sessionId); ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) + 1 } }
            connection.prepareStatement("UPDATE session_summaries SET is_active=0 WHERE session_id=? AND is_active=1").use { ps ->
                ps.setString(1, summary.sessionId); ps.executeUpdate()
            }
            connection.prepareStatement(
                """INSERT INTO session_summaries(session_id, version, covered_from_message_id, covered_until_message_id,
                   summary_json, rendered_text, token_estimate, is_active, generator_model, created_at)
                   VALUES(?,?,?,?,?,?,?,?,?,?)"""
            ).use { ps ->
                ps.setString(1, summary.sessionId); ps.setInt(2, nextVersion)
                ps.setLong(3, summary.coveredFromMessageId); ps.setLong(4, summary.coveredUntilMessageId)
                ps.setString(5, Json.stringify(StructuredSummaryJson.toMap(summary.summary)))
                ps.setString(6, summary.renderedText); ps.setInt(7, summary.tokenEstimate); ps.setInt(8, 1)
                ps.setString(9, summary.generatorModel); ps.setLong(10, summary.createdAt)
                ps.executeUpdate()
            }
            val id = connection.prepareStatement("SELECT last_insert_rowid()").use { ps -> ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) } }
            summary.copy(id = id, version = nextVersion, isActive = true)
        }
    }

    override fun activeSummary(sessionId: String): SessionSummaryRecord? = locked {
        connection.prepareStatement("SELECT * FROM session_summaries WHERE session_id=? AND is_active=1 ORDER BY version DESC LIMIT 1").use { ps ->
            ps.setString(1, sessionId); ps.executeQuery().use { rs -> if (rs.next()) mapSummary(rs) else null }
        }
    }

    override fun summaryHistory(sessionId: String): List<SessionSummaryRecord> = locked {
        connection.prepareStatement("SELECT * FROM session_summaries WHERE session_id=? ORDER BY version ASC").use { ps ->
            ps.setString(1, sessionId); ps.executeQuery().use { rs ->
                val out = ArrayList<SessionSummaryRecord>()
                while (rs.next()) out.add(mapSummary(rs))
                out
            }
        }
    }

    private fun mapSummary(rs: ResultSet): SessionSummaryRecord {
        val map = Json.parse(rs.getString("summary_json")) as Map<*, *>
        return SessionSummaryRecord(
            id = rs.getLong("id"), sessionId = rs.getString("session_id"), version = rs.getInt("version"),
            coveredFromMessageId = rs.getLong("covered_from_message_id"),
            coveredUntilMessageId = rs.getLong("covered_until_message_id"),
            summary = StructuredSummaryJson.fromMap(map)!!, renderedText = rs.getString("rendered_text"),
            tokenEstimate = rs.getInt("token_estimate"), isActive = rs.getInt("is_active") == 1,
            generatorModel = rs.getString("generator_model"), createdAt = rs.getLong("created_at"),
        )
    }

    override fun upsertTaskContext(context: TaskContextRecord): TaskContextRecord = locked {
        connection.prepareStatement(
            """INSERT INTO task_contexts(session_id, goal, completed_steps, current_step, decisions, pending_questions,
               tool_states, status, updated_at) VALUES(?,?,?,?,?,?,?,?,?)
               ON CONFLICT(session_id) DO UPDATE SET goal=excluded.goal, completed_steps=excluded.completed_steps,
               current_step=excluded.current_step, decisions=excluded.decisions, pending_questions=excluded.pending_questions,
               tool_states=excluded.tool_states, status=excluded.status, updated_at=excluded.updated_at"""
        ).use { ps ->
            ps.setString(1, context.sessionId); ps.setString(2, context.goal)
            ps.setString(3, context.completedSteps.toJsonArray()); ps.setString(4, context.currentStep)
            ps.setString(5, context.decisions.toJsonArray()); ps.setString(6, context.pendingQuestions.toJsonArray())
            ps.setString(7, Json.stringify(context.toolStates)); ps.setString(8, context.status)
            ps.setLong(9, context.updatedAt); ps.executeUpdate()
        }
        context
    }

    override fun taskContext(sessionId: String): TaskContextRecord? = locked {
        connection.prepareStatement("SELECT * FROM task_contexts WHERE session_id=?").use { ps ->
            ps.setString(1, sessionId); ps.executeQuery().use { rs ->
                if (!rs.next()) return@locked null
                TaskContextRecord(
                    sessionId = rs.getString("session_id"), goal = rs.getString("goal"),
                    completedSteps = parseStringList(rs.getString("completed_steps")),
                    currentStep = rs.getString("current_step"), decisions = parseStringList(rs.getString("decisions")),
                    pendingQuestions = parseStringList(rs.getString("pending_questions")),
                    toolStates = parseStringMap(rs.getString("tool_states")), status = rs.getString("status"),
                    updatedAt = rs.getLong("updated_at"),
                )
            }
        }
    }

    private fun <T> inTransaction(block: () -> T): T {
        val previous = connection.autoCommit
        connection.autoCommit = false
        try {
            val result = block()
            connection.commit()
            return result
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = previous
        }
    }

    override fun <T> transaction(block: () -> T): T = locked { inTransaction(block) }

    override fun close() = locked { connection.close() }
}
