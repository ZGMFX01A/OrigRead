package me.ash.reader.infrastructure.sync.core

import me.ash.reader.infrastructure.db.AndroidDatabase

/** 同一行被多个身份临时写入时，后续身份读取的业务值可能已被前一条操作污染。 */
internal class ReaderSharedBaseline(private val database: AndroidDatabase) {
    private data class Member(val id: String, val local: String?, val firstWrite: Long?)

    /** 只在共享行内选择首次插入的旧值，不能按撤销请求、actor 或操作接收顺序推断应用先后。 */
    fun firstOwner(entity: ReaderEntityKey, field: String, active: List<ReaderEntityKey>): ReaderEntityKey {
        if (active.size <= 1) return entity
        val ids = active.mapTo(mutableSetOf()) { it.id }
        val members = members(entity, field).filter { it.id in ids }
        // 映射缺席的别名与 resolveMapping 一样，使用同代按身份排序的首个有效本机行。
        val shared = members.sortedBy { it.id }.firstNotNullOfOrNull { it.local }
        val target = members.find { it.id == entity.id }?.local ?: shared
        val first = members.filter { (it.local ?: shared) == target && it.firstWrite != null }
            .minByOrNull { checkNotNull(it.firstWrite) } ?: return entity
        return entity.copy(id = first.id)
    }

    /** 普通基线以 INSERT OR IGNORE 建立且只原位修复，rowid 保留首次写入先后；不读业务正文。 */
    private fun members(entity: ReaderEntityKey, field: String): List<Member> {
        val sql = database.openHelper.writableDatabase
        val scope = arrayOf<Any>(entity.space, entity.type, entity.generation)
        return sql.query("""SELECT a.aliasSyncId,m.localId,b.rowid FROM sync_entity_alias a
            LEFT JOIN sync_identity_mapping m ON m.syncSpaceId=a.syncSpaceId AND m.entityType=a.entityType
              AND m.syncId=a.aliasSyncId AND m.generation=a.generation
            LEFT JOIN sync_field_rollback_baseline b ON b.syncSpaceId=a.syncSpaceId AND b.entityType=a.entityType
              AND b.entitySyncId=a.aliasSyncId AND b.entityGeneration=a.generation AND b.fieldId=?
            WHERE a.syncSpaceId=? AND a.entityType=? AND a.generation=? AND a.canonicalSyncId=(
              SELECT canonicalSyncId FROM sync_entity_alias WHERE syncSpaceId=? AND entityType=? AND generation=? AND aliasSyncId=?)""",
            arrayOf(field, *scope, *scope, entity.id)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(Member(cursor.getString(0), cursor.getString(1), if (cursor.isNull(2)) null else cursor.getLong(2)))
                }
            }
        }
    }
}
