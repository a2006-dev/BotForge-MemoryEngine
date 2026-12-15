import com.botforge.memory.*
import kotlinx.coroutines.runBlocking
fun main() = runBlocking {
    val d = SqliteMemoryDao(":memory:")
    val e = MemoryOrchestrator(d, EngineConfig(modelId="mock"), null, RuleBasedMemoryExtractor(), null)
    val s = SessionKey("qq","bot1",ChatType.PRIVATE,"u1")
    e.appendMessage(s, MemoryMessage(role=MessageRole.USER, content="记住 我喜欢喝美式咖啡", messageId="m1"))
    e.appendMessage(s, MemoryMessage(role=MessageRole.USER, content="记住 我住在上海浦东", messageId="m2"))
    e.appendMessage(s, MemoryMessage(role=MessageRole.USER, content="记住 我的项目叫 BotForge 引擎", messageId="m3"))
    e.extractMemories(s)
    e.getMemories(s).forEach { println("MEM ${it.memoryId.take(8)} [${it.category}] t=${it.title} c=${it.content}") }
    for (q in listOf("咖啡","上海 咖啡","botforge")) {
      println("Q=$q -> " + e.retrieve(MemoryQuery(s, q)).map { "${it.record.title}|r=${it.relevance}|score=${it.score}" })
    }
    println("fts raw: " + d.ftsSearch(e.getMemories(s).map{it.memoryId}, "上海 咖啡"))
    println("match: " + FtsTokenizer.buildMatchQuery("上海 咖啡"))
    println("seg: " + FtsTokenizer.segment("我住在上海浦东"))
    e.close()
    val c = TokenizerRegistry.get("conservative")
    println("tok=nihao ${c.count("你好世界")} cjk20=${c.count("我".repeat(20))} abcdefgh=${c.count("abcdefgh")} unknown=${TokenizerRegistry.get("custom-model-tokenizer").count("abc")}")
}
