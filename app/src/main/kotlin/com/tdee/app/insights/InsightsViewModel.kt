package com.tdee.app.insights

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tdee.app.data.ChartWindow
import com.tdee.app.data.DayExpenditurePoint
import com.tdee.app.data.DayWeightPoint
import com.tdee.app.data.MacroSummary
import com.tdee.app.data.TdeeRepository
import com.tdee.app.data.WeightProjection
import com.tdee.app.data.catching
import com.tdee.domain.KG_TO_LB
import com.tdee.domain.Projection
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate

// ---------------------------------------------------------------------------
// Display types (all weights in lb)
// ---------------------------------------------------------------------------

/** A single chart data point with weights in lb. */
data class WeightPointLb(
    val date: LocalDate,
    val rawLb: Double?,
    val emaLb: Double,
    val inBreak: Boolean = false,
)

/** Projection info in lb display units. */
sealed interface ProjectionUi {
    data class Ready(
        val goalLb: Double,
        val currentTrendLb: Double,
        val goalPace: PaceUi,
        val currentPace: PaceUi,
        val expectedPace: PaceUi,
        /** λ-blended expected rate in lb/day; drives the P90 cone geometry at draw time. */
        val expectedRateLbPerDay: Double,
    ) : ProjectionUi

    data object NoGoal : ProjectionUi
}

sealed interface PaceUi {
    data class Reachable(val date: LocalDate, val rateLbPerDay: Double) : PaceUi
    data class Unreachable(val reason: String) : PaceUi
}

// ---------------------------------------------------------------------------
// Range selection (shared by the weight-trend and expenditure charts)
// ---------------------------------------------------------------------------

enum class ChartRange(val label: String, val days: Int?) {
    M1("1 mo", 30),
    M3("3 mo", 90),
    M6("6 mo", 180),
    Y1("1 yr", 365),
    ALL("All", null),
}

/** The points inside [range], counted back from the last one. */
internal fun <T> List<T>.within(range: ChartRange, date: (T) -> LocalDate): List<T> {
    val days = range.days ?: return this
    val cutoff = date(lastOrNull() ?: return this).minusDays(days.toLong())
    return filter { !date(it).isBefore(cutoff) }
}

// ---------------------------------------------------------------------------
// UI state
// ---------------------------------------------------------------------------

data class InsightsUiState(
    val allPoints: List<WeightPointLb> = emptyList(),
    val selectedRange: ChartRange = ChartRange.M3,
    val predictionOn: Boolean = false,
    val projection: ProjectionUi = ProjectionUi.NoGoal,
    val isLoading: Boolean = true,
    // Expenditure — independent of trend range/prediction
    val allExpenditurePoints: List<DayExpenditurePoint> = emptyList(),
    val expenditureRange: ChartRange = ChartRange.M3,
    // Macro donut — independent of trend and expenditure
    val macroSummary: MacroSummary? = null,
    val macroWindow: ChartWindow = ChartWindow.TODAY,
) {
    val visiblePoints = allPoints.within(selectedRange) { it.date }
    val visibleExpenditurePoints = allExpenditurePoints.within(expenditureRange) { it.date }
}

// ---------------------------------------------------------------------------
// ViewModel
// ---------------------------------------------------------------------------

class InsightsViewModel(private val repo: TdeeRepository) : ViewModel() {

    private val _state = MutableStateFlow(InsightsUiState())
    val state: StateFlow<InsightsUiState> = _state.asStateFlow()

    private var loadJob: Job? = null
    private var macroJob: Job? = null

    init {
        load()
    }

    fun setRange(range: ChartRange) = _state.update { it.copy(selectedRange = range) }

    /** Toggle prediction without touching the selected range. */
    fun setPrediction(on: Boolean) = _state.update { it.copy(predictionOn = on) }

    /** Change the expenditure chart range independently of the trend range. */
    fun setExpenditureRange(range: ChartRange) = _state.update { it.copy(expenditureRange = range) }

    /** Change the macro window independently of the trend and expenditure ranges. */
    fun setMacroWindow(window: ChartWindow) {
        _state.update { it.copy(macroWindow = window) }
        loadMacros()
    }

    /** Restarts the macro summary, so a slow answer for the previous window cannot replace it. */
    private fun loadMacros() {
        macroJob?.cancel()
        macroJob = viewModelScope.launch {
            // Keeps the previous summary on error.
            catching { repo.macroSummary(_state.value.macroWindow) }
                .onSuccess { summary -> _state.update { it.copy(macroSummary = summary) } }
        }
    }

    /**
     * Seeds sample data then reloads the chart.
     * Call site must guard with BuildConfig.DEBUG; this method itself has no guard
     * so it can be called from tests.
     */
    fun seedAndReload() {
        viewModelScope.launch {
            catching { repo.seedSampleData() }
            load()
        }
    }

    /** Re-fetches data from the repository (e.g. after seeding). */
    fun reload() = load()

    private fun load() {
        loadMacros()
        loadJob?.cancel()
        _state.update { it.copy(isLoading = true) }
        loadJob = viewModelScope.launch {
            catching {
                val points = repo.weightSeries().map { it.toLb() }
                val projection = buildProjectionUi(repo.weightProjection())
                val expenditure = repo.expenditureSeries()
                _state.update {
                    it.copy(allPoints = points, projection = projection, allExpenditurePoints = expenditure)
                }
            }
            _state.update { it.copy(isLoading = false) }
        }
    }
}

// ---------------------------------------------------------------------------
// Conversion helpers (internal so tests can use them)
// ---------------------------------------------------------------------------

internal fun DayWeightPoint.toLb() = WeightPointLb(
    date = date,
    rawLb = rawKg?.let { it * KG_TO_LB },
    emaLb = emaKg * KG_TO_LB,
    inBreak = inBreak,
)

internal fun buildProjectionUi(wp: WeightProjection?): ProjectionUi {
    if (wp == null) return ProjectionUi.NoGoal
    return ProjectionUi.Ready(
        goalLb = wp.goalKg * KG_TO_LB,
        currentTrendLb = wp.currentTrendKg * KG_TO_LB,
        goalPace = wp.goalPace.toPaceUi(),
        currentPace = wp.currentPace.toPaceUi(),
        expectedPace = wp.expectedPace.toPaceUi(),
        expectedRateLbPerDay = wp.expectedRateKgPerDay * KG_TO_LB,
    )
}

private fun Projection.toPaceUi(): PaceUi = when (this) {
    is Projection.Reachable -> PaceUi.Reachable(
        date = predictedDate,
        rateLbPerDay = rateKgPerDay * KG_TO_LB,
    )
    is Projection.Unreachable -> PaceUi.Unreachable(reason)
}
