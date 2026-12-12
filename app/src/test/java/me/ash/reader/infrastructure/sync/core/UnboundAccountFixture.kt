package me.ash.reader.infrastructure.sync.core

import kotlinx.coroutines.runBlocking
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** 未绑定同步空间的账户仍走真实业务写入；只替换运行时的账户判定。 */
fun unboundCoordinator(): SyncRuntimeCoordinator {
    val coordinator = mock<SyncRuntimeCoordinator>()
    runBlocking {
        whenever(coordinator.withLocalMutation<Any?>(any(), any())).thenAnswer { call ->
            val mutate = call.getArgument<suspend (SyncWritableActorContext?) -> Any?>(1)
            runBlocking { mutate(null) }
        }
        whenever(coordinator.detachLocalAccount<Any?>(any(), any(), any())).thenAnswer { call ->
            val delete = call.getArgument<suspend () -> Any?>(2)
            runBlocking { delete() }
        }
    }
    return coordinator
}

/** 启用业务层真实捕获入口，未启用同步的测试不应分配 Outbox 序号。 */
fun unboundMutations(): LibrarySyncMutationCapture = LibrarySyncMutationCapture(
    applicationContext = mock(), database = mock(), coordinator = unboundCoordinator(),
    allocator = mock(), localBlobStore = mock(), blobState = mock(), localEviction = mock(),
)
