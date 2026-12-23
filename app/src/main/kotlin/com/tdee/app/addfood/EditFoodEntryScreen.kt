package com.tdee.app.addfood

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.tdee.app.ui.Hint
import com.tdee.app.ui.LogToDayDialogs
import com.tdee.app.ui.NumberField
import com.tdee.app.ui.formatDate
import com.tdee.app.ui.formatFactor

@Composable
fun EditFoodEntryScreen(
    viewModel: EditFoodEntryViewModel,
    onDone: () -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val saved by viewModel.saved.collectAsState()
    val loggedToDate by viewModel.loggedToDate.collectAsState()

    LaunchedEffect(saved) {
        if (saved) onDone()
    }

    var loggingToDay by remember { mutableStateOf(false) }

    if (loggingToDay) {
        LogToDayDialogs(
            onLog = { date, factor -> viewModel.logToDate(date, factor); loggingToDay = false },
            onDismiss = { loggingToDay = false },
            initialFactor = state.scaleFactor,
            title = "Scale this item",
            contextText = if (kotlin.math.abs(state.scaleFactor - 1.0) > 1e-9) {
                "Logged at ×${formatFactor(state.scaleFactor)} of original serving."
            } else null,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Edit food", style = MaterialTheme.typography.headlineSmall)

        OutlinedTextField(
            value = state.name,
            onValueChange = viewModel::setName,
            label = { Text("Food name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        NumberField("Calories (kcal)", state.kcal, viewModel::setKcal)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val field = Modifier.weight(1f)
            NumberField("Protein (g)", state.proteinG, viewModel::setProteinG, field, "0")
            NumberField("Fat (g)", state.fatG, viewModel::setFatG, field, "0")
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val field = Modifier.weight(1f)
            NumberField("Carbs (g)", state.carbG, viewModel::setCarbG, field, "0")
            NumberField("Serving (g)", state.grams, viewModel::setGrams, field, "—")
            NumberField("Scale ×", state.scale, viewModel::setScale, field, isError = !state.scaleValid)
        }

        Button(
            onClick = viewModel::save,
            enabled = state.canSave,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Save")
        }

        TextButton(
            onClick = { loggingToDay = true },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Log to another day")
        }

        loggedToDate?.let { date ->
            Hint("Logged to " + formatDate(date))
        }
    }
}
