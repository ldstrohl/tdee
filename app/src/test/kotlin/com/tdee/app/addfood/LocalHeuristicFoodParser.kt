package com.tdee.app.addfood

import com.tdee.app.data.FoodItem
/**
 * Local, offline [FoodParser] that splits text into named items with zero macros.
 *
 * No longer the production path — [LlmFoodParser] (client-direct, bring-your-own-key) backs the
 * parse/confirm flow. Kept as a network-free fallback/test double: each item prefills the
 * confirmation screen so the user fills in the numbers manually.
 *
 * Heuristic: split [text] into items on commas and the word "and" (case-insensitive), trim each,
 * drop blanks, and emit one [FoodItem] per item using the item text as [FoodItem.name]
 * with zero/blank quantity, grams, kcal and macros and [FoodItem.needsConfirmation] = true.
 */
class LocalHeuristicFoodParser : FoodParser {

    override suspend fun parse(text: String, imageJpeg: ByteArray?): ParseResult {
        // Split on commas and the standalone word "and" (case-insensitive).
        val items = SPLIT_REGEX.split(text)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .map { item ->
                FoodItem(
                    name = item,
                    grams = null,
                    kcal = 0.0,
                    proteinG = 0.0,
                    fatG = 0.0,
                    carbG = 0.0,
                )
            }
        return ParseResult.Success(items)
    }

    private companion object {
        // Comma, or the standalone word "and" (word boundaries, so "sandwich" is not split).
        val SPLIT_REGEX = Regex(",|\\band\\b", RegexOption.IGNORE_CASE)
    }
}
