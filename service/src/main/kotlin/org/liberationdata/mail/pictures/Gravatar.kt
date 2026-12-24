package org.liberationdata.mail.pictures

import org.liberationdata.mail.store.MailStore
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.time.Duration
import java.util.Locale
import javax.net.ssl.SSLSocketFactory

/**
 * The picture a person chose for their address at Gravatar (https://docs.gravatar.com/sdk/images/), rated for
 * everyone. Asked by the address's SHA-256, as Gravatar has it, which hides an address only from those who don't
 * already know it. Fetched as a mark certificate is ([PinnedGet]): no cookies, nothing that names Mail or its user.
 */
class Gravatar(
    addresses: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    connect: (InetSocketAddress, Int) -> Socket = PinnedGet.DIRECT,
    tls: SSLSocketFactory = PinnedGet.SYSTEM_TLS,
) : PictureSource {
    private val get = PinnedGet(
        accept = "image/jpeg, image/png, image/webp, image/gif", MAX_BYTES, Duration.ofSeconds(5), addresses, connect, tls, known = true,
        redirect = { _, to -> itsOwn(to) },
    )

    override val name = NAME
    override fun keyOf(sender: MailStore.Sender) = sender.email.trim().lowercase(Locale.ROOT)
    override fun fetch(key: String): Fetched = get.get(url(key))

    companion object {
        const val NAME = "gravatar"
        private const val HOST = "gravatar.com"
        private const val MAX_BYTES = 256 * 1024

        /** [to], if it is Gravatar's own: nobody else is told an address's hash. */
        internal fun itsOwn(to: URI): URI? = Bimi.httpsUrl(to.toString())?.takeIf { it.host == HOST || it.host.endsWith(".$HOST") }

        /** `d=404`: none, rather than a picture made up for the address. */
        internal fun url(key: String) = URI("https://$HOST/avatar/${SenderPictures.hash(key.toByteArray())}?s=${WebPictures.SIZE}&d=404&r=g")
    }
}
