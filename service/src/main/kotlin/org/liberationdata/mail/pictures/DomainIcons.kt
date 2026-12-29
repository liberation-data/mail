package org.liberationdata.mail.pictures

import org.liberationdata.mail.store.Drawn
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Thumbnailer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.time.Duration
import javax.net.ssl.SSLSocketFactory

/**
 * The icon of the website at a sender's domain, as DuckDuckGo keeps them for its search results. Asked of it rather
 * than of the site, which would learn that its mail arrived, much as from a picture in the message.
 *
 * The address is one DuckDuckGo's own pages use, not a service it documents or promises: it may change or go, and then
 * senders have their initials. That is why it is behind [PictureSource], for another to take its place.
 *
 * An icon says no more than whose domain it is: nobody has checked it, as a verified logo is, so it is drawn small in a
 * plain circle ([icon]). Mail's providers have none: a friend's address there isn't the company's.
 */
class DomainIcons(
    addresses: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    connect: (InetSocketAddress, Int) -> Socket = PinnedGet.DIRECT,
    tls: SSLSocketFactory = PinnedGet.SYSTEM_TLS,
    private val orgDomains: OrgDomains = OrgDomains(),
) : PictureSource {
    private val get = PinnedGet(
        accept = "image/x-icon, image/png, image/*", MAX_BYTES, Duration.ofSeconds(3), addresses, connect, tls, known = true,
        redirect = { _, to -> itsOwn(to) },
    )

    override val name = NAME
    override val icon = true

    /** The organisation's domain, so mail from `news.shop.example` has the icon of `shop.example`, and it is asked for once. */
    override fun keyOf(sender: MailStore.Sender): String? {
        val domain = orgDomains.of(sender.domain) ?: sender.domain
        return domain.takeIf { DOMAIN.matches(it) && it.length <= 253 && !isMailProvider(it) }
    }

    override fun fetch(key: String): Fetched = get.get(url(key))
    override fun draw(bytes: ByteArray): Drawn<ByteArray> = Thumbnailer.icon(bytes, SIZE)

    companion object {
        const val NAME = "duckduckgo"
        private const val HOST = "icons.duckduckgo.com"
        private const val MAX_BYTES = 256 * 1024

        /** px: an icon is drawn at six tenths of the circle ([WebPictures.SIZE]). */
        private const val SIZE = 80
        private val DOMAIN = Regex("[a-z0-9-]+(\\.[a-z0-9-]+)+")

        /** [to], if it is the same host: nobody else is told a domain. */
        internal fun itsOwn(to: URI): URI? = Bimi.httpsUrl(to.toString())?.takeIf { it.host == HOST }

        internal fun url(key: String) = URI("https://$HOST/ip3/$key.ico")

        /** Whether anyone may have an address at [domain]. */
        internal fun isMailProvider(domain: String) = domain in PROVIDERS || PROVIDERS_ANYWHERE.any { domain.startsWith("$it.") }

        /** Those with a domain in many countries, by its first label. */
        private val PROVIDERS_ANYWHERE = setOf("yahoo", "hotmail", "outlook", "live", "gmx", "yandex", "rediffmail")
        private val PROVIDERS = setOf(
            "gmail.com", "googlemail.com", "msn.com", "passport.com", "ymail.com", "rocketmail.com", "aol.com", "aim.com", "icloud.com", "me.com", "mac.com",
            "proton.me", "protonmail.com", "protonmail.ch", "pm.me", "tuta.com", "tuta.io", "tutanota.com", "tutanota.de", "tutamail.com", "keemail.me",
            "fastmail.com", "fastmail.fm", "hey.com", "zoho.com", "zohomail.com", "zohomail.eu", "zohomail.in", "mail.com", "email.com", "hushmail.com", "posteo.de", "posteo.net", "mailbox.org", "runbox.com", "disroot.org", "riseup.net",
            "web.de", "freenet.de", "t-online.de", "arcor.de", "orange.fr", "wanadoo.fr", "free.fr", "laposte.net", "sfr.fr", "libero.it", "virgilio.it", "tiscali.it", "tin.it",
            "terra.com.br", "uol.com.br", "bol.com.br", "seznam.cz", "email.cz", "centrum.cz", "wp.pl", "o2.pl", "onet.pl", "interia.pl", "ziggo.nl", "telenet.be", "bluewin.ch",
            "mail.ru", "bk.ru", "inbox.ru", "list.ru", "internet.ru", "ya.ru", "rambler.ru", "ukr.net", "qq.com", "foxmail.com", "163.com", "126.com", "yeah.net", "sina.com", "sina.cn", "sohu.com", "139.com", "189.cn", "naver.com", "hanmail.net", "daum.net", "kakao.com", "nate.com",
            "comcast.net", "verizon.net", "att.net", "sbcglobal.net", "bellsouth.net", "cox.net", "charter.net", "earthlink.net", "juno.com", "shaw.ca", "rogers.com", "sympatico.ca", "telus.net",
            "btinternet.com", "talktalk.net", "sky.com", "virginmedia.com", "ntlworld.com", "blueyonder.co.uk", "bigpond.com", "bigpond.net.au", "optusnet.com.au", "iinet.net.au", "xtra.co.nz", "duck.com",
            // Anyone's too, though not mailboxes: Microsoft 365's own names for its customers, groups, and Apple's hidden addresses.
            "onmicrosoft.com", "googlegroups.com", "appleid.com",
        )
    }
}
