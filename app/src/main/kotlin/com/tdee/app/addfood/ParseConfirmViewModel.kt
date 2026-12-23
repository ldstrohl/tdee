package com.tdee.app.addfood

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tdee.app.data.ConsumedMacros
import com.tdee.app.data.FoodItem
import com.tdee.app.data.ProductLookup
import com.tdee.app.data.ProductLookupService
import com.tdee.app.data.TdeeRepository
import com.tdee.app.data.scaledBy
import com.tdee.app.data.sumMacros
import com.tdee.app.ui.SaveOnce
import com.tdee.app.ui.toAmountOrNull
import com.tdee.app.ui.toPositiveOrNull
import com.tdee.domain.Macro
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate

/**
 * One editable confirmation row. All numeric fields are held as strings so the user can clear and
 * retype them; they are prefilled from a parsed [FoodItem].
 */
data class EditableFoodItem(
    val name: String = "",
    val kcal: String = "",
    val proteinG: String = "",
    val fatG: String = "",
    val carbG: String = "",
    val grams: String = "",
    /** Per-item scale multiplier, e.g. "1.5" for "50% more than the estimate". */
    val factor: String = "1",
    /** Macros that were LLM-estimated rather than sourced from Open Food Facts (barcode scans only). */
    val estimatedMacros: Set<Macro> = emptySet(),
    /**
     * True for a row produced by a barcode lookup or a label photo, rather than by the text box;
     * such rows survive a later [ParseConfirmViewModel.parse].
     */
    val fromScan: Boolean = false,
) {
    /** Savable when the name is non-blank and kcal is a valid non-negative number. */
    val isValid: Boolean get() = name.isNotBlank() && kcal.toAmountOrNull() != null

    /** The scaled item to log, or null when not [isValid]. Invalid macros count as 0, an invalid factor as 1. */
    fun toItem(): FoodItem? = if (!isValid) null else FoodItem(
        name = name.trim(),
        kcal = kcal.toAmountOrNull() ?: 0.0,
        proteinG = proteinG.toAmountOrNull() ?: 0.0,
        fatG = fatG.toAmountOrNull() ?: 0.0,
        carbG = carbG.toAmountOrNull() ?: 0.0,
        grams = grams.toAmountOrNull(),
    ).scaledBy(factor.toPositiveOrNull() ?: 1.0)

    companion object {
        fun from(
            parsed: FoodItem,
            estimatedMacros: Set<Macro> = emptySet(),
            fromScan: Boolean = false,
        ): EditableFoodItem {
            fun text(amount: Double?) = amount?.takeIf { it > 0 }?.toString().orEmpty()
            return EditableFoodItem(
                name = parsed.name,
                kcal = text(parsed.kcal),
                proteinG = text(parsed.proteinG),
                fatG = text(parsed.fatG),
                carbG = text(parsed.carbG),
                grams = text(parsed.grams),
                estimatedMacros = estimatedMacros,
                fromScan = fromScan,
            )
        }
    }
}

data class ParseConfirmState(
    val text: String = "",
    val items: List<EditableFoodItem> = emptyList(),
    val parsing: Boolean = false,
    /** Non-null when the last parse failed; shown as a dismissible banner. Cleared on next parse. */
    val parseError: String? = null,
    /** Meal name suggested by the parser, if any; prefills the meal-name field. */
    val mealName: String? = null,
    /** Non-null when the last save was rejected (blank name, no items, or the meal is gone). */
    val mealSaveError: String? = null,
    /** True when this screen is appending items to an already-logged meal. */
    val appendMode: Boolean = false,
) {
    /** The items a save writes. Invalid rows are skipped. */
    val validItems: List<FoodItem> get() = items.mapNotNull { it.toItem() }

    val canSave: Boolean get() = items.any { it.isValid }

    /** Prefill for the meal-name field: the parser's name, else the whole description as typed. */
    val suggestedMealName: String get() = mealName?.takeIf { it.isNotBlank() } ?: text

    /** Totals of [validItems], scaled by each item's factor. */
    val totals: ConsumedMacros get() = validItems.sumMacros()
}

/**
 * Drives the natural-language parse → confirm → save flow.
 *
 * [parse] runs the input text through [FoodParser] and loads the result into an editable item list.
 * The user edits any field, adds or removes items, then one of the save functions writes each VALID
 * item for the selected log-day. [saved] flips to true once writes complete so the screen can
 * navigate away.
 *
 * @param targetMealId when set, saving appends to this already-logged meal.
 * @param productLookup barcode → product lookup, used by [lookupBarcode]. When null the scan
 *   affordance is not shown (the screen checks [scanningAvailable]).
 */
class ParseConfirmViewModel(
    private val parser: FoodParser,
    private val repo: TdeeRepository,
    private val targetMealId: String? = null,
    private val productLookup: ProductLookupService? = null,
    initialDate: LocalDate = LocalDate.now(),
) : ViewModel() {

    /** True when barcode scanning/lookup is available; the screen uses this to show/hide it. */
    val scanningAvailable: Boolean get() = productLookup != null

    private val _state = MutableStateFlow(ParseConfirmState(appendMode = targetMealId != null))
    val state: StateFlow<ParseConfirmState> = _state.asStateFlow()

    private val saver = SaveOnce(viewModelScope)
    val saved: StateFlow<Boolean> = saver.saved

    /** Selected log-day. */
    val selectedDate = MutableStateFlow(initialDate)

    // -----------------------------------------------------------------------
    // Input
    // -----------------------------------------------------------------------

    fun setText(v: String) = _state.update { it.copy(text = v, mealSaveError = null) }

    fun setSelectedDate(date: LocalDate) {
        selectedDate.value = date
    }

    /** Runs one parse or lookup at a time. [request] returns how its result changes the state. */
    private fun runParse(request: suspend () -> (ParseConfirmState) -> ParseConfirmState) {
        if (_state.value.parsing) return
        _state.update { it.copy(parsing = true, parseError = null, mealSaveError = null) }
        viewModelScope.launch {
            val change = request()
            _state.update { change(it).copy(parsing = false) }
        }
    }

    fun parse() {
        val text = _state.value.text
        if (text.isBlank()) return
        runParse {
            when (val result = parser.parse(text)) {
                is ParseResult.Success -> { s ->
                    s.copy(
                        // Re-parsing replaces what the last parse produced, but must not discard
                        // scanned rows: they came from a barcode or a label photo, not from this
                        // text box, and silently dropping them would lose work the user cannot
                        // get back.
                        items = s.items.filter { it.fromScan } + result.items.map { EditableFoodItem.from(it) },
                        mealName = result.mealName,
                    )
                }
                is ParseResult.Failure -> { s -> s.copy(parseError = result.message) }
            }
        }
    }

    /**
     * Looks up [barcode] and appends the result to the item list (a user may scan several items
     * into one meal). Blank input is a no-op.
     */
    fun lookupBarcode(barcode: String) {
        // Strip non-digits: a stray character silently turns a valid barcode into a not-found.
        val digits = barcode.filter { it.isDigit() }
        val lookup = productLookup
        if (digits.isEmpty() || lookup == null) return
        runParse {
            when (val result = lookup.lookup(digits)) {
                is ProductLookup.Found -> { s ->
                    s.copy(items = s.items + EditableFoodItem.from(result.item, result.gaps, fromScan = true))
                }
                is ProductLookup.NotFound -> { s ->
                    s.copy(
                        parseError = "No product found for $digits. " +
                            "Photograph the nutrition label instead, or describe it above.",
                    )
                }
                is ProductLookup.Failure -> { s -> s.copy(parseError = result.message) }
            }
        }
    }

    /** Called when the scanner UI itself fails to launch/complete (not a cancel — that's silent). */
    fun scannerFailed() =
        _state.update { it.copy(parseError = "Couldn't open the scanner. Try again or photograph the label.") }

    /**
     * Transcribes a nutrition-label photo and appends the result to the item list. Like a barcode
     * scan, several labels can be photographed into one meal.
     */
    fun parseLabel(imageJpeg: ByteArray) = runParse {
        when (val result = parser.parse("", imageJpeg)) {
            is ParseResult.Success -> if (result.items.isEmpty()) {
                { s ->
                    s.copy(
                        parseError = "Couldn't read a nutrition panel in that photo. Try again with the " +
                            "label filling the frame, or describe the food above.",
                    )
                }
            } else {
                { s ->
                    s.copy(
                        items = s.items + result.items.map { EditableFoodItem.from(it, fromScan = true) },
                        mealName = s.mealName ?: result.mealName,
                    )
                }
            }
            is ParseResult.Failure -> { s -> s.copy(parseError = result.message) }
        }
    }

    /** Called when the camera returned but the photo could not be read or decoded. */
    fun labelPhotoFailed() = _state.update { it.copy(parseError = "Couldn't read that photo. Try again.") }

    // -----------------------------------------------------------------------
    // Item editing
    // -----------------------------------------------------------------------

    fun updateItem(index: Int, change: (EditableFoodItem) -> EditableFoodItem) = _state.update { s ->
        s.copy(items = s.items.mapIndexed { i, item -> if (i == index) change(item) else item }, mealSaveError = null)
    }

    fun addItem() = _state.update { it.copy(items = it.items + EditableFoodItem(), mealSaveError = null) }

    fun removeItem(index: Int) = _state.update { s ->
        s.copy(items = s.items.filterIndexed { i, _ -> i != index }, mealSaveError = null)
    }

    // -----------------------------------------------------------------------
    // Save
    // -----------------------------------------------------------------------

    /** The day to log to, or null for "now" when it is today. */
    private fun backdate(): LocalDate? = selectedDate.value.takeUnless { it == LocalDate.now() }

    /** Appends the valid items to the target meal, or logs them as one meal named [mealName]. */
    fun saveAll(mealName: String? = null) {
        val items = _state.value.validItems
        if (items.isEmpty()) return
        saver.run {
            if (targetMealId == null) {
                repo.addFoodGroup(items, backdate(), mealName?.trim()?.ifEmpty { null })
                true
            } else {
                val added = repo.addItemsToMeal(targetMealId, items)
                // The meal vanished underneath us (e.g. soft-deleted elsewhere): stay on the screen.
                if (!added) {
                    _state.update { it.copy(mealSaveError = "That meal no longer exists. Nothing was added.") }
                }
                added
            }
        }
    }

    /** Saves each valid item individually (no meal grouping). */
    fun saveAllIndividually() {
        val items = _state.value.validItems
        if (items.isEmpty()) return
        saver.run {
            repo.addFoodItems(items, backdate())
            true
        }
    }

    /** Saves the valid items to the library under [name] AND logs them as a meal with that name. */
    fun saveMealAndAdd(name: String) {
        val items = _state.value.validItems
        val error = when {
            name.isBlank() -> "Enter a meal name before saving."
            items.isEmpty() -> "Add at least one item before saving."
            else -> null
        }
        _state.update { it.copy(mealSaveError = error) }
        if (error != null) return
        saver.run {
            repo.saveMeal(name.trim(), items)
            repo.addFoodGroup(items, backdate(), name.trim())
            true
        }
    }
}
