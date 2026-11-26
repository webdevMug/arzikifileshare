package com.arziki.fileshare

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections

object Net {
    private fun rank(name: String): Int {
        val n = name.lowercase()
        return when {
            n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("eth") -> 0
            else -> 1
        }
    }

    /** Private IPv4 addresses of this phone, WiFi / hotspot first. */
    fun localIps(): List<String> {
        val found = ArrayList<Pair<Int, String>>()
        try {
            val all = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (ni in Collections.list(all)) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in Collections.list(ni.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress
                        if (ip != null) found.add(Pair(rank(ni.name), ip))
                    }
                }
            }
        } catch (e: Exception) {
            // ignore
        }
        return found.sortedBy { it.first }.map { it.second }.distinct()
    }

    fun broadcastAddresses(): List<InetAddress> {
        val out = ArrayList<InetAddress>()
        try {
            out.add(InetAddress.getByName("255.255.255.255"))
            val all = NetworkInterface.getNetworkInterfaces() ?: return out
            for (ni in Collections.list(all)) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val b = ia.broadcast
                    if (b != null && !out.contains(b)) out.add(b)
                }
            }
        } catch (e: Exception) {
            // ignore
        }
        return out
    }
}
