package com.tdee.app.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tdee.app.data.ConsumedMacros
import com.tdee.app.data.FoodEntryEntity
import com.tdee.app.data.TdeeRepository
import com.tdee.app.data.totalMacros
import com.tdee.domain.Targets
import com.tdee.domain.TdeeMethod
import com.tdee.domain.kgToLb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate

// ---------------------------------------------------------------------------
// UI state
// ---------------------------------------------------------------------------

sealed interface DashboardUiState {
    data object Loading : DashboardUiState

    data class Error(val message: String) : DashboardUiState

    data class Loaded(
        /** TDEE estimate, rounded to nearest kcal. */
        val tdeeKcal: Int,
        val tdeeMethod: TdeeMethod,
        /** True while the engine has fewer than a full window of paired data days. */
        val calibrating: Boolean,
        /** Current EMA trend weight in lb (kg × 2.2046226). */
        val trendWeightLb: Double,
        /** Calorie and macro targets. */
        val targets: Targets,
        /** Totals of the selected day's food, derived reactively from the food list. */
        val consumed: ConsumedMacros = emptyList<FoodEntryEntity>().totalMacros(),
        /** False when nothing is logged on the selected day. */
        val hasFood: Boolean = false,
        /** True when a weekly check-in is due (no period yet, or latest ≥ 7 days old). */
        val checkinDue: Boolean,
        /** Days since the most recent weigh-in, or null if the user has no weight entries yet. */
        val daysSinceLastWeighIn: Long?,
    ) : DashboardUiState
}

// ---------------------------------------------------------------------------
// ViewModel
// ---------------------------------------------------------------------------

class DashboardViewModel(
    private val repo: TdeeRepository,
    initialDate: LocalDate = LocalDate.now(),
    private val clock: () -> LocalDate = { LocalDate.now() },
) : ViewModel() {

    // Engine-derived state, loaded once per [reload] because it is heavy to compute.
    private val _base = MutableStateFlow<DashboardUiState>(DashboardUiState.Loading)
    private var loadJob: Job? = null

    /**
     * Transient result of the most recent save-meal action, for a one-shot Toast (mirrors the
     * Toast pattern `SettingsRoute` uses for export status). Null when there is nothing to show.
     * The screen should call [clearSaveMealMessage] after displaying it.
     */
    private val _saveMealMessage = MutableStateFlow<String?>(null)
    val saveMealMessage: StateFlow<String?> = _saveMealMessage.asStateFlow()

    /** Dismisses the current save-meal message so it isn't shown again on recomposition. */
    fun clearSaveMealMessage() { _saveMealMessage.value = null }

    /** The current date ceiling; used to clamp future navigation. */
    private fun today(): LocalDate = clock()

    /** The currently viewed log-day. Defaults to today; can be navigated by the user. */
    val selectedDate = MutableStateFlow(initialDate)

    /**
     * Reactive list of food entries for [selectedDate]. Room re-emits on every insert or
     * soft-delete, so the dashboard updates without polling or re-navigation. Switching the
     * selected date instantly updates the list via flatMapLatest.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val dayFoods: StateFlow<List<FoodEntryEntity>> = selectedDate
        .flatMapLatest { repo.observeFoodEntriesForDate(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * The primary UI state, combining the one-shot loaded base with the reactive food list.
     * Whenever dayFoods emits a new list, consumed totals are re-derived and the state
     * is updated automatically — no polling or re-navigation needed.
     */
    val state: StateFlow<DashboardUiState> = combine(_base, dayFoods) { base, foods ->
        if (base is DashboardUiState.Loaded) {
            base.copy(consumed = foods.totalMacros(), hasFood = foods.isNotEmpty())
        } else base
    }.stateIn(viewModelScope, SharingStarted.Eagerly, DashboardUiState.Loading)

    init {
        load()
    }

    /**
     * Re-runs the one-shot TDEE/targets/checkin-due load. Call when returning to the dashboard
     * after a check-in or manual target edit so the displayed targets reflect the new active
     * period (the reactive food list updates on its own; these engine-derived values do not).
     */
    fun reload() = load()

    fun deleteFood(id: Long) {
        viewModelScope.launch { repo.softDeleteFood(id) }
    }

    fun deleteMeal(mealId: String) {
        viewModelScope.launch { repo.softDeleteMeal(mealId) }
    }

    fun saveMealFromGroup(mealId: String, name: String) = saveMeal(name) { repo.saveMealFromGroup(name, mealId) }

    fun saveMealFromEntry(entryId: Long, name: String) = saveMeal(name) { repo.saveMealFromEntry(name, entryId) }

    private fun saveMeal(name: String, save: suspend () -> Long?) {
        viewModelScope.launch {
            _saveMealMessage.value =
                if (save() != null) "Saved \"$name\"" else "Couldn't save — that entry no longer exists."
        }
    }

    fun renameMeal(mealId: String, name: String) {
        viewModelScope.launch { repo.renameMeal(mealId, name) }
    }

    fun renameFood(id: Long, name: String) {
        viewModelScope.launch { repo.renameFood(id, name) }
    }

    fun logMealToDate(mealId: String, date: LocalDate, factor: Double) {
        viewModelScope.launch { repo.repeatMeal(mealId, targetDate = date, factor = factor) }
    }

    // -----------------------------------------------------------------------
    // Date navigation
    // -----------------------------------------------------------------------

    /** Clamps [d] to [today] (prevents future-date navigation) and updates [selectedDate]. */
    fun setSelectedDate(d: LocalDate) { selectedDate.value = minOf(d, today()) }

    /** Moves [selectedDate] one day into the past. */
    fun prevDay() { setSelectedDate(selectedDate.value.minusDays(1)) }

    /**
     * Moves [selectedDate] one day into the future, clamped to [today].
     * No-op when already viewing today.
     */
    fun nextDay() { setSelectedDate(selectedDate.value.plusDays(1)) }

    /** Resets [selectedDate] to today. */
    fun goToToday() { selectedDate.value = today() }

    /** Restarts the load, so an older one cannot finish last and show old values. */
    private fun load() {
        loadJob?.cancel()
        if (_base.value is DashboardUiState.Error) _base.value = DashboardUiState.Loading
        loadJob = viewModelScope.launch {
            _base.value = try {
                val snapshot = repo.dashboardSnapshot()
                DashboardUiState.Loaded(
                    tdeeKcal = snapshot.estimate.valueKcal.toInt(),
                    tdeeMethod = snapshot.estimate.method,
                    calibrating = snapshot.estimate.calibrating,
                    trendWeightLb = kgToLb(snapshot.trendKg),
                    targets = snapshot.targets,
                    checkinDue = repo.checkinDue(),
                    daysSinceLastWeighIn = repo.daysSinceLastWeighIn(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DashboardUiState.Error(e.message ?: "Failed to load")
            }
        }
    }
}
