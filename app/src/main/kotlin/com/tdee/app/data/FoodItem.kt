package com.tdee.app.data

/**
 * One food with its amounts, not yet tied to a day: an item to log, or an item of a saved meal.
 *
 * @param grams serving weight, or null when not known.
 * @param factor cumulative multiplier relative to the item's native single-serving values.
 */
data class FoodItem(
    val name: String,
    val kcal: Double,
    val proteinG: Double,
    val fatG: Double,
    val carbG: Double,
    val grams: Double?,
    val factor: Double = 1.0,
)

/** Scales every amount by [factor] and accumulates it into [FoodItem.factor]. 1.0 is an exact no-op. */
fun FoodItem.scaledBy(factor: Double): FoodItem = copy(
    kcal = kcal * factor,
    proteinG = proteinG * factor,
    fatG = fatG * factor,
    carbG = carbG * factor,
    grams = grams?.let { it * factor },
    factor = this.factor * factor,
)

/** The logged amounts of this entry as an item. Stored grams of 0.0 mean "not known". */
internal fun FoodEntryEntity.toItem() = FoodItem(
    name = name, kcal = kcal, proteinG = proteinG, fatG = fatG, carbG = carbG,
    grams = grams.takeIf { it > 0 },
    factor = scaleFactor,
)
