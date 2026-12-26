package com.khimaros.mimic

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

// helpers for choosing the http/mcp bind interface. the surfaces bind loopback by
// default; the user may instead pick a tailscale address to reach the device from
// another machine on the tailnet. nothing else (lan, all interfaces) is allowed.
object Net {
    const val LOOPBACK = "127.0.0.1"

    // tailscale assigns device addresses from the cgnat range 100.64.0.0/10.
    private const val CGNAT_OCTET_1 = 100
    private val CGNAT_OCTET_2 = 64..127

    // the bind allowlist: loopback, or an ipv4 literal in 100.64.0.0/10. strict on
    // form (four plain decimal octets), so a hostname, or a spelling the resolver
    // could read as some other address, is refused.
    fun isBindAllowed(addr: String): Boolean {
        if (addr == LOOPBACK) return true
        val octets = addr.split('.').map { part ->
            part.toIntOrNull()?.takeIf { it in 0..255 && it.toString() == part } ?: return false
        }
        return octets.size == 4 && octets[0] == CGNAT_OCTET_1 && octets[1] in CGNAT_OCTET_2
    }

    fun allowedOrLoopback(addr: String?): String =
        if (addr != null && isBindAllowed(addr)) addr else LOOPBACK

    // up, non-loopback ipv4 addresses on the allowlist, paired with their interface
    // name. mobile carriers use the same range, so the ui shows the name to tell the
    // tailscale interface from a cellular one.
    fun tailscaleAddresses(): List<Pair<String, String>> = try {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback }
            .flatMap { ni ->
                Collections.list(ni.inetAddresses)
                    .filterIsInstance<Inet4Address>()
                    .map { (it.hostAddress ?: "") to ni.name }
            }
            .filter { isBindAllowed(it.first) }
    } catch (_: Exception) {
        emptyList()
    }

    fun isLoopback(bind: String): Boolean = bind == LOOPBACK
}
