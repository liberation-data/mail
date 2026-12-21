package org.liberationdata.mail.accounts

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.liberationdata.mail.api.ApiServer
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.io.path.deleteRecursively
import kotlin.test.Test

/**
 * A made-up keyring locked, unlocked, put away, gone and back, in any order, as accounts are signed in to and out of,
 * mail is sent, and Mail stops and starts. Whatever the order: the person is asked no more than once a start and once a
 * press; no account is said to be signed out that isn't, nor kept in a file; once the keyring can be read every
 * account works by itself, what was held is sent, once, and nothing of an account signed out of is left in it.
 * MAIL_SEEDS runs more, MAIL_SEED_FROM from a later one.
 */
class KeyringSeededTest {
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun `whatever the keyring does, it is asked for once, and everything goes on once it is open`() {
        assumeTrue(FakeSecretService.canRun, "needs dbus-daemon")
        for (seed in (System.getenv("MAIL_SEED_FROM")?.toLong() ?: 1L)..(System.getenv("MAIL_SEEDS")?.toLong() ?: 12)) {
            val dir = Files.createTempDirectory("keyring-seeds")
            try {
                FakeSecretService(dir).use { Run(seed, dir, it).check() }
            } catch (e: Throwable) {
                throw AssertionError("seed $seed: ${e.message}", e)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    private class Run(seed: Long, private val dir: Path, private val fake: FakeSecretService) {
        private val random = Random(seed)
        private val json = jacksonObjectMapper()
        private val http = HttpClient.newHttpClient()
        private val secret = "s".repeat(64)
        private val store = MailStore(dir.resolve("mail.db"))
        private val file = dir.resolve("sign-ins.json")
        private val list = AccountList(dir.resolve("accounts.json"))
        /** The first is never signed out of: with no account there is no sign-in to keep from the file. */
        private val people = listOf("ada", "bo", "cy", "di").map { "$it@example.org" }
        private val done = CopyOnWriteArrayList<String>()
        /** How often each message went. */
        private val went = ConcurrentHashMap<String, AtomicInteger>()
        private val unsent = CopyOnWriteArrayList<Pair<String, String>>()
        /** Those being signed out of, once a sign-out. */
        private val leaving = CopyOnWriteArrayList<String>()
        private var messages = 0
        private val logged = CopyOnWriteArrayList<String>()
        private var there = true

        private lateinit var keyring: Keyring
        private lateinit var accounts: Accounts
        private lateinit var server: ApiServer
        private var port = 0

        private fun start() {
            keyring = Keyring({
                openSecrets(file, {}, inFile = false, keyring = {
                    KeyringSecrets("Mail (test)", null, other = { throw IllegalStateException("no KWallet") }) {
                        runCatching { SecretService(fake.connect(), Duration.ofMillis(100)) }.getOrNull()
                    }
                }, elsewhere = list::elsewhere)
            }, Duration.ofMillis(10), Duration.ofMillis(50))
            accounts = Accounts(
                store, keyring, list, ContentFiles(dir), null, gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
                outboxFor = { _, _, _ -> Outbox { _, request -> request.sendId!!.also { went.computeIfAbsent(it) { AtomicInteger() }.incrementAndGet() } } },
            )
            accounts.migrate(dir.resolve("none.json"))
            port = ServerSocket(0).use { it.localPort }
            server = ApiServer(store, null, port, secret = secret, accounts = accounts)
            server.start()
            accounts.startAll()
        }

        /** Every press made, which a stop waits for: a real one ends them with the process. */
        private val pressed = CopyOnWriteArrayList<Thread>()

        private fun stop() {
            pressed.forEach { it.join(10_000) }
            keyring.changed = {}
            server.stop()
            accounts.runs().forEach { it.stop() }
        }

        private fun call(method: String, path: String, body: Any? = null): Pair<Int, Map<String, Any?>> {
            val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).header("X-Mail-Secret", secret)
                .method(method, body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody())
            if (body != null) req.header("Content-Type", "application/json")
            val res = http.send(req.build(), HttpResponse.BodyHandlers.ofString())
            return res.statusCode() to json.readValue(res.body())
        }

        private fun signIn(email: String) = runCatching {
            accounts.add(SignedIn(email, json.createObjectNode().put("token", "at").put("refresh_token", "r").put("expiry", "2999-01-01T00:00:00Z").put("account", email)))
        }.onFailure { if (it !is SignInFailed) throw it }

        /** As the window does: one held for the keyring is sent again once that is open. */
        private fun send(email: String, id: String) {
            val (status, body) = call("POST", "/api/send", mapOf("account" to email, "sendId" to id, "to" to "tess@example.com", "subject" to "Hi", "text" to "Hi", "html" to "<p>Hi</p>"))
            if (status != 200) {
                check(body["locked"] == true || email !in list.all().map { it.email } || list.all().none { accounts.run(it.id) != null }) { "not sent, and not for the keyring: $body" }
                unsent += email to id
            }
        }

        private fun until(what: String, done: () -> Boolean) {
            val end = System.nanoTime() + 10_000_000_000
            while (!done()) {
                check(System.nanoTime() < end) { "$what, after ${this.done}" }
                Thread.sleep(3)
            }
        }

        fun check() {
            fake.add(mapOf("service" to "Mail (test)", "account" to people[0]), """{"token":"at","refresh_token":"r","account":"${people[0]}"}""")
            list.save(listOf(AccountEntry(people[0])))
            fake.locked = random.nextBoolean()
            var allowed = 1
            start()
            repeat(25) {
                fake.answer = listOf(true, false, null)[random.nextInt(3)]
                val email = people[random.nextInt(people.size)]
                val presses = mutableListOf<Thread>()
                fun press(what: String, work: () -> Unit) {
                    done += what
                    allowed++
                    presses += thread(isDaemon = true) { runCatching(work).onFailure { done += "$what failed: $it" } }.also { pressed += it }
                }
                when (random.nextInt(11)) {
                    0, 1 -> { done += "lock"; fake.locked = true }
                    2 -> { done += "unlock"; fake.locked = false }
                    3 -> if (there) { done += "gone"; there = false; fake.leave() }
                    4 -> if (!there) { done += "back"; there = true; fake.startAgain(locked = random.nextBoolean()); fake.comeBack() }
                    5 -> press("press unlock") { call("POST", "/api/keyring/unlock") }
                    6 -> press("get new mail") { call("POST", "/api/sync") }
                    7 -> press("sign in $email") { signIn(email) }
                    8 -> if (email != people[0]) {
                        // Before its thread starts, so no look comes first.
                        leaving += email
                        press("sign out $email") { call("DELETE", "/api/accounts/${Ids.account(email)}"); leaving.remove(email) }
                    }
                    9 -> { done += "send"; send(people[0], "message-${++messages}-${"x".repeat(12)}") }
                    10 -> { done += "stop, start"; allowed++; stop(); start() }
                }
                // Mostly one thing after another, and now and then the next meanwhile.
                if (random.nextInt(4) > 0) presses.forEach { it.join(10_000); check(!it.isAlive) { "still at it, after $done" } }
                Thread.sleep(random.nextInt(40).toLong())
                // One being signed out of may be on its way off the list. Who those are is read first: a sign-out
                // ending while the accounts are read leaves it gone from leaving, though the accounts were read halfway.
                val away = leaving.toSet()
                val says = accounts.all().filter { it.email !in away }
                check(says.none { it.state == "signed-out" }) { "signed out: $says, after $done" }
                check(fake.asked.get() <= allowed) { "asked ${fake.asked.get()} times, not $allowed, after $done" }
                check(!Files.exists(file)) { "kept in the file, after $done" }
            }
            check(done.none { "failed" in it }) { "$done" }
            // Unlocked by something else: everything goes on with no press.
            if (!there) fake.comeBack()
            fake.locked = false
            val asked = fake.asked.get()
            until("the keyring isn't open") { call("GET", "/api/accounts").second["keyring"] == "open" }
            until("not every account works: ${list.all().filter { accounts.run(it.id) == null }.map { it.email to runCatching { keyring.get(it.secretName) } }} ${keyring.state} ${logged}") { list.all().all { accounts.run(it.id) != null } }
            check(accounts.runs().size == list.all().size)
            until("left in the keyring: ${fake.entries.values.map { it.its }}, listed ${list.all().map { it.email }}") {
                fake.entries.values.map { it.its["account"] }.toSet() == list.all().map { it.email }.toSet()
            }
            check(!Files.exists(dir.resolve(Accounts.LEFT_IN_KEYRING))) { "still to be removed" }
            val held = unsent.toList().also { unsent.clear() }
            held.forEach { (email, id) -> send(email, id) }
            check(unsent.isEmpty() && went.size == messages && went.values.all { it.get() == 1 }) { "sent: $went of $messages, after $done" }
            check(fake.asked.get() == asked) { "asked with no press" }
            stop()
            store.close()
        }
    }
}
