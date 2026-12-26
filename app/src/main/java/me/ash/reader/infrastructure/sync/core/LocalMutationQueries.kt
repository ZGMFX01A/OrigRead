package me.ash.reader.infrastructure.sync.core

import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.Query
import me.ash.reader.domain.model.article.Article
import me.ash.reader.domain.repository.EVICTED_ARTICLE_PARENT
import me.ash.reader.infrastructure.sync.identity.SyncIdentityMappingEntity

/** 保留 SQLite 的空间、类型与账户绑定参数余量，不限制一次业务操作的总行数。 */
internal const val LOCAL_MUTATION_KEYS = 800

data class LocalMappedRow(@Embedded val identity: SyncIdentityMappingEntity, val deletedGeneration: Long?)
data class LocalObservedField(val entitySyncId: String, val entityGeneration: Long, val fieldId: String, val versionToken: String)
data class LocalAliasMember(val id: String, val generation: Long, val member: String)
/** 配置列表联查只内联小值，长规则仍由分段读取器按原字节完整读取。 */
private const val INLINE_CONFIG_BYTES = 2048
data class LocalConfigVersion(@Embedded val identity: SyncIdentityMappingEntity, val versionRow: Long, val value: String?)
data class LocalArticleParent(
    val id: String, val generation: Long, val parent: String, val parentToken: String?,
    val parentGeneration: String?, val generationToken: String?,
)

/** 围栏只按完整的固定语句识别这两项清理；首个占位符始终是原始空间 ID。 */
internal const val FORGET_CLEARED_ARTICLE =
    "DELETE FROM local_config_state WHERE `key`='$EVICTED_ARTICLE_PARENT' || hex(:space) || ':' || :generation || ':' || :id"

/** 解绑批量清理用十六进制分隔空间 ID，不能把通配符或共享前缀带进另一空间。 */
internal const val FORGET_CLEARED_SPACE =
    "DELETE FROM local_config_state WHERE `key` GLOB '$EVICTED_ARTICLE_PARENT' || hex(:space) || ':*'"

/** 仅 Reader 库拥有业务表；这些批量查询不能加入与 Chat 共用的 Mapping DAO。 */
interface LocalMutationQueries {
    @Query("""SELECT m.*, t.entityGeneration AS deletedGeneration FROM sync_identity_mapping m
        LEFT JOIN sync_tombstone t ON t.syncSpaceId=m.syncSpaceId AND t.entityType=m.entityType AND t.entitySyncId=m.syncId
        WHERE m.syncSpaceId=:space AND m.entityType=:type AND m.localId IN (:ids)""")
    suspend fun mappedRows(space: String, type: String, ids: List<String>): List<LocalMappedRow>

    @Insert
    suspend fun insertLocalMappings(rows: List<SyncIdentityMappingEntity>)

    @Query("""SELECT entitySyncId,entityGeneration,fieldId,versionToken FROM sync_field_version
        WHERE syncSpaceId=:space AND entityType=:type AND entitySyncId IN (:ids)""")
    suspend fun observedFields(space: String, type: String, ids: List<String>): List<LocalObservedField>

    @Query("""SELECT a.aliasSyncId AS id,a.generation,b.aliasSyncId AS member FROM sync_entity_alias a
        JOIN sync_entity_alias b ON a.syncSpaceId=b.syncSpaceId AND a.entityType=b.entityType
            AND a.canonicalSyncId=b.canonicalSyncId AND a.generation=b.generation
        WHERE a.syncSpaceId=:space AND a.entityType=:type AND a.aliasSyncId IN (:ids)""")
    suspend fun aliasMembers(space: String, type: String, ids: List<String>): List<LocalAliasMember>

    @Query("""SELECT m.*,v.rowid AS versionRow,
        CASE WHEN length(CAST(v.valueJson AS BLOB)) <= $INLINE_CONFIG_BYTES THEN v.valueJson END AS value
        FROM sync_identity_mapping m
        JOIN sync_field_version v ON m.syncSpaceId=v.syncSpaceId AND m.entityType=v.entityType
            AND m.syncId=v.entitySyncId AND m.generation=v.entityGeneration AND v.fieldId=:field
        WHERE m.syncSpaceId=:space AND m.entityType=:type AND NOT EXISTS(
            SELECT 1 FROM sync_tombstone t WHERE t.syncSpaceId=m.syncSpaceId AND t.entityType=m.entityType
            AND t.entitySyncId=m.syncId AND t.entityGeneration>=m.generation)
        ORDER BY m.localId""")
    suspend fun activeConfigVersions(space: String, type: String, field: String): List<LocalConfigVersion>

    @Query("""SELECT m.localId FROM sync_identity_mapping m JOIN sync_tombstone t
        ON t.syncSpaceId=m.syncSpaceId AND t.entityType=m.entityType AND t.entitySyncId=m.syncId
        WHERE m.syncSpaceId=:space AND m.entityType='feed' AND t.entityGeneration>=m.generation
            AND NOT EXISTS(SELECT 1 FROM feed f WHERE f.id=m.localId)""")
    suspend fun deletedFeedIds(space: String): List<String>

    /** 旧归档只有真实主键能证明关系；链接去重记录不能用来推测同步身份。 */
    @Query("""INSERT OR IGNORE INTO local_config_state(`key`,value)
        SELECT '$EVICTED_ARTICLE_PARENT' || hex(m.syncSpaceId) || ':' || m.generation || ':' || m.syncId,
            p.generation || ':' || p.syncId
        FROM archived_article a JOIN feed f ON f.id=a.feedId AND f.accountId=:account
        JOIN sync_identity_mapping p ON p.syncSpaceId=:space AND p.entityType='feed' AND p.localId=a.feedId
        JOIN sync_identity_mapping m ON m.syncSpaceId=p.syncSpaceId AND m.entityType='article' AND m.localId=a.articleId
        WHERE a.feedId IN (:feedIds) AND a.articleId IS NOT NULL AND m.generation=0 AND p.generation=0
        AND NOT EXISTS(SELECT 1 FROM article live WHERE live.id=a.articleId)
        AND NOT EXISTS(SELECT 1 FROM sync_tombstone t WHERE t.syncSpaceId=m.syncSpaceId AND t.entityType='article'
            AND t.entitySyncId=m.syncId AND t.entityGeneration>=m.generation)""")
    suspend fun retainOldArchives(account: Int, space: String, feedIds: List<String>)

    /** 清理前像覆盖首次创世后没有字段寄存器的文章。旧库仍可按已提交的关系寄存器精确找回。 */
    @Query("""WITH owner AS (
        SELECT syncSpaceId FROM (SELECT localAccountId AS accountId,syncSpaceId FROM sync_local_space_binding)
        WHERE accountId=:account
    )
    SELECT child.* FROM (
        SELECT p.entitySyncId AS id,p.entityGeneration AS generation,p.valueJson AS parent,
            p.versionToken AS parentToken,g.valueJson AS parentGeneration,g.versionToken AS generationToken
        FROM sync_field_version p
        LEFT JOIN sync_field_version g ON g.syncSpaceId=p.syncSpaceId AND g.entityType=p.entityType
            AND g.entitySyncId=p.entitySyncId AND g.entityGeneration=p.entityGeneration AND g.fieldId='feedGeneration'
        WHERE p.syncSpaceId=(SELECT syncSpaceId FROM owner) AND p.entityType='article' AND p.fieldId='feedSyncId' AND p.valueJson IN (:fields)
        UNION ALL
        SELECT m.syncId,m.generation,c.value,NULL,NULL,NULL
        FROM sync_identity_mapping m JOIN local_config_state c
          ON c.`key`='$EVICTED_ARTICLE_PARENT' || hex(m.syncSpaceId) || ':' || m.generation || ':' || m.syncId
        WHERE m.syncSpaceId=(SELECT syncSpaceId FROM owner) AND m.entityType='article' AND c.value IN (:markers)
        AND NOT EXISTS(SELECT 1 FROM sync_field_version v WHERE v.syncSpaceId=m.syncSpaceId AND v.entityType=m.entityType
            AND v.entitySyncId=m.syncId AND v.entityGeneration=m.generation AND v.fieldId='feedSyncId')
        ) child
        LEFT JOIN sync_identity_mapping m ON m.syncSpaceId=(SELECT syncSpaceId FROM owner) AND m.entityType='article' AND m.syncId=child.id
        WHERE (m.generation IS NULL OR m.generation=child.generation)
        AND NOT EXISTS(SELECT 1 FROM article a WHERE a.id=m.localId)
        AND NOT EXISTS(SELECT 1 FROM sync_tombstone t WHERE t.syncSpaceId=(SELECT syncSpaceId FROM owner) AND t.entityType='article'
            AND t.entitySyncId=child.id AND t.entityGeneration>=child.generation)
        AND NOT EXISTS(SELECT 1 FROM sync_entity_alias a JOIN sync_entity_alias b
            ON a.syncSpaceId=b.syncSpaceId AND a.entityType=b.entityType AND a.generation=b.generation
                AND a.canonicalSyncId=b.canonicalSyncId
            JOIN sync_identity_mapping l ON b.syncSpaceId=l.syncSpaceId AND b.entityType=l.entityType
                AND b.aliasSyncId=l.syncId AND b.generation=l.generation
            JOIN article live ON live.id=l.localId
            WHERE a.syncSpaceId=(SELECT syncSpaceId FROM owner) AND a.entityType='article' AND a.aliasSyncId=child.id
                AND a.generation=child.generation)
        ORDER BY child.id,child.parentToken DESC""")
    suspend fun missingArticleParents(account: Int, fields: List<String>, markers: List<String>): List<LocalArticleParent>

    /** 墓碑与清理凭证同事务回收，不能删除已复活的下一代。 */
    @Query(FORGET_CLEARED_ARTICLE)
    suspend fun forgetClearedArticle(space: String, id: String, generation: Long)

    @Query(FORGET_CLEARED_SPACE)
    suspend fun forgetClearedArticles(space: String)

    @Query("SELECT * FROM sync_identity_mapping WHERE syncSpaceId=:space AND entityType=:type AND syncId IN (:ids)")
    suspend fun mappedAliases(space: String, type: String, ids: List<String>): List<SyncIdentityMappingEntity>

    @Query("SELECT * FROM sync_tombstone WHERE syncSpaceId=:space AND entityType=:type AND entitySyncId IN (:ids)")
    suspend fun deletedOwners(space: String, type: String, ids: List<String>): List<SyncTombstoneEntity>

    @Query("DELETE FROM article WHERE accountId=:account AND id IN (:ids)")
    suspend fun deleteAliasArticles(account: Int, ids: List<String>)

    @Query("DELETE FROM feed WHERE accountId=:account AND id IN (:ids)")
    suspend fun deleteAliasFeeds(account: Int, ids: List<String>)

    @Query("DELETE FROM `group` WHERE accountId=:account AND id IN (:ids)")
    suspend fun deleteAliasGroups(account: Int, ids: List<String>)

    @Query("SELECT id FROM feed WHERE accountId=:account AND groupId IN (:ids)")
    suspend fun childFeeds(account: Int, ids: List<String>): List<String>

    @Query("SELECT id FROM feed WHERE accountId=:account ORDER BY rowid")
    suspend fun accountFeedIds(account: Int): List<String>

    @Query("SELECT * FROM article WHERE accountId=:account AND id IN (:ids)")
    suspend fun selectedArticles(account: Int, ids: List<String>): List<Article>

    @Query("SELECT * FROM article WHERE accountId=:account AND feedId IN (:ids)")
    suspend fun feedArticles(account: Int, ids: List<String>): List<Article>

    @Query("SELECT id,feedId,link FROM article WHERE accountId=:account AND feedId IN (:ids)")
    suspend fun childArticleLinks(account: Int, ids: List<String>): List<me.ash.reader.domain.repository.ArticleIdentityLink>

    @Query("SELECT id,feedId,link FROM article WHERE accountId=:account AND id IN (:ids)")
    suspend fun articleLinks(account: Int, ids: List<String>): List<me.ash.reader.domain.repository.ArticleIdentityLink>
}
