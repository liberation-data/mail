package org.liberationdata.mail.net

import java.net.InetAddress
import java.net.UnknownHostException
import java.net.spi.InetAddressResolver
import java.net.spi.InetAddressResolverProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.stream.Stream

/**
 * No test reaches another computer (#323): not Google, Microsoft or a mail server, even with made-up data. This looks up
 * localhost and nothing else, for the whole test JVM (found through META-INF/services), so no test has anything to
 * remember and no client is missed, those told to use no proxy among them. Any other name is unknown, as with no network.
 *
 * Mail reaches every provider by name. What it can't refuse is an address given as numbers, which needs no looking up:
 * the DNS lookups of sender pictures go to one, so they refuse by themselves in tests (SystemTxtResolver).
 */
class ThisComputerOnly : InetAddressResolverProvider() {
    override fun name() = "this computer only"

    override fun get(configuration: Configuration): InetAddressResolver {
        val system = configuration.builtinResolver()
        return object : InetAddressResolver {
            override fun lookupByName(host: String, policy: InetAddressResolver.LookupPolicy): Stream<InetAddress> =
                if (host.equals("localhost", ignoreCase = true)) system.lookupByName(host, policy)
                else {
                    refused += host
                    throw UnknownHostException("$host: tests don't leave this computer (#323)")
                }

            override fun lookupByAddress(address: ByteArray): String =
                if (InetAddress.getByAddress(address).isLoopbackAddress) system.lookupByAddress(address)
                else {
                    val number = InetAddress.getByAddress(address).hostAddress
                    refused += number
                    throw UnknownHostException("$number: tests don't leave this computer (#323)")
                }
        }
    }

    companion object {
        /** The names (and numbers whose name was asked for) refused, as asked for: many a client says only that it couldn't connect. */
        val refused: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }
}
