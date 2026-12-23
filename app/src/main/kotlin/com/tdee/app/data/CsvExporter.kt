package com.tdee.app.data

import com.tdee.domain.kgToLb
import java.util.Locale

private const val CSV_HEADER =
    "date,weight_lb,smoothed_weight_lb,calories_kcal,protein_g,fat_g,carb_g,tdee_kcal\n"

/** Builds the CSV described at [TdeeRepository.exportCsv]; the header only when [log] is null or empty. */
internal fun exportCsv(log: UserLog?): String {
    val dates = log?.let { it.rawKgByDay.keys + it.macrosByDay.keys }.orEmpty().toSortedSet()

    fun num1(v: Double) = String.format(Locale.US, "%.1f", v)
    fun whole(v: Double) = Math.round(v).toString()

    return dates.joinToString("", prefix = CSV_HEADER) { date ->
        val start = log!!.startOf(date)
        val macros = log.macrosByDay[date]
        listOf(
            date.toString(),
            log.rawKgByDay[date]?.let { num1(kgToLb(it)) }.orEmpty(),
            num1(kgToLb(log.engine.weightTrendAt(start))),
            macros?.let { whole(it.kcal) }.orEmpty(),
            macros?.let { whole(it.proteinG) }.orEmpty(),
            macros?.let { whole(it.fatG) }.orEmpty(),
            macros?.let { whole(it.carbG) }.orEmpty(),
            whole(log.engine.estimateAt(start).valueKcal),
        ).joinToString(",", postfix = "\n")
    }
}
