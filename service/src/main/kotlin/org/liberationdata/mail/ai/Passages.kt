package org.liberationdata.mail.ai

import com.embabel.agent.rag.graph.GraphObjectManagerStore
import com.embabel.agent.rag.graph.GraphRagServiceProperties
import com.embabel.agent.rag.ingestion.ChunkTransformer
import com.embabel.agent.rag.ingestion.ContentChunker
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.model.LeafSection
import com.embabel.agent.rag.model.MaterializedDocument
import com.embabel.agent.rag.store.EmbeddingIncompleteException
import com.embabel.common.ai.model.EmbeddingService
import com.embabel.common.ai.model.PricingModel
import com.embabel.common.core.types.TextSimilaritySearchRequest
import org.drivine.Drivine
import org.drivine.connection.ConnectionProperties
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import org.drivine.manager.PersistenceManager
import org.drivine.manager.StatelessGraphObjectManager
import org.drivine.mapper.Neo4jObjectMapper
import org.drivine.schema.RangeIndexSpec
import org.drivine.query.QuerySpecification
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.search.queryWords
import org.liberationdata.mail.store.Checkpoints
import org.liberationdata.mail.summaries.OwnMessage
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale

/** One passage a search found: of conversation [thread], from its message [message] ([OwnMessage.key]), its [text], and how well it matched ([score], 0 to 1). */
data class Passage(val thread: String, val message: String, val text: String, val score: Double)

/**
 * The mail's passages in Embabel's rag-graph (#413): each message's own words a document, cut into chunks by rag-graph, in
 * a SQLite graph of their own beside the store ([FILE]), through Drivine as the store is. A document for each message, not
 * one for each conversation: rag-graph makes one chunk of all a document's sections while they fit in one (1,500
 * characters), and a passage found is to say which message it is from. Each knows its conversation and message.
 *
 * A file of its own and not the store's, as the search index is (search.db). Everything in it is made again from the mail,
 * so it can be deleted and made anew (after a change of embedding model too) and needn't be backed up. In the store's file,
 * under Drivine's default graph name (what rag-graph is given), its documents and chunks would be among the mail's nodes, in
 * the same tables, and its indexes among those the store checks against its own schema at each start; under a graph name
 * of its own, it would still share the store's one writer, its log and the copying of it Mail keeps to itself
 * ([org.liberationdata.mail.store.Checkpoints]): a conversation's passages written would keep the sync waiting. Opened on
 * the AI's own thread, once the window's first pages are out ([Ai.start]), so Mail's own start doesn't wait for it.
 *
 * Search by words is all yet ([search]). rag-graph has no store without an embedding model: it reads the model's width as
 * it makes its indexes, and embeds every chunk it writes. Until Mail gives it one (#415), [NoEmbeddings] stands in, and
 * each chunk is kept without a vector ([keep]).
 */
class Passages internal constructor(
    private val file: Path,
    private val embeddings: EmbeddingService,
    /** For tests: what the store's reads and writes go through, to see what they ask SQLite. */
    wrap: (PersistenceManager) -> PersistenceManager,
) : AutoCloseable {
    constructor(file: Path) : this(file, NoEmbeddings, { it })

    // What is deleted is overwritten ([Checkpoints.SECURE]): signing out erases an account's passages from disk, not only from Mail's view.
    private val drivine = Drivine(DataSourceMap(mapOf(GRAPH to ConnectionProperties(type = DatabaseType.SQLITE, databaseName = Checkpoints.secure(file)))))
    /** Beside [file] while what was forgotten may still be on the disk ([forgetWhere]). */
    private val erasing: Path = erasingOf(file)
    internal val pm: PersistenceManager = wrap(drivine.persistenceManager(GRAPH))
    // Over [pm], so that the object manager's reads go through it too (Drivine's own factory makes it the same way).
    private val gom = StatelessGraphObjectManager(pm, Neo4jObjectMapper.instance, drivine.subtypeRegistry)
    private val store = GraphObjectManagerStore(
        gom = gom,
        persistenceManager = pm,
        properties = GraphRagServiceProperties(),
        chunkerConfig = ContentChunker.Config(),
        chunkTransformer = ChunkTransformer.NO_OP,
        embeddingService = embeddings,
    )

    init {
        // rag-graph's indexes, then those it misses here: kept as they are when there already.
        store.provision()
        pm.indexes.ensure(CHUNK_BY_DOCUMENT)
        // Goes once embabel-agent-rag-graph#98 is released: rag-graph then declares it itself.
        pm.indexes.ensure(BY_URI)
        pm.indexes.ensure(BY_THREAD)
    }

    /**
     * Keeps conversation [thread]'s [messages] (oldest first, their own words: [OwnMessage]) as its passages, in place of
     * what was kept of it before: a message's again only when its words have changed, those no longer in it forgotten. One
     * write. Messages with no words of their own are left out.
     */
    fun keep(thread: String, messages: List<OwnMessage>) {
        val said = messages.filter { it.text.isNotBlank() }.associateBy { uriOf(thread, it.key) }
        drivine.transaction {
            val kept = kept(thread)
            for ((uri, words) in kept) if (said[uri]?.let(::wordsOf) != words) store.deleteRootAndDescendants(uri)
            for ((uri, m) in said) if (kept[uri] != wordsOf(m)) write(thread, uri, m)
        }
    }

    /** Forgets conversation [thread]'s passages. */
    fun forget(thread: String) = keep(thread, emptyList())

    /** Forgets every passage of [account]'s conversations, as it is signed out of: those whose ids are its ([Ids.accountOf]). How many messages'. */
    fun forgetAccount(account: String): Int = forgetWhere { it != null && Ids.accountOf(it) == account }

    /**
     * Forgets the passages of any account but [accounts] (Mail's own, as it opens them): those of an account signed out
     * of while they weren't open, which [forgetAccount] never saw. How many messages'.
     */
    fun keepAccounts(accounts: Collection<String>): Int {
        val mine = accounts.toSet()
        return forgetWhere { it == null || Ids.accountOf(it) !in mine }
    }

    /**
     * What was forgotten before and may still be on the disk, erased: as Mail 0.1.8 and earlier forgot an account's
     * passages, without that ([org.liberationdata.mail.accounts.Accounts.eraseLeft]). Kept owed till it is done ([owe]).
     */
    fun erase() {
        owe(file)
        forgetWhere { false }
    }

    /**
     * Forgets the passages of each conversation that is [gone] (null: of none), in one write: how many messages'. Then, if
     * any went, what was deleted goes from the disk too ([Checkpoints.erase]): the file rewritten whole and the log beside
     * it cut to nothing, as far as that can be done. Its callers write nothing else meanwhile ([Ai]'s lock).
     */
    private fun forgetWhere(gone: (thread: String?) -> Boolean): Int {
        // There from before anything goes until it is erased: Mail stopping between, or a read going on, leaves it for
        // the next forgetting (the next open's [keepAccounts]) to erase.
        val owed = Files.exists(erasing)
        if (!owed) runCatching { Files.write(erasing, ByteArray(0)) }
        val forgotten = drivine.transaction {
            val uris = pm.query(
                QuerySpecification.withStatement("MATCH (d:Document) RETURN {uri: d.uri, thread: d.`metadata.$THREAD`}").transform(Map::class.java),
            ).filter { gone(it["thread"] as? String) }.map { it["uri"] as String }
            uris.forEach(store::deleteRootAndDescendants)
            uris.size
        }
        // Tried again as the next are forgotten; never a reason the forgetting failed.
        val done = forgotten == 0 && !owed || runCatching { Checkpoints.erase(file) }.getOrDefault(false)
        if (done) runCatching { Files.deleteIfExists(erasing) }
        return forgotten
    }

    /**
     * Passages holding [words], the best [most] first. As words, not a query language: Drivine reads a full-text query as
     * Lucene's (NOT, OR, a field and a colon; one of only those fails), so only their letters and digits go ([queryWords]),
     * in lower case, which its operators never are.
     */
    fun search(words: String, most: Int = 10): List<Passage> {
        val asked = queryWords(words).joinToString(" ") { it.lowercase(Locale.ROOT) }.ifEmpty { return emptyList() }
        return store.textSearch(TextSimilaritySearchRequest.create(asked, 0.0, most), Chunk::class.java).mapNotNull { found ->
            val chunk = found.match
            val thread = chunk.metadata[THREAD] as? String ?: return@mapNotNull null
            val message = chunk.metadata[MESSAGE] as? String ?: return@mapNotNull null
            Passage(thread, message, chunk.text, found.score)
        }
    }

    private fun write(thread: String, uri: String, m: OwnMessage) {
        val id = "message:$thread/${m.key}"
        val document = MaterializedDocument(
            id = id,
            uri = uri,
            // A section's title is the first line of its chunk: who wrote it, which a search's words may be.
            title = m.from,
            children = listOf(LeafSection(id = "$id/words", uri = uri, title = m.from, text = m.text, parentId = id)),
            // Given to each chunk by rag-graph: which conversation and message a passage found is from, and the words kept.
            metadata = mapOf(THREAD to thread, MESSAGE to m.key, WORDS to wordsOf(m)),
        )
        try {
            store.writeAndChunkDocument(document)
        } catch (e: EmbeddingIncompleteException) {
            // Each chunk is kept, with no vector, when there is no embedding model (rag-graph throws once it has all been written).
            if (embeddings !== NoEmbeddings) throw e
        }
    }

    /** What is kept of conversation [thread]: each message's document's uri, and what its words were ([wordsOf]). */
    private fun kept(thread: String): Map<String, String?> = pm.query(
        QuerySpecification.withStatement("MATCH (d:Document) WHERE d.`metadata.$THREAD` = \$thread RETURN {uri: d.uri, words: d.`metadata.$WORDS`}")
            .bind(mapOf("thread" to thread)).transform(Map::class.java),
    ).associate { it["uri"] as String to it["words"] as String? }

    override fun close() = drivine.close()

    companion object {
        /** Its file's name, beside the store. */
        const val FILE = "passages.db"

        private const val GRAPH = "passages"
        private const val THREAD = "thread"
        private const val MESSAGE = "message"
        private const val WORDS = "words"

        private fun uriOf(thread: String, message: String) = "mail:$thread/$message"

        private fun erasingOf(file: Path): Path = file.resolveSibling("${file.fileName}-erasing")

        /**
         * Marks the passages in [file], if there are any, to be erased from the disk as they are next opened or forget
         * something ([forgetWhere]), whether they are open now or not.
         */
        fun owe(file: Path) {
            if (Files.exists(file)) Files.write(erasingOf(file), ByteArray(0))
        }

        /** Which words a message's passages were made of: a digest of them, so a message is cut and kept again only when they change. */
        private fun wordsOf(m: OwnMessage): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(m.text.toByteArray())).take(32)

        /** What [kept] finds a conversation's messages by: without it, every message's document is read each time one is kept. */
        internal val BY_THREAD = RangeIndexSpec("Document", listOf("metadata.$THREAD"))

        /**
         * rag-graph's read of a document's chunks as each is stored (`Chunk` by `root_document_id`) has no index on SQLite:
         * rag-graph declares `ContentElement (root_document_id, ordinal)`, which Drivine makes on SQLite as an index of the
         * nodes labelled ContentElement, and SQLite can't use it for a query of the nodes labelled Chunk, though every chunk is
         * both. So every chunk in the store was read for each conversation kept (embabel-agent-rag-graph#91). Declared here
         * until rag-graph declares it itself (PassagesTest checks it is used).
         */
        internal val CHUNK_BY_DOCUMENT = RangeIndexSpec("Chunk", listOf("root_document_id"))

        /**
         * rag-graph's lookup of a document by its uri, as a changed message's is replaced ([store]'s deleteRootAndDescendants
         * starts from it), has no index on SQLite: every element in the store was read for each (embabel-agent-rag-graph#97).
         * Declared here until rag-graph's fix (#98) is released, then it goes (PassagesTest checks it is used).
         */
        internal val BY_URI = RangeIndexSpec("ContentElement", listOf("uri"))
    }
}

/**
 * The embedding model rag-graph is given while Mail gives it none (#415): of the width of Mail's own (Qwen3 Embedding 0.6B's
 * 1,024), so its index is of that width already, and it embeds nothing: each chunk is kept without a vector.
 */
internal object NoEmbeddings : EmbeddingService {
    override val name = "none"
    override val provider = "Mail"
    override val pricingModel: PricingModel = PricingModel.ALL_YOU_CAN_EAT
    override val dimensions = 1024
    override fun embed(text: String): FloatArray = throw UnsupportedOperationException("no embedding model yet")
    override fun embed(texts: List<String>): List<FloatArray> = throw UnsupportedOperationException("no embedding model yet")
}
