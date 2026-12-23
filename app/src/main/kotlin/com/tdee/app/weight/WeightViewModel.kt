package com.tdee.app.weight

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tdee.app.data.HealthConnectSource
import com.tdee.app.data.HealthConnectSyncManager
import com.tdee.app.data.TdeeRepository
import com.tdee.app.data.catching
import com.tdee.app.insights.ChartRange
import com.tdee.app.insights.ProjectionUi
import com.tdee.app.insights.WeightPointLb
import com.tdee.app.insights.buildProjectionUi
import com.tdee.app.insights.toLb
import com.tdee.app.insights.within
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Health Connect state for the weight screen's sync affordance. */
enum class HcAvailability { UNKNOWN, CONNECTED, NEEDS_SETUP, UNAVAILABLE }

data class WeightUiState(
    val allPoints: List<WeightPointLb> = emptyList(),
    val selectedRange: ChartRange = ChartRange.M3,
    val predictionOn: Boolean = false,
    val projection: ProjectionUi = ProjectionUi.NoGoal,
    val isLoading: Boolean = true,
    val hc: HcAvailability = HcAvailability.UNKNOWN,
    val syncing: Boolean = false,
    /** Last sync result message, shown until the next sync. */
    val syncStatus: String? = null,
    /** Current EMA trend weight in lb (last point in the full series), or null when no data. */
    val currentTrendLb: Double? = null,
    /** 7-day change in EMA trend (lb/week). Negative = losing. Null when fewer than 8 data points. */
    val weeklyRateLb: Double? = null,
) {
    val visiblePoints = allPoints.within(selectedRange) { it.date }
}

/**
 * Drives the Weight hub: the weight trend chart, a Health Connect "sync now" affordance, and
 * (via navigation) manual entry. The trend chart reuses the Insights `WeightTrendPanel` composable
 * (goal line, range pills, and prediction toggle included) and the shared lb-conversion helpers.
 */
class WeightViewModel(
    private val repo: TdeeRepository,
    private val syncManager: HealthConnectSyncManager,
    private val source: HealthConnectSource,
) : ViewModel() {

    private val _state = MutableStateFlow(WeightUiState())
    val state: StateFlow<WeightUiState> = _state.asStateFlow()

    private var loadJob: Job? = null

    init {
        load()
    }

    fun setRange(range: ChartRange) = _state.update { it.copy(selectedRange = range) }

    /** Toggle prediction without touching the selected range. */
    fun setPrediction(on: Boolean) = _state.update { it.copy(predictionOn = on) }

    /** Re-fetch the chart + HC state (e.g. on screen resume after manual entry or HC changes). */
    fun reload() = load()

    /** Pull the latest weigh-ins from Health Connect, then refresh the chart. */
    fun syncFromHealthConnect() = sync(fullHistory = false)

    fun reimportFullHistory() = sync(fullHistory = true)

    private fun sync(fullHistory: Boolean) {
        if (_state.value.syncing) return
        _state.update { it.copy(syncing = true, syncStatus = null) }
        viewModelScope.launch {
            val imported = catching { syncManager.sync(fullHistory) }.getOrNull()
            val earlier = if (fullHistory) "earlier " else ""
            val status = when (imported) {
                null -> "Couldn't ${if (fullHistory) "re-import" else "sync"}. Try again."
                0 -> "Up to date — ${if (fullHistory) "full history already imported" else "no new weigh-ins"}."
                1 -> "Imported 1 ${earlier}weigh-in."
                else -> "Imported $imported ${earlier}weigh-ins."
            }
            _state.update { it.copy(syncing = false, syncStatus = status) }
            if (imported != null && imported > 0) load()
        }
    }

    /** Restarts the load, so an older one cannot finish last and show old values. */
    private fun load() {
        loadJob?.cancel()
        _state.update { it.copy(isLoading = true) }
        loadJob = viewModelScope.launch {
            val points = catching { repo.weightSeries().map { it.toLb() } }.getOrDefault(emptyList())
            val projection = buildProjectionUi(catching { repo.weightProjection() }.getOrNull())
            val hc = catching {
                when {
                    !source.isAvailable() -> HcAvailability.UNAVAILABLE
                    source.hasReadPermission() -> HcAvailability.CONNECTED
                    else -> HcAvailability.NEEDS_SETUP
                }
            }.getOrDefault(HcAvailability.UNAVAILABLE)
            _state.update {
                it.copy(
                    allPoints = points,
                    projection = projection,
                    isLoading = false,
                    hc = hc,
                    currentTrendLb = points.lastOrNull()?.emaLb,
                    weeklyRateLb =
                        if (points.size >= 8) points.last().emaLb - points[points.size - 8].emaLb else null,
                )
            }
        }
    }
}
