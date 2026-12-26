package me.ash.reader.infrastructure.sync.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** MERGE owner 原子保存两份签名根及当前会话身份，重启时不从新远端头重建输入。 */
@Serializable
internal data class SyncPagedMergeOwnerIdentity(
    val space: String,
    val localBundleId: String,
    val localRootHash: String,
    val targetBundleId: String,
    val targetRootHash: String,
    val accountId: Int,
    val peerDeviceId: String,
    val endpointId: String?,
    val lanes: List<String>,
    val pipelineRevision: Int,
) {
    /** 根本身不包含本机会话归属，恢复必须比对原账户、设备、端点和协商范围。 */
    fun requireSession(session: SyncPagedMergeSession) {
        check(space == session.space && accountId == session.accountId &&
            peerDeviceId == session.peerDeviceId && endpointId == session.endpointId) {
            "SNAPSHOT_JOB_CONFLICT: original merge account or endpoint changed"
        }
        check(lanes == session.lanes.sorted() && pipelineRevision == SyncPagedRecoveryMerge.PIPELINE_REVISION) {
            "SNAPSHOT_JOB_CONFLICT: original merge scope or pipeline changed"
        }
    }
}

/** 控制库 identity 可独立于分页库恢复，旧 hash identity 仍由 job_input 解析。 */
internal object SyncPagedMergeOwnerIdentityCodec {
    /** 新 identity 的版本前缀与旧 hash 格式区分，避免把不可逆值误解析为 roots。 */
    private const val PREFIX = "merge:v2:"
    /** 旧 owner 关联分页输出的稳定 ID 前缀。 */
    const val BUNDLE_PREFIX = "snapshot:merge:stable-policy:"
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = false }

    /** 规范 JSON 保留 bundle ID、两条 root、范围和会话身份，不依赖字符串分隔符。 */
    fun encode(identity: SyncPagedMergeOwnerIdentity): String =
        PREFIX + SyncOperationCanonicalizer.canonicalJson(json.encodeToString(identity))

    /** 只解析完整的新格式；旧版本仍通过其原 job_input 映射恢复。 */
    fun decode(value: String): SyncPagedMergeOwnerIdentity? =
        if (value.startsWith(PREFIX)) json.decodeFromString(value.removePrefix(PREFIX)) else null

    /** 7660a3bd 的 hash owner 通过同一派生 bundle 查找原先固定的两份输入。 */
    fun legacyJobBundleId(value: String): String? =
        value.takeIf { it.startsWith("merge:") && !it.startsWith(PREFIX) }
            ?.removePrefix("merge:")
            ?.takeIf { it.isNotBlank() }
            ?.let { BUNDLE_PREFIX + it }
}
