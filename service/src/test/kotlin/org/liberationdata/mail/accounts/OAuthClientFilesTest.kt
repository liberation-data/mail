package org.liberationdata.mail.accounts

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which OAuth client signs in (#40): made-up clients in a temp home, never the real ~/.config/mail. */
class OAuthClientFilesTest {
    private val dir: Path = Files.createTempDirectory("mail-oauth-client")
    private val home: Path = dir.resolve("home").createDirectories()
    private val own: Path = home.resolve(".config/mail/client_secret.json")
    private val bundled: Path = dir.resolve("resources/service/oauth-client.json")
    private val chosen: Path = dir.resolve("chosen.json")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    private fun client(file: Path, id: String) {
        file.parent.createDirectories()
        file.writeText("""{"installed":{"client_id":"$id.apps.googleusercontent.com","client_secret":"made-up-$id-secret"}}""")
    }

    private fun env(vararg pairs: Pair<String, String>): (String) -> String? = mapOf(*pairs)::get

    private fun found(env: (String) -> String?, log: MutableList<String> = mutableListOf()) =
        findOAuthClient(oauthClientFiles(env, home)) { log += it }?.clientId?.substringBefore('.')

    @Test
    fun `MAIL_OAUTH_CLIENT is the one file looked at when set`() {
        client(chosen, "chosen")
        client(own, "own")
        client(bundled, "bundled")
        assertEquals(listOf(chosen), oauthClientFiles(env("MAIL_OAUTH_CLIENT" to chosen.toString(), "MAIL_BUNDLED_OAUTH_CLIENT" to bundled.toString()), home))
        assertEquals("chosen", found(env("MAIL_OAUTH_CLIENT" to chosen.toString(), "MAIL_BUNDLED_OAUTH_CLIENT" to bundled.toString())))
        // Set to a file that isn't there (the end-to-end tests' temp path): no client, not the person's or the bundled one.
        assertNull(found(env("MAIL_OAUTH_CLIENT" to dir.resolve("none.json").toString(), "MAIL_BUNDLED_OAUTH_CLIENT" to bundled.toString())))
    }

    @Test
    fun `a person's own client wins over the bundled one`() {
        client(own, "own")
        client(bundled, "bundled")
        assertEquals(listOf(own, bundled), oauthClientFiles(env("MAIL_BUNDLED_OAUTH_CLIENT" to bundled.toString()), home))
        assertEquals("own", found(env("MAIL_BUNDLED_OAUTH_CLIENT" to bundled.toString())))
    }

    @Test
    fun `with another home folder, a person's own client in the account's own is found after that one's, before the bundled (#646)`() {
        val account = dir.resolve("account")
        val there = account.resolve(".config/mail/client_secret.json")
        val bundle = env("MAIL_BUNDLED_OAUTH_CLIENT" to bundled.toString())
        fun found() = findOAuthClient(oauthClientFiles(bundle, home, account)) {}?.clientId?.substringBefore('.')
        client(bundled, "bundled")
        client(there, "there")
        assertEquals(listOf(own, there, bundled), oauthClientFiles(bundle, home, account))
        assertEquals("there", found())
        client(own, "own")
        assertEquals("own", found())
        assertEquals(listOf(chosen), oauthClientFiles(env("MAIL_OAUTH_CLIENT" to chosen.toString()), home, account))
    }

    @Test
    fun `the bundled client signs in when the person has none`() {
        client(bundled, "bundled")
        val log = mutableListOf<String>()
        assertEquals("bundled", found(env("MAIL_BUNDLED_OAUTH_CLIENT" to bundled.toString()), log))
        assertEquals(listOf("Signing in to Google with the OAuth client in $bundled"), log)
        assertFalse(log.any { "secret" in it }, "the client's secret is never logged")
    }

    @Test
    fun `a damaged own client is passed over for the bundled one, without quoting either`() {
        own.parent.createDirectories()
        own.writeText("{\"installed\": {\"client_secret\": made-up-own-secret}}")
        client(bundled, "bundled")
        val log = mutableListOf<String>()
        assertEquals("bundled", found(env("MAIL_BUNDLED_OAUTH_CLIENT" to bundled.toString()), log))
        assertTrue(log.first().startsWith("Can't read Mail's Google client file $own"))
        // Says it was passed over, not that signing in is off: the bundled client signs in.
        assertTrue("passed over" in log.first(), log.first())
        assertFalse(log.any { "signing in is off" in it }, log.toString())
        assertEquals("Signing in to Google with the OAuth client in $bundled", log.last())
        assertFalse(log.any { "made-up" in it })
    }

    @Test
    fun `with every client there damaged, the log says signing in is off`() {
        own.parent.createDirectories()
        own.writeText("not json")
        bundled.parent.createDirectories()
        bundled.writeText("not json either")
        val log = mutableListOf<String>()
        assertNull(found(env("MAIL_BUNDLED_OAUTH_CLIENT" to bundled.toString()), log))
        assertEquals(3, log.size, log.toString())
        assertTrue("signing in is off" in log.last(), log.last())
    }

    @Test
    fun `no client anywhere means no sign-in`() {
        assertEquals(listOf(own), oauthClientFiles(env(), home))
        assertNull(found(env()))
        assertNull(found(env("MAIL_BUNDLED_OAUTH_CLIENT" to bundled.toString())))
        // An empty variable is as good as none.
        assertEquals(listOf(own), oauthClientFiles(env("MAIL_OAUTH_CLIENT" to "", "MAIL_BUNDLED_OAUTH_CLIENT" to ""), home))
    }
}
