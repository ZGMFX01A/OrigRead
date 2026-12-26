package me.ash.reader.infrastructure.sync.core

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** A configured LAN or Cloud endpoint. Both transports use the same Sync Core session. */
@Entity(
    tableName = "sync_endpoint",
    indices = [Index(value = ["syncSpaceId", "enabled"])],
)
data class SyncEndpointEntity(
    @androidx.room.PrimaryKey val endpointId: String,
    val syncSpaceId: String,
    val baseUrl: String,
    val accessToken: String? = null,
    val transport: String = "CLOUD",
    val enabled: Boolean = true,
    val createdAt: Long,
    val updatedAt: Long,
)

@Dao
interface SyncEndpointDao {
    /** 设置只订阅当前绑定空间的云端点，排序与后台全量调度一致。 */
    @Query("""
        SELECT e.* FROM sync_endpoint e
        INNER JOIN sync_local_space_binding b ON b.syncSpaceId = e.syncSpaceId
        WHERE b.localAccountId = :accountId AND e.syncSpaceId = :space AND e.transport = 'CLOUD'
        ORDER BY e.updatedAt DESC, e.endpointId ASC
    """)
    fun observeCloudEndpoints(accountId: Int, space: String): Flow<List<SyncEndpointEntity>>

    /** 旧页面的删除必须同时匹配原端点和原空间，不允许误删同名 LAN 端点。 */
    @Query("DELETE FROM sync_endpoint WHERE endpointId = :id AND syncSpaceId = :space AND transport = 'CLOUD'")
    suspend fun deleteCloudEndpoint(id: String, space: String): Int

    /** 排队后按端点主键复核启用状态和地址，不重复扫描完整端点表。 */
    @Query("SELECT * FROM sync_endpoint WHERE endpointId = :endpointId AND enabled = 1")
    suspend fun findEnabled(endpointId: String): SyncEndpointEntity?

    @Query("SELECT * FROM sync_endpoint ORDER BY updatedAt DESC, endpointId ASC")
    suspend fun listAll(): List<SyncEndpointEntity>

    @Query("SELECT * FROM sync_endpoint WHERE enabled = 1 ORDER BY updatedAt DESC, endpointId ASC")
    suspend fun listEnabled(): List<SyncEndpointEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(endpoint: SyncEndpointEntity)

    @Query("DELETE FROM sync_endpoint WHERE endpointId = :endpointId")
    suspend fun delete(endpointId: String): Int
}

/** 持久化远程同步对端或自建 Server 的游标（R12/R13）。 */
@Entity(
    tableName = "sync_peer_cursor",
)
data class SyncPeerCursorEntity(
    @androidx.room.PrimaryKey val endpointId: String,
    val syncSpaceId: String,
    val cursorJson: String?,
    val updatedAt: Long,
)

@Dao
interface SyncPeerCursorDao {
    @Query("SELECT * FROM sync_peer_cursor WHERE endpointId = :endpointId LIMIT 1")
    suspend fun findCursor(endpointId: String): SyncPeerCursorEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveCursor(cursor: SyncPeerCursorEntity)

    @Query("DELETE FROM sync_peer_cursor WHERE endpointId = :endpointId")
    suspend fun deleteCursor(endpointId: String): Int
}
