package com.tdee.app.data

import java.time.Clock

/**
 * Orchestrates a Health Connect → Room sync for weight entries.
 *
 * Dedup contract
 * --------------
 * Each [HcWeight.uid] is stored as [WeightEntryEntity.healthConnectUid]. The DB schema
 * carries a UNIQUE index on (userId, healthConnectUid) ([idx_weight_user_hc_uid]).
 * Inserts use [WeightEntryDao.insertIgnoreDuplicates] (ON CONFLICT IGNORE), so:
 *   - re-syncing a record that already exists is a no-op (returns -1, not counted).
 *   - syncing a superset of previous records inserts only the new ones.
 *   - records from other users are never touched.
 *
 * @param source       Source seam; swap with [FakeHealthConnectSource] in tests.
 * @param weightDao    Room DAO for weight_entry table.
 * @param currentUser  Provides the active user id.
 * @param clock        Source of "now" for [WeightEntryEntity.createdAt]; use [Clock.fixed]
 *                     in tests for determinism.
 */
class HealthConnectSyncManager(
    private val source: HealthConnectSource,
    private val weightDao: WeightEntryDao,
    private val currentUser: CurrentUser,
    private val clock: Clock,
) {

    /**
     * Pull weight records from Health Connect and insert new ones into Room.
     *
     * @param fullHistory  When true, reads all available HC history (since = null).
     *                     This is the weight-history pre-seed path, called once after
     *                     the user grants permission. When false, reads only records
     *                     at or after the most recent existing HEALTH_CONNECT entry's
     *                     timestamp for the current user (incremental sync).
     *
     * @return The count of rows actually inserted (duplicates don't count).
     */
    suspend fun sync(fullHistory: Boolean): Int {
        val userId = currentUser.userId()

        val since =
            if (fullHistory) null else weightDao.getLatestTimestamp(userId, WeightSource.HEALTH_CONNECT)
        val now = clock.instant()
        val entries = source.readWeights(since).map {
            WeightEntryEntity(
                userId = userId,
                timestamp = it.time,
                weightKg = it.weightKg,
                bodyFatPct = it.bodyFatPct,
                source = WeightSource.HEALTH_CONNECT,
                healthConnectUid = it.uid,
                createdAt = now,
            )
        }
        return weightDao.insertIgnoreDuplicates(entries).count { it != -1L }
    }
}
