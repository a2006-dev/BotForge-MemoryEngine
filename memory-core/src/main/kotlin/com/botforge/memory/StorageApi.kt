package com.botforge.memory

interface MemoryDao {
    fun ensureSession(session: SessionKey, now: Long)
    fun insertMessage(sessionId: String, message: MemoryMessage): MessageRecord
    fun messages(sessionId: String, afterId: Long, limit: Int): List<MessageRecord>
    fun messagesUpTo(sessionId: String, afterId: Long, untilId: Long, limit: Int): List<MessageRecord>
    fun messageById(sessionId: String, messageId: String): MessageRecord?
    fun messageCount(sessionId: String, afterId: Long, untilId: Long): Int
    fun lastMessageId(sessionId: String): Long
    fun extractionWatermark(sessionId: String): Long
    fun setExtractionWatermark(sessionId: String, messageId: Long)
    fun compareAndSetExtractionWatermark(sessionId: String, expected: Long, newValue: Long): Boolean

    fun insertMemory(memory: MemoryRecord): MemoryRecord
    fun mergeMemorySources(memoryId: String, sourceMessageIds: List<String>, confidence: Double, importance: Double, now: Long): MemoryRecord?
    fun updateMemory(memory: MemoryRecord): Boolean
    fun getMemory(memoryId: String): MemoryRecord?
    fun findMemoryByDedupKey(dedupKey: String): MemoryRecord?
    fun memoriesInScope(sessionId: String, includeGlobal: Boolean): List<MemoryRecord>
    fun ftsSearch(scopedIds: Collection<String>, queryText: String): Map<String, Double>
    fun countMemories(): Int

    fun insertSummary(summary: SessionSummaryRecord): SessionSummaryRecord

    fun insertSummary(
        summary: SessionSummaryRecord,
        expectedActiveVersion: Int?,
        expectedCoveredUntil: Long?,
    ): SessionSummaryRecord? = insertSummary(summary)

    fun activeSummary(sessionId: String): SessionSummaryRecord?
    fun summaryHistory(sessionId: String): List<SessionSummaryRecord>

    fun upsertTaskContext(context: TaskContextRecord): TaskContextRecord
    fun taskContext(sessionId: String): TaskContextRecord?

    fun <T> transaction(block: (MemoryDao) -> T): T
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

fun normalizeMemoryText(s: String): String = s.trim().lowercase().replace(Regex("\\s+"), " ")

fun dedupKeyOf(scope: MemoryScope, scopeId: String, category: MemoryCategory, title: String, content: String): String {
    val raw = "${scope.name}|$scopeId|${category.name}|${normalizeMemoryText(title)}|${normalizeMemoryText(content)}"
    return sha256Hex(raw)
}

fun sha256Hex(text: String): String {
    val md = java.security.MessageDigest.getInstance("SHA-256")
    val bytes = md.digest(text.toByteArray(Charsets.UTF_8))
    val sb = StringBuilder(bytes.size * 2)
    for (b in bytes) {
        val v = b.toInt() and 0xFF
        sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0x0F])
    }
    return sb.toString()
}
