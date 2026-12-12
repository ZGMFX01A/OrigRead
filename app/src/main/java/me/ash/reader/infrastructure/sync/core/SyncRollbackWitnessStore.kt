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

interface SyncRollbackWitnessStore {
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

    /** 序号先于业务提交持久化；崩溃留下的超前见证必须触发换代。 */
    override fun reserveSequence(actorIncarnationId: String, replicationLaneId: String, sequence: Long) {
        require(sequence > 0) { "sequence must be positive" }
        synchronized(lock) {
            val current = load()
            // 获取写入上下文后见证可能已丢失，不能用一条新序号创建没有设备身份的文件。
            check(current.deviceId != null) { "Sync device witness missing before sequence reservation" }
            val key = witnessKey(actorIncarnationId, replicationLaneId)
            val existing = current.actorLaneHighWater[key] ?: 0L
            check(sequence == existing + 1L) {
                "Non-contiguous rollback witness reservation for $key: existing=$existing requested=$sequence"
            }
            write(current.copy(actorLaneHighWater = current.actorLaneHighWater + (key to sequence)))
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
