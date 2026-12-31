package org.liberationdata.mail.summaries

import com.embabel.agent.rag.model.SimpleNamedEntityData
import com.embabel.dice.common.KnownEntity
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.People

/**
 * Who reads the mail (#783): their own [addresses], in lower case, and the [names] the mail calls them by. A summary says
 * "you" for mail from those addresses; a model not told the names took "Alex" in a greeting or a signature for someone
 * else beside "you". The names, longest first:
 *  - each account's display name, and the names on the reader's own sent mail that have its first name (another's, as
 *    someone in the family writing from a shared address, are theirs), with the first word of each;
 *  - "Mr", "Ms", "Mrs" and "Dr" before the surname of an account's display name;
 *  - learned from the mail ([learn]): what greetings call the reader in mail sent to them alone (neither Spam nor
 *    Quiet's), and the name they sign their sent mail with (sent under no name, or under theirs), each seen [SEEN] times
 *    at least, and none with the first name of someone else who sends from their addresses. This is how a child's "Papa" is found, which no setting holds.
 * Of one letter, an address, or "you": none. Kept in memory only.
 *
 * An account named for a company or a team ("Acme Support", [isOrganisation]) has no first name (#792): "Acme" is in
 * every colleague's "Sam at Acme". Its whole name is the reader's, and nothing is learned from mail to or from its
 * address but under a name of theirs that another account gives, as anyone there may write it or be greeted in it. An
 * account with no name goes by the one most used on its sent mail.
 *
 * The same reader is the one a summary is told about ([namesIn]) and the user Dice's extraction is told about ([asCurrentUser]).
 */
class Reader(val addresses: Set<String>, names: Collection<String> = emptyList()) {
    val names: List<String> = names.map(::oneLine).filter(::isName).distinctBy(Names::key).sortedByDescending { it.length }

    /**
     * Of [names], those a conversation can't mean anyone else by: none whose words, less a title, are all in the name of
     * someone else in it, [others] (who writes or is written to, at an address that isn't the reader's). Two "Alex"es in
     * one conversation leave "Alex" to the model, and to no check, as a "Sam Blake" leaves "Mr Blake"; "Alex Blake" stays.
     */
    fun namesIn(others: Collection<String>): List<String> {
        val theirs = others.map { Names.words(it).toSet() }
        return names.filter { n -> Names.words(n).let { w -> theirs.none { it.containsAll(w) } } }
    }

    /**
     * The reader as Dice's extraction is told of its user (#735, #754): named by their longest display name (a person's before a
     * company's), else their address, with every other name and form as an alias, so that a proposition about "Papa" is bound to them.
     */
    fun asCurrentUser(): KnownEntity {
        val address = addresses.sorted().firstOrNull().orEmpty()
        val people = names.filterNot(::isOrganisation).ifEmpty { names }
        val name = people.firstOrNull { ' ' in it } ?: people.firstOrNull() ?: address
        val entity = SimpleNamedEntityData(id = "reader:$address", name = name, description = "The person reading this mail", labels = setOf("Person"), properties = emptyMap())
        return KnownEntity.asCurrentUser(entity, names.filter { it != name })
    }

    override fun toString() = "Reader(${addresses.size} addresses, ${names.size} names)"

    companion object {
        /** A name learned from the mail is seen this many times at least: one greeting may be to someone else. */
        const val SEEN = 2
        /** Messages read to learn names: the newest of the reader's own, and of everyone's. */
        const val OWN = 300
        const val ALL = 2_000

        /**
         * The names of the reader with [accountNames] and [displayNames] (on their sent mail, the most used first) that
         * are theirs ([theirs], by [firstNames]), with [learned] names seen [SEEN] times at least.
         */
        fun of(addresses: Set<String>, displayNames: Collection<String>, accountNames: Collection<String> = emptyList(), learned: Collection<String> = emptyList(),
            firstNames: Set<String> = firstNames(accountNames, displayNames)): Reader {
            val people = accountNames.filterNot(::isOrganisation)
            val sent = when {
                !companiesOnly(firstNames, accountNames, displayNames) -> displayNames.filter { theirs(it, firstNames) }
                // Whoever else is named on the mail may be a colleague.
                accountNames.any(::isOrganisation) -> emptyList()
                else -> displayNames.filter(::isName).take(1)
            }
            val shown = (accountNames + sent).map(::oneLine).map(::turned).filter(::isName)
            // The first word after any title ("Dr Alex Blake" is "Alex", never "Dr"); with a company or a team named too, only a
            // first name of theirs ("Acme - Alex" gives no "Acme"). With none, "Elizabeth (Liz) Blake" gives "Elizabeth" as well.
            val company = (accountNames + displayNames).any(::isOrganisation)
            val first = shown.mapNotNull { n -> n.split(' ').dropWhile(Names::isTitle).takeIf { it.size > 1 }?.first() }.filter { !company || Names.words(it).firstOrNull() in firstNames }
            val surnames = people.map(::oneLine).map(::turned).filter(::isName).mapNotNull { n -> n.split(' ').takeIf { it.size > 1 }?.last() }
                .flatMap { s -> TITLES.map { "$it $s" } }
            // The first names of others who send from the reader's addresses: a greeting or sign-off with one of them is theirs.
            val others = displayNames.filterNot { theirs(it, firstNames) }.mapNotNullTo(HashSet()) { Names.words(turned(oneLine(it))).firstOrNull() } - firstNames
            val seen = learned.map(::oneLine).filter(::isName).groupingBy(Names::key).eachCount()
            val kept = learned.map(::oneLine).filter { (seen[Names.key(it)] ?: 0) >= SEEN && Names.words(it).firstOrNull() !in others }
            return Reader(addresses, shown + first + surnames + kept)
        }

        /**
         * The reader of [accounts], whose addresses are [mine], as [store] has their mail: [accountName] gives the name an
         * address's mail goes out under. Reads the newest [OWN] of their own messages and the newest [ALL] of everyone's.
         */
        fun learn(store: MailStore, accounts: Collection<String>, mine: Set<String>, accountName: (String) -> String?): Reader {
            // Only what the reader sent: spam, or any mail, can claim their address as its From.
            val sent = accounts.flatMap { a -> store.heardFrom(a).filter { it.email.lowercase() in mine && it.name != null && MailStore.isSent(it.labels) } }
            // Each name's count over every set of labels it went out with; of two used as often, the newer first, then by name.
            fun namesOn(from: (String) -> Boolean) = sent.filter { from(it.email.lowercase()) }.groupBy { it.name!! }.map { (name, rows) -> Triple(name, rows.sumOf { it.count }, rows.maxOf { it.last }) }
                .sortedWith(compareByDescending<Triple<String, Int, Long>> { it.second }.thenByDescending { it.third }.thenBy { it.first }).map { it.first }
            val sentNames = namesOn { true }
            // Asked for once an address: each reads the accounts' file.
            val named = mine.associateWith(accountName)
            val accountNames = named.values.filterNotNull()
            // Beside a team's account, a person's own may have no name set: the sent mail of the others says it.
            val firstNames = firstNames(accountNames, sentNames).ifEmpty { firstNames(emptyList(), namesOn { a -> named[a]?.let(::isOrganisation) != true }) }
            if (companiesOnly(firstNames, accountNames, sentNames)) return of(mine, sentNames, accountNames, firstNames = firstNames)
            val teams = mine.filterTo(HashSet()) { a -> (named[a]?.takeIf(::isName) ?: namesOn { it == a }.firstOrNull(::isName))?.let(::isOrganisation) == true }
            // Signed by the reader: sent, under no name or under theirs.
            val own = store.messages(store.newestMessageIds(accounts, mine, null, null, OWN).map { it.first })
                .filter { m -> MailStore.isSent(m.labelIds.orEmpty()) && (if (m.fromName.isNullOrBlank()) m.fromEmail?.lowercase() !in teams else theirs(m.fromName, firstNames)) }
            val bodies = store.bodies(own.map { it.id })
            val signed = own.mapNotNull { m -> bodies[m.id]?.text?.takeIf { !it.isBlank() }?.let { signOff(OwnWords().of(it, null, answersHeld = true)) } }
            val toThem = store.messages(store.newestMessageIds(accounts, emptyList(), null, null, ALL).map { it.first })
                .filter { m -> m.fromEmail?.lowercase() !in mine && People.heardCounts(m.labelIds.orEmpty()) && toReaderAlone(m.toEmails.orEmpty(), mine - teams) }
            val theirs = store.bodies(toThem.map { it.id })
            val greeted = toThem.mapNotNull { m -> (theirs[m.id]?.text?.takeIf { !it.isBlank() } ?: m.snippet)?.let(::greeting) }
            return of(mine, sentNames, accountNames, greeted + signed, firstNames)
        }

        /** The reader's first names: of the accounts' display names, else of the name most used on their sent mail; none of a company's or a team's ([isOrganisation]). */
        internal fun firstNames(accountNames: Collection<String>, sentNames: Collection<String>): Set<String> =
            accountNames.filter(::isName).ifEmpty { sentNames.filter(::isName).take(1) }.filterNot(::isOrganisation).mapNotNullTo(HashSet()) { Names.words(turned(oneLine(it))).firstOrNull() }

        /** Whether no one but a company or a team is named, by the accounts or on most sent mail: no other name on it is known to be the reader's. */
        private fun companiesOnly(firstNames: Set<String>, accountNames: Collection<String>, sentNames: Collection<String>) =
            firstNames.isEmpty() && (accountNames + sentNames.filter(::isName).take(1)).any(::isOrganisation)

        /**
         * Whether [name] is a company's or a team's, by a word of it no one is called ([ORGANISATION]): "Acme Support", "Blake GmbH".
         * One of a single made-up word ("Acme") can't be told from a first name, and "Alex Sales" is read as a team's: a
         * person so named is only learned less about, where a team read as a person has colleagues told as "you".
         * Each part of a joined word counts ("Support-Team", "L'Équipe"); an address ("info@example.org") is no name.
         */
        internal fun isOrganisation(name: String) = '@' !in name && Names.words(name).any { w -> w.split('-', '\'').any { it in ORGANISATION } }

        /** Whether [name], on mail from one of the reader's addresses, is the reader's: it has one of their [firstNames], or nobody's is known. */
        internal fun theirs(name: String, firstNames: Set<String>) = firstNames.isEmpty() || Names.words(turned(oneLine(name))).any { it in firstNames }

        /** Whether a message's To is the reader alone: a greeting in it is to them. */
        fun toReaderAlone(to: List<String>, mine: Set<String>) = to.size == 1 && to.single().lowercase() in mine

        /** What the greeting at the start of [text] calls who it is to ("Hi Alex," "Dear Mr Blake," "Papa!"), or null. */
        fun greeting(text: String): String? {
            val line = text.trimStart().lineSequence().firstOrNull()?.trim() ?: return null
            val m = GREETING.find(line) ?: BARE.find(line) ?: return null
            // Written as a name: its first word, less a title, with a capital ("Hello again," names no one).
            return m.groups["name"]?.value?.trim()?.takeIf { n -> Names.words(n).let { it.isNotEmpty() && it.none { w -> w in GROUPS || w in NOT_NAMES } } }
                ?.takeIf { n -> n.split(' ').firstOrNull { !Names.isTitle(it) }?.first()?.isUpperCase() == true }
                ?.takeIf { n -> !CLOSING.matches(n) && GREETING_WORD.matchEntire(n) == null }
        }

        /** The name [text] is signed with, after its closing ("Thanks, Alex" or "Cheers," and "Alex" below), or null. */
        fun signOff(text: String): String? {
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.takeLast(6)
            for (i in lines.indices.reversed()) {
                CLOSING_WITH.matchEntire(lines[i])?.let { m -> return m.groups["name"]!!.value.trim().takeIf { SIGNED.matches(it) } }
                if (CLOSING.matches(lines[i])) return lines.getOrNull(i + 1)?.takeIf { SIGNED.matches(it) }
            }
            return null
        }

        private fun oneLine(s: String) = s.replace(Regex("[\"“”]"), "").replace(Regex("\\s+"), " ").trim()

        /** "Blake, Alex" as "Alex Blake". */
        private fun turned(s: String) = s.split(", ").takeIf { it.size == 2 && ' ' !in it[0] && ' ' !in it[1] }?.let { "${it[1]} ${it[0]}" } ?: s

        private fun isName(s: String) = s.count(Char::isLetter) > 1 && '@' !in s && !s.equals("you", ignoreCase = true) && s.length <= 60

        /** Words in a company's or a team's name, in lower case: English, German and French. Left out are those that are surnames as often (Church, Banks, Price). */
        private val ORGANISATION = setOf("support", "helpdesk", "team", "sales", "info", "office", "billing", "accounts", "accounting", "admin", "administration", "service", "services", "customer", "customers",
            "marketing", "careers", "jobs", "recruiting", "media", "news", "newsletter", "contact", "reception", "bookings", "orders", "shop", "store", "studio", "studios", "department",
            "ltd", "limited", "llc", "llp", "inc", "incorporated", "corp", "corporation", "plc", "pty", "company", "group", "association", "society", "foundation", "club", "committee", "council", "community",
            "agency", "partners", "consulting", "solutions", "systems", "software", "technology", "technologies", "labs", "school", "university", "college", "institute", "clinic", "hotel", "restaurant", "library",
            "gmbh", "ohg", "verein", "stiftung", "büro", "vertrieb", "kundenservice", "kundendienst", "buchhaltung", "praxis", "kanzlei", "firma", "schule", "gemeinde", "hausverwaltung",
            "équipe", "ventes", "comptabilité", "société", "sarl", "mairie", "école", "cabinet", "agence", "secrétariat")

        private val TITLES = listOf("Mr", "Ms", "Mrs", "Dr")
        private const val NAME = "(?:Mr\\.?|Mrs\\.?|Ms\\.?|Dr\\.?|Herr|Frau|Monsieur|Madame)?\\s*\\p{L}[\\p{L}'’-]*(?:\\s+\\p{Lu}[\\p{L}'’-]*){0,2}"
        /** A greeting word, then the name. English, German and French. */
        private val GREETING = Regex("^(?i:$GREETINGS)\\s+(?<name>$NAME)\\s*[,!:.]")
        private const val GREETINGS = "hi|hello|hey|hiya|dear|good morning|morning|hallo|moin|servus|liebe[rs]?|sehr geehrte[rs]?|guten (?:morgen|tag)|bonjour|salut|coucou|cher|chère"
        /** A greeting word alone ("Hi," on its own line): no name. */
        private val GREETING_WORD = Regex("(?i:$GREETINGS)")
        /** Words a first line may be alone that aren't a name ("Thanks!", "Great!"). */
        private val NOT_NAMES = setOf("yes", "no", "ok", "okay", "sure", "great", "sorry", "perfect", "done", "wow", "oh", "ah", "hmm", "fyi", "ps", "update", "reminder",
            "welcome", "congratulations", "urgent", "important", "attention", "ja", "nein", "genau", "super", "bitte", "achtung", "oui", "non", "parfait", "bravo")
        /** A name alone: "Alex," on its own line. */
        private val BARE = Regex("^(?<name>\\p{Lu}[\\p{L}'’-]*(?:\\s+\\p{Lu}[\\p{L}'’-]*)?)\\s*[,!]$")
        /** Words a greeting uses for anyone it is sent to: never a name. */
        private val GROUPS = setOf("all", "everyone", "everybody", "team", "there", "guys", "folks", "both", "you", "friends", "colleagues", "sir", "madam", "zusammen", "alle", "allerseits", "tous", "à",
            "customer", "customers", "client", "member", "members", "user", "subscriber", "valued", "guest", "friend", "colleague",
            "neighbour", "neighbor", "neighbours", "parent", "parents", "kunde", "kundin", "mitglied", "nachbarn", "abonné", "cliente")
        private const val CLOSINGS = "thanks|thank you|many thanks|thanks again|cheers|regards|best|best regards|kind regards|warm regards|all the best|best wishes|love|sincerely|yours|viele grüße|liebe grüße|beste grüße|schöne grüße|grüße|gruß|lg|vg|mfg|mit freundlichen grüßen|danke|cordialement|bien à vous|merci|bises|amitiés|à bientôt"
        private val CLOSING = Regex("(?i)(?:$CLOSINGS)\\s*[,!.]?")
        private val CLOSING_WITH = Regex("(?i)(?:$CLOSINGS)\\s*[,!.]\\s*(?<name>.+)")
        private val SIGNED = Regex("\\p{Lu}[\\p{L}'’-]*(?:\\s+\\p{Lu}[\\p{L}'’.-]*){0,2}")
    }
}

/**
 * The [Reader] of each set of accounts, learned from [store] the first time it is asked for and kept in memory from then on
 * ([Reader.learn]); [accountName] gives the name an address's mail goes out under. One that can't be learned has no names.
 */
class Readers(private val store: MailStore, private val accountName: (String) -> String?, private val log: (String) -> Unit = {}) {
    private val known = HashMap<Pair<Set<String>, Set<String>>, Reader>()

    @Synchronized
    fun of(shown: Set<String>, mine: Set<String>): Reader = known.getOrPut(shown to mine) {
        if (known.size >= 8) known.clear()
        runCatching { Reader.learn(store, shown, mine, accountName) }
            .onFailure { log("The names the mail calls the reader by weren't read: ${it.javaClass.simpleName}") }
            .getOrElse { Reader(mine) }
    }
}
