package me.ash.reader.infrastructure.sync.core

import android.database.sqlite.SQLiteDatabase
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

/** 专用快照库的 lease、未完成容量预约与无引用后继回收。 */
internal class SyncSnapshotLifecycle(
    private val database: SQLiteDatabase,
    private val receipts: SyncSnapshotValidationCache,
) {
    val budget = SyncSnapshotResourceBudget(database)
    private val active = mutableMapOf<String, MutableSet<String>>()
    private data class Stored(val id: Long, val bundle: String, val state: String, val updated: Long)
    private data class Scope(val policy: String, val lanes: Set<String>, val type: String, val author: String)
    private data class Head(val row: Stored, val scope: Scope, val coverage: SyncCoverage, val root: String)
    init {
        database.execSQL("CREATE TABLE IF NOT EXISTS sync_snapshot_lease(bundle_id TEXT NOT NULL,owner TEXT NOT NULL,expires_at INTEGER NOT NULL,PRIMARY KEY(bundle_id,owner))")
        database.execSQL("CREATE TABLE IF NOT EXISTS sync_snapshot_reservation(bundle_id TEXT PRIMARY KEY,peer TEXT NOT NULL,bytes INTEGER NOT NULL,updated_at INTEGER NOT NULL)")
        database.execSQL("CREATE TABLE IF NOT EXISTS sync_snapshot_job_input(job_id TEXT NOT NULL,bundle_id TEXT NOT NULL,PRIMARY KEY(job_id,bundle_id))")
    }

    /** 每 Peer 512 MiB、全局 1 GiB，与既有 LAN 暂存配置一致，不静默丢弃超额页面。 */
    fun reserve(manifest: SyncPagedSnapshotManifest, peer: String, now: Long) = atomic {
        // 容量不足时名额和磁盘预算一起回滚，避免拒绝的第十七份清单留下虚假占用。
        reserveLocked(manifest, peer, now)
    }

    /** 相同根只占一个接收名额，检查和登记在同一页库事务内完成。 */
    private fun reserveLocked(manifest: SyncPagedSnapshotManifest, peer: String, now: Long) {
        val bytes = manifest.lanes.sumOf { it.pageHashes.size.toLong() * SNAPSHOT_PAGE_BYTES }
        budget.reserve(manifest.snapshotBundleId, bytes)
        val present = database.rawQuery("SELECT 1 FROM sync_snapshot_reservation WHERE bundle_id=?", arrayOf(manifest.snapshotBundleId)).use { it.moveToFirst() }
        if (present) return
        database.rawQuery("SELECT COALESCE(SUM(bytes),0),COALESCE(SUM(CASE WHEN peer=? THEN bytes ELSE 0 END),0),COUNT(CASE WHEN peer=? THEN 1 END) FROM sync_snapshot_reservation", arrayOf(peer, peer)).use {
            it.moveToFirst()
            require(bytes + it.getLong(0) <= TOTAL_BYTES && bytes + it.getLong(1) <= PEER_BYTES && it.getInt(2) < PEER_MANIFESTS) { "SNAPSHOT_STAGING_LIMIT: insufficient temporary capacity" }
        }
        if (database.path != ":memory:") require(java.io.File(database.path).usableSpace >= bytes * STORAGE_COPIES + SNAPSHOT_PAGE_BYTES) {
            "SNAPSHOT_STAGING_LIMIT: insufficient free disk space"
        }
        database.execSQL("INSERT INTO sync_snapshot_reservation VALUES(?,?,?,?)", arrayOf(manifest.snapshotBundleId, peer, bytes, now))
    }

    /** 每个真实页请求刷新续传期限，活动会话不能被后台回收。 */
    fun pin(bundle: String, owner: String = UUID.randomUUID().toString(), now: Long = System.currentTimeMillis()): String {
        // 抢占回收与新租约由同一 SQLite 写连接裁决，不能在分批删除期间交出残缺视图。
        database.compileStatement("""INSERT OR REPLACE INTO sync_snapshot_lease SELECT ?,?,?
            WHERE NOT EXISTS(SELECT 1 FROM sync_paged_snapshot WHERE snapshot_bundle_id=? AND state='RETIRING')""").use {
            it.bindAllArgsAsStrings(arrayOf(bundle, owner, (now + RETENTION_MS).toString(), bundle))
            check(it.executeInsert() != -1L) { "SNAPSHOT_JOB_BUSY: Snapshot is being retired" }
        }
        database.execSQL("UPDATE sync_snapshot_reservation SET updated_at=? WHERE bundle_id=?", arrayOf(now, bundle))
        return owner
    }
    /** 复制或压缩期间固定每个输入和输出，仅在本消费者退出时释放租约。 */
    suspend fun <T> withLease(bundle: String, action: suspend () -> T): T {
        val owner = hold(bundle)
        return withSyncRelease({ release(bundle, owner) }, action)
    }

    /** 安装、合并和正文消费共用会话租约，长会话不因续传期限而被回收。 */
    fun hold(bundle: String): String {
        val owner = UUID.randomUUID().toString()
        synchronized(active) { active.getOrPut(bundle) { mutableSetOf() }.add(owner) }
        try {
            return pin(bundle, owner)
        } catch (error: Exception) {
            // 预约写入失败不能留下虚构的活动消费者，原始数据库错误继续暴露。
            synchronized(active) { active[bundle]?.remove(owner); if (active[bundle]?.isEmpty() == true) active.remove(bundle) }
            throw error
        }
    }
    /** 只释放本消费者，其他 Peer 的相同 root 保持受保护。 */
    fun release(bundle: String, owner: String) {
        database.delete("sync_snapshot_lease", "bundle_id=? AND owner=?", arrayOf(bundle, owner))
        synchronized(active) {
            active[bundle]?.remove(owner)
            if (active[bundle]?.isEmpty() == true) active.remove(bundle)
        }
    }
    /** 页面发布只是中间阶段，预约保留到安装、尾部和正文全部完成。 */
    fun published(bundle: String) { database.execSQL("UPDATE sync_snapshot_reservation SET updated_at=? WHERE bundle_id=?", arrayOf(System.currentTimeMillis(), bundle)) }

    /** 完整安装或捕获成功后，原子结清该作业拥有的预约和输入依赖。 */
    fun completed(bundle: String) = atomic {
        budget.complete(bundle)
        database.delete("sync_snapshot_reservation", "bundle_id=?", arrayOf(bundle))
        database.delete("sync_snapshot_job_input", "job_id=?", arrayOf(bundle))
    }

    /** 派生副本只结清自身的复制任务；相同 ID 被动接收或重复导出不能冒领安装名额。 */
    fun finishCopy(bundle: String, source: String) = atomic {
        if (inputs(bundle) == listOf(source)) {
            database.delete("sync_snapshot_job_input", "job_id=?", arrayOf(bundle))
            if (!receiving(bundle)) budget.complete(bundle)
        }
    }

    /** 主动拉取不经过被动安装器；正文消费结束才能释放接收预约，不能撤掉同根的安装任务。 */
    fun finishDownload(bundle: String) = atomic {
        if (!receiving(bundle)) {
            budget.complete(bundle)
            database.delete("sync_snapshot_reservation", "bundle_id=?", arrayOf(bundle))
        }
    }

    /** 已认证的同一对端改发新头时，旧主动下载只保留页和断点，不能永久占用未完成传输名额。 */
    fun supersedeDownloads(current: SyncPagedSnapshotManifest, protected: Set<String>) = atomic {
        val sql = """SELECT r.bundle_id FROM sync_snapshot_reservation r
            JOIN sync_paged_snapshot s ON s.snapshot_bundle_id=r.bundle_id
            WHERE s.sync_space_id=? AND r.peer=? AND r.bundle_id<>?
            AND NOT EXISTS(SELECT 1 FROM sync_paged_snapshot_receive_journal j WHERE j.snapshot_bundle_id=r.bundle_id)
            AND NOT EXISTS(SELECT 1 FROM sync_snapshot_job_input i WHERE i.bundle_id=r.bundle_id OR i.job_id=r.bundle_id)"""
        // 崩溃可能留下磁盘租约，租约继续保护字节；只有进程内仍活跃的消费者需要持有传输名额。
        val args = arrayOf(current.syncSpaceId, current.authorDeviceId, current.snapshotBundleId)
        val abandoned = database.rawQuery(sql, args).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        for (bundle in abandoned) {
            if (bundle !in protected && synchronized(active) { bundle !in active }) finishDownload(bundle)
        }
    }

    /** 被动接收与 COMMITTING 的真正终态由安装器负责。 */
    private fun receiving(bundle: String): Boolean = database.rawQuery(
        "SELECT 1 FROM sync_paged_snapshot_receive_journal WHERE snapshot_bundle_id=? AND state<>'READY'",
        arrayOf(bundle),
    ).use { it.moveToFirst() }

    /** 嵌入接收事务时沿用外层事务，独立收口则只持有短写锁。 */
    private fun atomic(action: () -> Unit) {
        if (database.inTransaction()) return action()
        database.beginTransaction()
        try {
            action()
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    /** 同一空间内按策略、实际范围、类别、作者分组；仅完整覆盖历史和 Genesis 的后继可替代旧根。 */
    fun collect(space: String, now: Long, protected: Set<String>): Int {
        database.delete("sync_snapshot_lease", "expires_at<=?", arrayOf(now.toString()))
        val rows = database.rawQuery(
            "SELECT rowid,snapshot_bundle_id,state,updated_at FROM sync_paged_snapshot WHERE sync_space_id=? ORDER BY updated_at DESC",
            arrayOf(space),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(Stored(cursor.getLong(0), cursor.getString(1), cursor.getString(2), cursor.getLong(3)))
            }
        }
        val candidates = rows.filter { it.bundle !in protected && it.updated <= now - RETENTION_MS }
        if (candidates.isEmpty()) return 0
        val heads = rows.filter { it.state == "VERIFIED" }.map { head(space, it) }
        val observations = baselines(space)
        val successors = mutableMapOf<String, Head>()
        for (group in heads.groupBy { it.scope }.values) {
            val verified = group.filter { receipts.indexed(it.row.bundle, it.root) }
            for (old in group) {
                val next = verified.firstOrNull { covers(it, old, observations) } ?: continue
                successors[old.row.bundle] = next
            }
        }
        var removed = 0
        for (row in candidates) {
            if (!claimRetirement(row, successors[row.bundle])) continue
            remove(row.bundle)
            removed++
        }
        if (removed > 0) SyncSnapshotContentCleanup.sources(database)
        return removed
    }

    /** 只保留轻量比较字段；完整清单分块读取，不让 CursorWindow 装入所有页面哈希。 */
    private fun head(space: String, row: Stored): Head {
        val text = SyncPagedSnapshotText.read(database, SyncPagedSnapshotText.Source.MANIFEST, row.id)
        val manifest = Json.decodeFromString<SyncPagedSnapshotManifest>(text)
        check(manifest.snapshotBundleId == row.bundle && manifest.syncSpaceId == space) {
            "SNAPSHOT_CORRUPTED: GC manifest identity changed"
        }
        val lanes = manifest.lanes.mapTo(mutableSetOf()) { it.replicationLaneId }
        val scope = Scope(manifest.policyHash, lanes, manifest.snapshotClass, manifest.authorDeviceId)
        check(SyncPagedSnapshotWire.rootHash(manifest) == manifest.rootHash) {
            "SNAPSHOT_CORRUPTED: GC manifest root changed"
        }
        return Head(row, scope, manifest.coverage, manifest.rootHash)
    }

    /** 先按轻量索引取出整组 Genesis 身份，不为每个根对重复解码或读取正文。 */
    private fun baselines(space: String): Map<String, Set<Pair<String, String>>> {
        val result = mutableMapOf<String, MutableSet<Pair<String, String>>>()
        database.rawQuery("""SELECT r.snapshot_bundle_id,r.replication_lane_id,r.record_json
            FROM sync_paged_snapshot s JOIN sync_paged_snapshot_record r USING(snapshot_bundle_id)
            WHERE s.sync_space_id=? AND s.state='VERIFIED' AND r.kind='GENESIS'""", arrayOf(space)).use { cursor ->
            while (cursor.moveToNext()) {
                val record = SyncSnapshotRecordCodec.decode(cursor.getString(2))
                val id = record.value.getValue("genesisBaselineId").jsonPrimitive.content
                result.getOrPut(cursor.getString(0)) { mutableSetOf() }.add(cursor.getString(1) to id)
            }
        }
        return result
    }

    /** 不同域即使具有同名 Genesis 也不能互相代替，缺口和不可比较前缀均保留。 */
    private fun covers(next: Head, old: Head, observations: Map<String, Set<Pair<String, String>>>): Boolean =
        next.row.updated > old.row.updated && coverageDominates(next.coverage, old.coverage) &&
            observations[next.row.bundle].orEmpty().containsAll(observations[old.row.bundle].orEmpty())

    /** 删除前再确认代次、租约和暂停依赖；分批删除中断后不能把残缺内容当成 VERIFIED。 */
    private fun claimRetirement(row: Stored, successor: Head?): Boolean {
        var claimed = false
        atomic {
            val bundle = row.bundle
            if (synchronized(active) { bundle in active }) return@atomic
            // 页、记录、来源或派生索引变化都会推进 revision；必须在同一写锁内复核后继回执。
            if (row.state == "VERIFIED" && (successor == null || !receipts.indexed(successor.row.bundle, successor.root))) return@atomic
            val sql = """UPDATE sync_paged_snapshot SET state='RETIRING'
                WHERE snapshot_bundle_id=? AND state=? AND updated_at=?
                AND NOT EXISTS(SELECT 1 FROM sync_snapshot_resource_budget WHERE bundle=?)
                AND NOT EXISTS(SELECT 1 FROM sync_snapshot_job_input WHERE bundle_id=? OR job_id=?)
                AND NOT EXISTS(SELECT 1 FROM sync_snapshot_reservation WHERE bundle_id=?)
                AND NOT EXISTS(SELECT 1 FROM sync_snapshot_lease WHERE bundle_id=?)"""
            database.compileStatement(sql).use { statement ->
                statement.bindAllArgsAsStrings(arrayOf(bundle, row.state, row.updated.toString(), bundle, bundle, bundle, bundle, bundle))
                claimed = statement.executeUpdateDelete() == 1
            }
        }
        return claimed
    }

    /** 固定输入必须一次登记，不能在崩溃时只保留合并的单侧根。 */
    fun protectInputs(job: String, inputBundles: Set<String>) {
        require(inputBundles.isNotEmpty()) { "SNAPSHOT_JOB_CONFLICT: merge has no fixed inputs" }
        database.beginTransaction()
        try {
            val existing = inputs(job).toSet()
            require(existing.isEmpty() || existing == inputBundles) { "SNAPSHOT_JOB_CONFLICT: merge input roots changed" }
            for (input in inputBundles) database.execSQL("INSERT OR IGNORE INTO sync_snapshot_job_input VALUES(?,?)", arrayOf(job, input))
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    /** 旧版 hash owner 只允许从原 job_input 读取两侧，不重建当前远端目标。 */
    fun inputs(job: String): List<String> = database.rawQuery(
        "SELECT bundle_id FROM sync_snapshot_job_input WHERE job_id=? ORDER BY bundle_id", arrayOf(job),
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }

    /** 已完成根的周期复验只使用短期预算，不把复验变成新的接收任务。 */
    fun hasUnreleasedWork(bundle: String): Boolean = database.rawQuery(
        "SELECT 1 FROM sync_snapshot_reservation WHERE bundle_id=? UNION ALL " +
            "SELECT 1 FROM sync_snapshot_resource_budget WHERE bundle=? LIMIT 1",
        arrayOf(bundle, bundle),
    ).use { it.moveToFirst() }

    /** 内核 journal 的 root 由调用者显式保护，不能因本机 TTL 破坏未完成安装。 */
    private fun remove(bundle: String) {
        SyncSnapshotContentCleanup.content(database, bundle)
        SyncSnapshotContentCleanup.tail(database, bundle)
        listOf("sync_paged_snapshot_receive_journal", "sync_paged_snapshot").forEach {
            database.delete(it, "snapshot_bundle_id=?", arrayOf(bundle))
        }
        database.delete("sync_snapshot_revision", "bundle_id=?", arrayOf(bundle))
        database.delete("sync_snapshot_reservation", "bundle_id=?", arrayOf(bundle))
        database.delete("sync_snapshot_batch_progress", "job_id=?", arrayOf(bundle))
        database.delete("sync_snapshot_resource_usage", "bundle=?", arrayOf(bundle))
        database.delete("sync_snapshot_resource_usage_version", "bundle=?", arrayOf(bundle))
        database.delete("sync_snapshot_index_receipt", "bundle=?", arrayOf(bundle))
    }
    companion object {
        /** 复用现有 LAN 暂存 TTL。 */
        private const val RETENTION_MS = 24L * 60L * 60L * 1000L
        /** 单 Peer 未完成接收容量。 */
        private const val PEER_BYTES = 512L * 1024L * 1024L
        /** 全局未完成接收容量。 */
        private const val TOTAL_BYTES = 1024L * 1024L * 1024L
        /** 空 manifest 也计入单 Peer 名额，防止仅堆积元数据。 */
        private const val PEER_MANIFESTS = 16
        /** 页面和记录索引均占空间，额外保留一个最大页面的写入余量。 */
        private const val STORAGE_COPIES = 2
    }
}
