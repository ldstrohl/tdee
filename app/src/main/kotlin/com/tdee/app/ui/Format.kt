package com.tdee.app.ui

import com.tdee.app.data.FoodItem
import com.tdee.app.data.sumMacros
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Formats a factor or amount with at most 2 decimals and no trailing zeros (2.0 -> "2", 1.5 -> "1.5"). */
internal fun formatFactor(value: Double): String {
    val rounded = Math.round(value * 100) / 100.0
    return if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString() else rounded.toString()
}

/** The text as a finite, non-negative number, or null. */
internal fun String.toAmountOrNull(): Double? = toDoubleOrNull()?.takeIf { it >= 0 && it.isFinite() }

/** The text as a finite number above zero, or null. */
internal fun String.toPositiveOrNull(): Double? = toAmountOrNull()?.takeIf { it > 0 }

internal fun formatDate(date: LocalDate): String = date.format(DateTimeFormatter.ofPattern("MMM d, yyyy"))

/** "Today", or the date for any other day. */
internal fun dayLabel(date: LocalDate): String = if (date == LocalDate.now()) "Today" else formatDate(date)

/** ENUM_NAME -> "Enum name". */
internal fun Enum<*>.label(): String =
    name.lowercase(Locale.ROOT).replace('_', ' ').replaceFirstChar { it.uppercaseChar() }

/** One-line totals, e.g. "1,250 kcal · P 80 F 40 C 120". */
internal fun macroLine(items: List<FoodItem>): String {
    val total = items.sumMacros()
    return "%,d kcal · P %d F %d C %d".format(
        total.kcal.toInt(), total.proteinG.toInt(), total.fatG.toInt(), total.carbG.toInt(),
    )
}
