package com.tdee.app.savedmeals

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.unit.dp
import com.tdee.app.data.FoodItem
import com.tdee.app.ui.Hint
import com.tdee.app.ui.MealMultiplierDialog
import com.tdee.app.ui.NameDialog
import com.tdee.app.ui.NumberField
import com.tdee.app.ui.ScreenHeader
import com.tdee.app.ui.formatFactor
import com.tdee.app.ui.macroLine

@Composable
fun EditSavedMealScreen(
    viewModel: EditSavedMealViewModel,
    onBack: () -> Unit,
) {
    val meal by viewModel.meal.collectAsState()
    val items = meal?.items.orEmpty()

    var renaming by remember { mutableStateOf(false) }
    var addingItem by remember { mutableStateOf(false) }
    var editingIndex by remember { mutableStateOf<Int?>(null) }
    var scalingIndex by remember { mutableStateOf<Int?>(null) }

    if (renaming) {
        NameDialog(
            title = "Rename meal",
            initialName = meal?.name.orEmpty(),
            confirmLabel = "Rename",
            onConfirm = { viewModel.rename(it); renaming = false },
            onDismiss = { renaming = false },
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
        ScreenHeader(meal?.name.orEmpty(), onBack)

        Text(
            macroLine(items),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { renaming = true }) { Text("Rename") }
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
                            Hint(macroLine(listOf(item)) +
                                item.grams?.let { " · ${formatFactor(it)} g" }.orEmpty())
                        }
                        TextButton(onClick = { scalingIndex = index }) { Text("Scale") }
                        TextButton(onClick = { editingIndex = index }) { Text("Edit") }
                    }
                }
            }
        }

        Hint("Changes apply the next time you log this meal. Days already logged stay the same.")
    }
}

@Composable
private fun ItemDialog(
    title: String,
    initial: SavedMealItemForm,
    onSave: (FoodItem) -> Unit,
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
                NumberField("Calories (kcal)", form.kcal, { form = form.copy(kcal = it) })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val field = Modifier.weight(1f)
                    NumberField("Protein (g)", form.proteinG, { form = form.copy(proteinG = it) }, field)
                    NumberField("Fat (g)", form.fatG, { form = form.copy(fatG = it) }, field)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val field = Modifier.weight(1f)
                    NumberField("Carbs (g)", form.carbG, { form = form.copy(carbG = it) }, field)
                    NumberField("Serving (g)", form.grams, { form = form.copy(grams = it) }, field)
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
