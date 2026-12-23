package com.tdee.app.addfood

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tdee.app.data.FoodItem
import com.tdee.app.data.TdeeRepository
import com.tdee.app.data.scaledBy
import com.tdee.app.data.toItem
import com.tdee.app.ui.SaveOnce
import com.tdee.app.ui.formatFactor
import com.tdee.app.ui.toAmountOrNull
import com.tdee.app.ui.toPositiveOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate

data class EditFoodEntryState(
    val name: String = "",
    val kcal: String = "",
    val proteinG: String = "",
    val fatG: String = "",
    val carbG: String = "",
    val grams: String = "",
    /** Editable ABSOLUTE multiplier vs. the item's native serving (displayed macros = base × scale). */
    val scale: String = "1",
) {
    val scaleValid: Boolean get() = scale.toPositiveOrNull() != null

    /** Parsed [scale], falling back to 1.0 when invalid (e.g. for dialogs that need a Double). */
    val scaleFactor: Double
        get() = scale.toPositiveOrNull() ?: 1.0

    val canSave: Boolean
        get() = name.isNotBlank() && kcal.toAmountOrNull() != null && scaleValid
}

/**
 * Drives the single-entry food edit screen. Loads the entry with [foodId] on init and
 * pre-fills String fields; [save] writes updated name/macros/grams and flips [saved].
 */
class EditFoodEntryViewModel(
    private val repo: TdeeRepository,
    private val foodId: Long,
) : ViewModel() {

    private val _state = MutableStateFlow(EditFoodEntryState())
    val state: StateFlow<EditFoodEntryState> = _state.asStateFlow()

    private val saver = SaveOnce(viewModelScope)
    val saved: StateFlow<Boolean> = saver.saved

    private val _loggedToDate = MutableStateFlow<LocalDate?>(null)
    /** Set to the target date after a successful "log to another day"; drives a confirmation label. */
    val loggedToDate: StateFlow<LocalDate?> = _loggedToDate.asStateFlow()

    // Native (×1) values the displayed, scaled fields are derived from. Updated whenever the
    // user edits a macro/kcal/grams field directly (that field's base is redefined from the
    // typed, currently-scaled value); read whenever the scale field changes to recompute display.
    private var base = FoodItem("", 0.0, 0.0, 0.0, 0.0, 0.0)

    // The entry's scaleFactor as last persisted to the DB (set on load, refreshed on successful
    // save). Used by [logToDate] instead of the live [EditFoodEntryState.scaleFactor], since that
    // field tracks unsaved edits to the scale text box.
    private var storedScaleFactor = 1.0

    init {
        viewModelScope.launch {
            val entry = repo.getFoodEntry(foodId) ?: return@launch
            val scale = entry.scaleFactor.takeIf { it > 0 } ?: 1.0
            storedScaleFactor = scale
            base = entry.toItem().copy(grams = entry.grams).scaledBy(1 / scale)
            _state.value = EditFoodEntryState(
                name = entry.name,
                kcal = entry.kcal.toString(),
                proteinG = if (entry.proteinG > 0) entry.proteinG.toString() else "",
                fatG = if (entry.fatG > 0) entry.fatG.toString() else "",
                carbG = if (entry.carbG > 0) entry.carbG.toString() else "",
                grams = if (entry.grams > 0) entry.grams.toString() else "",
                scale = formatFactor(scale),
            )
        }
    }

    fun setName(v: String) = _state.update { it.copy(name = v) }

    /** The native amount for a typed, currently scaled one; [old] when the text is not a valid amount. */
    private fun native(v: String, old: Double) = v.toAmountOrNull()?.div(_state.value.scaleFactor) ?: old

    fun setKcal(v: String) {
        base = base.copy(kcal = native(v, base.kcal))
        _state.update { it.copy(kcal = v) }
    }

    fun setProteinG(v: String) {
        base = base.copy(proteinG = native(v, base.proteinG))
        _state.update { it.copy(proteinG = v) }
    }

    fun setFatG(v: String) {
        base = base.copy(fatG = native(v, base.fatG))
        _state.update { it.copy(fatG = v) }
    }

    fun setCarbG(v: String) {
        base = base.copy(carbG = native(v, base.carbG))
        _state.update { it.copy(carbG = v) }
    }

    fun setGrams(v: String) {
        base = base.copy(grams = native(v, base.grams ?: 0.0))
        _state.update { it.copy(grams = v) }
    }

    /** Edits the scale field; when it parses to a valid factor > 0, recomputes the displayed
     * macro/kcal/grams fields as base × factor. An invalid factor updates only the field itself
     * (leaves the displayed macros alone; [EditFoodEntryState.canSave] goes false). */
    fun setScale(v: String) {
        val item = v.toPositiveOrNull()?.let { base.scaledBy(it) }
        fun text(amount: Double) = if (amount > 0) formatFactor(amount) else ""
        _state.update {
            if (item == null) it.copy(scale = v) else it.copy(
                scale = v,
                kcal = formatFactor(item.kcal),
                proteinG = text(item.proteinG),
                fatG = text(item.fatG),
                carbG = text(item.carbG),
                grams = text(item.grams ?: 0.0),
            )
        }
    }

    fun save() {
        val s = _state.value
        if (!s.canSave) return
        saver.run {
            repo.updateFood(
                id = foodId,
                name = s.name.trim(),
                kcal = s.kcal.toAmountOrNull() ?: 0.0,
                proteinG = s.proteinG.toAmountOrNull() ?: 0.0,
                fatG = s.fatG.toAmountOrNull() ?: 0.0,
                carbG = s.carbG.toAmountOrNull() ?: 0.0,
                grams = s.grams.toAmountOrNull(),
                scaleFactor = s.scaleFactor,
            )
            storedScaleFactor = s.scaleFactor
            true
        }
    }

    /**
     * Re-logs the STORED entry (not unsaved form edits) as a standalone copy on [date].
     * [confirmedFactor] is the ABSOLUTE multiplier vs. the item's original serving (what the
     * scale dialog shows/confirms, matching what's on screen); it's converted here to the
     * RELATIVE factor [TdeeRepository.repeatEntry] expects (relative to the STORED entry that
     * [TdeeRepository.repeatEntry] re-reads from the DB) by dividing by [storedScaleFactor] — the
     * last-persisted scale, NOT the live (possibly unsaved-edited) [EditFoodEntryState.scaleFactor].
     */
    fun logToDate(date: LocalDate, confirmedFactor: Double) {
        viewModelScope.launch {
            val relativeFactor = confirmedFactor / storedScaleFactor
            repo.repeatEntry(foodId, targetDate = date, factor = relativeFactor)
            _loggedToDate.value = date
        }
    }
}
