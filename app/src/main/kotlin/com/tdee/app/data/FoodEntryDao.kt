package com.tdee.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import java.time.Instant

@Dao
interface FoodEntryDao {

    /** Batch insert; Room runs the whole list in a single transaction. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(entries: List<FoodEntryEntity>): List<Long>

    @Update
    suspend fun update(entry: FoodEntryEntity)

    /** All rows for the user including soft-deleted; primarily for debugging/export. */
    @Query("SELECT * FROM food_entry WHERE userId = :userId ORDER BY timestamp ASC")
    suspend fun getAll(userId: String): List<FoodEntryEntity>

    /** Non-deleted entries for the user only — used for intake mapping. */
    @Query("SELECT * FROM food_entry WHERE userId = :userId AND deletedAt IS NULL ORDER BY timestamp ASC")
    suspend fun getActive(userId: String): List<FoodEntryEntity>

    /** Reactive non-deleted entries for the user whose timestamp falls in [from, until). */
    @Query(
        "SELECT * FROM food_entry " +
        "WHERE userId = :userId AND deletedAt IS NULL " +
        "AND timestamp >= :from AND timestamp < :until " +
        "ORDER BY timestamp ASC"
    )
    fun observeActiveInRange(userId: String, from: Instant, until: Instant): Flow<List<FoodEntryEntity>>

    @Query("SELECT * FROM food_entry WHERE id = :id")
    suspend fun getById(id: Long): FoodEntryEntity?

    /** Soft-delete by setting deletedAt. */
    @Query("UPDATE food_entry SET deletedAt = :deletedAt WHERE id = :id")
    suspend fun softDelete(id: Long, deletedAt: Instant)

    /** Soft-delete all entries belonging to the given meal group. */
    @Query("UPDATE food_entry SET deletedAt = :deletedAt WHERE userId = :userId AND mealId = :mealId")
    suspend fun softDeleteByMeal(userId: String, mealId: String, deletedAt: Instant)

    /** Rename a meal group — mealName is denormalized onto every row of the group. */
    @Query(
        "UPDATE food_entry SET mealName = :name, updatedAt = :updatedAt " +
        "WHERE userId = :userId AND mealId = :mealId"
    )
    suspend fun renameMeal(userId: String, mealId: String, name: String, updatedAt: Instant)

    @Query("UPDATE food_entry SET name = :name, updatedAt = :updatedAt WHERE id = :id")
    suspend fun rename(id: Long, name: String, updatedAt: Instant)

    /** Scale the logged amounts of one entry in place. */
    @Query(
        "UPDATE food_entry SET kcal = kcal * :factor, proteinG = proteinG * :factor, fatG = fatG * :factor, " +
        "carbG = carbG * :factor, grams = grams * :factor, updatedAt = :updatedAt WHERE id = :id"
    )
    suspend fun scale(id: Long, factor: Double, updatedAt: Instant)

    /** Scale the logged amounts of every non-deleted entry of a meal group in place. */
    @Query(
        "UPDATE food_entry SET kcal = kcal * :factor, proteinG = proteinG * :factor, fatG = fatG * :factor, " +
        "carbG = carbG * :factor, grams = grams * :factor, updatedAt = :updatedAt " +
        "WHERE userId = :userId AND mealId = :mealId AND deletedAt IS NULL"
    )
    suspend fun scaleByMeal(userId: String, mealId: String, factor: Double, updatedAt: Instant)

    @Query("DELETE FROM food_entry WHERE userId = :userId")
    suspend fun deleteAll(userId: String)

    /** Non-deleted entries belonging to the given meal group for this user. */
    @Query(
        "SELECT * FROM food_entry " +
        "WHERE userId = :userId AND mealId = :mealId AND deletedAt IS NULL " +
        "ORDER BY timestamp ASC"
    )
    suspend fun getByMeal(userId: String, mealId: String): List<FoodEntryEntity>

    /** Reactive mirror of [getByMeal]. */
    @Query(
        "SELECT * FROM food_entry " +
        "WHERE userId = :userId AND mealId = :mealId AND deletedAt IS NULL " +
        "ORDER BY timestamp ASC"
    )
    fun observeByMeal(userId: String, mealId: String): Flow<List<FoodEntryEntity>>

    /**
     * Non-deleted entries for the user whose [FoodEntryEntity.name] or [FoodEntryEntity.mealName]
     * matches [pattern] (a `LIKE` pattern with `\` as the escape character — see
     * [TdeeRepository]'s `likePattern` helper), newest first, capped at [limit].
     * Used by [TdeeRepository.searchMeals].
     */
    @Query(
        "SELECT * FROM food_entry " +
        "WHERE userId = :userId AND deletedAt IS NULL " +
        "AND (name LIKE :pattern ESCAPE '\\' OR mealName LIKE :pattern ESCAPE '\\') " +
        "ORDER BY timestamp DESC LIMIT :limit"
    )
    suspend fun searchActive(userId: String, pattern: String, limit: Int): List<FoodEntryEntity>

    /**
     * Non-deleted entries for the user belonging to any of [mealIds], oldest first within each
     * group. Used by [TdeeRepository.searchMeals] to hydrate the full item list of the
     * representative group for each matched meal.
     */
    @Query(
        "SELECT * FROM food_entry " +
        "WHERE userId = :userId AND mealId IN (:mealIds) AND deletedAt IS NULL " +
        "ORDER BY timestamp ASC"
    )
    suspend fun getByMeals(userId: String, mealIds: List<String>): List<FoodEntryEntity>
}
