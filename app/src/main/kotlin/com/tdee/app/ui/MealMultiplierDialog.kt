package com.tdee.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

private val PRESET_FACTORS = listOf(0.5, 1.0, 1.5, 2.0)

/**
 * Prompts for a positive scale factor to apply when (re-)logging a meal — e.g. 1.5x = "50% more
 * than the estimate". Defaults to 1.0 (no change). [onConfirm] receives the chosen factor;
 * [onDismiss] cancels without logging.
 *
 * Shared by every meal-logging path that lets the user scale quantities: saved-meal "Log" and
 * "Repeat" (meal or entry).
 */
@Composable
fun MealMultiplierDialog(
    onConfirm: (factor: Double) -> Unit,
    onDismiss: () -> Unit,
    initialFactor: Double = 1.0,
    title: String = "Scale this meal",
    contextText: String? = null,
    confirmLabel: String = "Log",
) {
    var text by remember { mutableStateOf(formatFactor(initialFactor)) }
    val factor = text.toPositiveOrNull()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (contextText != null) {
                    Text(contextText, style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PRESET_FACTORS.forEach { preset ->
                        val label = formatFactor(preset)
                        FilterChip(
                            selected = text == label,
                            onClick = { text = label },
                            label = { Text("${label}×") },
                        )
                    }
                }
                NumberField("Multiplier", text, { text = it }, Modifier, isError = factor == null)
            }
        },
        confirmButton = {
            TextButton(onClick = { factor?.let(onConfirm) }, enabled = factor != null) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
