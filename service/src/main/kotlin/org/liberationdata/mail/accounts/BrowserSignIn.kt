package org.liberationdata.mail.accounts

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A sign-in in the person's own browser, as desktop apps are asked to sign in (RFC 8252): the provider's page opens in
 * the browser, and its answer comes back to a listener on this computer's loopback address that lives only for this
 * sign-in. PKCE (S256) ties the answer to this sign-in, and a random state turns away any other request to the
 * listener. One sign-in at a time: a new one ends the one before. Google's ([GoogleSignIn]) and Microsoft's
 * ([MicrosoftSignIn]) are this with their own page and code exchange.
 */
abstract class BrowserSignIn<A : BrowserSignIn.Ask>(
    private val timeout: Duration,
    /** How the redirect names this computer: Google takes 127.0.0.1, Microsoft ignores the port only for localhost. */
    private val redirectHost: String = "127.0.0.1",
) {
    /** What one sign-in asks for, and its words for the person. */
    interface Ask {
        /** The provider said no for the person ("access_denied"). */
        val refused: String
        /** Another error the provider named. */
        fun saidNo(error: String): String
        /** The page shown once the provider has given its yes (the keyring has yet to keep it). */
        fun done(email: String): String
    }

    private val random = SecureRandom()
    private var current: Attempt? = null

    /** The address of the provider's page for [ask], with this sign-in's redirect, state and PKCE challenge. */
    protected abstract fun page(ask: A, redirect: String, state: String, challenge: String): String

    /** The code exchanged for a sign-in, with [verifier]; throws [SignInFailed] in words. */
    protected abstract fun exchange(code: String, verifier: String, redirect: String, ask: A): SignedIn

    private inner class Attempt(val servers: List<HttpServer>, val ask: A, val done: (Result<SignedIn>) -> Unit) {
        @Volatile var finished = false

        fun finish(result: Result<SignedIn>) {
            synchronized(this) {
                if (finished) return
                finished = true
            }
            // Stopped off the listener's own thread, which is answering the browser now, and only once that answer has
            // gone (up to 2 s): stopping at once could cut the page short, and the browser then asked again of a
            // listener no longer there ("Unable to connect", though the sign-in had worked).
            Thread { servers.forEach { it.stop(2) } }.start()
            done(result)
        }
    }

    /**
     * Starts a sign-in for [ask] and gives the address of the provider's page, for the app to open in the browser.
     * [done] is told once: signed in, or why not (turned down, timed out, ended by a newer sign-in or [cancel]).
     */
    @Synchronized
    protected fun begin(ask: A, done: (Result<SignedIn>) -> Unit): String {
        current?.finish(Result.failure(SignInFailed("A newer sign-in took its place.")))
        val state = token(32)
        val verifier = token(48)
        val challenge = b64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(StandardCharsets.US_ASCII)))
        val first = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val port = first.address.port
        // localhost may be looked up as ::1 first: listened for there too, on the same port, where the system has it.
        val servers = listOf(first) + if (redirectHost == "localhost") listOfNotNull(runCatching {
            HttpServer.create(InetSocketAddress(Inet6Address.getByName("::1"), port), 0)
        }.getOrNull()) else emptyList()
        val redirect = "http://$redirectHost:$port/"
        val attempt = Attempt(servers, ask, done)
        val executor = Executors.newSingleThreadExecutor { Thread(it, "sign-in").apply { isDaemon = true } }
        for (server in servers) {
            server.executor = executor
            server.createContext("/") { ex -> answer(ex, attempt, state, verifier, redirect) }
            server.start()
        }
        current = attempt
        Executors.newSingleThreadScheduledExecutor { Thread(it, "sign-in-timeout").apply { isDaemon = true } }
            .schedule({ attempt.finish(Result.failure(SignInFailed("The sign-in took too long. Try again."))) }, timeout.toMillis(), TimeUnit.MILLISECONDS)
        return page(ask, redirect, state, challenge)
    }

    /** Ends the sign-in under way, if there is one: the provider's answer to it, should it still come, is for no one. */
    @Synchronized
    fun cancel() {
        current?.finish(Result.failure(SignInFailed("The sign-in was cancelled.")))
    }

    private fun answer(ex: HttpExchange, attempt: Attempt, state: String, verifier: String, redirect: String) {
        // The page is sent and its exchange closed before the attempt finishes (and its listener starts to stop).
        val outcome: Result<SignedIn> = ex.use {
            val q = query(ex.requestURI.rawQuery)
            // Not this sign-in's answer (a favicon, another page, a forged request): turned away, still waiting.
            if (ex.requestMethod != "GET" || ex.requestURI.path != "/" || q["state"] != state || attempt.finished) {
                return page(ex, 400, "This isn't a sign-in Mail is waiting for.")
            }
            val result = runCatching {
                q["error"]?.let { throw SignInFailed(if (it == "access_denied") attempt.ask.refused else attempt.ask.saidNo(it)) }
                val code = q["code"] ?: throw SignInFailed("The answer had no sign-in code.")
                // Cancelled while the provider was asked: the page doesn't say it went through.
                exchange(code, verifier, redirect, attempt.ask).also { if (attempt.finished) throw SignInFailed("The sign-in was cancelled.") }
            }
            result.fold(
                { page(ex, 200, attempt.ask.done(it.email)) },
                { page(ex, 400, (it as? SignInFailed)?.message ?: "Mail couldn't finish signing in. Go back to Mail and try again.") },
            )
            result.recoverCatching { throw if (it is SignInFailed) it else SignInFailed("Mail couldn't finish signing in. Try again in a moment.", it) }
        }
        attempt.finish(outcome)
    }

    private fun page(ex: HttpExchange, status: Int, words: String) {
        val escaped = words.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val html = """<!doctype html><meta charset="utf-8"><title>Liberation Mail</title><meta name="viewport" content="width=device-width"><link rel="icon" href="data:,">""" +
            """<body style="font: 16px system-ui, sans-serif; margin: 48px auto; max-width: 32em; padding: 0 16px"><h1 style="font-size: 20px">Liberation Mail</h1><p>$escaped</p>"""
        val bytes = html.toByteArray(StandardCharsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
        ex.responseHeaders.add("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'")
        ex.responseHeaders.add("Cache-Control", "no-store")
        ex.responseHeaders.add("Referrer-Policy", "no-referrer")
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.write(bytes)
    }

    private fun token(bytes: Int) = b64(ByteArray(bytes).also(random::nextBytes))
    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    companion object {
        fun form(vararg pairs: Pair<String, String>) = pairs.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, StandardCharsets.UTF_8)}" }

        fun query(raw: String?): Map<String, String> = raw.orEmpty().split('&').filter { '=' in it }.associate {
            val (k, v) = it.split('=', limit = 2)
            URLDecoder.decode(k, StandardCharsets.UTF_8) to URLDecoder.decode(v, StandardCharsets.UTF_8)
        }
    }
}

private inline fun <T> HttpExchange.use(block: () -> T): T = try {
    block()
} finally {
    close()
}

/**
 * The first of [files] that holds a client [load] can read, or null (no sign-in, as without a client file). A file that is there
 * but can't be read is logged as passed over (by its error's class alone: a parser's message can quote the file), and
 * when none is left, that signing in is off. Logs which file is used, never what is in it. [what] names the provider.
 */
fun <T> findClient(files: List<Path>, what: String, load: (Path) -> T, log: (String) -> Unit = ::println): T? {
    var unreadable = false
    for (file in files) {
        if (!Files.isRegularFile(file)) continue
        val client = try {
            load(file)
        } catch (e: Exception) {
            unreadable = true
            log("Can't read Mail's $what client file $file (${e.javaClass.simpleName}): passed over")
            continue
        }
        log("Signing in to $what with the OAuth client in $file")
        return client
    }
    if (unreadable) log("No readable $what client file: signing in is off until one is replaced")
    return null
}
