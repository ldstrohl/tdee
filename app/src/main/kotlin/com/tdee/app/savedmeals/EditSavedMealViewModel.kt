package com.tdee.app.savedmeals

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tdee.app.data.FoodItem
import com.tdee.app.data.SavedMealEntity
import com.tdee.app.data.TdeeRepository
import com.tdee.app.data.scaledBy
import com.tdee.app.ui.formatFactor
import com.tdee.app.ui.toAmountOrNull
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

    fun addItem(item: FoodItem) = updateItems { it + item }

    fun replaceItem(index: Int, item: FoodItem) =
        updateItems { items -> items.mapIndexed { i, old -> if (i == index) item else old } }

    fun scaleItem(index: Int, factor: Double) =
        updateItems { items -> items.mapIndexed { i, old -> if (i == index) old.scaledBy(factor) else old } }

    /** Removes the item at [index]. A saved meal keeps at least one item; delete the meal instead. */
    fun removeItem(index: Int) =
        updateItems { items -> if (items.size > 1) items.filterIndexed { i, _ -> i != index } else items }

    private fun updateItems(change: (List<FoodItem>) -> List<FoodItem>) =
        update { it.copy(items = change(it.items)) }

    private fun update(change: (SavedMealEntity) -> SavedMealEntity) {
        viewModelScope.launch { repo.updateSavedMeal(savedMealId, change) }
    }
}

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
    constructor(item: FoodItem) : this(
        name = item.name,
        kcal = formatFactor(item.kcal),
        proteinG = formatFactor(item.proteinG),
        fatG = formatFactor(item.fatG),
        carbG = formatFactor(item.carbG),
        grams = item.grams?.let(::formatFactor).orEmpty(),
        factor = item.factor,
    )

    /** The item these fields describe, or null while any of them is invalid. */
    fun toItem(): FoodItem? {
        return FoodItem(
            name = name.trim().ifEmpty { return null },
            kcal = kcal.toAmountOrNull() ?: return null,
            proteinG = proteinG.ifBlank { "0" }.toAmountOrNull() ?: return null,
            fatG = fatG.ifBlank { "0" }.toAmountOrNull() ?: return null,
            carbG = carbG.ifBlank { "0" }.toAmountOrNull() ?: return null,
            grams = if (grams.isBlank()) null else grams.toAmountOrNull() ?: return null,
            factor = factor,
        )
    }
}
