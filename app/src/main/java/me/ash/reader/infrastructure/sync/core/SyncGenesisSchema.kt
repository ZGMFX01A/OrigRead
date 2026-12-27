package me.ash.reader.infrastructure.sync.core

import androidx.sqlite.db.SupportSQLiteDatabase

/** v16 引入的单包快照及分片使用原始表结构，后续分页库不参与这次迁移。 */
internal fun createGenesisSnapshotTables(db: SupportSQLiteDatabase) {
    db.execSQL(
        "CREATE TABLE IF NOT EXISTS sync_snapshot_bundle (" +
            "snapshotBundleId TEXT NOT NULL, syncSpaceId TEXT NOT NULL, snapshotClass TEXT NOT NULL, " +
            "schemaVersion INTEGER NOT NULL, snapshotEpoch INTEGER NOT NULL, crossDbCutId TEXT NOT NULL, " +
            "replicationPolicyHash TEXT NOT NULL, requiredCoreShardIdsJson TEXT NOT NULL, " +
            "shardDescriptorsJson TEXT NOT NULL, authStabilityCheckpointId TEXT, rootHash TEXT NOT NULL, " +
            "createdByDeviceId TEXT NOT NULL, createdAt INTEGER NOT NULL, PRIMARY KEY(snapshotBundleId))"
    )
    db.execSQL(
        "CREATE INDEX IF NOT EXISTS index_sync_snapshot_bundle_syncSpaceId_createdAt " +
            "ON sync_snapshot_bundle(syncSpaceId, createdAt)"
    )
    db.execSQL(
        "CREATE UNIQUE INDEX IF NOT EXISTS index_sync_snapshot_bundle_syncSpaceId_rootHash " +
            "ON sync_snapshot_bundle(syncSpaceId, rootHash)"
    )
    db.execSQL(
        "CREATE TABLE IF NOT EXISTS sync_snapshot_shard (" +
            "snapshotBundleId TEXT NOT NULL, syncSpaceId TEXT NOT NULL, replicationLaneId TEXT NOT NULL, " +
            "frontierByActorJson TEXT NOT NULL, receivedCoverageSummaryJson TEXT NOT NULL, " +
            "entityStateJson TEXT NOT NULL, fieldVersionStateJson TEXT NOT NULL, " +
            "causalMergeMetadataJson TEXT NOT NULL, genesisCoverageJson TEXT NOT NULL, " +
            "deletionSummaryJson TEXT NOT NULL, generationSummaryJson TEXT NOT NULL, " +
            "blobManifestIndexJson TEXT NOT NULL, blobReferenceIndexJson TEXT NOT NULL, " +
            "shardHash TEXT NOT NULL, PRIMARY KEY(snapshotBundleId, replicationLaneId))"
    )
    db.execSQL(
        "CREATE INDEX IF NOT EXISTS index_sync_snapshot_shard_syncSpaceId_replicationLaneId " +
            "ON sync_snapshot_shard(syncSpaceId, replicationLaneId)"
    )
}
