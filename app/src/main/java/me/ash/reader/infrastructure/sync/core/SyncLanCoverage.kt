package me.ash.reader.infrastructure.sync.core

import androidx.room.withTransaction
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.ash.reader.infrastructure.db.AndroidDatabase

/** 报告是单向进度记录，不是 GC 授权。每种报告独立单调推进，读旧值与写新值不可跨事务。 */
internal class SyncLanCoverage(private val database: AndroidDatabase) {
    /** 在写入前验证整批；晚到的旧报告不得覆盖新报告或只更新半批。 */
    suspend fun report(call: LanSpaceCall): LanHttpResponse {
        val action = call.action
        if (action !in kinds) return LanHttpResponse(404, "application/json", "{}")
        val name = checkNotNull(action)
        val value = SyncStrictJson.parse(call.request.body).jsonObject[name]
            ?: throw IllegalArgumentException("INVALID_COVERAGE: $name coverage is required")
        val records = value.jsonObject.flatMap { (lane, actors) ->
            require(lane.isNotBlank()) { "INVALID_COVERAGE: lane must not be blank" }
            actors.jsonObject.map { (actor, number) ->
                val seq = number.jsonPrimitive.longOrNull
                require(!number.jsonPrimitive.isString && seq != null && seq in 0L..MAX_PREFIX && actor.isNotBlank()) {
                    "INVALID_COVERAGE: invalid actor or prefix"
                }
                (lane to actor) to seq
            }
        }
        database.withTransaction { advance(call, name.uppercase(), records) }
        return LanHttpResponse(204, "", "")
    }

    /** 每条通道按 actor 独立合并；零前缀和重复报告不产生写放大。 */
    private suspend fun advance(call: LanSpaceCall, kind: String, records: List<Pair<Pair<String, String>, Long>>) {
        val dao = database.syncPeerCoverageReportDao()
        val current = dao.list(call.space, call.peer, kind).associateBy { it.replicationLaneId to it.actorIncarnationId }
        val now = System.currentTimeMillis()
        for ((key, seq) in records) {
            if (seq <= (current[key]?.sequence ?: 0L)) continue
            dao.upsert(SyncPeerCoverageReportEntity(
                syncSpaceId = call.space, peerDeviceId = call.peer, coverageKind = kind,
                replicationLaneId = key.first, actorIncarnationId = key.second, sequence = seq, updatedAt = now,
            ))
        }
    }

    private companion object {
        /** 只接纳既有三类单独的进度回执。 */
        val kinds = setOf("received", "applied", "retained")
        /** 与桌面端可无损表示的最大序号一致。 */
        const val MAX_PREFIX = 9_007_199_254_740_991L
    }
}
