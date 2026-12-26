package me.ash.reader.infrastructure.sync.core

/** Reader 只交付固定视图中的完整实体和覆盖度；变更类型和正文契约由所属扩展决定。 */
data class SyncJoinBaselineInput(
    val context: SyncWritableActorContext,
    val entities: List<SyncGenesisProjectionEntity>,
    val baselineId: String,
    val observed: List<SyncAppliedFrontierEntity>,
)
