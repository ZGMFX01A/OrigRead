package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.Serializable

/** 受理和完成是不同状态，客户端只有看到 COMPLETED 才推进同步完成。 */
@Serializable
data class SyncSnapshotJobStatus(
    val snapshotBundleId: String,
    val rootHash: String,
    val generation: Long,
    val state: String,
    val phase: String,
    val error: String? = null,
    /** 仅当前执行器持有的受理凭据；重启后不能用旧 POST 接管新执行器。 */
    val submissionId: String? = null,
)

/** 空间、来源与包已由签名 URL 绑定；正文再限定具体根和执行代次。 */
@Serializable
internal data class SyncSnapshotJobIdentity(val rootHash: String, val generation: Long)

/** 受理前由发送方分配，供提交响应中断时辨认仍在运行的原任务。 */
@Serializable
internal data class SyncSnapshotSubmission(val rootHash: String, val submissionId: String)

/** 作业恢复身份包含来源、选定范围和处理版本，不能接管另一固定输入。 */
internal data class SyncSnapshotJobInput(
    val space: String,
    val peer: String,
    val manifest: SyncPagedSnapshotManifest,
    val submissionId: String? = null,
)
