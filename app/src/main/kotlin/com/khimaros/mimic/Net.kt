package com.khimaros.mimic

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

// helpers for choosing the http/mcp bind interface. the surfaces bind loopback by
// default; the user may instead pick an address on a vpn tunnel (meant for
// tailscale) to reach the device from another machine. nothing else (lan, cellular,
// all interfaces) is allowed.
//
// this is not proof of tailscale: its range, 100.64.0.0/10, is shared cgnat space
// that mobile carriers and other vpns use too, and android does not tell an app
// which vpn owns a tunnel. the interface name rules out carrier interfaces; it
// cannot tell tailscale from another vpn, so nothing here or in the ui claims it.
object Net {
    const val LOOPBACK = "127.0.0.1"

    private const val CGNAT_OCTET_1 = 100
    private val CGNAT_OCTET_2 = 64..127

    // android names every VpnService interface tunN (the tailscale app's included);
    // tailscaleN is what tailscaled uses by default outside the app, e.g. on a
    // rooted device. cellular (rmnet*, ccmni*, ...) and wifi names do not match, and
    // an unknown name is refused.
    private val TUNNEL_NAME = Regex("(tun|tailscale)[0-9]+")

    // whether an address may be saved as the bind choice: loopback, or an ipv4
    // literal in 100.64.0.0/10. strict on form (four plain decimal octets), so a
    // hostname, or a spelling the resolver could read as some other address, is
    // refused. it says nothing about the interface: a saved address has to survive
    // the vpn being down. isBindAllowed decides whether a socket may open.
    fun isBindCandidate(addr: String): Boolean {
        if (addr == LOOPBACK) return true
        val octets = addr.split('.').map { part ->
            part.toIntOrNull()?.takeIf { it in 0..255 && it.toString() == part } ?: return false
        }
        return octets.size == 4 && octets[0] == CGNAT_OCTET_1 && octets[1] in CGNAT_OCTET_2
    }

    fun candidateOrLoopback(addr: String?): String =
        if (addr != null && isBindCandidate(addr)) addr else LOOPBACK

    // the bind allowlist, checked against the live interfaces: loopback, or a
    // candidate that is on a vpn tunnel, and on nothing else, right now. the answer
    // goes stale as interfaces change, so HostService keeps asking.
    fun isBindAllowed(addr: String): Boolean =
        addr == LOOPBACK || tunnelAddresses().any { it.first == addr }

    // candidate addresses on interfaces that are up and named like a vpn tunnel,
    // paired with the interface name. an address that any other interface also has,
    // up or down, is left out: a socket binds an address, not an interface, so it
    // would be reachable there too. empty if the interfaces cannot be read, so that
    // failure also means loopback only.
    fun tunnelAddresses(): List<Pair<String, String>> = try {
        val (tunnel, other) = Collections.list(NetworkInterface.getNetworkInterfaces())
            .flatMap { ni ->
                Collections.list(ni.inetAddresses)
                    .filterIsInstance<Inet4Address>()
                    .map { (it.hostAddress ?: "") to ni }
            }
            .partition { (_, ni) -> !ni.isLoopback && TUNNEL_NAME.matches(ni.name) }
        val elsewhere = other.map { it.first }.toSet()
        tunnel
            .filter { (ip, ni) -> ni.isUp && isBindCandidate(ip) && ip !in elsewhere }
            .map { (ip, ni) -> ip to ni.name }
    } catch (_: Exception) {
        emptyList()
    }

    fun isLoopback(bind: String): Boolean = bind == LOOPBACK
}
