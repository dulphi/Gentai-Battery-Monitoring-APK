package com.gentai.monitor

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

object Net {
    /** Tailscale hands out 100.64.0.0/10 (IPv4) and fd7a:115c:a1e0::/48 (IPv6). */
    fun isTailscale(a: InetAddress): Boolean {
        val b = a.address
        return when (a) {
            is Inet4Address -> (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 0x40
            is Inet6Address -> b.size == 16 &&
                (b[0].toInt() and 0xFF) == 0xFD && (b[1].toInt() and 0xFF) == 0x7A &&
                (b[2].toInt() and 0xFF) == 0x11 && (b[3].toInt() and 0xFF) == 0x5C &&
                (b[4].toInt() and 0xFF) == 0xA1 && (b[5].toInt() and 0xFF) == 0xE0
            else -> false
        }
    }

    /** Private LAN ranges: 10/8, 172.16/12, 192.168/16, link-local, IPv6 unique-local (fc00::/7). */
    fun isPrivate(a: InetAddress): Boolean =
        a.isSiteLocalAddress || a.isLinkLocalAddress ||
            (a is Inet6Address && (a.address[0].toInt() and 0xFE) == 0xFC)

    /** This phone's Tailscale IPv4 address(es), if Tailscale is connected. */
    fun tailscaleAddresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .flatMap { it.inetAddresses.toList() }
            .filter { it is Inet4Address && isTailscale(it) }
            .mapNotNull { it.hostAddress }
    } catch (_: Exception) {
        emptyList()
    }
}
