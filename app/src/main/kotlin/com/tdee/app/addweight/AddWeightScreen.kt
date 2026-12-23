package com.tdee.app.addweight

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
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
import com.tdee.app.ui.NumberField
import com.tdee.app.ui.PastDatePickerDialog
import com.tdee.app.ui.dayLabel

@Composable
fun AddWeightScreen(
    viewModel: AddWeightViewModel,
    onDone: () -> Unit,
) {
    val weightLb by viewModel.weightLb.collectAsState()
    val selectedDate by viewModel.selectedDate.collectAsState()
    val saved by viewModel.saved.collectAsState()

    LaunchedEffect(saved) {
        if (saved) onDone()
    }

    var showDatePicker by remember { mutableStateOf(false) }
    if (showDatePicker) {
        PastDatePickerDialog(
            onPick = { viewModel.setSelectedDate(it); showDatePicker = false },
            onDismiss = { showDatePicker = false },
            initialDate = selectedDate,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Log Weight", style = MaterialTheme.typography.headlineSmall)

        OutlinedButton(
            onClick = { showDatePicker = true },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Date: ${dayLabel(selectedDate)}")
        }
        Hint("Logging for a past day? Tap the date to pick one.")

        NumberField("Weight (lb)", weightLb, viewModel::setWeightLb)

        Button(
            onClick = viewModel::save,
            enabled = viewModel.canSave,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Save")
        }
    }
}
