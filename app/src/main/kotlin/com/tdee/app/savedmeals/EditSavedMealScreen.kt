package com.tdee.app.savedmeals

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tdee.app.dashboard.formatFactor
import com.tdee.app.data.SavedMealItem
import com.tdee.app.ui.MealMultiplierDialog

@Composable
fun EditSavedMealScreen(
    viewModel: EditSavedMealViewModel,
    onBack: () -> Unit,
) {
    val meal by viewModel.meal.collectAsState()
    val items = meal?.items.orEmpty()

    var renameText by remember { mutableStateOf<String?>(null) }
    var addingItem by remember { mutableStateOf(false) }
    var editingIndex by remember { mutableStateOf<Int?>(null) }
    var scalingIndex by remember { mutableStateOf<Int?>(null) }

    renameText?.let { text ->
        AlertDialog(
            onDismissRequest = { renameText = null },
            title = { Text("Rename meal") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { renameText = it },
                    label = { Text("Name") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.rename(text); renameText = null },
                    enabled = text.isNotBlank(),
                ) { Text("Rename") }
            },
            dismissButton = { TextButton(onClick = { renameText = null }) { Text("Cancel") } },
        )
    }
    if (addingItem) {
        ItemDialog(
            title = "Add item",
            initial = SavedMealItemForm(),
            onSave = { viewModel.addItem(it); addingItem = false },
            onDismiss = { addingItem = false },
        )
    }
    editingIndex?.let { index ->
        items.getOrNull(index)?.let { item ->
            ItemDialog(
                title = "Edit item",
                initial = SavedMealItemForm(item),
                onSave = { viewModel.replaceItem(index, it); editingIndex = null },
                onDismiss = { editingIndex = null },
                onRemove = if (items.size > 1) {
                    { viewModel.removeItem(index); editingIndex = null }
                } else null,
            )
        }
    }
    scalingIndex?.let { index ->
        MealMultiplierDialog(
            onConfirm = { factor -> viewModel.scaleItem(index, factor); scalingIndex = null },
            onDismiss = { scalingIndex = null },
            title = "Scale this item",
            confirmLabel = "Scale",
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                meal?.name.orEmpty(),
                style = MaterialTheme.typography.headlineSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onBack) { Text("Back") }
        }

        Text(
            macroSummary(items),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { renameText = meal?.name }) { Text("Rename") }
            TextButton(onClick = { addingItem = true }) { Text("Add item") }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items.forEachIndexed { index, item ->
                    if (index > 0) HorizontalDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { editingIndex = index }
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(item.name, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                macroSummary(listOf(item)) +
                                    item.grams?.let { " · ${formatFactor(it)} g" }.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = { scalingIndex = index }) { Text("Scale") }
                        TextButton(onClick = { editingIndex = index }) { Text("Edit") }
                    }
                }
            }
        }

        Text(
            "Changes apply the next time you log this meal. Days already logged stay the same.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun macroSummary(items: List<SavedMealItem>): String = "%,d kcal · P %d F %d C %d".format(
    items.sumOf { it.kcal }.toInt(),
    items.sumOf { it.proteinG }.toInt(),
    items.sumOf { it.fatG }.toInt(),
    items.sumOf { it.carbG }.toInt(),
)

@Composable
private fun ItemDialog(
    title: String,
    initial: SavedMealItemForm,
    onSave: (SavedMealItem) -> Unit,
    onDismiss: () -> Unit,
    onRemove: (() -> Unit)? = null,
) {
    var form by remember { mutableStateOf(initial) }
    val item = form.toItem()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = form.name,
                    onValueChange = { form = form.copy(name = it) },
                    label = { Text("Food name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row {
                    NumberField("Calories (kcal)", form.kcal) { form = form.copy(kcal = it) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField("Protein (g)", form.proteinG) { form = form.copy(proteinG = it) }
                    NumberField("Fat (g)", form.fatG) { form = form.copy(fatG = it) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField("Carbs (g)", form.carbG) { form = form.copy(carbG = it) }
                    NumberField("Serving (g)", form.grams) { form = form.copy(grams = it) }
                }
                if (onRemove != null) {
                    TextButton(onClick = onRemove) {
                        Text("Remove from meal", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { item?.let(onSave) }, enabled = item != null) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun RowScope.NumberField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label, maxLines = 1) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        singleLine = true,
        modifier = Modifier.weight(1f),
    )
}
