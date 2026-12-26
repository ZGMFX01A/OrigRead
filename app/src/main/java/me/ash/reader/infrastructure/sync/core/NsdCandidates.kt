package me.ash.reader.infrastructure.sync.core

import android.net.Network
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.ext.SdkExtensions

/** 系统发现回调和协程解析结果在同一张服务表交接，按服务而非临时设备 ID 移除。 */
internal class NsdCandidates(private val networkOf: (NsdServiceInfo) -> Network? = ::serviceNetwork) {
    private data class Instance(val network: Network?, val name: String)
    private class Service(val info: NsdServiceInfo, var peer: AndroidSyncDiscoveredPeer? = null)
    private val services = mutableMapOf<Instance, Service>()

    /** 只发现一种 DNS-SD 服务，实例名在所属网络内才唯一。 */
    private fun instance(info: NsdServiceInfo) = Instance(networkOf(info), info.serviceName.orEmpty())

    /** 再次出现视为新一代地址，旧解析即使优先级更高也不能继续供连接使用。 */
    @Synchronized
    fun found(info: NsdServiceInfo) {
        services[instance(info)] = Service(info)
    }

    @Synchronized
    fun lost(info: NsdServiceInfo) {
        services.remove(instance(info))
    }

    @Synchronized
    fun present(info: NsdServiceInfo): Boolean = services[instance(info)]?.info === info

    /** 解析期间已经消失或重新出现的服务，不接收旧事件的地址。 */
    @Synchronized
    fun resolved(origin: NsdServiceInfo, info: NsdServiceInfo) {
        val current = services[instance(origin)] ?: return
        if (current.info === origin) current.peer = candidate(info)
    }

    /** 对端可能同时广播多个服务，优先 IPv4，其次主机名、普通 IPv6、链路本地 IPv6。 */
    @Synchronized
    fun peers(): List<AndroidSyncDiscoveredPeer> = services.values.mapNotNull { it.peer }
        .sortedWith(hostOrder)
        .distinctBy { it.endpointId }
        .sortedBy { it.endpointId }

    /** TXT 字段只作为候选展示及地址线索，身份和授权由后续挑战核验。 */
    private fun candidate(info: NsdServiceInfo): AndroidSyncDiscoveredPeer? {
        val host = info.host?.hostAddress ?: info.host?.hostName
        if (host.isNullOrBlank() || info.port !in LAN_PORT_RANGE) return null
        val attributes = info.attributes.mapValues { (_, value) -> value.toString(Charsets.UTF_8) }
        val id = attributes["deviceId"] ?: info.serviceName
        return AndroidSyncDiscoveredPeer(
            endpointId = "nsd:$id", deviceId = id, displayName = attributes["name"] ?: info.serviceName,
            host = host, port = info.port, tls = attributes["tls"] == "1",
            syncSpaceIds = attributes["space"]?.split(',')?.filter(String::isNotBlank).orEmpty(),
            fingerprint = attributes["fingerprint"],
        )
    }

    /** 地址首选顺序沿用既有扫描行为。 */
    private enum class Route { IPV4, NAME, IPV6, LINK_LOCAL }

    /** IPv6 区域标识不参与地址类型判断。 */
    private fun rank(host: String): Route {
        val literal = host.substringBefore('%')
        return when {
            IPV4_LITERAL.matches(literal) -> Route.IPV4
            ':' !in host -> Route.NAME
            literal.startsWith("fe80:", ignoreCase = true) -> Route.LINK_LOCAL
            else -> Route.IPV6
        }
    }

    private val hostOrder = compareBy<AndroidSyncDiscoveredPeer> { rank(it.host) }.thenBy { it.host }

    private companion object {
        /** 判断 IPv4 字面量，避免为候选排序发起 DNS 查询。 */
        val IPV4_LITERAL = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")
    }
}

/** Android 13 及对应 SDK 扩展开始提供发现事件所属的网络。 */
private const val NSD_NETWORK_EXTENSION = 3

/** 不返回网络的旧系统仅有实例名，不可借用当前默认网络猜测事件来源。 */
private fun serviceNetwork(info: NsdServiceInfo): Network? {
    val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ||
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= NSD_NETWORK_EXTENSION)
    return if (supported) info.network else null
}
