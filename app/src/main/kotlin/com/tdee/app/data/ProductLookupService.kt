package com.tdee.app.data

import com.tdee.app.addfood.FoodParser
import com.tdee.app.addfood.ParseResult
import com.tdee.app.ui.formatFactor
import com.tdee.domain.Macro

/**
 * Wraps [OpenFoodFactsClient] with LLM gap-filling: Open Food Facts is crowd-sourced, so a
 * product often has calories but is missing one or more macros ([ProductLookup.Found.gaps]).
 * When that happens, this asks [parser] to estimate just the missing macros from the OFF facts
 * it does have — OFF-supplied values always win, and any problem with the LLM call simply leaves
 * the OFF item as-is (a user with no API key still gets their scanned product).
 */
class ProductLookupService(
    private val off: OpenFoodFactsClient,
    private val parser: FoodParser,
) {
    suspend fun lookup(barcode: String): ProductLookup {
        val result = off.lookup(barcode)
        if (result !is ProductLookup.Found || result.gaps.isEmpty()) return result

        val estimate = parser.parse(describe(result.item, result.gaps))
        val filled = (estimate as? ParseResult.Success)
            ?.items
            ?.firstOrNull()
            ?.let { result.item.fillGaps(it, result.gaps) }
            ?: result.item

        return ProductLookup.Found(filled, result.gaps)
    }
}

/** A short factual prompt: name, serving basis, and every macro OFF already supplied. */
private fun describe(item: FoodItem, gaps: Set<Macro>): String {
    val parts = mutableListOf("${item.name}, ${servingBasis(item)}, ${formatFactor(item.kcal)} kcal")
    if (Macro.PROTEIN !in gaps) parts += "${formatFactor(item.proteinG)} g protein"
    if (Macro.FAT !in gaps) parts += "${formatFactor(item.fatG)} g fat"
    if (Macro.CARB !in gaps) parts += "${formatFactor(item.carbG)} g carbohydrate"
    return parts.joinToString(", ")
}

private fun servingBasis(item: FoodItem): String = when (item.grams) {
    null -> "one serving"
    100.0 -> "100 g"
    else -> "one ${formatFactor(item.grams)} g serving"
}

/**
 * Fills only the fields named in [gaps] with the corresponding value from [from], rejecting
 * non-finite or non-positive estimates. Every other field — including OFF-supplied macros, kcal,
 * name and grams, is left untouched.
 */
internal fun FoodItem.fillGaps(from: FoodItem, gaps: Set<Macro>): FoodItem {
    fun estimate(value: Double): Double? = value.takeIf { it.isFinite() && it > 0.0 }

    var result = this
    if (Macro.PROTEIN in gaps) estimate(from.proteinG)?.let { result = result.copy(proteinG = it) }
    if (Macro.FAT in gaps) estimate(from.fatG)?.let { result = result.copy(fatG = it) }
    if (Macro.CARB in gaps) estimate(from.carbG)?.let { result = result.copy(carbG = it) }
    return result
}
