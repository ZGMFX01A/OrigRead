package me.ash.reader.infrastructure.sync.core

/** 第一份绑定继续沿用原键，保留已有端点、队列、历史及游标。 */
private const val LEGACY_LAN = "lan:"
/** 仅同设备跨空间冲突时使用独立命名空间，不与旧设备 ID 中的冒号混淆。 */
private const val SCOPED_LAN = "lan-space:"

/** 两端使用 UTF-16 单元长度，避免一个空间名是另一空间名前缀时解析错位。 */
private fun scopedPrefix(space: String): String = "$SCOPED_LAN${space.length}:$space:"

/** LAN 设备身份只从所属空间的完整端点键中解析；云端没有预先协商的设备 ID。 */
internal fun lanDeviceId(space: String, endpointId: String?): String? {
    if (endpointId == null) return null
    if (endpointId.startsWith(LEGACY_LAN)) return endpointId.removePrefix(LEGACY_LAN)
    if (!endpointId.startsWith(SCOPED_LAN)) return null
    val expected = scopedPrefix(space)
    check(endpointId.startsWith(expected)) { "LAN endpoint belongs to another Sync Space" }
    return endpointId.removePrefix(expected)
}

/** 端点分配与反查都只认精确的空间及设备，不按子串寻找设备。 */
internal class SyncLanEndpointKey(private val space: String, private val device: String) {
    val legacy = LEGACY_LAN + device
    private val scoped = scopedPrefix(space) + device

    /** 原键属于其他空间时分配独立键；原键后来释放也不能迁移已有独立键。 */
    fun resolve(endpoints: List<SyncEndpointEntity>): String {
        val original = endpoints.firstOrNull { it.endpointId == legacy }
        if (original != null && matches(original)) return legacy
        val isolated = endpoints.firstOrNull { it.endpointId == scoped }
        check(isolated == null || matches(isolated)) { "LAN endpoint identity conflicts with an existing endpoint" }
        return if (original != null || isolated != null) scoped else legacy
    }

    fun matches(endpoint: SyncEndpointEntity): Boolean =
        endpoint.syncSpaceId == space && endpoint.transport.equals("LAN", true) && owns(endpoint.endpointId)

    fun matches(endpoint: AndroidSyncEndpointConfig): Boolean =
        endpoint.syncSpaceId == space && endpoint.transport.equals("LAN", true) && owns(endpoint.endpointId)

    /** AUTH 事务内只禁用目标空间中该设备的端点，不清理其他账户的历史游标。 */
    suspend fun disable(endpoints: SyncEndpointDao, now: Long) {
        val endpoint = endpoints.listAll().firstOrNull { it.enabled && matches(it) } ?: return
        endpoints.upsert(endpoint.copy(enabled = false, updatedAt = now))
    }

    private fun owns(id: String): Boolean = id == legacy || id == scoped
}
