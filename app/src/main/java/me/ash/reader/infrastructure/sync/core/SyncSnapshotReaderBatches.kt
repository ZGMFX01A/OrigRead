package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import javax.inject.Inject
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.ash.reader.infrastructure.db.AndroidDatabase
import kotlinx.coroutines.sync.withLock

/** 小批业务写入与恢复游标共用 Reader 事务，准备正文在事务之前完成。 */
class SyncSnapshotReaderBatches @Inject constructor(private val database: AndroidDatabase) {
    data class Phase(val manifest: SyncPagedSnapshotManifest, val name: String,
        val prepare: suspend (SyncSnapshotRecord) -> SyncSnapshotRecord = { it })

    /** 返回本轮开始前的断点，供事务外的附件阶段辨别是否跳过了已提交行。 */
    suspend fun apply(
        phase: Phase,
        records: Sequence<SyncSnapshotRecord>,
        write: suspend (List<SyncSnapshotRecord>) -> Unit,
    ): SyncSnapshotInstallProgress? {
        val previous = progress(phase)
        val input = records.filter { pending(it.key, previous) }.iterator()
        commitBatches(phase, {
            if (!input.hasNext()) null else {
                val record = phase.prepare(input.next())
                Pending(record.key, Json.encodeToString(record).toByteArray(Charsets.UTF_8).size.toLong(), record)
            }
        }, write)
        return previous
    }

    /** 字段的候选、胜者与最后业务键在同一批次提交，不再二次扫描已恢复的数据。 */
    suspend fun applyFields(
        phase: Phase,
        records: Sequence<SyncSnapshotFieldIndex.Entry>,
        write: suspend (List<SyncSnapshotFieldIndex.Entry>) -> Unit,
    ) {
        val previous = progress(phase)
        val input = records.filter { pending(it.record.key, previous) }.iterator()
        commitBatches(phase, {
            if (!input.hasNext()) null else input.next().let { Pending(it.record.key, it.bytes, it) }
        }, write)
    }

    /** 寄存器与游标仍在 applyFields 的同一 Room 事务内；候选不可按胜者主键折叠。 */
    internal fun saveRegisters(candidates: List<SyncFieldVersionEntity>, winners: List<SyncFieldVersionEntity>) {
        insertRegisters("sync_field_candidate", candidates)
        insertRegisters("sync_field_version", winners)
        SyncSnapshotCancellation.checkpoint()
    }

    /** 两张表使用相同列、不同主键；按原顺序批量 REPLACE，保留跨代胜者覆盖和 NULL 语义。 */
    private fun insertRegisters(table: String, rows: List<SyncFieldVersionEntity>) {
        val sql = database.openHelper.writableDatabase
        for (part in rows.chunked(SQLITE_BIND_LIMIT / REGISTER_COLUMNS)) {
            SyncSnapshotCancellation.checkpoint()
            val values = part.joinToString(",") { "(?,?,?,?,?,?,?,?,?,?,?)" }
            val args = buildList<Any?>(part.size * REGISTER_COLUMNS) {
                for (row in part) {
                    add(row.syncSpaceId); add(row.entityType); add(row.entitySyncId); add(row.fieldId)
                    add(row.entityGeneration); add(row.versionToken); add(row.sourceOperationId); add(row.valueJson)
                    add(row.updatedAt); add(row.causalContextJson); add(row.logicalClock)
                }
            }
            sql.execSQL("""INSERT OR REPLACE INTO $table
                (syncSpaceId,entityType,entitySyncId,fieldId,entityGeneration,versionToken,sourceOperationId,
                 valueJson,updatedAt,causalContextJson,logicalClock) VALUES $values""", args.toTypedArray())
        }
    }

    private data class Pending<T>(val key: String, val bytes: Long, val value: T)

    /** 只接受同一输出根的断点，跨批次仍遵循数据库 BINARY 顺序。 */
    internal suspend fun progress(phase: Phase): SyncSnapshotInstallProgress? {
        val progress = database.snapshotInstallProgressDao().find(phase.manifest.snapshotBundleId, phase.name)
        check(progress == null || progress.rootHash == phase.manifest.rootHash) { "SNAPSHOT_CONFLICT: install progress names another root" }
        return progress
    }

    /** 写事务外准备下一项，超大记录独占一批；持锁区只包含业务写入及进度。 */
    private suspend fun <T> commitBatches(phase: Phase, next: suspend () -> Pending<T>?, write: suspend (List<T>) -> Unit) {
        var pending = next()
        while (pending != null) {
            SyncSnapshotCancellation.checkpoint()
            val batch = mutableListOf<T>()
            var lastKey = pending.key
            var bytes = 0L
            while (pending != null && batch.size < BATCH_ROWS) {
                if (batch.isNotEmpty() && bytes + pending.bytes > BATCH_BYTES) break
                batch.add(pending.value)
                lastKey = pending.key
                bytes += pending.bytes
                pending = next()
            }
            database.syncProjectionMutex.withLock {
                database.withTransaction {
                    val started = System.nanoTime()
                    write(batch)
                    database.snapshotInstallProgressDao().save(SyncSnapshotInstallProgress(phase.manifest.snapshotBundleId,
                        phase.name, phase.manifest.rootHash, lastKey))
                    SyncSnapshotTrace.transactionHold(System.nanoTime() - started)
                }
            }
            SyncSnapshotTrace.add(SyncSnapshotTrace.Work(batch.size.toLong(), bytes))
        }
    }

    /** 跨库动作自行提交真实同库 receipt，Reader 游标仅在动作返回后登记，不包住 Chat。 */
    suspend fun crossDatabase(phase: Phase, records: Sequence<SyncSnapshotRecord>, write: suspend (SyncSnapshotRecord) -> Unit) {
        val progress = progress(phase)
        for (source in records) {
            if (!pending(source.key, progress)) continue
            SyncSnapshotCancellation.checkpoint()
            check(!database.inTransaction()) { "Cross-database install cannot inherit Reader transaction" }
            val record = phase.prepare(source)
            database.syncProjectionMutex.withLock { write(record) }
            database.withTransaction {
                database.snapshotInstallProgressDao().save(SyncSnapshotInstallProgress(phase.manifest.snapshotBundleId,
                    phase.name, phase.manifest.rootHash, record.key))
            }
        }
    }

    /** SQLite BINARY 按 UTF-8 字节排序；UTF-16 字符串比较会漏掉补充平面的实体 ID。 */
    internal fun pending(key: String, progress: SyncSnapshotInstallProgress?): Boolean {
        val cursor = progress?.cursor ?: return true
        val left = key.toByteArray(Charsets.UTF_8)
        val right = cursor.toByteArray(Charsets.UTF_8)
        for (index in 0 until minOf(left.size, right.size)) {
            val difference = (left[index].toInt() and 0xff) - (right[index].toInt() and 0xff)
            if (difference != 0) return difference > 0
        }
        return left.size > right.size
    }

    companion object {
        /** 最低支持版本 SQLite 的单语句绑定上限；不改变原有事务和字节边界。 */
        private const val SQLITE_BIND_LIMIT = 999
        /** 候选与胜者共用全部十一列，包含来源、因果上下文和逻辑时钟。 */
        private const val REGISTER_COLUMNS = 11
        /** 每次写连接占用的最大记录数，单条超大正文独占一个批次。 */
        internal const val BATCH_ROWS = 256
        /** 按原始 UTF-8 载荷控制准备批次内存。 */
        private const val BATCH_BYTES = 2L * 1024L * 1024L
    }
}
