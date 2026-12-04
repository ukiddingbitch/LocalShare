package dev.localshare.core

import java.net.InetAddress
import java.net.NetworkInterface

/** Conservative advertisement/binding: physical LAN/hotspot interfaces and private IPv4/ULA IPv6 only. */
object NetworkPolicy {
    fun localAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { network ->
            val name=network.name.lowercase()
            val display=network.displayName.orEmpty().lowercase()
            network.isUp && !network.isLoopback && !network.isVirtual &&
                listOf("wlan","wifi","wireless","swlan","ap","softap","eth","en","usb","rndis","br").any(name::startsWith) &&
                listOf("vpn","wireguard","tailscale","zerotier","vmware","hyper-v","virtual","docker","wsl","bluetooth").none { display.contains(it) }
        }.flatMap { it.inetAddresses.toList() }.filter { address ->
            address.isSiteLocalAddress || (address.address.size==16 && (address.address[0].toInt() and 0xfe)==0xfc)
        }.mapNotNull { it.hostAddress?.substringBefore('%') }.distinct().sortedWith(compareBy<String> { it.contains(':') }.thenBy { it })
    }.getOrDefault(emptyList())
    fun host(address: String) = if(address.contains(':')) "[$address]" else address
    fun url(address: String, port: Int, scheme: String="http") = "$scheme://${host(address)}:$port"
    fun matchesBind(address: String, current: List<String>) = address in current
}
