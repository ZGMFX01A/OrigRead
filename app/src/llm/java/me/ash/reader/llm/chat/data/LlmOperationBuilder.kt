package me.ash.reader.llm.chat.data

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ash.reader.infrastructure.sync.core.ReaderOperationBuilder
import me.ash.reader.infrastructure.sync.core.SyncMutationType
import me.ash.reader.infrastructure.sync.core.SyncOutboxEntity

/** 直接调用时沿用原 Chat 批量，网络会话传入协商上限。 */
private const val CHAT_BATCH = 100

/** Chat 与 Reader 无法跨库原子提交。先提交全局日志和引用，再确认原始 Chat 草稿。 */
@Singleton
class LlmOperationBuilder @Inject constructor(
    private val chat: LlmChatDatabase,
    private val reader: ReaderOperationBuilder,
    private val payloads: LlmOperationPayloads,
) {
    private val building = Mutex()

    /** 并发端点共享一个 Chat 写者；进入锁后才读取本批，避免争抢同一条待建操作。 */
    suspend fun buildPending(syncSpaceId: String, limit: Int = CHAT_BATCH, now: Long = System.currentTimeMillis()): Int = building.withLock {
        val outbox = chat.syncOutboxDao()
        val pending = outbox.listPending(syncSpaceId, limit)
        for (draft in pending) {
            reader.commitExternal(resolve(draft), now, payloads::verify)
            check(outbox.markBuilt(draft.outboxId, now) == 1) {
                "Chat outbox changed before confirmation: ${draft.outboxId}"
            }
        }
        pending.size
    }

    /** 删除只携带原协议规定的删除标志，其他载荷在进入 Reader 写事务之前解析跨库引用。 */
    private suspend fun resolve(draft: SyncOutboxEntity): SyncOutboxEntity {
        val payload = if (draft.mutationType == SyncMutationType.GLOBAL_DELETE.name) {
            """{"deleted":true}"""
        } else payloads.resolve(draft.syncSpaceId, draft.payloadJson)
        return draft.copy(payloadJson = payload)
    }
}
