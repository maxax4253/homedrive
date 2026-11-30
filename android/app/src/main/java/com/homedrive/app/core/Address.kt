package com.homedrive.app.core

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

class AddressException(message: String) : Exception(message)

/**
 * Turns what someone typed into a HomeDrive address:
 * "homedrive.tail1234.ts.net" -> "https://homedrive.tail1234.ts.net".
 * Plain http is only allowed to this device or a home network address (a
 * connection to a server elsewhere must be encrypted). Same rules as the
 * Windows and Linux app.
 */
object Address {
    fun clean(typed: String): String {
        var s = typed.trim()
        if (s.isEmpty()) throw AddressException("Type your HomeDrive's address.")
        if (!s.contains("://")) {
            val host = s.substringBefore('/').let { h -> if (h.startsWith("[")) h else h.substringBefore(':') }
            s = if (host == "localhost" || isIpLiteral(host)) "http://$s" else "https://$s"
        }
        val uri = try {
            URI(s)
        } catch (e: Exception) {
            throw AddressException(BAD)
        }
        val scheme = uri.scheme?.lowercase()
        val host = uri.host
        if ((scheme != "http" && scheme != "https") || host.isNullOrEmpty() || uri.userInfo != null) throw AddressException(BAD)
        if (scheme == "http" && !localHost(host)) throw AddressException("Use the https:// address of your HomeDrive.")
        val port = if (uri.port > 0) ":${uri.port}" else ""
        val path = (uri.rawPath ?: "").trimEnd('/')
        return "$scheme://${if (host.contains(':') && !host.startsWith("[")) "[$host]" else host}$port$path"
    }

    private const val BAD = "That doesn't look like a HomeDrive address. It looks like https://homedrive.….ts.net"

    private fun isIpLiteral(h: String): Boolean {
        if (h.startsWith("[")) return true
        return h.isNotEmpty() && (h.all { it.isDigit() || it == '.' } && h.count { it == '.' } == 3)
    }

    /** This device or a private (home network) address. */
    fun localHost(host: String): Boolean {
        val h = host.removePrefix("[").removeSuffix("]")
        if (h == "localhost") return true
        if (!(h.contains(':') || (h.all { it.isDigit() || it == '.' } && h.count { it == '.' } == 3))) return false
        val ip = try {
            InetAddress.getByName(h) // an IP literal: no lookup happens
        } catch (e: Exception) {
            return false
        }
        return when (ip) {
            is Inet4Address -> ip.isLoopbackAddress || ip.isSiteLocalAddress
            is Inet6Address -> ip.isLoopbackAddress || (ip.address[0].toInt() and 0xfe) == 0xfc
            else -> false
        }
    }
}
