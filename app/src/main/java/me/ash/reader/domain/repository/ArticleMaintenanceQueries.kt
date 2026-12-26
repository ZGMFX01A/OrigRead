package me.ash.reader.domain.repository

import androidx.room.Query
import androidx.room.Transaction
import me.ash.reader.domain.model.article.Article
import java.util.Date

/** 本机清理证据只存于 Reader 私有配置命名空间，不进入业务配置或同步字段。 */
internal const val EVICTED_ARTICLE_PARENT = "sync.evicted-article-parent:"

/** 空间使用十六进制编码，任意 ID 内的分隔符都不能改变键边界。 */
private const val RETAIN_ARTICLE_PARENTS = """
    INSERT OR REPLACE INTO local_config_state(`key`,value)
    SELECT '$EVICTED_ARTICLE_PARENT' || hex(b.syncSpaceId) || ':' || m.generation || ':' || m.syncId,
        p.generation || ':' || p.syncId
    FROM article a
    JOIN sync_local_space_binding b ON b.localAccountId=a.accountId
    JOIN sync_identity_mapping m ON m.syncSpaceId=b.syncSpaceId AND m.entityType='article' AND m.localId=a.id
    JOIN sync_identity_mapping p ON p.syncSpaceId=b.syncSpaceId AND p.entityType='feed' AND p.localId=a.feedId
    WHERE """

/** 文章保留策略与账户、分组、来源删除查询。 */
interface ArticleMaintenanceQueries {

    @Query(RETAIN_ARTICLE_PARENTS + "a.accountId=:accountId AND a.id IN (:ids)")
    suspend fun retainArchivedParents(accountId: Int, ids: List<String>)

    @Query(RETAIN_ARTICLE_PARENTS + "a.accountId=:accountId AND a.feedId=:feedId AND (a.isStarred=0 OR :includeStarred=1)")
    suspend fun retainFeedParents(accountId: Int, feedId: String, includeStarred: Boolean)

    @Query(RETAIN_ARTICLE_PARENTS + """a.accountId=:accountId AND (a.isStarred=0 OR :includeStarred=1)
        AND a.feedId IN (SELECT id FROM feed WHERE accountId=:accountId AND groupId=:groupId)""")
    suspend fun retainGroupParents(accountId: Int, groupId: String, includeStarred: Boolean)

    @Query(RETAIN_ARTICLE_PARENTS + "a.accountId=:accountId")
    suspend fun retainAccountParents(accountId: Int)

    /** 仅清空来源的本机文章。与真正删除订阅不同，不发送墓碑。 */
    @Transaction
    suspend fun clearFeedArticles(accountId: Int, feedId: String, includeStarred: Boolean) {
        retainFeedParents(accountId, feedId, includeStarred)
        deleteByFeedId(accountId, feedId, includeStarred)
    }

    /** 按完全相同的分组及收藏条件保存父代次，再移除业务行。 */
    @Transaction
    suspend fun clearGroupArticles(accountId: Int, groupId: String, includeStarred: Boolean) {
        retainGroupParents(accountId, groupId, includeStarred)
        deleteByGroupId(accountId, groupId, includeStarred)
    }

    /** 设置页清空账户保留订阅，区别于解绑或整库恢复。 */
    @Transaction
    suspend fun clearAccountArticles(accountId: Int) {
        retainAccountParents(accountId)
        deleteByAccountId(accountId)
    }

    @Query(
        """
        DELETE FROM article
        WHERE accountId = :accountId
        AND updateAt < :before
        AND isUnread = 0
        AND isStarred = 0
        """
    )
    suspend fun deleteAllArchivedBeforeThan(
        accountId: Int,
        before: Date,
    )

    @Query(
        """
        select * FROM article
        WHERE accountId = :accountId
        AND updateAt < :before
        AND isUnread = 0
        AND isStarred = 0
        """
    )
    suspend fun queryArchivedArticleBefore(
        accountId: Int,
        before: Date,
    ): List<Article>

    @Query(
        """
        DELETE FROM article
        WHERE accountId = :accountId
        AND feedId = :feedId
        AND (isStarred = :includeStarred OR :includeStarred = 1)
        """
    )
    suspend fun deleteByFeedId(accountId: Int, feedId: String, includeStarred: Boolean = false)

    @Query("DELETE FROM article WHERE id IN (:articleIds)")
    suspend fun deleteByIds(articleIds: List<String>)

    @Query(
        """
        DELETE FROM article
        WHERE id IN (
            SELECT a.id FROM article AS a, feed AS b, `group` AS c
            WHERE a.accountId = :accountId
            AND a.feedId = b.id
            AND b.groupId = c.id
            AND c.id = :groupId
            AND (a.isStarred = :includeStarred OR :includeStarred = 1)
        )
        """
    )
    suspend fun deleteByGroupId(accountId: Int, groupId: String, includeStarred: Boolean = false)

    @Query(
        """
        DELETE FROM article
        WHERE accountId = :accountId
        """
    )
    suspend fun deleteByAccountId(accountId: Int)
}
