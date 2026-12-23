package com.tdee.app.savedmeals

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tdee.app.data.SavedMealEntity
import com.tdee.app.data.TdeeRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate

class SavedMealsViewModel(
    private val repo: TdeeRepository,
    private val logDate: LocalDate = LocalDate.now(),
) : ViewModel() {

    val meals: StateFlow<List<SavedMealEntity>> = repo.observeSavedMeals()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * Logs the saved meal onto [logDate] (today by default), scaled
     * by [factor] (1.0 = no change).
     */
    fun logToDate(savedMealId: Long, factor: Double = 1.0) {
        viewModelScope.launch { repo.logSavedMeal(savedMealId, logDate, factor) }
    }

    fun delete(savedMealId: Long) {
        viewModelScope.launch { repo.deleteSavedMeal(savedMealId) }
    }
}
