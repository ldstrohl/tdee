package com.tdee.app.data

import com.tdee.domain.DailyIntake
import com.tdee.domain.GoalProjector
import com.tdee.domain.KalmanTdeeEngine
import com.tdee.domain.Projection
import com.tdee.domain.TargetCalculator
import com.tdee.domain.Targets
import com.tdee.domain.TdeeEstimate
import com.tdee.domain.TdeeMethod
import com.tdee.domain.UserProfile
import com.tdee.domain.kgToLb
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.random.Random

/** Input type used by [TdeeRepository.addFoodGroup] and [TdeeRepository.addFood] callers. */
data class NewFoodItem(
    val name: String,
    val kcal: Double,
    val proteinG: Double,
    val fatG: Double,
    val carbG: Double,
    val grams: Double?,
    val factor: Double = 1.0,
)

/**
 * Scales [NewFoodItem.kcal], [NewFoodItem.proteinG], [NewFoodItem.fatG], [NewFoodItem.carbG], and
 * (when non-null) [NewFoodItem.grams] by [factor]. [NewFoodItem.name] is unchanged.
 * [NewFoodItem.factor] accumulates (`factor = factor * this factor`), tracking the cumulative
 * multiplier vs. the item's native single-serving values. `factor = 1.0` is an exact no-op.
 */
fun NewFoodItem.scaledBy(factor: Double): NewFoodItem = copy(
    kcal = kcal * factor,
    proteinG = proteinG * factor,
    fatG = fatG * factor,
    carbG = carbG * factor,
    grams = grams?.let { it * factor },
    factor = this.factor * factor,
)

/** Applies [scaledBy] to every item in the list. */
fun List<NewFoodItem>.scaledBy(factor: Double): List<NewFoodItem> = map { it.scaledBy(factor) }

/** Single-engine-build snapshot of the values the dashboard needs, returned by [TdeeRepository.dashboardSnapshot]. */
data class DashboardSnapshot(
    val estimate: TdeeEstimate,
    val trendKg: Double,
    val targets: Targets,
)

/**
 * Integration layer between the Room data layer and the domain TDEE engine.
 *
 * All compute functions require that a [UserProfileEntity] exists in the database for the current
 * user (onboarding guarantees this before any of these are called). If no profile is found for
 * [currentUser], they throw [IllegalStateException] with message "No user profile".
 *
 * @param currentUser  provides the id of the active user; today returns a stable local UUID,
 *   later replaced by a real auth-backed impl without changing this class.
 * @param zone  zone used for log-day bucketing; pass [ZoneId.of]("UTC") in tests.
 * @param clock source of "now"; pass [Clock.fixed] in tests for determinism.
 */
class TdeeRepository(
    private val profileDao: UserProfileDao,
    private val weightDao: WeightEntryDao,
    private val foodDao: FoodEntryDao,
    private val targetDao: TargetPeriodDao,
    private val trendCacheDao: WeightTrendCacheDao,
    private val savedMealDao: SavedMealDao,
    private val currentUser: CurrentUser,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val clock: Clock = Clock.systemDefaultZone(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    // -----------------------------------------------------------------------
    // Internal helpers
    // -----------------------------------------------------------------------

    /**
     * Load all data for the current user and build a [KalmanTdeeEngine]. Caller must already be
     * on a background thread (the suspend DAO calls satisfy this when used with Room's coroutine
     * dispatcher, but we wrap each public function in withContext(IO) to be explicit).
     */
    /** The start instant of the log-day [date], given [dayStartHour]: midnight of [date] in [zone] shifted forward by [dayStartHour] hours. */
    private fun logDayStart(date: LocalDate, dayStartHour: Int): Instant =
        date.atStartOfDay(zone).toInstant().plusSeconds(dayStartHour.toLong() * 3600)

    // Cohesive slices extracted from this class; the repository stays the single public seam and
    // delegates to them. They share this class's [logDayStart] helper (no duplication).
    private val csvExporter = CsvExporter(
        profileDao, weightDao, foodDao, currentUser, zone, ::logDayStart,
    )
    private val chartSeriesBuilder = ChartSeriesBuilder(
        profileDao, weightDao, foodDao, currentUser, zone, clock, ::logDayStart,
    )

    private suspend fun buildEngine(): Pair<KalmanTdeeEngine, UserProfile> {
        val uid = currentUser.userId()
        val profileEntity = profileDao.get(uid)
            ?: throw IllegalStateException("No user profile")
        val profile = profileEntity.toDomain()
        val samples = weightDao.getAll(uid).toWeightSamples()
        val intake = foodDao.getActive(uid).toDailyIntake(zone, profile.dayStartHour)
        return KalmanTdeeEngine(samples, intake, profile, zone) to profile
    }

    /** Estimate + trend weight from a single [buildEngine] call, evaluated at [clock]'s current instant. */
    private data class EngineSnapshot(
        val estimate: TdeeEstimate,
        val trendKg: Double,
        val profile: UserProfile,
    )

    /**
     * Builds the engine once and evaluates both [TdeeEstimate] and trend weight at [clock]'s
     * current instant. Shared by [currentEstimate], [currentTrendKg], [proposedTargets], and
     * [dashboardSnapshot] so their semantics can't drift apart.
     */
    private suspend fun computeEngineSnapshot(): EngineSnapshot {
        val (engine, profile) = buildEngine()
        val now = clock.instant()
        return EngineSnapshot(engine.estimateAt(now), engine.weightTrendAt(now), profile)
    }

    // -----------------------------------------------------------------------
    // Public API
    // -----------------------------------------------------------------------

    /** Returns the current TDEE estimate evaluated at [clock]'s current instant. */
    suspend fun currentEstimate(): TdeeEstimate = withContext(ioDispatcher) {
        computeEngineSnapshot().estimate
    }

    /** Returns the current trend weight in kg evaluated at [clock]'s current instant. */
    suspend fun currentTrendKg(): Double = withContext(ioDispatcher) {
        computeEngineSnapshot().trendKg
    }

    /**
     * Derives daily calorie/macro targets from the current estimate and profile goal.
     * Builds the engine once internally to avoid redundant DB reads.
     */
    suspend fun proposedTargets(): Targets = withContext(ioDispatcher) {
        val snapshot = computeEngineSnapshot()
        TargetCalculator.targets(snapshot.estimate, snapshot.trendKg, snapshot.profile)
    }

    /**
     * The dashboard's one-shot read model: current [TdeeEstimate], trend weight (kg), and the
     * active [Targets] (latest [TargetPeriodEntity], falling back to the live engine proposal) —
     * all derived from a single engine build instead of the three separate calls
     * [currentEstimate]/[currentTrendKg]/[activeTargets] would each perform on their own.
     */
    suspend fun dashboardSnapshot(): DashboardSnapshot = withContext(ioDispatcher) {
        val snapshot = computeEngineSnapshot()
        val proposed = TargetCalculator.targets(snapshot.estimate, snapshot.trendKg, snapshot.profile)
        val uid = currentUser.userId()
        val targets = targetDao.getLatest(uid)?.toTargets() ?: proposed
        DashboardSnapshot(snapshot.estimate, snapshot.trendKg, targets)
    }

    // -----------------------------------------------------------------------
    // Check-in (Module 8): active targets, due check, proposal, commit
    // -----------------------------------------------------------------------

    /**
     * The targets the dashboard should display: the most recent [TargetPeriodEntity] for the
     * current user (latest by `startDate`, tie-broken by `acceptedAt`) mapped to [Targets].
     *
     * Falls back to the live [proposedTargets] when the user has no period yet — i.e. before the
     * first check-in or manual edit exists, the dashboard shows what the engine recommends.
     */
    suspend fun activeTargets(): Targets = withContext(ioDispatcher) {
        val uid = currentUser.userId()
        targetDao.getLatest(uid)?.toTargets() ?: proposedTargets()
    }

    /**
     * Whether a weekly check-in is due. True when:
     *   - the user has no target period yet (never checked in), OR
     *   - the latest period's `startDate` is ≥ 7 days before today's log-day.
     *
     * Drives the weekly "check-in due" prompt; the app never acts on this on its own — it only
     * surfaces the flag for the user to accept.
     */
    suspend fun checkinDue(): Boolean = withContext(ioDispatcher) {
        val uid = currentUser.userId()
        val latest = targetDao.getLatest(uid) ?: return@withContext true
        val profileEntity = profileDao.get(uid)
            ?: throw IllegalStateException("No user profile")
        val today = logDay(clock.instant(), zone, profileEntity.dayStartHour)
        !latest.startDate.isAfter(today.minusDays(7))
    }

    /**
     * Days between today's log-day and the log-day of the most recent weight entry, or null if the
     * user has no weight entries yet. Drives the "weigh-in reminder" dashboard nudge.
     */
    suspend fun daysSinceLastWeighIn(): Long? = withContext(ioDispatcher) {
        val uid = currentUser.userId()
        val latestTimestamp = weightDao.getLatestTimestamp(uid) ?: return@withContext null
        val profileEntity = profileDao.get(uid)
            ?: throw IllegalStateException("No user profile")
        val today = logDay(clock.instant(), zone, profileEntity.dayStartHour)
        val lastWeighInDay = logDay(latestTimestamp, zone, profileEntity.dayStartHour)
        ChronoUnit.DAYS.between(lastWeighInDay, today)
    }

    /**
     * Builds the read-model a check-in screen shows: current TDEE, a 7-day summary
     * (avg complete-day intake + trend change in lb), the active period's targets (or null),
     * and the live engine-proposed targets.
     *
     * The 7-day window matches the engine's convention: it ends the day BEFORE today's log-day
     * (the in-progress day is excluded). `last7AvgIntakeKcal` averages COMPLETE intake days in
     * `[today-7 .. today-1]`; `trendChangeLb` is trend(today) − trend(today − 7 days) converted to lb.
     */
    suspend fun proposeCheckin(): CheckinProposal = withContext(ioDispatcher) {
        val uid = currentUser.userId()
        val (engine, profile) = buildEngine()
        val now = clock.instant()
        val estimate = engine.estimateAt(now)
        val trendKg = engine.weightTrendAt(now)
        val proposed = TargetCalculator.targets(estimate, trendKg, profile)

        val today = logDay(now, zone, profile.dayStartHour)
        val windowEnd = today.minusDays(1)
        val windowStart = windowEnd.minusDays(6) // 7 inclusive log-days

        val intakeList = foodDao.getActive(uid).toDailyIntake(zone, profile.dayStartHour)
        val completeKcals = intakeList.filter {
            it.complete && !it.date.isBefore(windowStart) && !it.date.isAfter(windowEnd)
        }.map { it.kcal }
        val last7AvgIntakeKcal = if (completeKcals.isEmpty()) null else completeKcals.average()

        // Trend change over the last 7 days (lb): trend now minus trend a week ago, or minus the
        // trend restart if that is more recent, so the change never spans a tracking gap.
        val segmentStart = engine.trendSegmentStart(now)
        val weekAgo = today.minusDays(7)
        val fromDay = if (segmentStart != null && segmentStart.isAfter(weekAgo)) segmentStart else weekAgo
        val trendChangeKg = engine.weightTrendAt(now) -
            engine.weightTrendAt(logDayStart(fromDay, profile.dayStartHour))
        val trendChangeLb = kgToLb(trendChangeKg)

        val current = targetDao.getLatest(uid)?.toTargets()

        CheckinProposal(
            tdeeKcal = estimate.valueKcal,
            calibrating = estimate.calibrating,
            last7AvgIntakeKcal = last7AvgIntakeKcal,
            trendChangeLb = trendChangeLb,
            currentTargets = current,
            proposedTargets = proposed,
        )
    }

    /**
     * Writes a NEW active target period for the current user, effective immediately (it becomes
     * the period [activeTargets] returns and flips [checkinDue] to false).
     *
     * This is the single write path shared by BOTH check-in flows:
     *   - "Accept check-in" (weekly or on-demand) passes the proposed targets, and
     *   - "Manual target edit" passes the user-edited targets.
     * Both take effect immediately — there is no in-period immutability. The app never calls this
     * on its own; it only runs in response to an explicit user accept or edit.
     *
     * The new period spans `[today, today + 7 days]`, records [tdeeAtCheckinKcal] as the immutable
     * snapshot of what we believed when targets were set, and stamps `acceptedAt = clock.instant()`.
     */
    suspend fun commitTargets(targets: Targets, tdeeAtCheckinKcal: Double) =
        withContext(ioDispatcher) {
            val uid = currentUser.userId()
            val profileEntity = profileDao.get(uid)
                ?: throw IllegalStateException("No user profile")
            val today = logDay(clock.instant(), zone, profileEntity.dayStartHour)
            targetDao.insert(
                TargetPeriodEntity(
                    userId = uid,
                    startDate = today,
                    endDate = today.plusDays(7),
                    tdeeAtCheckin = tdeeAtCheckinKcal,
                    calorieTarget = targets.calorieTargetKcal,
                    proteinTargetG = targets.proteinG,
                    fatTargetG = targets.fatG,
                    carbTargetG = targets.carbG,
                    acceptedAt = clock.instant(),
                )
            )
        }

    /**
     * Projects when [goalKg] is reached at [scenarioIntakeKcal] daily intake.
     *
     * @param scenarioIntakeKcal hypothetical daily intake in kcal (caller converts lb→kg before
     *   passing goalKg if needed — this function expects SI units throughout).
     * @param goalKg target body weight in kg.
     */
    suspend fun project(scenarioIntakeKcal: Double, goalKg: Double): Projection =
        withContext(ioDispatcher) {
            val (engine, profile) = buildEngine()
            val now = clock.instant()
            val estimate = engine.estimateAt(now)
            val trendKg = engine.weightTrendAt(now)
            GoalProjector.project(scenarioIntakeKcal, estimate, trendKg, goalKg, now, zone, profile)
        }

    /**
     * Rebuilds [WeightTrendCacheEntity] rows for every log-day from the first aggregated
     * weight day through the current log-day (inclusive) for the current user.
     *
     * Each row stores the trend weight and TDEE estimate that the engine produces
     * when queried at an instant that maps to that log-day (specifically: midnight of
     * that date in [zone] shifted forward by [UserProfile.dayStartHour] hours, which
     * lands exactly at the start of the log-day boundary).
     *
     * The engine runs its filter once (O(N)) and each day is a lookup.
     *
     * No-op if there are no weight samples.
     */
    suspend fun recomputeTrendCache() = withContext(ioDispatcher) {
        val uid = currentUser.userId()
        val profileEntity = profileDao.get(uid)
            ?: throw IllegalStateException("No user profile")
        val profile = profileEntity.toDomain()
        val samples = weightDao.getAll(uid).toWeightSamples()
        val intake = foodDao.getActive(uid).toDailyIntake(zone, profile.dayStartHour)

        if (samples.isEmpty()) return@withContext

        val engine = KalmanTdeeEngine(samples, intake, profile, zone)

        // Determine iteration range: first measured day through current log-day.
        val firstDay = samples.minOf { it.t }
            .minusSeconds(profile.dayStartHour.toLong() * 3600)
            .atZone(zone)
            .toLocalDate()
        val currentDay = clock.instant()
            .minusSeconds(profile.dayStartHour.toLong() * 3600)
            .atZone(zone)
            .toLocalDate()

        val cacheRows = mutableListOf<WeightTrendCacheEntity>()
        var day = firstDay
        while (!day.isAfter(currentDay)) {
            val dayInstant = logDayStart(day, profile.dayStartHour)

            val estimate = engine.estimateAt(dayInstant)
            val emaKg = engine.weightTrendAt(dayInstant)

            cacheRows.add(
                WeightTrendCacheEntity(
                    userId = uid,
                    date = day,
                    emaKg = emaKg,
                    tdeeEstimate = estimate.valueKcal,
                    tdeeMethod = estimate.method.toDb(),
                    uncertaintyKcal = estimate.uncertaintyKcal,
                    calibrating = estimate.calibrating,
                )
            )
            day = day.plusDays(1)
        }
        trendCacheDao.upsertAll(cacheRows)
    }

    // -----------------------------------------------------------------------
    // Routing / onboarding helpers
    // -----------------------------------------------------------------------

    /**
     * Reactive profile query for the current user. Emits `null` when no profile exists (→
     * onboarding) and the [UserProfileEntity] once one is saved (→ dashboard). Callers observe
     * this Flow to drive top-level navigation without polling.
     */
    fun observeProfile(): Flow<UserProfileEntity?> =
        profileDao.observeByUserId(currentUser.userId())

    /**
     * Updates [profile] for the current user without inserting any weight entry.
     *
     * Preserves [UserProfileEntity.createdAt] from the existing DB row (falls back to
     * [clock]'s current instant if no row exists yet) and sets [UserProfileEntity.updatedAt]
     * to [clock]'s current instant. Call after onboarding from the Edit Profile screen.
     */
    suspend fun updateProfile(profile: UserProfileEntity) = withContext(ioDispatcher) {
        val uid = currentUser.userId()
        val now = clock.instant()
        val existing = profileDao.get(uid)
        val scopedProfile = profile.copy(
            userId = uid,
            createdAt = existing?.createdAt ?: now,
            updatedAt = now,
        )
        profileDao.upsert(scopedProfile)
    }

    /**
     * Atomically saves [profile] (with `userId` forced to the current user) and inserts a seed
     * weight entry. Call once during onboarding immediately after the user provides their starting
     * weight.
     *
     * The weight entry uses [WeightSource.MANUAL] and is timestamped at [clock]'s current instant.
     */
    suspend fun saveProfileAndSeedWeight(
        profile: UserProfileEntity,
        seedWeightKg: Double,
    ) = withContext(ioDispatcher) {
        val uid = currentUser.userId()
        val now = clock.instant()
        val scopedProfile = profile.copy(userId = uid)
        profileDao.upsert(scopedProfile)
        weightDao.insert(
            WeightEntryEntity(
                userId = uid,
                timestamp = now,
                weightKg = seedWeightKg,
                source = WeightSource.MANUAL,
                createdAt = now,
            )
        )
    }

    /**
     * Returns the [DailyIntake] whose log-day equals today, or `null` when:
     * - no profile exists for the current user (no `dayStartHour` available), or
     * - the user has logged no food entries on today's log-day.
     *
     * "Today" is the log-day that contains [clock]'s current instant.
     */
    suspend fun todayConsumed(): DailyIntake? = withContext(ioDispatcher) {
        val uid = currentUser.userId()
        val profileEntity = profileDao.get(uid) ?: return@withContext null
        val today = logDay(clock.instant(), zone, profileEntity.dayStartHour)
        foodDao.getActive(uid)
            .toDailyIntake(zone, profileEntity.dayStartHour)
            .firstOrNull { it.date == today }
    }

    // -----------------------------------------------------------------------
    // Food logging
    // -----------------------------------------------------------------------

    /**
     * Inserts a new manual food entry for the current user.
     *
     * @param name       display name (also stored as [FoodEntryEntity.rawText]).
     * @param kcal       energy in kcal.
     * @param proteinG   protein in grams.
     * @param fatG       fat in grams.
     * @param carbG      carbohydrate in grams.
     * @param grams      serving weight in grams; defaults to 0 when not known.
     * @param factor     cumulative multiplier vs. the item's native single-serving values,
     *   stored as [FoodEntryEntity.scaleFactor]; defaults to 1.0 (no scaling).
     * @param loggedDate when non-null, backdates the entry so its log-day equals this date.
     *   The timestamp is placed at noon of that day (dayStartHour + 12 hours past midnight in
     *   [zone]), which guarantees [logDay](timestamp) == [loggedDate] for any dayStartHour 0–23.
     *   When null, the entry is timestamped at [clock]'s current instant (current behavior).
     */
    suspend fun addFood(
        name: String,
        kcal: Double,
        proteinG: Double,
        fatG: Double,
        carbG: Double,
        grams: Double? = null,
        mealId: String? = null,
        loggedDate: LocalDate? = null,
        factor: Double = 1.0,
    ) = withContext(ioDispatcher) {
        val uid = currentUser.userId()
        val profileEntity = profileDao.get(uid)
        val dayStartHour = profileEntity?.dayStartHour ?: 0
        val now = clock.instant()
        val timestamp = if (loggedDate != null) {
            loggedDate.atStartOfDay(zone).toInstant()
                .plusSeconds((dayStartHour + 12) * 3600L)
        } else {
            now
        }
        foodDao.insert(
            FoodEntryEntity(
                userId = uid,
                timestamp = timestamp,
                rawText = name,
                name = name,
                quantity = 1.0,
                unit = "serving",
                grams = grams ?: 0.0,
                kcal = kcal,
                proteinG = proteinG,
                fatG = fatG,
                carbG = carbG,
                sourceDb = FoodSourceDb.MANUAL,
                mealId = mealId,
                scaleFactor = factor,
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    /**
     * Inserts a group of food items under a single shared meal ID. All items get the same
     * timestamp so they sort together, and can later be deleted as a unit via [softDeleteMeal].
     *
     * @param items  the items to insert; an empty list is a no-op.
     * @param loggedDate  when non-null, backdates entries to that log-day (noon in [zone]).
     * @return the generated meal ID (a random UUID string).
     */
    suspend fun addFoodGroup(
        items: List<NewFoodItem>,
        loggedDate: LocalDate? = null,
        mealName: String? = null,
    ): String = withContext(ioDispatcher) {
        if (items.isEmpty()) return@withContext UUID.randomUUID().toString()
        val uid = currentUser.userId()
        val profileEntity = profileDao.get(uid)
        val dayStartHour = profileEntity?.dayStartHour ?: 0
        val now = clock.instant()
        val timestamp = if (loggedDate != null) {
            loggedDate.atStartOfDay(zone).toInstant()
                .plusSeconds((dayStartHour + 12) * 3600L)
        } else {
            now
        }
        val mealId = UUID.randomUUID().toString()
        foodDao.insertAll(
            items.map { item ->
                FoodEntryEntity(
                    userId = uid,
                    timestamp = timestamp,
                    rawText = item.name,
                    name = item.name,
                    quantity = 1.0,
                    unit = "serving",
                    grams = item.grams ?: 0.0,
                    kcal = item.kcal,
                    proteinG = item.proteinG,
                    fatG = item.fatG,
                    carbG = item.carbG,
                    sourceDb = FoodSourceDb.MANUAL,
                    mealId = mealId,
                    mealName = mealName,
                    scaleFactor = item.factor,
                    createdAt = now,
                    updatedAt = now,
                )
            }
        )
        mealId
    }

    /**
     * Appends [items] to an already-logged meal: same [mealId], same `mealName`, and the same
     * `timestamp` as the meal's existing entries (so appended items land on the meal's original
     * log-day, not today). If [mealId] has no existing entries for this user, or [items] is empty,
     * this is a no-op. Returns true if items were actually inserted, false on the no-op paths.
     */
    suspend fun addItemsToMeal(mealId: String, items: List<NewFoodItem>): Boolean = withContext(ioDispatcher) {
        if (items.isEmpty()) return@withContext false
        val uid = currentUser.userId()
        val existing = foodDao.getByMeal(uid, mealId)
        val first = existing.firstOrNull() ?: return@withContext false
        val now = clock.instant()
        foodDao.insertAll(
            items.map { item ->
                FoodEntryEntity(
                    userId = uid,
                    timestamp = first.timestamp,
                    rawText = item.name,
                    name = item.name,
                    quantity = 1.0,
                    unit = "serving",
                    grams = item.grams ?: 0.0,
                    kcal = item.kcal,
                    proteinG = item.proteinG,
                    fatG = item.fatG,
                    carbG = item.carbG,
                    sourceDb = FoodSourceDb.MANUAL,
                    mealId = mealId,
                    mealName = first.mealName,
                    scaleFactor = item.factor,
                    createdAt = now,
                    updatedAt = now,
                )
            }
        )
        true
    }

    /**
     * Inserts [items] as standalone entries (no meal grouping — `mealId`/`mealName` are null on
     * every row). Shares the same timestamp logic as [addFoodGroup] (all items get one shared
     * timestamp; [loggedDate] backdates to noon of that log-day when non-null).
     *
     * @param items  the items to insert; an empty list is a no-op.
     * @param loggedDate  when non-null, backdates entries to that log-day (noon in [zone]).
     */
    suspend fun addFoodItems(
        items: List<NewFoodItem>,
        loggedDate: LocalDate? = null,
    ) = withContext(ioDispatcher) {
        if (items.isEmpty()) return@withContext
        val uid = currentUser.userId()
        val profileEntity = profileDao.get(uid)
        val dayStartHour = profileEntity?.dayStartHour ?: 0
        val now = clock.instant()
        val timestamp = if (loggedDate != null) {
            loggedDate.atStartOfDay(zone).toInstant()
                .plusSeconds((dayStartHour + 12) * 3600L)
        } else {
            now
        }
        foodDao.insertAll(
            items.map { item ->
                FoodEntryEntity(
                    userId = uid,
                    timestamp = timestamp,
                    rawText = item.name,
                    name = item.name,
                    quantity = 1.0,
                    unit = "serving",
                    grams = item.grams ?: 0.0,
                    kcal = item.kcal,
                    proteinG = item.proteinG,
                    fatG = item.fatG,
                    carbG = item.carbG,
                    sourceDb = FoodSourceDb.MANUAL,
                    mealId = null,
                    mealName = null,
                    scaleFactor = item.factor,
                    createdAt = now,
                    updatedAt = now,
                )
            }
        )
    }

    /** Returns the [FoodEntryEntity] with the given [id], or null if not found. */
    suspend fun getFoodEntry(id: Long): FoodEntryEntity? = withContext(ioDispatcher) {
        foodDao.getById(id)
    }

    /**
     * Updates the editable fields of the food entry with [id]. If no entry with that id exists,
     * this is a no-op. Preserves [FoodEntryEntity.rawText], [FoodEntryEntity.userId],
     * [FoodEntryEntity.timestamp], [FoodEntryEntity.createdAt], [FoodEntryEntity.mealId],
     * and [FoodEntryEntity.deletedAt]; bumps [FoodEntryEntity.updatedAt] to [clock]'s instant.
     * Persists [scaleFactor] (defaults to 1.0, matching prior behavior when not specified).
     */
    suspend fun updateFood(
        id: Long,
        name: String,
        kcal: Double,
        proteinG: Double,
        fatG: Double,
        carbG: Double,
        grams: Double?,
        scaleFactor: Double = 1.0,
    ) = withContext(ioDispatcher) {
        val existing = foodDao.getById(id) ?: return@withContext
        foodDao.update(
            existing.copy(
                name = name,
                kcal = kcal,
                proteinG = proteinG,
                fatG = fatG,
                carbG = carbG,
                grams = grams ?: existing.grams,
                scaleFactor = scaleFactor,
                updatedAt = clock.instant(),
            )
        )
    }

    /**
     * Renames the food entry with [id]. No-op if the entry doesn't exist.
     * Only [FoodEntryEntity.name] changes; bumps [FoodEntryEntity.updatedAt].
     */
    suspend fun renameFood(id: Long, name: String) = withContext(ioDispatcher) {
        val existing = foodDao.getById(id) ?: return@withContext
        foodDao.update(existing.copy(name = name, updatedAt = clock.instant()))
    }

    /**
     * Renames the meal group [mealId] for the current user by stamping the new
     * [FoodEntryEntity.mealName] onto every row of the group.
     */
    suspend fun renameMeal(mealId: String, name: String) = withContext(ioDispatcher) {
        foodDao.renameMeal(currentUser.userId(), mealId, name, clock.instant())
    }

    /**
     * Soft-deletes all food entries belonging to [mealId] for the current user.
     */
    suspend fun softDeleteMeal(mealId: String) = withContext(ioDispatcher) {
        foodDao.softDeleteByMeal(currentUser.userId(), mealId, clock.instant())
    }

    /**
     * Soft-deletes the food entry with the given [id] by setting its [FoodEntryEntity.deletedAt]
     * to [clock]'s current instant.
     */
    suspend fun softDeleteFood(id: Long) = withContext(ioDispatcher) {
        foodDao.softDelete(id, clock.instant())
    }

    /**
     * Reactive stream of today's non-deleted food entries for the current user.
     *
     * Room re-emits the list automatically whenever any food_entry row changes (insert or
     * soft-delete), so collectors on the dashboard stay up-to-date without polling or
     * re-navigation.
     *
     * The today window ([windowStart, windowEnd)) is computed once when this Flow is collected,
     * using the profile's [UserProfileEntity.dayStartHour] and [clock]'s current instant. This
     * is acceptable for MVP — no mid-session midnight-rollover handling is performed.
     *
     * Emits an empty list when no profile exists for the current user.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun observeTodayFoodEntries(): Flow<List<FoodEntryEntity>> {
        val uid = currentUser.userId()
        return profileDao.observeByUserId(uid).flatMapLatest { profileEntity ->
            if (profileEntity == null) {
                emptyFlow()
            } else {
                val dayStart = logDay(clock.instant(), zone, profileEntity.dayStartHour)
                val windowStart = logDayStart(dayStart, profileEntity.dayStartHour)
                val windowEnd = windowStart.plusSeconds(24 * 3600L)
                foodDao.observeActiveInRange(uid, windowStart, windowEnd)
            }
        }
    }

    /**
     * Returns the current user's non-deleted food entries whose log-day equals today's log-day
     * (computed using the profile's [UserProfileEntity.dayStartHour] and [clock]'s current instant).
     *
     * Returns an empty list when the profile has no entries for today or no profile exists.
     */
    suspend fun todayFoodEntries(): List<FoodEntryEntity> = withContext(ioDispatcher) {
        val uid = currentUser.userId()
        val profileEntity = profileDao.get(uid) ?: return@withContext emptyList()
        val dayStart = logDay(clock.instant(), zone, profileEntity.dayStartHour)
        // Log-day window: [dayStart + dayStartHour, dayStart + dayStartHour + 24h)
        val windowStart = logDayStart(dayStart, profileEntity.dayStartHour)
        val windowEnd = windowStart.plusSeconds(24 * 3600L)
        foodDao.getActiveInRange(uid, windowStart, windowEnd)
    }

    /**
     * Returns the summed macros for today's food entries.
     * All fields are 0.0 when no entries exist for today.
     */
    suspend fun todayConsumedMacros(): ConsumedMacros = withContext(ioDispatcher) {
        val entries = todayFoodEntries()
        ConsumedMacros(
            kcal = entries.sumOf { it.kcal },
            proteinG = entries.sumOf { it.proteinG },
            fatG = entries.sumOf { it.fatG },
            carbG = entries.sumOf { it.carbG },
        )
    }

    // -----------------------------------------------------------------------
    // Saved meals library
    // -----------------------------------------------------------------------

    /**
     * Saves [items] as a named reusable meal for the current user.
     * @return the auto-generated saved meal id.
     */
    suspend fun saveMeal(name: String, items: List<NewFoodItem>): Long =
        withContext(ioDispatcher) {
            val uid = currentUser.userId()
            savedMealDao.insert(
                SavedMealEntity(
                    userId = uid,
                    name = name,
                    items = items.map {
                        SavedMealItem(
                            name = it.name, kcal = it.kcal, proteinG = it.proteinG,
                            fatG = it.fatG, carbG = it.carbG, grams = it.grams,
                            factor = it.factor,
                        )
                    },
                    createdAt = clock.instant(),
                )
            )
        }

    /**
     * Snapshots the active entries in [mealId] and saves them as a named reusable meal.
     * @return the auto-generated saved meal id, or null if [mealId] has no active entries
     *   (nothing is saved in that case).
     */
    suspend fun saveMealFromGroup(name: String, mealId: String): Long? =
        withContext(ioDispatcher) {
            val uid = currentUser.userId()
            val entries = foodDao.getByMeal(uid, mealId)
            if (entries.isEmpty()) return@withContext null
            savedMealDao.insert(
                SavedMealEntity(
                    userId = uid,
                    name = name,
                    items = entries.map {
                        SavedMealItem(
                            name = it.name, kcal = it.kcal, proteinG = it.proteinG,
                            fatG = it.fatG, carbG = it.carbG,
                            grams = it.grams.takeIf { g -> g > 0 },
                            factor = it.scaleFactor,
                        )
                    },
                    createdAt = clock.instant(),
                )
            )
        }

    /**
     * Snapshots the standalone food entry with [entryId] and saves it as a one-item named
     * reusable meal.
     * @return the auto-generated saved meal id, or null if [entryId] does not resolve to an
     *   entry (nothing is saved in that case).
     */
    suspend fun saveMealFromEntry(name: String, entryId: Long): Long? =
        withContext(ioDispatcher) {
            val uid = currentUser.userId()
            val entry = foodDao.getById(entryId) ?: return@withContext null
            savedMealDao.insert(
                SavedMealEntity(
                    userId = uid,
                    name = name,
                    items = listOf(
                        SavedMealItem(
                            name = entry.name, kcal = entry.kcal, proteinG = entry.proteinG,
                            fatG = entry.fatG, carbG = entry.carbG,
                            grams = entry.grams.takeIf { g -> g > 0 },
                            factor = entry.scaleFactor,
                        )
                    ),
                    createdAt = clock.instant(),
                )
            )
        }

    /** Reactive stream of saved meals for the current user, newest first. */
    fun observeSavedMeals(): Flow<List<SavedMealEntity>> =
        savedMealDao.observeForUser(currentUser.userId())

    /** Reactive stream of the saved meal with [id]; null once it is deleted. */
    fun observeSavedMeal(id: Long): Flow<SavedMealEntity?> = savedMealDao.observeById(id)

    /**
     * Replaces the name and items of the saved meal with [id]. No-op if it doesn't exist.
     * Meals already logged from it are independent copies and do not change.
     */
    suspend fun updateSavedMeal(id: Long, name: String, items: List<SavedMealItem>) = withContext(ioDispatcher) {
        val existing = savedMealDao.getById(id) ?: return@withContext
        savedMealDao.update(existing.copy(name = name, items = items))
    }

    /** Deletes the saved meal with [id]. */
    suspend fun deleteSavedMeal(id: Long) = withContext(ioDispatcher) {
        savedMealDao.deleteById(id)
    }

    /**
     * Logs the saved meal with [savedMealId] as a new food group on [loggedDate] (today when null),
     * scaling every item by [factor] (1.0 = no change, e.g. 1.5 = "50% more than the estimate").
     * @return the new mealId, or an empty string if the saved meal was not found.
     */
    suspend fun logSavedMeal(
        savedMealId: Long,
        loggedDate: LocalDate? = null,
        factor: Double = 1.0,
    ): String =
        withContext(ioDispatcher) {
            val meal = savedMealDao.getById(savedMealId) ?: return@withContext ""
            val items = meal.items.map {
                NewFoodItem(
                    name = it.name, kcal = it.kcal, proteinG = it.proteinG,
                    fatG = it.fatG, carbG = it.carbG, grams = it.grams,
                    factor = it.factor,
                )
            }.scaledBy(factor)
            addFoodGroup(items, loggedDate, meal.name)
        }

    /**
     * Searches saved meals and previously-logged meals/entries for [query], for use by a
     * meal-search UI (e.g. an "add from history/saved" picker).
     *
     * - Blank [query]: returns ALL saved meals for the current user, newest first (browse default).
     * - Non-blank [query]: matches saved meals by name or item name; matches logged rows by
     *   [FoodEntryEntity.name] or [FoodEntryEntity.mealName] (via [FoodEntryDao.searchActive]).
     *   Logged meal groups are deduped by `mealName` (case-insensitive) when named, else by
     *   `mealId`, keeping the most recently logged instance as the representative and hydrating
     *   its full item list. Standalone logged entries are deduped by name, keeping the most recent.
     *   A logged result whose title exactly matches (case/whitespace-insensitive) a matched saved
     *   meal's title is suppressed — the saved meal wins.
     * - Results are ranked by title match quality (prefix > substring > item-only match), then
     *   saved-before-logged, then most-recent-first, and capped at [limit].
     */
    suspend fun searchMeals(query: String, limit: Int = 50): List<MealSearchResult> =
        withContext(ioDispatcher) {
            val uid = currentUser.userId()
            val q = query.trim()

            if (q.isBlank()) {
                return@withContext savedMealDao.getForUser(uid)
                    .take(limit)
                    .map { it.toSearchResult() }
            }

            val savedMealEntities = savedMealDao.getForUser(uid).filter { meal ->
                meal.name.contains(q, ignoreCase = true) ||
                    meal.items.any { it.name.contains(q, ignoreCase = true) }
            }
            val savedRanked = savedMealEntities.map { RankedResult(it.toSearchResult(), it.createdAt) }
            val savedTitles = savedRanked.map { it.result.title.trim().lowercase() }.toSet()

            val loggedRows = foodDao.searchActive(uid, likePattern(q), 500)
            val (groupedRows, standaloneRows) = loggedRows.partition { it.mealId != null }

            // Grouped rows: dedup by mealName (case-insensitive) when named, else by mealId.
            // Rows arrive timestamp DESC, so the first occurrence per key is the most recent —
            // that becomes the representative whose full item list we hydrate below.
            val representativeByKey = LinkedHashMap<String, FoodEntryEntity>()
            for (row in groupedRows) {
                val dedupKey = row.mealName?.lowercase() ?: row.mealId!!
                representativeByKey.putIfAbsent(dedupKey, row)
            }
            val representativeMealIds = representativeByKey.values.map { it.mealId!! }.distinct()
            val hydratedByMealId: Map<String, List<FoodEntryEntity>> = if (representativeMealIds.isEmpty()) {
                emptyMap()
            } else {
                foodDao.getByMeals(uid, representativeMealIds).groupBy { it.mealId!! }
            }
            val loggedMealRanked = representativeByKey.values.mapNotNull { rep ->
                val groupRows = hydratedByMealId[rep.mealId!!]
                if (groupRows.isNullOrEmpty()) return@mapNotNull null
                val title = rep.mealName ?: "Meal · ${groupRows.size} items"
                RankedResult(
                    MealSearchResult.LoggedMeal(
                        mealId = rep.mealId!!,
                        title = title,
                        items = groupRows.map { it.toSearchItem() },
                        lastLogged = rep.timestamp,
                    ),
                    rep.timestamp,
                )
            }

            // Standalone rows: dedup by name (case-insensitive), keeping the most recent.
            val standaloneByName = LinkedHashMap<String, FoodEntryEntity>()
            for (row in standaloneRows) {
                standaloneByName.putIfAbsent(row.name.lowercase(), row)
            }
            val loggedEntryRanked = standaloneByName.values.map { row ->
                RankedResult(
                    MealSearchResult.LoggedEntry(
                        entryId = row.id,
                        title = row.name,
                        items = listOf(row.toSearchItem()),
                        lastLogged = row.timestamp,
                    ),
                    row.timestamp,
                )
            }

            val loggedRanked = (loggedMealRanked + loggedEntryRanked)
                .filterNot { it.result.title.trim().lowercase() in savedTitles }

            (savedRanked + loggedRanked)
                .sortedWith(
                    compareBy<RankedResult> { matchRank(it.result.title, q) }
                        .thenBy { sectionRank(it.result) }
                        .thenByDescending { it.recency }
                )
                .map { it.result }
                .take(limit)
        }

    /** Pairs a [MealSearchResult] with the instant used to break ties in [searchMeals]'s ranking. */
    private data class RankedResult(val result: MealSearchResult, val recency: Instant)

    private fun matchRank(title: String, q: String): Int = when {
        title.startsWith(q, ignoreCase = true) -> 0
        title.contains(q, ignoreCase = true) -> 1
        else -> 2
    }

    private fun sectionRank(result: MealSearchResult): Int = when (result) {
        is MealSearchResult.Saved -> 0
        is MealSearchResult.LoggedMeal, is MealSearchResult.LoggedEntry -> 1
    }

    private fun SavedMealEntity.toSearchResult(): MealSearchResult.Saved = MealSearchResult.Saved(
        savedMealId = id,
        title = name,
        items = items.map {
            MealSearchItem(
                name = it.name, kcal = it.kcal, proteinG = it.proteinG,
                fatG = it.fatG, carbG = it.carbG, grams = it.grams,
            )
        },
    )

    private fun FoodEntryEntity.toSearchItem(): MealSearchItem = MealSearchItem(
        name = name, kcal = kcal, proteinG = proteinG, fatG = fatG, carbG = carbG,
        grams = grams.takeIf { g -> g > 0 },
    )

    /** Escapes `\`, `%`, and `_` (in that order) so [query] is matched as a literal `LIKE` substring. */
    private fun likePattern(q: String): String =
        "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

    /**
     * Reactive stream of non-deleted food entries whose log-day equals [date] for the current user.
     *
     * Room re-emits the list automatically on any food_entry change, so collectors stay
     * up-to-date without polling. The window is computed using the profile's [dayStartHour].
     * Emits an empty list when no profile exists for the current user.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun observeFoodEntriesForDate(date: LocalDate): Flow<List<FoodEntryEntity>> {
        val uid = currentUser.userId()
        return profileDao.observeByUserId(uid).flatMapLatest { profileEntity ->
            if (profileEntity == null) {
                emptyFlow()
            } else {
                val windowStart = logDayStart(date, profileEntity.dayStartHour)
                val windowEnd = windowStart.plusSeconds(24 * 3600L)
                foodDao.observeActiveInRange(uid, windowStart, windowEnd)
            }
        }
    }

    /**
     * Returns the non-deleted food entries whose log-day equals [date] for the current user.
     */
    suspend fun foodEntriesForDate(date: LocalDate): List<FoodEntryEntity> =
        withContext(ioDispatcher) {
            val uid = currentUser.userId()
            val profileEntity = profileDao.get(uid) ?: return@withContext emptyList()
            val windowStart = logDayStart(date, profileEntity.dayStartHour)
            val windowEnd = windowStart.plusSeconds(24 * 3600L)
            foodDao.getActiveInRange(uid, windowStart, windowEnd)
        }

    /**
     * Re-inserts the entries of [mealId] as a new food group on [targetDate] (today when null),
     * scaling every item by [factor] (1.0 = no change, e.g. 1.5 = "50% more than the estimate").
     * @return the new mealId.
     */
    suspend fun repeatMeal(mealId: String, targetDate: LocalDate? = null, factor: Double = 1.0): String =
        withContext(ioDispatcher) {
            val uid = currentUser.userId()
            val entries = foodDao.getByMeal(uid, mealId)
            val sourceMealName = entries.firstOrNull()?.mealName
            val items = entries.map {
                NewFoodItem(
                    name = it.name, kcal = it.kcal, proteinG = it.proteinG,
                    fatG = it.fatG, carbG = it.carbG,
                    grams = it.grams.takeIf { g -> g > 0 },
                    factor = it.scaleFactor,
                )
            }.scaledBy(factor)
            addFoodGroup(items, targetDate, sourceMealName)
        }

    /**
     * Re-inserts the food entry with [id] as a standalone entry on [targetDate] (today when null),
     * scaling it by [factor] (1.0 = no change, e.g. 1.5 = "50% more than the estimate").
     */
    suspend fun repeatEntry(id: Long, targetDate: LocalDate? = null, factor: Double = 1.0) =
        withContext(ioDispatcher) {
            val entry = foodDao.getById(id) ?: return@withContext
            val item = NewFoodItem(
                name = entry.name, kcal = entry.kcal, proteinG = entry.proteinG,
                fatG = entry.fatG, carbG = entry.carbG,
                grams = entry.grams.takeIf { it > 0 },
                factor = entry.scaleFactor,
            ).scaledBy(factor)
            addFood(
                name = item.name,
                kcal = item.kcal,
                proteinG = item.proteinG,
                fatG = item.fatG,
                carbG = item.carbG,
                grams = item.grams,
                mealId = null,
                loggedDate = targetDate,
                factor = item.factor,
            )
        }

    /**
     * Returns the non-deleted food entries belonging to [mealId] for the current user.
     */
    suspend fun mealEntries(mealId: String): List<FoodEntryEntity> = withContext(ioDispatcher) {
        foodDao.getByMeal(currentUser.userId(), mealId)
    }

    /**
     * Reactive mirror of [mealEntries].
     */
    fun observeMealEntries(mealId: String): Flow<List<FoodEntryEntity>> =
        foodDao.observeByMeal(currentUser.userId(), mealId)

    /**
     * Scales the already-logged amounts of every entry in [mealId] by [factor] in place (same
     * ids, timestamps, and meal grouping — this is not [repeatMeal], which creates new entries).
     * [FoodEntryEntity.grams] uses `0.0` as the "unknown" sentinel, which multiplication preserves.
     * Empty meal is a no-op.
     */
    suspend fun scaleMeal(mealId: String, factor: Double) = withContext(ioDispatcher) {
        val uid = currentUser.userId()
        val entries = foodDao.getByMeal(uid, mealId)
        entries.forEach { entry ->
            foodDao.update(
                entry.copy(
                    kcal = entry.kcal * factor,
                    proteinG = entry.proteinG * factor,
                    fatG = entry.fatG * factor,
                    carbG = entry.carbG * factor,
                    grams = entry.grams * factor,
                    updatedAt = clock.instant(),
                )
            )
        }
    }

    /**
     * Scales the already-logged amounts of the food entry with [id] by [factor] in place. No-op
     * if the entry doesn't exist. [FoodEntryEntity.grams] uses `0.0` as the "unknown" sentinel,
     * which multiplication preserves.
     */
    suspend fun scaleFood(id: Long, factor: Double) = withContext(ioDispatcher) {
        val existing = foodDao.getById(id) ?: return@withContext
        foodDao.update(
            existing.copy(
                kcal = existing.kcal * factor,
                proteinG = existing.proteinG * factor,
                fatG = existing.fatG * factor,
                carbG = existing.carbG * factor,
                grams = existing.grams * factor,
                updatedAt = clock.instant(),
            )
        )
    }

    // -----------------------------------------------------------------------
    // Weight logging
    // -----------------------------------------------------------------------

    /**
     * Inserts a new manual weight entry for the current user, converting [weightLb] to kg
     * (× 0.45359237).
     *
     * @param weightLb   body weight in pounds.
     * @param loggedDate when non-null, backdates the entry so its log-day equals this date.
     *   The timestamp is placed at noon of that day (dayStartHour + 12 hours past midnight in
     *   [zone]), which guarantees [logDay](timestamp) == [loggedDate] for any dayStartHour 0–23.
     *   When null, the entry is timestamped at [clock]'s current instant (current behavior).
     */
    suspend fun addWeight(weightLb: Double, loggedDate: LocalDate? = null) =
        withContext(ioDispatcher) {
            val uid = currentUser.userId()
            val profileEntity = profileDao.get(uid)
            val dayStartHour = profileEntity?.dayStartHour ?: 0
            val timestamp = if (loggedDate != null) {
                loggedDate.atStartOfDay(zone).toInstant()
                    .plusSeconds((dayStartHour + 12) * 3600L)
            } else {
                clock.instant()
            }
            val createdAt = clock.instant()
            weightDao.insert(
                WeightEntryEntity(
                    userId = uid,
                    timestamp = timestamp,
                    weightKg = weightLb * 0.45359237,
                    source = WeightSource.MANUAL,
                    createdAt = createdAt,
                )
            )
        }

    // -----------------------------------------------------------------------
    // Chart data methods
    // -----------------------------------------------------------------------

    /**
     * Returns one [DayWeightPoint] per log-day from the first weight measurement through today.
     *
     * [DayWeightPoint.rawKg] is the first-of-day (earliest timestamp) raw weight for that day,
     * or null if no measurement was recorded on that day.
     * [DayWeightPoint.emaKg] is the engine trend weight at that day — always present.
     * [DayWeightPoint.inBreak] marks the days of a tracking gap, where the chart draws no trend.
     *
     * Note: builds a [KalmanTdeeEngine] (one O(N) filter pass) and reads it once per day.
     *
     * Returns an empty list when no weight samples exist.
     */
    suspend fun weightSeries(): List<DayWeightPoint> = chartSeriesBuilder.weightSeries()

    /**
     * Returns one [DayExpenditurePoint] per log-day from the first weight measurement through today.
     *
     * [DayExpenditurePoint.intakeKcal] is the logged kcal for that day if the day had at least one
     * food entry (complete=true in the engine's DailyIntake), or null otherwise. Never zero-filled.
     * [DayExpenditurePoint.tdeeKcal] and [calibrating] come from [KalmanTdeeEngine.estimateAt].
     *
     * Returns an empty list when no weight samples exist.
     */
    suspend fun expenditureSeries(): List<DayExpenditurePoint> = chartSeriesBuilder.expenditureSeries()

    // -----------------------------------------------------------------------
    // Export (Module 7)
    // -----------------------------------------------------------------------

    /**
     * Builds a CSV data dump for the current user: a header row documenting units,
     * then one row per log-day over the union of all dates that have any data
     * (weight measurements, smoothed weight, or food entries), sorted ascending.
     *
     * Columns:
     *   date, weight_lb, smoothed_weight_lb, calories_kcal, protein_g, fat_g, carb_g, tdee_kcal
     *
     *   - weight_lb           that day's raw (first-of-day) weight kg→lb, blank if none that day.
     *   - smoothed_weight_lb  the engine trend weight kg→lb for that day.
     *   - calories_kcal /
     *     protein_g / fat_g /
     *     carb_g              sums of that day's non-deleted food entries; blank when the day had
     *                          no entries (never 0 for unlogged days).
     *   - tdee_kcal           the day's TDEE estimate from the engine.
     *
     * Weights are rounded to 1 dp; kcal and grams to whole numbers. Values are numeric / ISO dates,
     * so no quoting is required, but the output is valid CSV.
     *
     * Empty case: header row only when there is no data for the user (or no profile).
     */
    suspend fun exportCsv(): String = csvExporter.exportCsv()

    /**
     * Returns macro and calorie summary for the given [window].
     *
     * For [ChartWindow.TODAY]: returns today's running totals.
     * For all other windows: returns per-day averages over complete logging days only within the
     * window. [MacroSummary.completeDays] = days with at least one entry; [MacroSummary.totalDays]
     * = calendar days in the window.
     *
     * If no complete days exist in the window (non-TODAY), all macro/calorie fields are 0.0
     * and [MacroSummary.completeDays] = 0.
     */
    suspend fun macroSummary(window: ChartWindow): MacroSummary = withContext(ioDispatcher) {
        val uid = currentUser.userId()
        val profileEntity = profileDao.get(uid)
            ?: throw IllegalStateException("No user profile")
        val profile = profileEntity.toDomain()
        val targets = proposedTargets()

        if (window == ChartWindow.TODAY) {
            val macros = todayConsumedMacros()
            return@withContext MacroSummary(
                proteinG = macros.proteinG,
                fatG = macros.fatG,
                carbG = macros.carbG,
                kcal = macros.kcal,
                completeDays = 1,
                totalDays = 1,
                targets = targets,
            )
        }

        val today = logDay(clock.instant(), zone, profile.dayStartHour)
        val windowStart: LocalDate = when (window) {
            ChartWindow.M1  -> today.minusMonths(1)
            ChartWindow.M3  -> today.minusMonths(3)
            ChartWindow.M6  -> today.minusMonths(6)
            ChartWindow.Y1  -> today.minusYears(1)
            ChartWindow.ALL -> {
                val allEntries = foodDao.getActive(uid)
                if (allEntries.isEmpty()) today
                else allEntries.minOf { logDay(it.timestamp, zone, profile.dayStartHour) }
            }
            ChartWindow.TODAY -> today // unreachable; handled above
        }

        val totalDays = (windowStart.until(today, java.time.temporal.ChronoUnit.DAYS) + 1).toInt()

        val intakeList = foodDao.getActive(uid).toDailyIntake(zone, profile.dayStartHour)
        val completeDaysInWindow = intakeList.filter { di ->
            di.complete && !di.date.isBefore(windowStart) && !di.date.isAfter(today)
        }

        if (completeDaysInWindow.isEmpty()) {
            return@withContext MacroSummary(
                proteinG = 0.0,
                fatG = 0.0,
                carbG = 0.0,
                kcal = 0.0,
                completeDays = 0,
                totalDays = totalDays,
                targets = targets,
            )
        }

        // Per-day averages over complete days only require the food entries for those days.
        val foodEntries = foodDao.getActive(uid).filter { it.deletedAt == null }
        val entriesByDay = foodEntries.groupBy { logDay(it.timestamp, zone, profile.dayStartHour) }
        val windowDates = completeDaysInWindow.map { it.date }.toSet()

        var totalProteinG = 0.0
        var totalFatG = 0.0
        var totalCarbG = 0.0
        var totalKcal = 0.0

        for (date in windowDates) {
            val dayEntries = entriesByDay[date] ?: continue
            totalProteinG += dayEntries.sumOf { it.proteinG }
            totalFatG += dayEntries.sumOf { it.fatG }
            totalCarbG += dayEntries.sumOf { it.carbG }
            totalKcal += dayEntries.sumOf { it.kcal }
        }

        val n = windowDates.size.toDouble()
        MacroSummary(
            proteinG = totalProteinG / n,
            fatG = totalFatG / n,
            carbG = totalCarbG / n,
            kcal = totalKcal / n,
            completeDays = windowDates.size,
            totalDays = totalDays,
            targets = targets,
        )
    }

    /**
     * Returns a [WeightProjection] when the user has set a goal weight, or null otherwise.
     *
     * [WeightProjection.goalPace] projects arrival using the profile's [UserProfile.goalRateKgPerWeek].
     * [WeightProjection.currentPace] projects arrival using the recent trend slope over a short
     *   lookback:
     *   rate = (trend_today − trend_(today − lookback)) / lookback kg/day.
     *
     * A flat or adverse current pace produces [Projection.Unreachable] for [currentPace].
     */
    suspend fun weightProjection(): WeightProjection? = chartSeriesBuilder.weightProjection()

    // -----------------------------------------------------------------------
    // Dev / sample-data seeder (for QA and chart development only)
    // -----------------------------------------------------------------------

    /**
     * Inserts approximately 60 days of backdated sample data for the current user.
     * Intended for development and QA use only — call only when BuildConfig.DEBUG is true
     * at the call site. This method itself has no debug guard so it can be unit-tested.
     *
     * Seeded data:
     *   - 60 daily weight entries: a gentle downward trend starting ~90 kg with ±0.5 kg noise.
     *   - Food entries on ~80 % of days (random skip, reproducible via fixed seed), each with
     *     three meals totalling ~2200 kcal/day with a small random variation.
     *
     * Timestamps are backdated relative to [clock]'s current instant; day 0 = today,
     * day 59 = 59 days ago. Weights are recorded at 07:00 local (zone), meals at 08:00,
     * 13:00, and 19:00.
     *
     * Existing data is NOT cleared before seeding — call on a fresh user or wipe manually.
     */
    suspend fun seedSampleData() = withContext(ioDispatcher) {
        val uid = currentUser.userId()
        val profileEntity = profileDao.get(uid)
            ?: throw IllegalStateException("No user profile")
        // Give the sample profile a goal + loss rate so the prediction overlay is demoable.
        profileDao.upsert(
            profileEntity.copy(
                goalWeightKg = 84.0,          // ~185 lb, below the seeded current weight
                goalRateKgPerWeek = -0.45,    // ~1 lb/week loss, so goal-pace projects
                updatedAt = clock.instant(),
            )
        )
        val profile = profileEntity.toDomain()

        val rng = Random(seed = 42L)
        val today = logDay(clock.instant(), zone, profile.dayStartHour)
        val totalDays = 60
        val startWeightKg = 90.0
        val dailyTrendKg = -0.05 // ~0.35 kg/week loss

        val weightRows = mutableListOf<WeightEntryEntity>()
        val foodRows = mutableListOf<FoodEntryEntity>()
        for (dayOffset in (totalDays - 1) downTo 0) {
            val date = today.minusDays(dayOffset.toLong())
            val trendWeight = startWeightKg + dailyTrendKg * (totalDays - 1 - dayOffset)
            val noise = (rng.nextDouble() - 0.5) * 1.0 // ±0.5 kg
            val weightKg = trendWeight + noise

            val weightTs = date.atStartOfDay(zone).toInstant().plusSeconds(7 * 3600L)
            weightRows.add(
                WeightEntryEntity(
                    userId = uid,
                    timestamp = weightTs,
                    weightKg = weightKg,
                    source = WeightSource.MANUAL,
                    createdAt = weightTs,
                )
            )

            // Skip food on ~20 % of days to create incomplete-day gaps for testing.
            if (rng.nextDouble() < 0.80) {
                val baseKcal = 2200.0 + (rng.nextDouble() - 0.5) * 200.0
                val mealKcals = listOf(baseKcal * 0.25, baseKcal * 0.40, baseKcal * 0.35)
                val mealHours = listOf(8L, 13L, 19L)

                for ((kcal, hour) in mealKcals.zip(mealHours)) {
                    val mealTs = date.atStartOfDay(zone).toInstant().plusSeconds(hour * 3600L)
                    foodRows.add(
                        FoodEntryEntity(
                            userId = uid,
                            timestamp = mealTs,
                            rawText = "sample meal",
                            name = "Sample Meal",
                            quantity = 1.0,
                            unit = "serving",
                            grams = 300.0,
                            kcal = kcal,
                            proteinG = kcal * 0.20 / 4.0,  // 20 % protein
                            fatG = kcal * 0.30 / 9.0,      // 30 % fat
                            carbG = kcal * 0.50 / 4.0,     // 50 % carbs
                            sourceDb = FoodSourceDb.MANUAL,
                            createdAt = mealTs,
                            updatedAt = mealTs,
                        )
                    )
                }
            }
        }
        weightDao.insertAll(weightRows)
        foodDao.insertAll(foodRows)
    }
}

// ---------------------------------------------------------------------------
// Domain → DB enum mapping
// ---------------------------------------------------------------------------

private fun TdeeMethod.toDb(): TdeeMethodDb = when (this) {
    TdeeMethod.FORMULA -> TdeeMethodDb.FORMULA
    TdeeMethod.BLEND -> TdeeMethodDb.BLEND
    TdeeMethod.EMPIRICAL -> TdeeMethodDb.EMPIRICAL
}
