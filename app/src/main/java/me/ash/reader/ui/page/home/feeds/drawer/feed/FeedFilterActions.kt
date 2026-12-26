package me.ash.reader.ui.page.home.feeds.drawer.feed

import me.ash.reader.infrastructure.sync.core.LocalConfigStore
import kotlinx.coroutines.flow.update
import me.ash.reader.infrastructure.filter.ArticleFilterRule
import me.ash.reader.infrastructure.filter.ArticleFilterRuleType

/** showSourceFilterDialog：处理当前来源设置。 */
internal fun FeedOptionViewModel.performShowSourceFilterDialog() {
    val feed = _feedOptionUiState.value.feed ?: return
    _feedOptionUiState.update {
        it.copy(
            sourceFilterDialogVisible = true,
            sourceFilterRules = articleFilterRepository.getByFeed(feed.id),
            sourceFilterError = null,
        )
    }
}

/** hideSourceFilterDialog：处理当前来源设置。 */
internal fun FeedOptionViewModel.performHideSourceFilterDialog() {
    _feedOptionUiState.update { it.copy(sourceFilterDialogVisible = false, sourceFilterError = null) }
}

/** addSourceFilter：处理当前来源设置。 */
internal suspend fun FeedOptionViewModel.performAddSourceFilter(pattern: String, type: ArticleFilterRuleType): Boolean {
    val feed = _feedOptionUiState.value.feed ?: return false
    return runCatching {
        captureFilterMutation { articleFilterRepository.add(pattern, feed.id, feed.name, type) }
        _feedOptionUiState.update {
            it.copy(
                sourceFilterRules = articleFilterRepository.getByFeed(feed.id),
                sourceFilterError = null,
            )
        }
    }.onFailure { error ->
        _feedOptionUiState.update { it.copy(sourceFilterError = error.message) }
    }.isSuccess
}

/** setSourceFilterEnabled：处理当前来源设置。 */
internal suspend fun FeedOptionViewModel.performSetSourceFilterEnabled(rule: ArticleFilterRule, enabled: Boolean) {
    captureFilterMutation { articleFilterRepository.setEnabled(rule, enabled) }
    showSourceFilterDialog()
}

/** deleteSourceFilter：处理当前来源设置。 */
internal suspend fun FeedOptionViewModel.performDeleteSourceFilter(rule: ArticleFilterRule) {
    captureFilterMutation { articleFilterRepository.delete(rule) }
    showSourceFilterDialog()
}

/** 以来源所属账户捕获，不在异步写入中重新读取界面当前账户。 */
private suspend fun FeedOptionViewModel.captureFilterMutation(mutate: () -> Unit) {
    val feed = requireNotNull(_feedOptionUiState.value.feed)
    syncMutations.captureFilterRulesMutation(
        accountId = feed.accountId,
        store = LocalConfigStore(articleFilterRepository::getAll) { articleFilterRepository.replaceRules(it) },
        mutate = mutate,
    )
}
