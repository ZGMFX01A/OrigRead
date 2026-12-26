package me.ash.reader.infrastructure.sync.core

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 旧文件省略默认版本号，读取和生成都沿用现有 v1 格式。 */
private const val WITNESS_SCHEMA_VERSION = 1

@Serializable
data class SyncRollbackWitnessV1(
    val schemaVersion: Int = WITNESS_SCHEMA_VERSION,
    val deviceId: String? = null,
    val deviceWitnessId: String? = null,
    val actorLaneHighWater: Map<String, Long> = emptyMap(),
) {
    /** 同一次读取同时提供设备见证和各域序号，避免两次读取之间观察到不同版本。 */
    fun laneHighWater(actorIncarnationId: String): Map<String, Long> {
        val prefix = "$actorIncarnationId|"
        return actorLaneHighWater.filterKeys { it.startsWith(prefix) }.mapKeys { it.key.removePrefix(prefix) }
    }
}

/** 业务事务内连续的序号区间，起点必须紧接该域上一次已提交序号。 */
data class SyncWriterReservation(val lane: String, val previous: Long, val last: Long)

interface SyncRollbackWitnessStore {
    /** 整批作一次比较并原子发布，任一域不连续都不能覆盖已有见证。 */
    fun reserveBatch(context: SyncWritableActorContext, ranges: List<SyncWriterReservation>)

    fun snapshot(): SyncRollbackWitnessV1

    fun replaceDevice(deviceId: String, witnessId: String)

    fun highWater(actorIncarnationId: String, replicationLaneId: String): Long?

    /**
     * Persist the sequence before the SQLite transaction commits.
     *
     * If SQLite later rolls back/crashes, the witness intentionally stays ahead and forces a new Actor
     * Incarnation instead of allowing Dot reuse.
     */
    fun reserveSequence(actorIncarnationId: String, replicationLaneId: String, sequence: Long)
}

@Singleton
class AndroidSyncRollbackWitnessStore @Inject constructor(
    @ApplicationContext context: Context,
) : SyncRollbackWitnessStore {
    private val file = File(context.noBackupFilesDir, "origread-sync-rollback-witness-v1.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    override fun snapshot(): SyncRollbackWitnessV1 = synchronized(lock) { load() }

    /** 设备首次绑定先落见证，Reader 后续提交失败时仍能恢复同一身份。 */
    override fun replaceDevice(deviceId: String, witnessId: String) {
        require(deviceId.isNotBlank() && witnessId.isNotBlank()) { "Incomplete Sync rollback witness identity" }
        synchronized(lock) {
            val current = load()
            write(
                current.copy(
                    deviceId = deviceId,
                    deviceWitnessId = witnessId,
                )
            )
        }
    }

    override fun highWater(actorIncarnationId: String, replicationLaneId: String): Long? =
        synchronized(lock) {
            load().actorLaneHighWater[witnessKey(actorIncarnationId, replicationLaneId)]
        }

    /** 单条见证用于独立写者，与批量入口共享持久化和连续性校验。 */
    override fun reserveSequence(actorIncarnationId: String, replicationLaneId: String, sequence: Long) {
        require(sequence > 0L) { "sequence must be positive" }
        reserve(actorIncarnationId, null, listOf(SyncWriterReservation(replicationLaneId, sequence - 1L, sequence)))
    }

    /** 获取写入上下文后文件可能已经更换，不能把旧设备的序号写进新设备见证。 */
    override fun reserveBatch(context: SyncWritableActorContext, ranges: List<SyncWriterReservation>) {
        reserve(context.actorIncarnationId, context.deviceId, ranges)
    }

    /** 先持久化全部域的最高序号；随后 SQLite 回滚时必须由写者授权方换代。 */
    private fun reserve(actor: String, device: String?, ranges: List<SyncWriterReservation>) {
        synchronized(lock) {
            val current = load()
            check(current.deviceId != null) { "Sync device witness missing before sequence reservation" }
            check(device == null || current.deviceId == device) { "Sync rollback witness device changed" }
            val updates = ranges.associate { range ->
                val key = witnessKey(actor, range.lane)
                key to range.checkedLast(current.actorLaneHighWater[key])
            }
            write(current.copy(actorLaneHighWater = current.actorLaneHighWater + updates))
        }
    }

    /** 只把文件确实不存在视为首次安装，权限、格式和读取错误必须阻止身份重建。 */
    private fun load(): SyncRollbackWitnessV1 {
        val bytes = try {
            Files.readAllBytes(file.toPath())
        } catch (_: NoSuchFileException) {
            // 尚无本机见证；不能沿用从另一设备恢复的数据库身份。
            return SyncRollbackWitnessV1()
        }
        val witness = json.decodeFromString<SyncRollbackWitnessV1>(bytes.decodeToString(throwOnInvalidSequence = true))
        require(witness.schemaVersion == WITNESS_SCHEMA_VERSION) { "Unsupported Sync rollback witness schema" }
        require(!witness.deviceId.isNullOrBlank() && !witness.deviceWitnessId.isNullOrBlank()) {
            "Incomplete Sync rollback witness identity"
        }
        witness.actorLaneHighWater.forEach { (key, sequence) ->
            require(sequence > 0L) { "Invalid Sync rollback witness sequence" }
            // 键损坏不能在按 actor 筛选时静默丢掉高水位；不把可识别的 lane 限定在当前版本。
            validateKey(key.substringBefore('|'), key.substringAfter('|', missingDelimiterValue = ""))
        }
        return witness
    }

    /** 与附件共用同卷原子发布及目录同步，发布失败时不直接覆盖旧文件。 */
    private fun write(value: SyncRollbackWitnessV1) {
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(json.encodeToString(value), Charsets.UTF_8)
        SyncDurableFiles.publish(temp, file)
    }

    /** 写入与读取使用同样的 actor / lane 键结构。 */
    private fun witnessKey(actorIncarnationId: String, replicationLaneId: String): String {
        validateKey(actorIncarnationId, replicationLaneId)
        return "$actorIncarnationId|$replicationLaneId"
    }

    /** 分隔符不属于任一标识，否则不同的 Dot 会共享同一高水位。 */
    private fun validateKey(actor: String, lane: String) {
        require(actor.isNotBlank() && lane.isNotBlank() && '|' !in actor && '|' !in lane) {
            "Invalid Sync rollback witness actor/lane key"
        }
    }
}

/** 数据库和见证必须以同一高水位为起点，不能跳过已保留但未提交的 Dot。 */
internal fun SyncWriterReservation.checkedLast(previousWitness: Long?): Long {
    require(previous >= 0L && last > previous) { "Invalid Sync writer range" }
    if ((previousWitness ?: 0L) != previous) {
        throw SyncActorRollbackDetectedException("Actor/lane high-water mismatch: $lane db=$previous witness=$previousWitness")
    }
    return last
}
