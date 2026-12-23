package com.tdee.app.savedmeals

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.tdee.app.TdeeApplication
import com.tdee.app.dashboard.formatFactor
import com.tdee.app.data.SavedMealEntity
import com.tdee.app.data.SavedMealItem
import com.tdee.app.data.TdeeRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Drives the Edit Saved Meal screen. Each change is written at once, as on the Edit Meal screen.
 * Items have no id, so they are addressed by their index in [SavedMealEntity.items].
 */
class EditSavedMealViewModel(
    private val repo: TdeeRepository,
    private val savedMealId: Long,
) : ViewModel() {

    val meal: StateFlow<SavedMealEntity?> =
        repo.observeSavedMeal(savedMealId).stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun rename(name: String) {
        if (name.isNotBlank()) update { it.copy(name = name.trim()) }
    }

    fun addItem(item: SavedMealItem) = updateItems { it + item }

    fun replaceItem(index: Int, item: SavedMealItem) =
        updateItems { items -> items.mapIndexed { i, old -> if (i == index) item else old } }

    fun scaleItem(index: Int, factor: Double) =
        updateItems { items -> items.mapIndexed { i, old -> if (i == index) old.scaledBy(factor) else old } }

    /** Removes the item at [index]. A saved meal keeps at least one item; delete the meal instead. */
    fun removeItem(index: Int) =
        updateItems { items -> if (items.size > 1) items.filterIndexed { i, _ -> i != index } else items }

    private fun updateItems(change: (List<SavedMealItem>) -> List<SavedMealItem>) =
        update { it.copy(items = change(it.items)) }

    private fun update(change: (SavedMealEntity) -> SavedMealEntity) {
        val changed = change(meal.value ?: return)
        viewModelScope.launch { repo.updateSavedMeal(savedMealId, changed.name, changed.items) }
    }

    companion object {
        fun factory(savedMealId: Long): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as TdeeApplication
                EditSavedMealViewModel(app.container.repository, savedMealId)
            }
        }
    }
}

private fun SavedMealItem.scaledBy(f: Double) = copy(
    kcal = kcal * f,
    proteinG = proteinG * f,
    fatG = fatG * f,
    carbG = carbG * f,
    grams = grams?.let { it * f },
    factor = factor * f,
)

/** Text fields of the item dialog. Blank macros mean 0; a blank serving means unknown. */
data class SavedMealItemForm(
    val name: String = "",
    val kcal: String = "",
    val proteinG: String = "",
    val fatG: String = "",
    val carbG: String = "",
    val grams: String = "",
    private val factor: Double = 1.0,
) {
    constructor(item: SavedMealItem) : this(
        name = item.name,
        kcal = formatFactor(item.kcal),
        proteinG = formatFactor(item.proteinG),
        fatG = formatFactor(item.fatG),
        carbG = formatFactor(item.carbG),
        grams = item.grams?.let(::formatFactor).orEmpty(),
        factor = item.factor,
    )

    /** The item these fields describe, or null while any of them is invalid. */
    fun toItem(): SavedMealItem? {
        return SavedMealItem(
            name = name.trim().ifEmpty { return null },
            kcal = amount(kcal) ?: return null,
            proteinG = amount(proteinG.ifBlank { "0" }) ?: return null,
            fatG = amount(fatG.ifBlank { "0" }) ?: return null,
            carbG = amount(carbG.ifBlank { "0" }) ?: return null,
            grams = if (grams.isBlank()) null else amount(grams) ?: return null,
            factor = factor,
        )
    }

    private fun amount(text: String): Double? = text.toDoubleOrNull()?.takeIf { it >= 0 && it.isFinite() }
}
