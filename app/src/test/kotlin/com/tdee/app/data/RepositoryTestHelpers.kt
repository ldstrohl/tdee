package com.tdee.app.data

import kotlinx.coroutines.flow.first
import java.time.LocalDate

/** Shorthands that let tests read one value where the app observes a stream or a whole snapshot. */
suspend fun TdeeRepository.foodEntriesForDate(date: LocalDate) = observeFoodEntriesForDate(date).first()

suspend fun TdeeRepository.mealEntries(mealId: String) = observeMealEntries(mealId).first()

suspend fun TdeeRepository.currentEstimate() = dashboardSnapshot().estimate

suspend fun TdeeRepository.currentTrendKg() = dashboardSnapshot().trendKg

suspend fun TdeeRepository.activeTargets() = dashboardSnapshot().targets

suspend fun TdeeRepository.proposedTargets() = proposeCheckin().proposedTargets

suspend fun TdeeRepository.addFood(
    name: String,
    kcal: Double,
    proteinG: Double,
    fatG: Double,
    carbG: Double,
    grams: Double? = null,
    loggedDate: LocalDate? = null,
    factor: Double = 1.0,
) = addFoodItems(listOf(FoodItem(name, kcal, proteinG, fatG, carbG, grams, factor)), loggedDate)

suspend fun FoodEntryDao.insert(entry: FoodEntryEntity): Long = insertAll(listOf(entry)).single()

internal suspend fun WeightEntryDao.insertIgnoreDuplicate(entry: WeightEntryEntity): Long =
    insertIgnoreDuplicates(listOf(entry)).single()
