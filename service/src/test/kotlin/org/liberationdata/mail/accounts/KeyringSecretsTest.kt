package org.liberationdata.mail.accounts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The real system keyring, only when asked (MAIL_KEYRING_TEST=1): a dummy entry under a test service name, written,
 * read and deleted. Off by default, as CI has no keyring and a developer's keyring isn't the tests' to touch.
 */
class KeyringSecretsTest {
    @Test
    fun `the system keyring keeps, gives back and forgets an entry`() {
        if (System.getenv("MAIL_KEYRING_TEST") != "1") return
        val secrets = KeyringSecrets("Liberation Data Mail (test)")
        val name = "keyring-test@example.org"
        try {
            assertNull(secrets.get(name))
            secrets.put(name, "dummy-value")
            assertEquals("dummy-value", secrets.get(name))
        } finally {
            secrets.delete(name)
        }
        assertNull(secrets.get(name))
    }
}
