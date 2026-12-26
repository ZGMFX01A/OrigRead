package me.ash.reader.infrastructure.sync.core

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/** 一次网络快照同时用于路由选择和诊断，避免跨两次系统枚举拼接出不存在的网络状态。 */
internal class LanNetworks(manager: ConnectivityManager?) {
    private class Link(val network: Network, val caps: NetworkCapabilities, val properties: LinkProperties?) {
        val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val ethernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val addresses = properties?.linkAddresses.orEmpty()

        /** IPv6 链路本地地址的区域可以是接口名称或数字 scope id。 */
        fun matchesZone(zone: String): Boolean = addresses.any { link ->
            val address = link.address as? Inet6Address ?: return@any false
            address.isLinkLocalAddress && (zone.isBlank() || properties?.interfaceName == zone ||
                (address.scopeId > 0 && address.scopeId.toString() == zone))
        }
    }

    private val active = manager?.activeNetwork
    private val links = manager?.allNetworks.orEmpty().mapNotNull { network ->
        val caps = manager?.getNetworkCapabilities(network) ?: return@mapNotNull null
        Link(network, caps, manager.getLinkProperties(network))
    }
    private val current = links.firstOrNull { it.network == active }
    private val vpn = links.any { it.vpn }
    private val lan = links.filter { !it.vpn && (it.wifi || it.ethernet) }
        .sortedWith(compareByDescending<Link> { it.ethernet }
            .thenBy { it.properties?.interfaceName.orEmpty() }.thenBy { it.network.toString() })
    private val selected = lan.firstOrNull { it.network == active } ?: lan.firstOrNull()
    val primary: Network? get() = selected?.network

    /** IPv4 同子网和 IPv6 链路本地地址按接口选路，其余目标使用当前首选局域网。 */
    fun networkFor(host: String): Network? {
        val normalized = host.trim().removePrefix("[").removeSuffix("]").replace("%25", "%")
        val literal = normalized.substringBefore('%')
        if (!IPV4_LITERAL.matches(literal) && ':' !in literal) return primary
        val address = InetAddress.getByName(literal)
        val match = when {
            address is Inet4Address -> lan.firstOrNull { link ->
                link.addresses.any { local ->
                    local.address is Inet4Address && sameIpv4Subnet(local.address, address, local.prefixLength)
                }
            }
            address is Inet6Address && address.isLinkLocalAddress ->
                lan.firstOrNull { it.matchesZone(normalized.substringAfter('%', "")) }
            else -> null
        }
        return match?.network ?: primary
    }

    /** 仅匹配前缀长度内的网络位，允许零位和非整字节前缀。 */
    private fun sameIpv4Subnet(local: InetAddress, remote: Inet4Address, prefixLength: Int): Boolean {
        val left = local.address
        val right = remote.address
        var bits = prefixLength
        for (index in left.indices) {
            if (bits == 0) return true
            val take = minOf(Byte.SIZE_BITS, bits)
            val shift = Byte.SIZE_BITS - take
            if ((left[index].toInt() shr shift) != (right[index].toInt() shr shift)) return false
            bits -= take
        }
        return true
    }

    /** 聚合所有局域网地址用于展示，实际首选网络和网络句柄用于判定换网。 */
    fun diagnostics(permitted: Boolean): LanNetworkDiagnostics {
        val addresses = lan.flatMap { it.addresses }.map { it.address }.filterNot { it.isLoopbackAddress }
        val ipv4 = addresses.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }.distinct().sorted()
        val ipv6 = addresses.filterIsInstance<Inet6Address>().mapNotNull { it.hostAddress }.distinct().sorted()
        val hasAddress = ipv4.isNotEmpty() || ipv6.isNotEmpty()
        return LanNetworkDiagnostics(
            hasLocalNetworkPermission = permitted,
            networkType = networkType(),
            isWifiOrEthernet = selected != null,
            isVpnActive = vpn,
            isLocalNetworkAvailable = permitted && selected != null && hasAddress,
            ipv4Addresses = ipv4,
            ipv6Addresses = ipv6,
            selectedInterface = selected?.properties?.interfaceName,
            diagnosticMessage = diagnosticMessage(permitted, hasAddress),
            networkHandles = (listOfNotNull(primary) + lan.map { it.network }).distinct().map { it.networkHandle },
        )
    }

    /** 局域网传输优先于其他默认网络类型，VPN 状态另行展示。 */
    private fun networkType(): String = when {
        selected?.wifi == true -> "WIFI"
        selected?.ethernet == true -> "ETHERNET"
        current?.caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "CELLULAR"
        vpn -> "VPN"
        current != null -> "OTHER"
        else -> "NONE"
    }

    /** 依次提示权限、链路、地址和 VPN 路由问题。 */
    private fun diagnosticMessage(permitted: Boolean, hasAddress: Boolean): String? = when {
        !permitted -> "Local network permission (ACCESS_LOCAL_NETWORK) is denied"
        selected == null && !vpn -> "Not connected to Wi-Fi or Ethernet. LAN sync is unavailable"
        !hasAddress -> "No valid local network address found"
        vpn -> "VPN is active; multicast mDNS discovery may be isolated by VPN routing"
        else -> null
    }

    private companion object {
        /** 仅解析地址字面量，主机名交给选定网络的 DNS。 */
        val IPV4_LITERAL = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")
    }
}
