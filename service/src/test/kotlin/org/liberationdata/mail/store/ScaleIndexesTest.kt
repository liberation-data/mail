package org.liberationdata.mail.store

import org.drivine.connection.ConnectionProperties
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import org.drivine.Drivine
import org.drivine.schema.FullTextIndexSpec
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.sync.NamesAgain
import org.liberationdata.mail.sync.NamesSource
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a mailbox ten times a heavy user's showed slow (#298, ScaleBench): reads that went through every message of an
 * account where an index finds the few they want, and the passes over the whole store, which read every row for each
 * batch. On SQLite, Drivine's SQL found rows by an index for an equality only (up to drivine4j 12.1); SQLite's plan says SEARCH … USING INDEX
 * for that, and SCAN for a read of every row (but of an UNWIND's list, a VIRTUAL TABLE, and of a co-routine's rows).
 */
class ScaleIndexesTest {
    private val dir: Path = Files.createTempDirectory("scale-indexes")
    private val acct = Ids.account("me@example.com")

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun cleanup() = dir.deleteRecursively()

    private fun MailStore.searchesBy(index: String, cypher: String, params: Map<String, Any?>, equalities: Int) {
        val plan = planOf(cypher, params)
        val line = plan.firstOrNull { it.trim().startsWith("SEARCH") && "USING INDEX drivine_ix2_${index}_" in it }
        // Each property an equality matches is two of the index's columns (Drivine's type and value).
        assertTrue(line != null && Regex("<expr>=\\?").findAll(line).count() == equalities, "$cypher\n${plan.joinToString("\n")}")
        // A count reads its own subquery's rows (a co-routine's), which are those found.
        val coroutines = plan.mapNotNull { Regex("CO-ROUTINE (\\w+)").find(it)?.groupValues?.get(1) }.toSet()
        assertTrue(plan.none { it.trim().startsWith("SCAN") && "VIRTUAL TABLE" !in it && it.trim().removePrefix("SCAN ") !in coroutines }, "$cypher\n${plan.joinToString("\n")}")
    }

    @Test
    fun `a sender's mail is found by the index on account and sender, never by every message of the account`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            store.searchesBy("MessagedmarcDomain", MailStore.THREADS_PASSING, mapOf("ds" to listOf("example.net")), equalities = 2)
            store.searchesBy("MessageaccountfromEmail", MailStore.SENT_BEFORE, mapOf("a" to acct, "e" to "ada@example.org", "b" to 5L), equalities = 4)
            store.searchesBy("MessageaccountfromEmail", MailStore.newestMessageIdsCypher(bySender = true),
                mapOf("accounts" to listOf(acct), "from" to listOf("ada@example.org", "bo@example.org"), "since" to 0L, "until" to 9L, "n" to 10), equalities = 4)
        }
    }

    @Test
    fun `the newest mail and files, the unread and the flagged are found by indexes, never by all of an account's (#361)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            val within = mapOf("accounts" to listOf(acct, "gmail:work@example.com"), "spans" to listOf(3L, 2L), "since" to 0L, "until" to 9L, "before" to "")
            store.searchesBy("MessageaccounttimeSpan", MailStore.MESSAGES_IN_SPANS, within, equalities = 4)
            store.searchesBy("MessageaccounttimeSpan", MailStore.SENDERS_PROVEN_IN_SPANS, mapOf("a" to acct, "spans" to within["spans"], "since" to 0L), equalities = 4)
            store.searchesBy("MessageaccounttimeSpan", MailStore.TEXTS_IN_SPANS, mapOf("a" to acct, "spans" to within["spans"], "since" to 0L), equalities = 4)
            store.searchesBy("AttachmentaccounttimeSpan", MailStore.FILES_IN_SPANS, within, equalities = 4)
            store.searchesBy("MessageaccounttimeSpan", MailStore.SENT_IN_SPANS, within, equalities = 4)
            store.searchesBy("Threadaccountunread", MailStore.markedThreadsCypher(unread = true, flagged = false), within, equalities = 4)
            store.searchesBy("Threadaccountflagged", MailStore.markedThreadsCypher(unread = false, flagged = true), within, equalities = 4)
            store.searchesBy("Threadaccountflagged", MailStore.markedThreadsCypher(unread = true, flagged = true), within, equalities = 4)
            store.findsBy("drivine_uq2_Messageid_", MailStore.MESSAGES_TO_NARROW, mapOf("ids" to listOf("m1", "m2")))
        }
    }

    @Test
    fun `properties set on many messages, some of them null, find each message by its id, never by every message (#405)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            val sets = MailStore.messageSets(mapOf(
                "m1" to mapOf("messageId" to "a@x", "inReplyTo" to null, "references" to listOf("b@x")),
                "m2" to mapOf("messageId" to "b@x", "inReplyTo" to null, "references" to null),
                "m3" to mapOf("messageId" to null, "inReplyTo" to null, "references" to null),
                "m4" to mapOf("messageId" to "c@x", "inReplyTo" to null, "references" to emptyList<String>()),
            ))
            // m1 and m4 together: an empty list is no null.
            assertEquals(3, sets.size)
            // A write's plan doesn't say how its messages are found; a read of the same rows does.
            for ((cypher, params) in sets) store.findsBy("drivine_uq2_Messageid_", cypher.substringBefore(" SET ") + " RETURN m.id", params)
            assertEquals(emptyList(), MailStore.messageSets(emptyMap()))
        }
    }

    @Test
    fun `headers and snippets set on many messages at once each keep their own, nulls too (#405)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
            store.saveFetched(acct, (1..4).map { Mapping.parse(acct, GmailMessage("m$it", "t$it", listOf("INBOX"), "snippet $it", 1000L * it, 100, "text/plain", mapOf("from" to "Ada <ada@example.org>", "subject" to "About $it", "message-id" to "<old$it@x>", "in-reply-to" to "<was$it@x>"))).let { p -> p.copy(node = p.node.copy(idsRead = null, subjectKey = null)) } })
            fun held() = store.messages((1..4).map { Ids.message(acct, "m$it") }).sortedBy { it.providerId }
            store.saveThreading(held().mapIndexed { i, m -> m.copy(messageId = if (i == 3) null else "new$i@x", inReplyTo = if (i == 1) "up@x" else null, references = if (i == 2) listOf("r1@x", "r2@x") else if (i == 0) emptyList() else null, subject = if (i == 3) null else m.subject, answersId = if (i == 0) "" else null) })
            assertEquals(listOf("new0@x", "new1@x", "new2@x", null), held().map { it.messageId })
            assertEquals(listOf(null, "up@x", null, null), held().map { it.inReplyTo })
            assertEquals(listOf(emptyList(), null, listOf("r1@x", "r2@x"), null), held().map { it.references })
            assertEquals(listOf("", null, null, null), held().map { it.answersId })
            // By the subject given, where no key is: none for none.
            assertEquals(listOf("about 1", "about 2", "about 3", null), held().map { it.subjectKey })
            // Stored as a boolean, as reads that match it by `= true` need.
            assertEquals(4, store.count("MATCH (m:Message) WHERE m.idsRead = true RETURN count(m)", emptyMap()))
            store.setSnippets(mapOf(held()[0].id to null, held()[1].id to "made again"))
            assertEquals(listOf(null, "made again", "snippet 3", "snippet 4"), held().map { it.snippet })
        }
    }

    @Test
    fun `an older Mail's indexes that are none of the schema's now go as the store opens, and only those`() {
        val file = dir.resolve("mail.db")
        fun made(): Set<String> = DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT type || ' ' || name FROM sqlite_master").use { rs -> generateSequence { if (rs.next()) rs.getString(1) else null }.toSet() }
            }
        }
        MailStore(file).close()
        val now = made()
        assertTrue(now.none { "Attachmentat_" in it || "Bodysubject" in it }, "$now")
        Drivine(DataSourceMap(mapOf("mail" to ConnectionProperties(type = DatabaseType.SQLITE, databaseName = "$file")))).use { drivine ->
            val pm = drivine.persistenceManager("mail")
            pm.indexes.ensureRange("Attachment", "at")
            pm.indexes.ensure(FullTextIndexSpec("Body", listOf("subject", "sender", "text")))
            assertTrue(made().containsAll(now) && (made() - now).any { "Attachmentat_" in it } && (made() - now).any { "Bodysubject" in it }, "${made() - now}")
            assertEquals(2, RetiredIndexes.drop(pm))
            assertEquals(0, RetiredIndexes.drop(pm))
            pm.indexes.ensureRange("Attachment", "at")
            pm.indexes.ensure(FullTextIndexSpec("Body", listOf("subject", "sender", "text")))
        }
        val log = mutableListOf<String>()
        MailStore(file, log::add).close()
        assertEquals(listOf("Old indexes dropped: 2 (attachment time, body text)"), log)
        MailStore(file, log::add).close()
        assertEquals(1, log.size, "$log")
        assertEquals(now, made().filterNot { "drivine_ft_stats" in it }.toSet())
        // As drivine4j 12.1 left the bodies' text index: a record of it, and nothing made.
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().use { st ->
                fun records() = st.executeQuery("SELECT count(*) FROM drivine_schema WHERE kind = 'FULLTEXT_INDEX'").use { rs -> rs.next(); rs.getInt(1) }
                assertEquals(0, records())
                st.execute("DROP TABLE drivine_ft_stats")
                st.execute("""INSERT INTO drivine_schema (kind, label, properties, name, details) VALUES ('FULLTEXT_INDEX', 'Body', '["subject","sender","text"]', 'Body_subject_sender_text_fulltext', '{}')""")
                assertEquals(1, records())
                MailStore(file, log::add).close()
                assertEquals("Old indexes dropped: 1 (body text)", log.last())
                assertEquals(0, records())
            }
        }
    }

    @Test
    fun `a store from before the index on account and sender has it made as it opens`() {
        val file = dir.resolve("mail.db")
        MailStore(file).use { store ->
            store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
            store.saveFetched(acct, listOf(
                Mapping.parse(acct, GmailMessage("m1", "t1", listOf("INBOX"), null, 1000, 100, "text/plain", mapOf("from" to "Ada <ada@example.org>", "message-id" to "<m1@x>"))),
                Mapping.parse(acct, GmailMessage("m2", "t1", listOf("INBOX", "SPAM"), null, 2000, 100, "text/plain", mapOf("from" to "Ada <ada@example.org>", "message-id" to "<m2@x>"))),
                Mapping.parse(acct, GmailMessage("m3", "t2", listOf("INBOX"), null, 3000, 100, "text/plain", mapOf("from" to "Bo <bo@example.org>", "message-id" to "<m3@x>"))),
            ))
        }
        // As a store an older Mail kept: no such index, and Drivine's own record of the schema without it.
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().use { st ->
                val names = st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index' AND name LIKE 'drivine_ix2_MessageaccountfromEmail_%'").use { rs ->
                    generateSequence { if (rs.next()) rs.getString(1) else null }.toList()
                }
                assertEquals(1, names.size, "made by the schema: $names")
                st.execute("DROP INDEX ${names.single()}")
                assertEquals(1, st.executeUpdate("DELETE FROM drivine_schema WHERE label = 'Message' AND properties = '[\"account\",\"fromEmail\"]'"))
            }
        }
        MailStore(file).use { store ->
            store.searchesBy("MessageaccountfromEmail", MailStore.SENT_BEFORE, mapOf("a" to acct, "e" to "ada@example.org", "b" to 5L), equalities = 4)
            // And what is asked of it is answered as before: Spam's aside, before the time given, the address in any case.
            assertEquals(1, store.sentBefore(acct, "ADA@example.org", 5000))
            assertEquals(0, store.sentBefore(acct, "ada@example.org", 1000))
            assertEquals(listOf(Ids.message(acct, "m2"), Ids.message(acct, "m1")), store.newestMessageIds(listOf(acct), listOf("ada@example.org"), null, null, 10).map { it.first })
            // Several senders: newest first across them, within the times.
            assertEquals(listOf("m3", "m2", "m1").map { Ids.message(acct, it) }, store.newestMessageIds(listOf(acct), listOf("bo@example.org", "ada@example.org"), null, null, 10).map { it.first })
            assertEquals(listOf("m2", "m1").map { Ids.message(acct, it) }, store.newestMessageIds(listOf(acct), listOf("bo@example.org", "ada@example.org"), null, 2500, 10).map { it.first })
            // The limit is over all senders together, not each sender's.
            assertEquals(listOf("m3", "m2").map { Ids.message(acct, it) }, store.newestMessageIds(listOf(acct), listOf("ada@example.org", "bo@example.org"), null, null, 2).map { it.first })
        }
    }

    @Test
    fun `the passes over an account's stored mail find its messages by the index on account, read once`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            for (q in listOf(MailStore.STORED_WITH_MESSAGE_ID, MailStore.STORED_WITH_SUBJECT, MailStore.STORED_UNTHREADED)) {
                store.searchesBy("Messageaccount", q, mapOf("a" to acct), equalities = 2)
            }
        }
    }

    /** [cypher] reads nothing whole: each row it reads is found by [uses], an index (or the relationships' own, `drivine_edge_src` or `_dst`). */
    private fun MailStore.findsBy(uses: String, cypher: String, params: Map<String, Any?>) {
        val plan = planOf(cypher, params)
        assertTrue(plan.any { it.trim().startsWith("SEARCH") && "USING INDEX $uses" in it }, "$cypher\n${plan.joinToString("\n")}")
        assertTrue(plan.none { it.trim().startsWith("SCAN") && "VIRTUAL TABLE" !in it }, "$cypher\n${plan.joinToString("\n")}")
    }

    @Test
    fun `who the mail is from and to is kept and read by indexes, and the status's labels counted by account (#360)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            // Compose's first suggestion: an account's correspondents.
            store.searchesBy("Correspondentaccount", MailStore.CORRESPONDENTS, mapOf("a" to acct), equalities = 2)
            store.searchesBy("Correspondentaccount", MailStore.CORRESPONDENT_ROWS, mapOf("a" to acct), equalities = 2)
            store.findsBy("drivine_uq2_Personid_", MailStore.PERSON_NAMES, mapOf("ids" to listOf("ada@example.org")))
            // What the person calls those who never wrote back (#161).
            store.findsBy("drivine_uq2_Personid_", MailStore.SENT_TO_PEOPLE, mapOf("a" to acct, "ids" to listOf("ada@example.org")))
            store.findsBy("drivine_uq2_Messageid_", MailStore.NAMES_IN_MESSAGES, mapOf("ids" to listOf("m1", "m2")))
            // As mail is stored: the threads' people and messages, the sent ones' To and Cc, and the correspondents by id.
            store.findsBy("drivine_uq2_ThreadPeopleid_", MailStore.PEOPLE_OF_THREADS, mapOf("ids" to listOf("t1", "t2")))
            store.searchesBy("MessagethreadId", MailStore.MESSAGES_FOR_PEOPLE, mapOf("ids" to listOf("t1", "t2")), equalities = 2)
            store.findsBy("drivine_edge_src", MailStore.SENT_TO, mapOf("ids" to listOf("m1", "m2")))
            store.findsBy("drivine_uq2_Correspondentid_", MailStore.CORRESPONDENTS_BY_ID, mapOf("ids" to listOf("c1", "c2")))
            // An address counted again: its mail by account and sender, and the relationships to it.
            store.searchesBy("MessageaccountfromEmail", MailStore.HEARD_OF, mapOf("a" to acct, "e" to "ada@example.org"), equalities = 4)
            store.findsBy("drivine_edge_dst", MailStore.WRITTEN_OF, mapOf("a" to acct, "e" to "ada@example.org"))
            // The check at each start: an account's messages and threads' people.
            store.searchesBy("Messageaccount", MailStore.MESSAGES_OF_ACCOUNT, mapOf("a" to acct), equalities = 2)
            store.searchesBy("ThreadPeopleaccount", MailStore.PEOPLE_OF_ACCOUNT, mapOf("a" to acct), equalities = 2)
            // The status: an account's labels, not every label of every account.
            store.searchesBy("Labelaccount", MailStore.LABEL_COUNT, mapOf("a" to acct), equalities = 2)
        }
    }

    @Test
    fun `a list page reads its place's listings by the index on account, place and span, never every thread of the place (#359)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            store.searchesBy("Listingaccountplacespan", MailStore.LISTINGS_IN, mapOf("a" to acct, "p" to "inbox", "spans" to listOf(1L, 2L)), equalities = 6)
            store.searchesBy("Listingaccountplacespan", MailStore.LISTED_FROM, mapOf("a" to acct, "p" to "inbox", "s" to 1L, "at" to 5L), equalities = 6)
            store.searchesBy("ListingSpanaccountplace", MailStore.LISTING_SPANS, mapOf("a" to acct, "p" to "inbox"), equalities = 4)
            store.searchesBy("Listingthread", MailStore.LISTINGS_OF_THREADS, mapOf("ids" to listOf("t1", "t2")), equalities = 2)
            // The check at each start: a place's listings, and an account's threads.
            store.searchesBy("Listingaccountplacespan", MailStore.LISTINGS_OF_PLACE, mapOf("a" to acct, "p" to "inbox"), equalities = 4)
            // By any index that starts with the account: each finds the same threads.
            store.findsBy("drivine_ix2_Threadaccount", MailStore.THREADS_TO_LIST, mapOf("a" to acct))
            // The rules over Quiet (#428): an account's Inbox, and the messages of its threads.
            store.findsBy("drivine_ix2_Threadaccountmailbox", MailStore.SORTED_BY_QUIET, mapOf("a" to acct))
            // Its groups are read whole, once they are counted: only the threads are to be found by the index.
            store.planOf(MailStore.KEPT_BY_RULES, mapOf("a" to acct)).let { plan -> assertTrue(plan.any { "SEARCH" in it && "USING INDEX drivine_ix2_Threadaccountmailbox" in it }, plan.joinToString("\n")) }
            store.searchesBy("MessagethreadId", MailStore.MESSAGES_TO_SORT, mapOf("ids" to listOf("t1", "t2")), equalities = 2)
            // Junk in other conversations (#856): looked for in every thread worked out again, and at each start.
            store.searchesBy("MessagethreadId", MailStore.WITH_SPAM, mapOf("ids" to listOf("t1", "t2")), equalities = 2)
            store.findsBy("drivine_edge_dst", MailStore.SPAM_AMONG_MAIL, mapOf("ids" to listOf("l1")))
            store.searchesBy("Threadsplit", MailStore.JUNK_AS_SPLIT, mapOf("ids" to listOf("s1")), equalities = 2)
        }
    }

    @Test
    fun `the sync's own reads find what they want by an index, never every message of the account (#362)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            // What the content fetch takes next, a few spans at a time, and the spans.
            store.searchesBy("MessageaccountunbodiedSpan", MailStore.UNBODIED_IN, mapOf("a" to acct, "spans" to listOf(1L, 2L), "limit" to 10), equalities = 4)
            store.searchesBy("UnbodiedSpanaccount", MailStore.UNBODIED_SPANS, mapOf("a" to acct), equalities = 2)
            store.searchesBy("MessageaccountunbodiedSpan", MailStore.UNBODIED_IN_SPAN, mapOf("a" to acct, "s" to 1L), equalities = 4)
            // The messages waiting for their threading headers, and how many.
            store.searchesBy("MessageaccountthreadingUnread", MailStore.THREADING_UNREAD_KEPT, mapOf("a" to acct, "limit" to 10), equalities = 4)
            store.searchesBy("MessageaccountthreadingUnread", MailStore.THREADING_UNREAD_COUNT, mapOf("a" to acct), equalities = 4)
            // The domains, and the threads in conversations with others.
            store.searchesBy("DmarcDomainaccount", MailStore.DMARC_DOMAINS_OF_ACCOUNT, mapOf("a" to acct), equalities = 2)
            store.searchesBy("ThreadaccountinConversation", MailStore.IN_CONVERSATION, mapOf("a" to acct), equalities = 4)
            // Kept as the mail is stored: a thread's messages; and each start's check, by account.
            store.searchesBy("MessagethreadId", MailStore.MESSAGES_FOR_READS, mapOf("ids" to listOf("t1", "t2")), equalities = 2)
            store.searchesBy("Messageaccount", MailStore.MESSAGES_OF_ACCOUNT_FOR_READS, mapOf("a" to acct), equalities = 2)
            store.searchesBy("ThreadReadsaccount", MailStore.THREAD_READS_OF_ACCOUNT, mapOf("a" to acct), equalities = 2)
            // By any index that starts with the account, as THREADS_TO_LIST.
            store.findsBy("drivine_ix2_Threadaccount", MailStore.THREADS_FOR_READS, mapOf("a" to acct))
        }
    }

    @Test
    fun `messages without the names of those they went to are found by the index on account, and one that went to nobody is done too (#104)`() {
        MailStore(dir.resolve("mail.db")).use { store ->
            store.searchesBy("Messageaccount", MailStore.UNNAMED, mapOf("a" to acct, "limit" to 10), equalities = 2)
            store.searchesBy("Messageaccount", MailStore.SENDERS_TO_READ, mapOf("a" to acct, "since" to 0L, "limit" to 10), equalities = 2)
            store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
            store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("m1", "t1", listOf("SENT"), null, 1000, 100, "text/plain", mapOf("from" to "Me <me@example.com>", "to" to "undisclosed-recipients:;")))))
            assertEquals(emptyList(), store.unnamed(acct, 10), "fetched with no recipients: nothing to read again")
            store.execForTest("MATCH (m:Message) SET m.toNames = null, m.ccNames = null", emptyMap())
            NamesAgain(store, acct, object : NamesSource {
                override fun headers(messages: List<MailStore.Unnamed>) = error("nobody to ask about")
            }).run({ false }) {}
            assertEquals(emptyList(), store.unnamed(acct, 10))
        }
    }
}
