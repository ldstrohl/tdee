package com.tdee.app.data

import com.tdee.domain.Targets
import com.tdee.domain.TdeeEstimate
import com.tdee.domain.kgToLb
import com.tdee.domain.lbToKg
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.random.Random

/** The engine-derived values the dashboard needs, returned by [TdeeRepository.dashboardSnapshot]. */
data class DashboardSnapshot(
    val estimate: TdeeEstimate,
    val trendKg: Double,
    val targets: Targets,
)

/**
 * Integration layer between the Room data layer and the domain TDEE engine.
 *
 * All compute functions need a saved profile for the current user (onboarding guarantees it). They
 * throw [IllegalStateException] "No user profile" without one.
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
    private val savedMealDao: SavedMealDao,
    private val currentUser: CurrentUser,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val clock: Clock = Clock.systemDefaultZone(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    private val savedMealEdits = Mutex()

    private val uid: String get() = currentUser.userId()

    private suspend fun requireProfile(): UserProfileEntity =
        profileDao.get(uid) ?: throw IllegalStateException("No user profile")

    private suspend fun loadLog(profile: UserProfileEntity) =
        UserLog(profile.toDomain(), weightDao.getAll(uid), foodDao.getActive(uid), zone)

    private fun today(profile: UserProfileEntity): LocalDate =
        logDay(clock.instant(), zone, profile.dayStartHour)

    /** Now, or noon of the log-day [loggedDate] (12 h after its start) for a backdated entry. */
    private suspend fun timestampFor(loggedDate: LocalDate?): Instant =
        if (loggedDate == null) clock.instant()
        else logDayStart(loggedDate, zone, (profileDao.get(uid)?.dayStartHour ?: 0) + 12)

    // -----------------------------------------------------------------------
    // Dashboard and check-in (Module 8)
    // -----------------------------------------------------------------------

    /**
     * The dashboard's one-shot read model: current [TdeeEstimate], trend weight (kg), and the
     * active [Targets]: the latest [TargetPeriodEntity], or the live engine proposal before the
     * first check-in or manual edit.
     */
    suspend fun dashboardSnapshot(): DashboardSnapshot = withContext(ioDispatcher) {
        val log = loadLog(requireProfile())
        val now = clock.instant()
        DashboardSnapshot(
            estimate = log.engine.estimateAt(now),
            trendKg = log.engine.weightTrendAt(now),
            targets = targetDao.getLatest(uid)?.toTargets() ?: log.targetsAt(now),
        )
    }

    /**
     * Whether a weekly check-in is due: the user has no target period yet, or the latest one
     * started 7 or more days before today's log-day. The app only shows this; it never acts on it.
     */
    suspend fun checkinDue(): Boolean {
        val latest = targetDao.getLatest(uid) ?: return true
        return !latest.startDate.isAfter(today(requireProfile()).minusDays(7))
    }

    /**
     * Days between today's log-day and the log-day of the most recent weight entry, or null if the
     * user has no weight entries yet. Drives the "weigh-in reminder" dashboard nudge.
     */
    suspend fun daysSinceLastWeighIn(): Long? {
        val latest = weightDao.getLatestTimestamp(uid) ?: return null
        val profile = requireProfile()
        return ChronoUnit.DAYS.between(logDay(latest, zone, profile.dayStartHour), today(profile))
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
        val log = loadLog(requireProfile())
        val now = clock.instant()
        val estimate = log.engine.estimateAt(now)
        val today = log.dayOf(now)
        val weekAgo = today.minusDays(7)

        val weekKcals = log.intake
            .filter { it.complete && !it.date.isBefore(weekAgo) && it.date.isBefore(today) }
            .map { it.kcal }

        // Trend now minus trend a week ago, or minus the trend restart if that is more recent, so
        // the change never spans a tracking gap.
        val fromDay = maxOf(log.engine.trendSegmentStart(now) ?: weekAgo, weekAgo)
        val trendChangeKg = log.engine.weightTrendAt(now) - log.engine.weightTrendAt(log.startOf(fromDay))

        CheckinProposal(
            tdeeKcal = estimate.valueKcal,
            calibrating = estimate.calibrating,
            last7AvgIntakeKcal = if (weekKcals.isEmpty()) null else weekKcals.average(),
            trendChangeLb = kgToLb(trendChangeKg),
            currentTargets = targetDao.getLatest(uid)?.toTargets(),
            proposedTargets = log.targetsAt(now),
        )
    }

    /**
     * Writes a new active target period for the current user, effective immediately. Both an
     * accepted check-in and a manual target edit use this path, and only on an explicit user action.
     *
     * The period spans `[today, today + 7 days]` and records [tdeeAtCheckinKcal] as the immutable
     * snapshot of what we believed when targets were set.
     */
    suspend fun commitTargets(targets: Targets, tdeeAtCheckinKcal: Double) {
        val today = today(requireProfile())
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

    // -----------------------------------------------------------------------
    // Profile
    // -----------------------------------------------------------------------

    /**
     * Reactive profile query for the current user. Emits `null` when no profile exists (→
     * onboarding) and the [UserProfileEntity] once one is saved (→ dashboard).
     */
    fun observeProfile(): Flow<UserProfileEntity?> = profileDao.observeByUserId(uid)

    /** Saves [profile] for the current user, keeping the stored [UserProfileEntity.createdAt]. */
    suspend fun updateProfile(profile: UserProfileEntity) {
        val now = clock.instant()
        profileDao.upsert(
            profile.copy(userId = uid, createdAt = profileDao.get(uid)?.createdAt ?: now, updatedAt = now)
        )
    }

    /**
     * Saves the onboarding [profile] and starting weight for the current user. The weight goes
     * first: saving the profile opens the dashboard, which must already find the weigh-in.
     */
    suspend fun saveProfileAndSeedWeight(profile: UserProfileEntity, seedWeightKg: Double) {
        insertWeight(seedWeightKg, clock.instant())
        profileDao.upsert(profile.copy(userId = uid))
    }

    // -----------------------------------------------------------------------
    // Food logging
    // -----------------------------------------------------------------------

    private suspend fun insertItems(
        items: List<FoodItem>,
        timestamp: Instant,
        mealId: String? = null,
        mealName: String? = null,
    ) {
        val now = clock.instant()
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
    }

    /** Logs [items] as standalone entries, now or on the log-day [loggedDate]. */
    suspend fun addFoodItems(items: List<FoodItem>, loggedDate: LocalDate? = null) =
        insertItems(items, timestampFor(loggedDate))

    /**
     * Logs [items] as one meal, now or on the log-day [loggedDate]. The items share a timestamp so
     * they sort together.
     * @return the generated meal ID (a random UUID string).
     */
    suspend fun addFoodGroup(
        items: List<FoodItem>,
        loggedDate: LocalDate? = null,
        mealName: String? = null,
    ): String {
        val mealId = UUID.randomUUID().toString()
        insertItems(items, timestampFor(loggedDate), mealId, mealName)
        return mealId
    }

    /**
     * Appends [items] to an already-logged meal, with the meal's name and timestamp, so they land
     * on its original log-day and not on today.
     * @return false when there was nothing to add or the meal no longer has entries.
     */
    suspend fun addItemsToMeal(mealId: String, items: List<FoodItem>): Boolean {
        val first = foodDao.getByMeal(uid, mealId).firstOrNull()
        if (items.isEmpty() || first == null) return false
        insertItems(items, first.timestamp, mealId, first.mealName)
        return true
    }

    /** Returns the [FoodEntryEntity] with the given [id], or null if not found. */
    suspend fun getFoodEntry(id: Long): FoodEntryEntity? = foodDao.getById(id)

    /**
     * Updates the editable fields of the food entry with [id]; a null [grams] keeps the stored
     * value. No-op if the entry does not exist.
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
    ) {
        val existing = foodDao.getById(id) ?: return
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

    /** Renames the food entry with [id]. No-op if the entry doesn't exist. */
    suspend fun renameFood(id: Long, name: String) = foodDao.rename(id, name, clock.instant())

    /** Renames the logged meal [mealId]. */
    suspend fun renameMeal(mealId: String, name: String) =
        foodDao.renameMeal(uid, mealId, name, clock.instant())

    /** Soft-deletes all food entries belonging to [mealId] for the current user. */
    suspend fun softDeleteMeal(mealId: String) = foodDao.softDeleteByMeal(uid, mealId, clock.instant())

    /** Soft-deletes the food entry with the given [id]. */
    suspend fun softDeleteFood(id: Long) = foodDao.softDelete(id, clock.instant())

    /**
     * Reactive stream of non-deleted food entries whose log-day equals [date] for the current user;
     * an empty list while no profile exists.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeFoodEntriesForDate(date: LocalDate): Flow<List<FoodEntryEntity>> =
        observeProfile().flatMapLatest { profile ->
            if (profile == null) {
                flowOf(emptyList())
            } else {
                // The next day's start, not start + 24 h: a day with a clock change is 23 or 25 h long.
                foodDao.observeActiveInRange(
                    uid,
                    from = logDayStart(date, zone, profile.dayStartHour),
                    until = logDayStart(date.plusDays(1), zone, profile.dayStartHour),
                )
            }
        }

    /** Reactive stream of the non-deleted entries of the logged meal [mealId]. */
    fun observeMealEntries(mealId: String): Flow<List<FoodEntryEntity>> = foodDao.observeByMeal(uid, mealId)

    /**
     * Logs a copy of the meal [mealId] on [targetDate] (today when null), scaling every item by
     * [factor] (1.0 = no change, e.g. 1.5 = "50% more than the estimate").
     * @return the new mealId.
     */
    suspend fun repeatMeal(mealId: String, targetDate: LocalDate? = null, factor: Double = 1.0): String {
        val entries = foodDao.getByMeal(uid, mealId)
        return addFoodGroup(entries.map { it.toItem().scaledBy(factor) }, targetDate, entries.firstOrNull()?.mealName)
    }

    /**
     * Logs a copy of the food entry with [id] as a standalone entry on [targetDate] (today when
     * null), scaling it by [factor].
     */
    suspend fun repeatEntry(id: Long, targetDate: LocalDate? = null, factor: Double = 1.0) {
        val entry = foodDao.getById(id) ?: return
        addFoodItems(listOf(entry.toItem().scaledBy(factor)), targetDate)
    }

    /**
     * Scales the logged amounts of every entry in [mealId] by [factor] in place (this is not
     * [repeatMeal], which creates new entries).
     */
    suspend fun scaleMeal(mealId: String, factor: Double) =
        foodDao.scaleByMeal(uid, mealId, factor, clock.instant())

    /** Scales the logged amounts of the food entry with [id] by [factor] in place. */
    suspend fun scaleFood(id: Long, factor: Double) = foodDao.scale(id, factor, clock.instant())

    // -----------------------------------------------------------------------
    // Saved meals library
    // -----------------------------------------------------------------------

    /**
     * Saves [items] as a named reusable meal for the current user.
     * @return the auto-generated saved meal id.
     */
    suspend fun saveMeal(name: String, items: List<FoodItem>): Long =
        savedMealDao.insert(SavedMealEntity(userId = uid, name = name, items = items, createdAt = clock.instant()))

    /**
     * Saves the current entries of the logged meal [mealId] as a named reusable meal.
     * @return the saved meal id, or null if [mealId] has no active entries (nothing is saved).
     */
    suspend fun saveMealFromGroup(name: String, mealId: String): Long? =
        foodDao.getByMeal(uid, mealId).ifEmpty { null }?.let { entries -> saveMeal(name, entries.map { it.toItem() }) }

    /**
     * Saves the standalone food entry with [entryId] as a one-item named reusable meal.
     * @return the saved meal id, or null if [entryId] does not exist (nothing is saved).
     */
    suspend fun saveMealFromEntry(name: String, entryId: Long): Long? =
        foodDao.getById(entryId)?.let { saveMeal(name, listOf(it.toItem())) }

    /** Reactive stream of saved meals for the current user, newest first. */
    fun observeSavedMeals(): Flow<List<SavedMealEntity>> = savedMealDao.observeForUser(uid)

    /** Reactive stream of the saved meal with [id]; null once it is deleted. */
    fun observeSavedMeal(id: Long): Flow<SavedMealEntity?> = savedMealDao.observeById(id)

    /**
     * Applies [change] to the stored saved meal with [id], one edit at a time, so quick successive
     * edits cannot overwrite each other. No-op if it doesn't exist. Meals already logged from it
     * are independent copies and do not change.
     */
    suspend fun updateSavedMeal(id: Long, change: (SavedMealEntity) -> SavedMealEntity) =
        savedMealEdits.withLock {
            savedMealDao.getById(id)?.let { savedMealDao.update(change(it)) }
        }

    /** Deletes the saved meal with [id]. */
    suspend fun deleteSavedMeal(id: Long) = savedMealDao.deleteById(id)

    /**
     * Logs the saved meal with [savedMealId] as a new food group on [loggedDate] (today when null),
     * scaling every item by [factor].
     * @return the new mealId, or an empty string if the saved meal was not found.
     */
    suspend fun logSavedMeal(savedMealId: Long, loggedDate: LocalDate? = null, factor: Double = 1.0): String {
        val meal = savedMealDao.getById(savedMealId) ?: return ""
        return addFoodGroup(meal.items.map { it.scaledBy(factor) }, loggedDate, meal.name)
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
                        items = groupRows.map { it.toItem() },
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
                        items = listOf(row.toItem()),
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

    private fun SavedMealEntity.toSearchResult() =
        MealSearchResult.Saved(savedMealId = id, title = name, items = items)

    /** Escapes `\`, `%`, and `_` (in that order) so [query] is matched as a literal `LIKE` substring. */
    private fun likePattern(q: String): String =
        "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

    // -----------------------------------------------------------------------
    // Weight logging
    // -----------------------------------------------------------------------

    private suspend fun insertWeight(weightKg: Double, timestamp: Instant) {
        weightDao.insert(
            WeightEntryEntity(
                userId = uid,
                timestamp = timestamp,
                weightKg = weightKg,
                source = WeightSource.MANUAL,
                createdAt = clock.instant(),
            )
        )
    }

    /** Logs a manual weigh-in of [weightLb] pounds, now or on the log-day [loggedDate]. */
    suspend fun addWeight(weightLb: Double, loggedDate: LocalDate? = null) =
        insertWeight(lbToKg(weightLb), timestampFor(loggedDate))

    // -----------------------------------------------------------------------
    // Charts and export
    // -----------------------------------------------------------------------

    /**
     * Returns one [DayWeightPoint] per log-day from the first weight measurement through today.
     *
     * [DayWeightPoint.rawKg] is the first-of-day (earliest timestamp) raw weight for that day,
     * or null if no measurement was recorded on that day.
     * [DayWeightPoint.emaKg] is the engine trend weight at that day — always present.
     * [DayWeightPoint.inBreak] marks the days of a tracking gap, where the chart draws no trend.
     *
     * Returns an empty list when no weight samples exist.
     */
    suspend fun weightSeries(): List<DayWeightPoint> =
        withContext(ioDispatcher) { loadLog(requireProfile()).weightSeries(clock.instant()) }

    /**
     * Returns one [DayExpenditurePoint] per log-day from the first weight measurement through today.
     *
     * [DayExpenditurePoint.intakeKcal] is the logged kcal for that day if the day had at least one
     * food entry (complete=true in the engine's DailyIntake), or null otherwise. Never zero-filled.
     * [DayExpenditurePoint.tdeeKcal] and [calibrating] come from the engine.
     *
     * Returns an empty list when no weight samples exist.
     */
    suspend fun expenditureSeries(): List<DayExpenditurePoint> =
        withContext(ioDispatcher) { loadLog(requireProfile()).expenditureSeries(clock.instant()) }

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
    suspend fun weightProjection(): WeightProjection? =
        withContext(ioDispatcher) { loadLog(requireProfile()).weightProjection(clock.instant()) }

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
    suspend fun exportCsv(): String =
        withContext(ioDispatcher) { exportCsv(profileDao.get(uid)?.let { loadLog(it) }) }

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
        val log = loadLog(requireProfile())
        val now = clock.instant()
        val today = log.dayOf(now)
        val start = when (window) {
            ChartWindow.TODAY -> today
            ChartWindow.M1 -> today.minusMonths(1)
            ChartWindow.M3 -> today.minusMonths(3)
            ChartWindow.M6 -> today.minusMonths(6)
            ChartWindow.Y1 -> today.minusYears(1)
            ChartWindow.ALL -> log.macrosByDay.keys.minOrNull() ?: today
        }
        val days = log.macrosByDay.filterKeys { it in start..today }.values
        val n = days.size.coerceAtLeast(1)
        MacroSummary(
            proteinG = days.sumOf { it.proteinG } / n,
            fatG = days.sumOf { it.fatG } / n,
            carbG = days.sumOf { it.carbG } / n,
            kcal = days.sumOf { it.kcal } / n,
            completeDays = if (window == ChartWindow.TODAY) 1 else days.size,
            totalDays = (ChronoUnit.DAYS.between(start, today) + 1).toInt(),
            targets = log.targetsAt(now),
        )
    }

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
        val profileEntity = requireProfile()
        // Give the sample profile a goal + loss rate so the prediction overlay is demoable.
        profileDao.upsert(
            profileEntity.copy(
                goalWeightKg = 84.0,          // ~185 lb, below the seeded current weight
                goalRateKgPerWeek = -0.45,    // ~1 lb/week loss, so goal-pace projects
                updatedAt = clock.instant(),
            )
        )
        val rng = Random(seed = 42L)
        val today = today(profileEntity)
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
