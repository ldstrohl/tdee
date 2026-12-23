package com.tdee.app.data

import androidx.room.TypeConverter
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate

class Converters {

    // --- Instant ---

    @TypeConverter
    fun fromInstant(value: Long?): Instant? = value?.let { Instant.ofEpochMilli(it) }

    @TypeConverter
    fun toInstant(instant: Instant?): Long? = instant?.toEpochMilli()

    // --- LocalDate ---

    @TypeConverter
    fun fromLocalDate(value: Long?): LocalDate? = value?.let { LocalDate.ofEpochDay(it) }

    @TypeConverter
    fun toLocalDate(date: LocalDate?): Long? = date?.toEpochDay()

    // --- FoodItem list (stored as JSON array string) ---

    @TypeConverter
    fun fromSavedMealItems(items: List<FoodItem>): String {
        val arr = JSONArray()
        for (item in items) {
            val obj = JSONObject()
            obj.put("name", item.name)
            obj.put("kcal", item.kcal)
            obj.put("proteinG", item.proteinG)
            obj.put("fatG", item.fatG)
            obj.put("carbG", item.carbG)
            if (item.grams != null) obj.put("grams", item.grams)
            obj.put("factor", item.factor)
            arr.put(obj)
        }
        return arr.toString()
    }

    @TypeConverter
    fun toSavedMealItems(value: String): List<FoodItem> {
        val arr = JSONArray(value)
        return (0 until arr.length()).map { i ->
            val obj = arr.getJSONObject(i)
            FoodItem(
                name = obj.getString("name"),
                kcal = obj.getDouble("kcal"),
                proteinG = obj.getDouble("proteinG"),
                fatG = obj.getDouble("fatG"),
                carbG = obj.getDouble("carbG"),
                grams = if (obj.has("grams")) obj.getDouble("grams") else null,
                factor = obj.optDouble("factor", 1.0),
            )
        }
    }
}

enum class WeightSource { HEALTH_CONNECT, MANUAL }
enum class FoodSourceDb { USDA, MANUAL }
enum class TdeeMethodDb { FORMULA, BLEND, EMPIRICAL }
