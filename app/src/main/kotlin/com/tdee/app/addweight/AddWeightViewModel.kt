package com.tdee.app.addweight

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tdee.app.data.TdeeRepository
import com.tdee.app.ui.SaveOnce
import com.tdee.app.ui.toPositiveOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalDate

class AddWeightViewModel(
    private val repo: TdeeRepository,
    private val today: LocalDate = LocalDate.now(),
) : ViewModel() {

    private val _weightLb = MutableStateFlow("")
    val weightLb: StateFlow<String> = _weightLb.asStateFlow()

    private val _selectedDate = MutableStateFlow(today)
    val selectedDate: StateFlow<LocalDate> = _selectedDate.asStateFlow()

    private val saver = SaveOnce(viewModelScope)
    val saved: StateFlow<Boolean> = saver.saved

    /** Save is enabled when weightLb is a valid positive number. */
    val canSave: Boolean get() = _weightLb.value.toPositiveOrNull() != null

    fun setWeightLb(v: String) {
        _weightLb.value = v
    }

    /**
     * Sets the log date. Silently clamps future dates to [today] so the UI cannot
     * schedule weight entries in the future.
     */
    fun setSelectedDate(date: LocalDate) {
        _selectedDate.value = minOf(date, today)
    }

    fun save() {
        val lb = _weightLb.value.toPositiveOrNull() ?: return
        saver.run {
            repo.addWeight(lb, loggedDate = _selectedDate.value)
            true
        }
    }
}
