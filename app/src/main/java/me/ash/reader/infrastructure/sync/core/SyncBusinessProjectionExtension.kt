package me.ash.reader.infrastructure.sync.core

import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import java.io.File
import androidx.room.RoomDatabase

/**
 * Edition-specific business projections plug into the transport-independent R10 apply boundary.
 *
 * Standard has an empty set. LLM contributes AI_HISTORY without making main depend on llm source-set classes.
 */
interface SyncBusinessProjectionExtension {
    /** 围栏已发布后等待本库先前写入退出；实现只持有自己的短事务，不回调 Reader。 */
    suspend fun drainSnapshotWriters() = Unit
    /** 真实发布后清理所属库的原始 cut 与已关闭转换副本，不删除产品正文。 */
    suspend fun retireRawGenesis(cut: String) = Unit
    fun owns(entityType: String): Boolean

    /** 身份回填在取共同 cut 之前执行，冻结阶段只复制 SQL 原始列。 */
    suspend fun prepareRawGenesis(space: String, now: Long) = Unit

    /** 对所属数据库单独冻结，与 Reader 共享逻辑屏障但不嵌套写事务。 */
    suspend fun freezeRawGenesis(cut: SyncGenesisCut) = Unit

    /** 不完整的跨库 cut 不能继续从活库补另一半。 */
    fun rawGenesisReady(cut: String): Boolean = true

    /** 转换副本必须由所属 Edition 创建，Main 不依赖 Chat 实现。 */
    suspend fun openFrozenGenesis(cut: String, progress: SyncSourceCopyProgress? = null): Pair<String, RoomDatabase>? = null

    fun canApplyWithoutBlob(entityType: String, referenceKind: String): Boolean = false

    /** 核销前由实际写端确认操作与实体匹配；没有该能力的扩展不能隐式认领待办。 */
    fun requireSnapshotOperation(operation: SyncOperationEntity) {
        throw SyncApplyDeferredException("Snapshot operation projection unavailable: ${operation.entityType}/${operation.operationType}")
    }

    suspend fun apply(operation: SyncOperationEntity)

    fun readLocalBlob(hash: String): ByteArray? = null

    fun localBlobFile(hash: String): File? = null

    /** 同一份下载凭据沿用授权时核对的拥有者、代次和清单。 */
    suspend fun persistFetchedBlob(input: SyncFetchedBlob, bytes: ByteArray) = Unit

    suspend fun prepareGenesis(
        syncSpaceId: String,
        genesisBaselineId: String,
        now: Long,
    ): List<SyncGenesisProjectionEntity> = emptyList()

    /** 分页捕获逐条消费正式投影，扩展不得用旧全库列表偷偷代替流式实现。 */
    suspend fun streamGenesis(options: SyncProjectionGenesisStream) {
        throw UnsupportedOperationException("Projection does not support paged Genesis capture")
    }

    /** 只追加扩展库在指定跨库切点上实际持久化的作者前缀。 */
    suspend fun genesisLaneFrontiers(cut: SyncGenesisCut, actorIncarnationIds: Set<String>): SyncCoverage = emptyMap()

    suspend fun markGenesisIncluded(
        syncSpaceId: String,
        laneFrontiers: Map<String, Map<String, Long>>,
        now: Long,
    ) = Unit

    /** 分页发布按真实 cut 更新 inclusion，不读取扩展拥有的整库 Outbox 正文。 */
    suspend fun markPagedGenesisIncluded(options: SyncProjectionGenesisInclusion) {
        throw UnsupportedOperationException("Projection does not support paged Genesis inclusion")
    }

    suspend fun buildPendingOperations(
        syncSpaceId: String,
        limit: Int,
        now: Long,
    ): Int = 0

    suspend fun hasPendingOutbox(syncSpaceId: String): Boolean = false

    /** 入组基线由所属数据库分配 Dot，避免 Reader/Chat 为同一 AI lane 分配冲突序列。 */
    suspend fun captureJoinBaseline(input: SyncJoinBaselineInput) {
        throw UnsupportedOperationException("Projection does not support Space join baseline capture")
    }

    suspend fun compactStableCoverage(
        syncSpaceId: String,
        stableCoverage: SyncCoverage,
    ) = Unit

    /**
     * Validate an extension-owned Snapshot entity before the Reader database enters the
     * destructive baseline transaction. Cross-database projections use this to surface
     * LocalRecovery requirements while all local materialized state is still intact.
     */
    suspend fun validateSnapshotEntity(
        syncSpaceId: String,
        entity: SyncGenesisProjectionEntity,
        resume: SyncProjectionResume?,
    ) = Unit

    suspend fun validateSnapshotTombstone(deletion: SyncProjectionDeletion) = Unit

    suspend fun materializeSnapshotEntity(
        syncSpaceId: String,
        entity: SyncGenesisProjectionEntity,
        now: Long,
    ): Boolean = false

    /** 分页安装使用不可变 bundle/root 和当前记录身份，扩展不得伪造 Operation。 */
    suspend fun materializePagedEntity(options: SyncPagedProjectionEntity): Boolean {
        throw UnsupportedOperationException("Projection does not support paged Snapshot installation")
    }

    /** 安装完成必须核对当前 bundle 的正文义务，调用方持有投影屏障且不占 Reader 事务。 */
    suspend fun requirePagedBodies(syncSpaceId: String, snapshotBundleId: String) = Unit

    suspend fun materializeSnapshotTombstone(deletion: SyncProjectionDeletion, versionToken: String, deletedAt: Long): Boolean = false
}

/** 下载与延迟补齐使用相同的拥有者身份；文件字节不进入元数据。 */
data class SyncFetchedBlob(val space: String, val owner: SyncBlobReferenceWire, val manifest: SyncBlobManifestWire)

/** 删除见证与同一签名快照内的存活代次分开保留，不能用本机映射反推快照内容。 */
data class SyncProjectionDeletion(
    val space: String,
    val type: String,
    val id: String,
    val generation: Long,
    val liveGeneration: Long?,
) {
    /** 只有快照确实包含新代实体时，旧墓碑才不会被误判为需要回退本机新代。 */
    fun covers(local: Long): Boolean = generation >= local || (liveGeneration != null && liveGeneration >= local)
}

data class SyncGenesisProjectionEntity(
    val entityType: String,
    val entitySyncId: String,
    val generation: Long,
    val fieldsJson: String,
)

/** 只有同源未完成安装的已提交前缀可以提供此证据，旧单包和首次预检均不具备。 */
class SyncProjectionResume internal constructor(
    val manifest: SyncPagedSnapshotManifest,
    val recordKey: String,
    private val store: SyncPagedSnapshotStore,
) {
    /** 只取相同实体在本包内的后继记录键，不展开可能跨页的 Chat 正文。 */
    fun successor(entity: SyncGenesisProjectionEntity, generation: Long): String? {
        val filter = SyncPagedSnapshotStore.RecordFilter(
            bundleId = manifest.snapshotBundleId, lane = SyncSnapshotRecordLane.entityLane(entity.entityType),
            kind = "ENTITY", entityType = entity.entityType, entitySyncId = entity.entitySyncId, generation = generation,
        )
        val input = SyncPagedSnapshotRecordKeys.Read(store.database, filter)
        return SyncPagedSnapshotRecordKeys.read(input).singleOrNull()?.key
    }
}

/** 每个跨库完成记录只绑定当前不可变实体，不保存整 lane 正文。 */
data class SyncPagedProjectionEntity(val space: String, val bundleId: String, val rootHash: String,
    val recordKey: String, val entity: SyncGenesisProjectionEntity, val now: Long)

/** Edition 投影共享既有 Genesis barrier，回调直接写入当前固定视图的记录索引。 */
data class SyncProjectionGenesisStream(
    val syncSpaceId: String,
    val genesisBaselineId: String,
    val now: Long,
    val deferBlobVerification: Boolean = false,
    val consume: suspend (SyncGenesisProjectionEntity) -> Unit,
)

/** 扩展只承认自己拥有的连续 writer cut，页面数量不参与覆盖度计算。 */
data class SyncProjectionGenesisInclusion(val syncSpaceId: String, val laneFrontiers: SyncCoverage, val now: Long)

@Module
@InstallIn(SingletonComponent::class)
abstract class SyncBusinessProjectionExtensionModule {
    @Multibinds
    abstract fun extensions(): Set<SyncBusinessProjectionExtension>
}
