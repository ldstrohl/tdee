package com.tdee.app.data

/** Summed calories and macros of a set of foods; all zero for an empty set. */
data class ConsumedMacros(
    val kcal: Double,
    val proteinG: Double,
    val fatG: Double,
    val carbG: Double,
)

internal fun List<FoodItem>.sumMacros() = ConsumedMacros(
    kcal = sumOf { it.kcal },
    proteinG = sumOf { it.proteinG },
    fatG = sumOf { it.fatG },
    carbG = sumOf { it.carbG },
)

internal fun List<FoodEntryEntity>.totalMacros() = map { it.toItem() }.sumMacros()
