package me.ash.reader.domain.service

import me.ash.reader.infrastructure.json.JsonRebindRequest
import me.ash.reader.infrastructure.sync.core.SyncLibrarySelection

/** 复用现有账户订阅锁，原地修复与新增来源串行，不改文章和阅读状态。 */
internal suspend fun LocalRssService.rebindJsonSource(request: JsonRebindRequest) =
    withSubscriptionLock(request.feed.accountId) { accountId ->
        val scope = SyncLibrarySelection(feedIds = setOf(request.feed.id))
        // 锁顺序为账户订阅、同一 JSON 来源、投影屏障、Room，等待网络抓取期间不占用数据库。
        localSourceService.rebindJsonSubscription(request) { change ->
            syncMutations.captureLibraryMutation(accountId, scope, change)
        }
    }
