package com.sonarpresence.recorder

import java.net.Inet4Address
import java.net.NetworkInterface

object NetUtil {
    /** The phone's IPv4 addresses on Wi-Fi, hotspot or Ethernet (private addresses first). */
    fun lanAddresses(): List<String> {
        val out = mutableListOf<Pair<Int, String>>()
        runCatching {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                val name = nif.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("dummy") || name.startsWith("tun")) continue
                for (a in nif.inetAddresses) {
                    if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) {
                        val rank = when {
                            name.startsWith("wlan") -> 0
                            name.startsWith("ap") || name.startsWith("swlan") -> 1
                            a.isSiteLocalAddress -> 2
                            else -> 3
                        }
                        out += rank to a.hostAddress!!
                    }
                }
            }
        }
        return out.sortedBy { it.first }.map { it.second }.distinct()
    }

    fun urls(port: Int): List<String> = lanAddresses().map { if (port == 80) "http://$it" else "http://$it:$port" }
}
