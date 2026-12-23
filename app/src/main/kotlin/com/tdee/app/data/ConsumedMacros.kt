package com.tdee.app.data

/** Summed calories and macros of a set of food entries; all zero for an empty set. */
data class ConsumedMacros(
    val kcal: Double,
    val proteinG: Double,
    val fatG: Double,
    val carbG: Double,
)

internal fun List<FoodEntryEntity>.totalMacros() = ConsumedMacros(
    kcal = sumOf { it.kcal },
    proteinG = sumOf { it.proteinG },
    fatG = sumOf { it.fatG },
    carbG = sumOf { it.carbG },
)
