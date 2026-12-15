package com.botforge.memory.storage.android

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.botforge.memory.*

class AndroidMemoryDao(
    context: Context,
    dbName: String = "botforge_memory.db",
    private val migrationListener: ((from: Int, to: Int) -> Unit)? = null,
) : MemoryDao {

    private val helper = Helper(context.applicationContext, dbName)
    private val lock = Any()
    private var txDepth = 0

    internal var ftsFailuresRemaining: Int = 0

    init {
        db()
    }

    private inner class Helper(context: Context, name: String) :
        SQLiteOpenHelper(context, name, null, SCHEMA_VERSION) {

        override fun onConfigure(db: SQLiteDatabase) {
            db.setForeignKeyConstraintsEnabled(true)
        }

        override fun onCreate(db: SQLiteDatabase) {
            createAll(db)
            migrationListener?.invoke(0, SCHEMA_VERSION)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                if (!columnExists(db, "sessions", "extraction_watermark")) {
                    db.execSQL("ALTER TABLE sessions ADD COLUMN extraction_watermark INTEGER NOT NULL DEFAULT 0")
                }
                if (!columnExists(db, "memories", "dedup_key")) {
                    db.execSQL("ALTER TABLE memories ADD COLUMN dedup_key TEXT NOT NULL DEFAULT ''")
                }
            }
            if (oldVersion < 2 || oldVersion < 3) {
                reconcileDedupIndex(db)
            }
            db.execSQL("CREATE TABLE IF NOT EXISTS memory_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            db.execSQL("CREATE TABLE IF NOT EXISTS memory_index (memory_id TEXT PRIMARY KEY, title TEXT NOT NULL, content TEXT NOT NULL)")
            var mode = existingFtsMode(db)
            if (mode == 0) mode = setupFts(db)
            db.execSQL("INSERT OR REPLACE INTO memory_meta(key, value) VALUES('fts_mode', '$mode')")
            if (mode == FTS_PLAIN) rebuildPlainIndex(db)
            migrationListener?.invoke(oldVersion, newVersion)
        }
    }

    private fun db(): SQLiteDatabase = helper.writableDatabase

    private fun <T> locked(block: () -> T): T = synchronized(lock) { block() }

    private fun <T> inTransaction(block: () -> T): T {
        val database = db()
        if (txDepth > 0) {
            txDepth++
            try {
                val out = block()
                return out
            } finally {
                txDepth--
            }
        }
        database.beginTransaction()
        txDepth = 1
        try {
            val result = block()
            database.setTransactionSuccessful()
            return result
        } finally {
            txDepth = 0
            database.endTransaction()
        }
    }

    override fun <T> transaction(block: (MemoryDao) -> T): T = locked {
        inTransaction { block(this) }
    }

    override fun ensureSession(session: SessionKey, now: Long) {
        locked {
            val cv = ContentValues().apply {
                put("session_id", session.stableId())
                put("platform", session.platform)
                put("bot_account_id", session.botAccountId)
                put("chat_type", session.chatType.name)
                put("chat_id", session.chatId)
                put("created_at", now)
                put("last_active_at", now)
                put("extraction_watermark", 0L)
            }
            db().insertWithOnConflict("sessions", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
            val update = ContentValues().apply { put("last_active_at", now) }
            db().update("sessions", update, "session_id=?", arrayOf(session.stableId()))
        }
    }

    override fun insertMessage(sessionId: String, message: MemoryMessage): MessageRecord = locked {
        val cv = ContentValues().apply {
            put("session_id", sessionId)
            put("message_id", message.messageId)
            put("role", message.role.name)
            put("type", message.type.name)
            put("content", message.content)
            message.toolName?.let { put("tool_name", it) }
            message.toolCallId?.let { put("tool_call_id", it) }
            message.toolArguments?.let { put("tool_arguments", it) }
            message.toolStatus?.let { put("tool_status", it.name) }
            message.toolResultRef?.let { put("tool_result_ref", it) }
            message.agentId?.let { put("agent_id", it) }
            put("created_at", message.createdAt)
        }
        db().insertWithOnConflict("messages", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        messageById(sessionId, message.messageId)
            ?: throw IllegalStateException("failed to insert message ${message.messageId}")
    }

    override fun messageById(sessionId: String, messageId: String): MessageRecord? = locked {
        db().rawQuery(
            "SELECT * FROM messages WHERE session_id=? AND message_id=?", arrayOf(sessionId, messageId)
        ).use { c -> if (c.moveToFirst()) mapMessage(c) else null }
    }

    override fun messages(sessionId: String, afterId: Long, limit: Int): List<MessageRecord> = locked {
        db().rawQuery(
            "SELECT * FROM messages WHERE session_id=? AND id>? ORDER BY id ASC LIMIT ?",
            arrayOf(sessionId, afterId.toString(), limit.coerceAtLeast(1).toString())
        ).use { c -> readMessages(c) }
    }

    override fun messagesUpTo(sessionId: String, afterId: Long, untilId: Long, limit: Int): List<MessageRecord> = locked {
        db().rawQuery(
            "SELECT * FROM messages WHERE session_id=? AND id>? AND id<=? ORDER BY id ASC LIMIT ?",
            arrayOf(sessionId, afterId.toString(), untilId.toString(), limit.coerceAtLeast(1).toString())
        ).use { c -> readMessages(c) }
    }

    private fun readMessages(c: Cursor): List<MessageRecord> {
        val out = ArrayList<MessageRecord>()
        while (c.moveToNext()) out.add(mapMessage(c))
        return out
    }

    private fun mapMessage(c: Cursor): MessageRecord {
        fun str(col: String): String? = if (c.getColumnIndex(col) >= 0 && !c.isNull(c.getColumnIndex(col))) c.getString(c.getColumnIndex(col)) else null
        val session = SessionKey.parse(c.getString(c.getColumnIndexOrThrow("session_id")))
        return MessageRecord(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            sessionId = c.getString(c.getColumnIndexOrThrow("session_id")),
            session = session,
            messageId = c.getString(c.getColumnIndexOrThrow("message_id")),
            role = MessageRole.valueOf(c.getString(c.getColumnIndexOrThrow("role"))),
            type = MessageType.valueOf(c.getString(c.getColumnIndexOrThrow("type"))),
            content = c.getString(c.getColumnIndexOrThrow("content")),
            toolName = str("tool_name"),
            toolCallId = str("tool_call_id"),
            toolArguments = str("tool_arguments"),
            toolStatus = str("tool_status")?.let { ToolExecutionStatus.valueOf(it) },
            toolResultRef = str("tool_result_ref"),
            agentId = str("agent_id"),
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
        )
    }

    override fun messageCount(sessionId: String, afterId: Long, untilId: Long): Int = locked {
        db().rawQuery(
            "SELECT COUNT(*) FROM messages WHERE session_id=? AND id>? AND id<=?",
            arrayOf(sessionId, afterId.toString(), untilId.toString())
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    override fun lastMessageId(sessionId: String): Long = locked {
        db().rawQuery(
            "SELECT COALESCE(MAX(id), 0) FROM messages WHERE session_id=?", arrayOf(sessionId)
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
    }

    override fun extractionWatermark(sessionId: String): Long = locked {
        db().rawQuery(
            "SELECT extraction_watermark FROM sessions WHERE session_id=?", arrayOf(sessionId)
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
    }

    override fun setExtractionWatermark(sessionId: String, messageId: Long) {
        locked {
            val cv = ContentValues().apply { put("extraction_watermark", messageId) }
            db().update("sessions", cv, "session_id=?", arrayOf(sessionId))
        }
    }

    override fun compareAndSetExtractionWatermark(sessionId: String, expected: Long, newValue: Long): Boolean = locked {
        val cv = ContentValues().apply { put("extraction_watermark", newValue) }
        db().update("sessions", cv, "session_id=? AND extraction_watermark=?", arrayOf(sessionId, expected.toString())) == 1
    }

    override fun insertMemory(memory: MemoryRecord): MemoryRecord = locked {
        inTransaction {
            val key = memory.dedupKey.ifBlank {
                dedupKeyOf(memory.scope, memory.scopeId, memory.category, memory.title, memory.content)
            }
            val existing = findMemoryByDedupKey(key)
            if (existing != null && existing.memoryId != memory.memoryId && existing.status != MemoryStatus.DELETED) {
                return@inTransaction existing
            }
            val cv = ContentValues().apply {
                put("memory_id", memory.memoryId)
                put("scope", memory.scope.name)
                put("scope_id", memory.scopeId)
                put("session_id", memory.sessionId)
                put("category", memory.category.name)
                put("title", memory.title)
                put("content", memory.content)
                put("importance", memory.importance)
                put("confidence", memory.confidence)
                put("source_type", memory.sourceType.name)
                put("source_message_ids", memory.sourceMessageIds.toJsonArray())
                put("status", memory.status.name)
                put("version", memory.version)
                put("supersedes_id", memory.supersedesId)
                put("conflict_group", memory.conflictGroup)
                put("created_at", memory.createdAt)
                put("updated_at", memory.updatedAt)
                put("dedup_key", key)
            }
            db().insertOrThrow("memories", null, cv)
            indexMemory(memory.copy(dedupKey = key))
            memory.copy(dedupKey = key)
        }
    }

    override fun mergeMemorySources(
        memoryId: String,
        sourceMessageIds: List<String>,
        confidence: Double,
        importance: Double,
        now: Long,
    ): MemoryRecord? = locked {
        inTransaction {
            val existing = getMemory(memoryId) ?: return@inTransaction null
            val merged = existing.copy(
                sourceMessageIds = (existing.sourceMessageIds + sourceMessageIds).distinct(),
                confidence = maxOf(existing.confidence, confidence),
                importance = maxOf(existing.importance, importance),
                version = existing.version + 1,
                updatedAt = now,
            )
            updateMemory(merged)
            merged
        }
    }

    private fun indexMemory(memory: MemoryRecord) {
        val mode = ftsMode()
        if (mode == FTS_PLAIN) {
            db().delete("memory_index", "memory_id=?", arrayOf(memory.memoryId))
            if (memory.status == MemoryStatus.DELETED) return
            val cv = ContentValues().apply {
                put("memory_id", memory.memoryId)
                put("title", FtsTokenizer.segment(memory.title))
                put("content", FtsTokenizer.segment(memory.content))
            }
            db().insert("memory_index", null, cv)
            return
        }
        if (!useFtsStore()) {
            indexMemory(memory)
            return
        }
        try {
            db().delete("memory_fts", "memory_id=?", arrayOf(memory.memoryId))
            if (memory.status == MemoryStatus.DELETED) return
            val cv = ContentValues().apply {
                put("memory_id", memory.memoryId)
                put("title", FtsTokenizer.segment(memory.title))
                put("content", FtsTokenizer.segment(memory.content))
            }
            db().insert("memory_fts", null, cv)
        } catch (_: Exception) {
            setPlainFallback()
            indexMemory(memory)
        }
    }

    private fun setPlainFallback() {
        val d = db()
        d.execSQL("CREATE TABLE IF NOT EXISTS memory_index (memory_id TEXT PRIMARY KEY, title TEXT NOT NULL, content TEXT NOT NULL)")
        d.execSQL("INSERT OR REPLACE INTO memory_meta(key, value) VALUES('fts_mode', '$FTS_PLAIN')")
        rebuildPlainIndex(d)
        try { d.execSQL("DROP TABLE IF EXISTS memory_fts") } catch (_: Exception) {}
    }

    private fun useFtsStore(): Boolean {
        if (ftsFailuresRemaining > 0) {
            ftsFailuresRemaining--
            setPlainFallback()
            return false
        }
        return true
    }

    private fun ftsMode(): Int {
        db().rawQuery("SELECT value FROM memory_meta WHERE key='fts_mode'", null).use { c ->
            if (c.moveToFirst()) return c.getString(0).toIntOrNull() ?: FTS_PLAIN
        }
        return FTS_PLAIN
    }

    override fun updateMemory(memory: MemoryRecord): Boolean = locked {
        inTransaction {
            val key = memory.dedupKey.ifBlank {
                dedupKeyOf(memory.scope, memory.scopeId, memory.category, memory.title, memory.content)
            }
            val cv = ContentValues().apply {
                put("scope", memory.scope.name)
                put("scope_id", memory.scopeId)
                put("category", memory.category.name)
                put("title", memory.title)
                put("content", memory.content)
                put("importance", memory.importance)
                put("confidence", memory.confidence)
                put("source_type", memory.sourceType.name)
                put("source_message_ids", memory.sourceMessageIds.toJsonArray())
                put("status", memory.status.name)
                put("version", memory.version)
                put("supersedes_id", memory.supersedesId)
                put("conflict_group", memory.conflictGroup)
                put("updated_at", memory.updatedAt)
                put("dedup_key", key)
            }
            val count = db().update("memories", cv, "memory_id=?", arrayOf(memory.memoryId))
            if (count > 0) {
                getMemory(memory.memoryId)?.let { indexMemory(it) }
            }
            count > 0
        }
    }

    override fun getMemory(memoryId: String): MemoryRecord? = locked {
        db().rawQuery("SELECT * FROM memories WHERE memory_id=?", arrayOf(memoryId)).use { c ->
            if (c.moveToFirst()) mapMemoryRecord(c) else null
        }
    }

    override fun findMemoryByDedupKey(dedupKey: String): MemoryRecord? {
        if (dedupKey.isBlank()) return null
        return locked {
            db().rawQuery(
                "SELECT * FROM memories WHERE dedup_key=? AND status IN ('ACTIVE','PENDING_CONFIRM','CONFLICT') ORDER BY updated_at DESC LIMIT 1",
                arrayOf(dedupKey),
            ).use { c -> if (c.moveToFirst()) mapMemoryRecord(c) else null }
        }
    }

    override fun memoriesInScope(sessionId: String, includeGlobal: Boolean): List<MemoryRecord> = locked {
        val sql = if (includeGlobal) {
            "SELECT * FROM memories WHERE status != 'DELETED' AND ((scope='SESSION' AND scope_id=?) OR scope='GLOBAL') ORDER BY updated_at DESC"
        } else {
            "SELECT * FROM memories WHERE status != 'DELETED' AND scope='SESSION' AND scope_id=? ORDER BY updated_at DESC"
        }
        db().rawQuery(sql, arrayOf(sessionId)).use { c ->
            val out = ArrayList<MemoryRecord>()
            while (c.moveToNext()) out.add(mapMemoryRecord(c))
            out
        }
    }

    private fun mapMemoryRecord(c: Cursor): MemoryRecord {
        fun str(col: String): String? = if (c.getColumnIndex(col) >= 0 && !c.isNull(c.getColumnIndex(col))) c.getString(c.getColumnIndex(col)) else null
        return MemoryRecord(
            memoryId = c.getString(c.getColumnIndexOrThrow("memory_id")),
            scope = MemoryScope.valueOf(c.getString(c.getColumnIndexOrThrow("scope"))),
            scopeId = c.getString(c.getColumnIndexOrThrow("scope_id")),
            category = MemoryCategory.valueOf(c.getString(c.getColumnIndexOrThrow("category"))),
            title = c.getString(c.getColumnIndexOrThrow("title")),
            content = c.getString(c.getColumnIndexOrThrow("content")),
            importance = c.getDouble(c.getColumnIndexOrThrow("importance")),
            confidence = c.getDouble(c.getColumnIndexOrThrow("confidence")),
            sourceType = SourceType.valueOf(c.getString(c.getColumnIndexOrThrow("source_type"))),
            sourceMessageIds = parseStringList(c.getString(c.getColumnIndexOrThrow("source_message_ids"))),
            status = MemoryStatus.valueOf(c.getString(c.getColumnIndexOrThrow("status"))),
            version = c.getInt(c.getColumnIndexOrThrow("version")),
            supersedesId = str("supersedes_id"),
            conflictGroup = str("conflict_group"),
            sessionId = c.getString(c.getColumnIndexOrThrow("session_id")),
            dedupKey = str("dedup_key") ?: "",
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
            updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
        )
    }

    override fun ftsSearch(scopedIds: Collection<String>, queryText: String): Map<String, Double> {
        return locked {
            if (scopedIds.isEmpty()) return@locked emptyMap()
            val match = FtsTokenizer.buildMatchQuery(queryText) ?: return@locked emptyMap()
            var mode = ftsMode()
            if (mode != FTS_PLAIN && ftsFailuresRemaining > 0) {
                ftsFailuresRemaining--
                setPlainFallback()
                mode = FTS_PLAIN
            }
            if (mode == FTS_FTS5) {
                try {
                    val out = HashMap<String, Double>()
                    db().rawQuery(
                        "SELECT memory_id, bm25(memory_fts, 0.0, 2.0, 1.0) AS rank FROM memory_fts WHERE memory_fts MATCH ?",
                        arrayOf(match),
                    ).use { c ->
                        while (c.moveToNext()) {
                            val id = c.getString(0)
                            if (id !in scopedIds) continue
                            val raw = -c.getDouble(1)
                            out[id] = if (raw <= 0) 0.0 else raw / (raw + 1.0)
                        }
                    }
                    return@locked out
                } catch (_: Exception) {
                    setPlainFallback()
                    return@locked plainSearch(scopedIds, queryText)
                }
            }
            if (mode == FTS_FTS4) {
                try {
                    val out = HashMap<String, Double>()
                    db().rawQuery(
                        "SELECT memory_id FROM memory_fts WHERE memory_fts MATCH ?", arrayOf(match)
                    ).use { c ->
                        val ids = ArrayList<String>()
                        while (c.moveToNext()) ids.add(c.getString(0))
                        for (id in ids) if (id in scopedIds) out[id] = 0.5
                    }
                    return@locked out
                } catch (_: Exception) {
                    setPlainFallback()
                    return@locked plainSearch(scopedIds, queryText)
                }
            }
            return@locked plainSearch(scopedIds, queryText)
        }
    }

    private fun plainSearch(scopedIds: Collection<String>, queryText: String): Map<String, Double> {
        val terms = queryText.trim().split(Regex("\\s+")).flatMap { term ->
            FtsTokenizer.segment(term).lowercase().split(" ").filter { it.isNotBlank() }
        }.filter { it.isNotBlank() }.distinct()
        if (terms.isEmpty()) return emptyMap()
        val out = HashMap<String, Double>()
        val placeholders = scopedIds.joinToString(",") { "?" }
        db().rawQuery(
            "SELECT memory_id, title, content FROM memory_index WHERE memory_id IN ($placeholders)",
            scopedIds.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) {
                val hay = (c.getString(1) + " " + c.getString(2)).lowercase()
                val tokens = hay.split(Regex("\\s+")).filter { it.isNotBlank() }.toSet()
                var hits = 0
                for (t in terms) if (t in tokens || hay.contains(t)) hits++
                if (hits > 0) out[c.getString(0)] = hits.toDouble() / terms.size
            }
        }
        return out
    }

    override fun countMemories(): Int = locked {
        db().rawQuery("SELECT COUNT(*) FROM memories", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    override fun insertSummary(summary: SessionSummaryRecord): SessionSummaryRecord = locked {
        inTransaction { insertSummaryRow(summary) }
    }

    override fun insertSummary(
        summary: SessionSummaryRecord,
        expectedActiveVersion: Int?,
        expectedCoveredUntil: Long?,
    ): SessionSummaryRecord? = locked {
        inTransaction {
            if (expectedActiveVersion != null || expectedCoveredUntil != null) {
                val activeRow = db().rawQuery(
                    "SELECT version, covered_until_message_id FROM session_summaries WHERE session_id=? AND is_active=1 ORDER BY version DESC LIMIT 1",
                    arrayOf(summary.sessionId),
                ).use { c -> if (c.moveToFirst()) c.getInt(0) to c.getLong(1) else null }
                if (activeRow?.first != expectedActiveVersion) return@inTransaction null
                if ((activeRow?.second ?: 0L) != (expectedCoveredUntil ?: 0L)) return@inTransaction null
            }
            insertSummaryRow(summary)
        }
    }

    private fun insertSummaryRow(summary: SessionSummaryRecord): SessionSummaryRecord {
            val nextVersion = db().rawQuery(
                "SELECT COALESCE(MAX(version), 0) FROM session_summaries WHERE session_id=?", arrayOf(summary.sessionId)
            ).use { c -> if (c.moveToFirst()) c.getInt(0) + 1 else 1 }
            val deactivate = ContentValues().apply { put("is_active", 0) }
            db().update("session_summaries", deactivate, "session_id=? AND is_active=1", arrayOf(summary.sessionId))
            val cv = ContentValues().apply {
                put("session_id", summary.sessionId)
                put("version", nextVersion)
                put("covered_from_message_id", summary.coveredFromMessageId)
                put("covered_until_message_id", summary.coveredUntilMessageId)
                put("summary_json", Json.stringify(StructuredSummaryJson.toMap(summary.summary)))
                put("rendered_text", summary.renderedText)
                put("token_estimate", summary.tokenEstimate)
                put("is_active", 1)
                put("generator_model", summary.generatorModel)
                put("created_at", summary.createdAt)
            }
            val rowId = db().insertOrThrow("session_summaries", null, cv)
        return summary.copy(id = rowId, version = nextVersion, isActive = true)
    }

    override fun activeSummary(sessionId: String): SessionSummaryRecord? = locked {
        db().rawQuery(
            "SELECT * FROM session_summaries WHERE session_id=? AND is_active=1 ORDER BY version DESC LIMIT 1",
            arrayOf(sessionId),
        ).use { c -> if (c.moveToFirst()) mapSummary(c) else null }
    }

    override fun summaryHistory(sessionId: String): List<SessionSummaryRecord> = locked {
        db().rawQuery(
            "SELECT * FROM session_summaries WHERE session_id=? ORDER BY version ASC", arrayOf(sessionId)
        ).use { c ->
            val out = ArrayList<SessionSummaryRecord>()
            while (c.moveToNext()) out.add(mapSummary(c))
            out
        }
    }

    private fun mapSummary(c: Cursor): SessionSummaryRecord {
        val map = Json.parse(c.getString(c.getColumnIndexOrThrow("summary_json"))) as Map<*, *>
        return SessionSummaryRecord(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            sessionId = c.getString(c.getColumnIndexOrThrow("session_id")),
            version = c.getInt(c.getColumnIndexOrThrow("version")),
            coveredFromMessageId = c.getLong(c.getColumnIndexOrThrow("covered_from_message_id")),
            coveredUntilMessageId = c.getLong(c.getColumnIndexOrThrow("covered_until_message_id")),
            summary = StructuredSummaryJson.fromMap(map)!!,
            renderedText = c.getString(c.getColumnIndexOrThrow("rendered_text")),
            tokenEstimate = c.getInt(c.getColumnIndexOrThrow("token_estimate")),
            isActive = c.getInt(c.getColumnIndexOrThrow("is_active")) == 1,
            generatorModel = if (c.isNull(c.getColumnIndex("generator_model"))) null else c.getString(c.getColumnIndex("generator_model")),
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
        )
    }

    override fun upsertTaskContext(context: TaskContextRecord): TaskContextRecord = locked {
        val cv = ContentValues().apply {
            put("session_id", context.sessionId)
            put("goal", context.goal)
            put("completed_steps", context.completedSteps.toJsonArray())
            put("current_step", context.currentStep)
            put("decisions", context.decisions.toJsonArray())
            put("pending_questions", context.pendingQuestions.toJsonArray())
            put("tool_states", Json.stringify(context.toolStates))
            put("status", context.status)
            put("updated_at", context.updatedAt)
        }
        db().insertWithOnConflict("task_contexts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        context
    }

    override fun taskContext(sessionId: String): TaskContextRecord? = locked {
        db().rawQuery("SELECT * FROM task_contexts WHERE session_id=?", arrayOf(sessionId)).use { c ->
            if (!c.moveToFirst()) return@use null
            return@use TaskContextRecord(
                sessionId = c.getString(c.getColumnIndexOrThrow("session_id")),
                goal = if (c.isNull(c.getColumnIndex("goal"))) null else c.getString(c.getColumnIndex("goal")),
                completedSteps = parseStringList(c.getString(c.getColumnIndexOrThrow("completed_steps"))),
                currentStep = if (c.isNull(c.getColumnIndex("current_step"))) null else c.getString(c.getColumnIndex("current_step")),
                decisions = parseStringList(c.getString(c.getColumnIndexOrThrow("decisions"))),
                pendingQuestions = parseStringList(c.getString(c.getColumnIndexOrThrow("pending_questions"))),
                toolStates = parseStringMap(c.getString(c.getColumnIndexOrThrow("tool_states"))),
                status = c.getString(c.getColumnIndexOrThrow("status")),
                updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
            )
        }
    }

    override fun close() = locked {
        helper.close()
    }

    companion object {
        const val SCHEMA_VERSION = 3
        const val FTS_FTS5 = 1
        const val FTS_FTS4 = 2
        const val FTS_PLAIN = 3

        private fun existingFtsMode(db: SQLiteDatabase): Int {
            try {
                db.rawQuery("SELECT value FROM memory_meta WHERE key='fts_mode'", null).use { c ->
                    if (c.moveToFirst()) return c.getString(0).toIntOrNull() ?: 0
                }
            } catch (_: Exception) {
            }
            return 0
        }

        private fun tableExists(db: SQLiteDatabase, name: String): Boolean =
            db.rawQuery("SELECT name FROM sqlite_master WHERE type IN ('table','view') AND name=?", arrayOf(name)).use { c -> c.moveToFirst() }

        private fun setupFts(db: SQLiteDatabase): Int {
            if (!tableExists(db, "memory_fts")) {
                try {
                    db.execSQL(
                        """CREATE VIRTUAL TABLE memory_fts USING fts5(
                            memory_id UNINDEXED, title, content, tokenize = 'unicode61 remove_diacritics 2'
                        )"""
                    )
                    return FTS_FTS5
                } catch (_: Exception) {
                }
                try {
                    db.execSQL("CREATE VIRTUAL TABLE memory_fts USING fts4(memory_id, title, content, tokenize=unicode61)")
                    return FTS_FTS4
                } catch (_: Exception) {
                }
                try { db.execSQL("DROP TABLE IF EXISTS memory_fts") } catch (_: Exception) {}
            } else {
                val sql = db.rawQuery("SELECT sql FROM sqlite_master WHERE name='memory_fts'", null).use { c ->
                    if (c.moveToFirst()) c.getString(0) ?: "" else ""
                }
                if (sql.contains("fts5", ignoreCase = true)) return FTS_FTS5
                if (sql.contains("fts4", ignoreCase = true)) return FTS_FTS4
            }
            return FTS_PLAIN
        }

        internal fun createAll(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS sessions (
                    session_id TEXT PRIMARY KEY,
                    platform TEXT NOT NULL,
                    bot_account_id TEXT NOT NULL,
                    chat_type TEXT NOT NULL,
                    chat_id TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    last_active_at INTEGER NOT NULL,
                    extraction_watermark INTEGER NOT NULL DEFAULT 0
                )"""
            )
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS messages (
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
                )"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_session ON messages(session_id, id)")
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS memories (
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
                    updated_at INTEGER NOT NULL,
                    dedup_key TEXT NOT NULL DEFAULT ''
                )"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_scope ON memories(scope, scope_id, status)")
            reconcileDedupIndex(db)
            db.execSQL("CREATE TABLE IF NOT EXISTS memory_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            db.execSQL("CREATE TABLE IF NOT EXISTS memory_index (memory_id TEXT PRIMARY KEY, title TEXT NOT NULL, content TEXT NOT NULL)")
            var mode = existingFtsMode(db)
            if (mode == 0) mode = setupFts(db)
            db.execSQL("INSERT OR REPLACE INTO memory_meta(key, value) VALUES('fts_mode', '$mode')")
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS session_summaries (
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
                )"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_summaries_session ON session_summaries(session_id, version)")
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS task_contexts (
                    session_id TEXT PRIMARY KEY,
                    goal TEXT,
                    completed_steps TEXT NOT NULL,
                    current_step TEXT,
                    decisions TEXT NOT NULL,
                    pending_questions TEXT NOT NULL,
                    tool_states TEXT NOT NULL,
                    status TEXT NOT NULL,
                    updated_at INTEGER NOT NULL
                )"""
            )
        }

        internal fun columnExists(db: SQLiteDatabase, table: String, column: String): Boolean {
            db.rawQuery("PRAGMA table_info($table)", null).use { c ->
                while (c.moveToNext()) {
                    if (c.getString(c.getColumnIndexOrThrow("name")) == column) return true
                }
            }
            return false
        }

        internal fun rebuildPlainIndex(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS memory_index (memory_id TEXT PRIMARY KEY, title TEXT NOT NULL, content TEXT NOT NULL)")
            db.execSQL("DELETE FROM memory_index")
            db.rawQuery("SELECT memory_id, title, content FROM memories WHERE status != 'DELETED'", null).use { c ->
                while (c.moveToNext()) {
                    val cv = ContentValues().apply {
                        put("memory_id", c.getString(0))
                        put("title", FtsTokenizer.segment(c.getString(1)))
                        put("content", FtsTokenizer.segment(c.getString(2)))
                    }
                    db.insertWithOnConflict("memory_index", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
        }

        internal fun reconcileDedupIndex(db: SQLiteDatabase) {
            backfillDedupKeys(db)
            db.execSQL("DROP INDEX IF EXISTS idx_memories_dedup_live")
            db.execSQL("DROP INDEX IF EXISTS idx_memories_dedup")
            db.rawQuery(
                """SELECT memory_id, dedup_key FROM memories
                   WHERE dedup_key != '' AND status IN ('ACTIVE','PENDING_CONFIRM','CONFLICT')
                   ORDER BY updated_at DESC, memory_id ASC""", null
            ).use { c ->
                val keepers = HashMap<String, String>()
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val key = c.getString(1)
                    val keeper = keepers[key]
                    if (keeper == null) {
                        keepers[key] = id
                    } else {
                        val cv = ContentValues().apply { put("status", MemoryStatus.SUPERSEDED.name) }
                        db.update("memories", cv, "memory_id=?", arrayOf(id))
                    }
                }
            }
            try {
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_memories_dedup_live ON memories(dedup_key) WHERE dedup_key != '' AND status IN ('ACTIVE','PENDING_CONFIRM','CONFLICT')")
            } catch (_: Exception) {
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_dedup ON memories(dedup_key)")
            }
        }

        internal fun backfillDedupKeys(db: SQLiteDatabase) {
            val rows = ArrayList<Triple<String, String, String>>()
            db.rawQuery("SELECT memory_id, scope, scope_id, category, title, content FROM memories WHERE dedup_key = ''", null).use { c ->
                while (c.moveToNext()) {
                    val key = dedupKeyOf(
                        MemoryScope.valueOf(c.getString(1)), c.getString(2),
                        MemoryCategory.valueOf(c.getString(3)), c.getString(4), c.getString(5),
                    )
                    rows.add(Triple(c.getString(0), key, ""))
                }
            }
            for ((id, key, _) in rows) {
                db.execSQL("UPDATE memories SET dedup_key=? WHERE memory_id=?", arrayOf(key, id))
            }
        }
    }
}
