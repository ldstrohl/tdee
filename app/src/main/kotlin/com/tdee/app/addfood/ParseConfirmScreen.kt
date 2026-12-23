package com.tdee.app.addfood

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.tdee.app.ui.Hint
import com.tdee.app.ui.NameDialog
import com.tdee.app.ui.NumberField
import com.tdee.app.ui.PastDatePickerDialog
import com.tdee.app.ui.ScreenHeader
import com.tdee.app.ui.dayLabel
import com.tdee.app.ui.label
import com.tdee.domain.Macro
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

@Composable
fun ParseConfirmScreen(
    viewModel: ParseConfirmViewModel,
    onDone: () -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val saved by viewModel.saved.collectAsState()
    val selectedDate by viewModel.selectedDate.collectAsState()

    LaunchedEffect(saved) {
        if (saved) onDone()
    }

    val context = LocalContext.current

    var captureUri by remember { mutableStateOf<Uri?>(null) }
    val scope = rememberCoroutineScope()
    val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val uri = captureUri
        if (!ok || uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = withContext(Dispatchers.IO) { LabelPhoto.readDownscaledJpeg(context, uri) }
            if (bytes == null) viewModel.labelPhotoFailed() else viewModel.parseLabel(bytes)
        }
    }

    fun launchScanner() {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(
                Barcode.FORMAT_EAN_13,
                Barcode.FORMAT_EAN_8,
                Barcode.FORMAT_UPC_A,
                Barcode.FORMAT_UPC_E,
            )
            .build()
        GmsBarcodeScanning.getClient(context, options).startScan()
            .addOnSuccessListener { barcode -> barcode.rawValue?.let(viewModel::lookupBarcode) }
            .addOnCanceledListener { /* user backed out — no message */ }
            .addOnFailureListener { viewModel.scannerFailed() }
    }

    var showDatePicker by remember { mutableStateOf(false) }
    var showSaveAsMealDialog by remember { mutableStateOf(false) }
    // Null until the user edits the meal-name field; until then it follows the suggestion.
    var editedMealName by remember { mutableStateOf<String?>(null) }
    val mealNameInput = editedMealName ?: state.suggestedMealName

    if (showDatePicker) {
        PastDatePickerDialog(
            onPick = { viewModel.setSelectedDate(it); showDatePicker = false },
            onDismiss = { showDatePicker = false },
            initialDate = selectedDate,
        )
    }

    if (showSaveAsMealDialog) {
        NameDialog(
            title = "Save meal & add",
            initialName = mealNameInput,
            confirmLabel = "Save",
            onConfirm = { viewModel.saveMealAndAdd(it); showSaveAsMealDialog = false },
            onDismiss = { showSaveAsMealDialog = false },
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
        ScreenHeader(if (state.appendMode) "Add to meal" else "Add food", onDone)

        // Date selector — defaults to today; tap to log to a prior day. Hidden in append mode:
        // appended items always land on the target meal's existing log-day.
        if (!state.appendMode) {
            OutlinedButton(
                onClick = { showDatePicker = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Logging for: ${dayLabel(selectedDate)}")
            }
        }

        // The two camera affordances are peers, so they carry the same weight. Only "Parse" below
        // is filled. "Photograph label" is not gated on scanningAvailable, which is about the Open
        // Food Facts lookup that the label path does not use.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (viewModel.scanningAvailable) {
                OutlinedButton(
                    onClick = { launchScanner() },
                    enabled = !state.parsing,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Scan barcode")
                }
            }
            OutlinedButton(
                onClick = {
                    try {
                        val uri = LabelPhoto.newCaptureUri(context)
                        captureUri = uri
                        takePicture.launch(uri)
                    } catch (_: IOException) {
                        viewModel.labelPhotoFailed()
                    }
                },
                enabled = !state.parsing,
                modifier = Modifier.weight(1f),
            ) {
                Text("Photograph label")
            }
        }

        OutlinedTextField(
            value = state.text,
            onValueChange = viewModel::setText,
            label = { Text("Describe your meal, e.g. '2 eggs and oatmeal'") },
            modifier = Modifier.fillMaxWidth(),
        )

        Button(
            onClick = viewModel::parse,
            enabled = state.text.isNotBlank() && !state.parsing,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Parse")
        }

        Hint("Review and fill in the numbers for each item, then save.")

        state.parseError?.let { error ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                ),
            ) {
                Text(
                    error,
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }

        if (state.items.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text("Meal totals", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "%,d kcal · P %d g · F %d g · C %d g".format(
                            state.totals.kcal.toInt(),
                            state.totals.proteinG.toInt(),
                            state.totals.fatG.toInt(),
                            state.totals.carbG.toInt(),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }

        state.items.forEachIndexed { index, item ->
            ItemCard(
                item = item,
                onChange = { change -> viewModel.updateItem(index, change) },
                onRemove = { viewModel.removeItem(index) },
            )
        }

        OutlinedButton(
            onClick = viewModel::addItem,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Add item manually")
        }

        if (!state.appendMode) {
            OutlinedTextField(
                value = mealNameInput,
                onValueChange = { editedMealName = it },
                label = { Text("Meal name") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
        }

        state.mealSaveError?.let { error ->
            Text(
                error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        if (!state.appendMode) {
            OutlinedButton(
                onClick = { showSaveAsMealDialog = true },
                enabled = state.canSave,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Save meal & add")
            }
        }

        if (state.appendMode) {
            Button(
                onClick = { viewModel.saveAll() },
                enabled = state.canSave,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Add to meal")
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = viewModel::saveAllIndividually,
                    enabled = state.canSave,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Add items")
                }
                Button(
                    onClick = { viewModel.saveAll(mealNameInput) },
                    enabled = state.canSave,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Add as meal")
                }
            }
        }
    }
}

/** Short, understated note for macros the row estimated rather than read off a label. */
private fun estimatedMacroCaption(estimated: Set<Macro>): String? {
    if (estimated.isEmpty()) return null
    val names = estimated.sorted().joinToString(", ") { if (it == Macro.CARB) "Carbs" else it.label() }
    return "$names estimated — not on the label"
}

@Composable
private fun ItemCard(
    item: EditableFoodItem,
    onChange: ((EditableFoodItem) -> EditableFoodItem) -> Unit,
    onRemove: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Item", style = MaterialTheme.typography.titleSmall)
                TextButton(onClick = onRemove) {
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            }

            OutlinedTextField(
                value = item.name,
                onValueChange = { v -> onChange { it.copy(name = v) } },
                label = { Text("Food name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            estimatedMacroCaption(item.estimatedMacros)?.let { caption ->
                Hint(caption)
            }

            NumberField("Calories (kcal)", item.kcal, { v -> onChange { it.copy(kcal = v) } })

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val field = Modifier.weight(1f)
                NumberField("Protein (g)", item.proteinG, { v -> onChange { it.copy(proteinG = v) } }, field, "0")
                NumberField("Fat (g)", item.fatG, { v -> onChange { it.copy(fatG = v) } }, field, "0")
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val field = Modifier.weight(1f)
                NumberField("Carbs (g)", item.carbG, { v -> onChange { it.copy(carbG = v) } }, field, "0")
                NumberField("Serving (g)", item.grams, { v -> onChange { it.copy(grams = v) } }, field, "—")
                NumberField("×", item.factor, { v -> onChange { it.copy(factor = v) } }, field, "1")
            }
        }
    }
}
