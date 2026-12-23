package com.tdee.app.dashboard

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tdee.app.data.FoodEntryEntity
import com.tdee.app.ui.Hint
import com.tdee.app.ui.LogToDayDialogs
import com.tdee.app.ui.NameDialog
import com.tdee.app.ui.formatFactor

// ---------------------------------------------------------------------------
// Display model
// ---------------------------------------------------------------------------

internal sealed interface FoodDisplayItem {
    data class Standalone(val entry: FoodEntryEntity) : FoodDisplayItem
    data class Group(val mealId: String, val items: List<FoodEntryEntity>, val mealName: String?) : FoodDisplayItem
}

/** Suffix appended to an entry's displayed name when its stored [FoodEntryEntity.scaleFactor]
 * differs from 1.0, e.g. " ×2"; empty string when unscaled. */
private fun FoodEntryEntity.scaleSuffix(): String =
    if (kotlin.math.abs(scaleFactor - 1.0) > 1e-9) " ×${formatFactor(scaleFactor)}" else ""

internal fun List<FoodEntryEntity>.toDisplayItems(): List<FoodDisplayItem> {
    val seenMeals = mutableSetOf<String>()
    val mealItemsMap = groupBy { it.mealId }.filterKeys { it != null }
    val result = mutableListOf<FoodDisplayItem>()
    forEach { entry ->
        val mid = entry.mealId
        if (mid == null) {
            result.add(FoodDisplayItem.Standalone(entry))
        } else if (seenMeals.add(mid)) {
            result.add(FoodDisplayItem.Group(mid, mealItemsMap[mid]!!, mealItemsMap[mid]!!.firstOrNull()?.mealName))
        }
    }
    return result
}

// ---------------------------------------------------------------------------
// Grouped food list
// ---------------------------------------------------------------------------

/** The row whose action menu or follow-up dialog is open: a logged meal or a single entry. */
private data class ActionTarget(val mealId: String?, val entryId: Long, val name: String)

private enum class RowAction(val label: String) {
    RENAME("Rename"), SAVE("Save as meal"), LOG("Log to another day")
}

/**
 * The day's food: meals as expandable groups, other entries as single rows. A tap edits an entry or
 * expands a meal; the "⋮" button or a long-press opens the action menu of the row.
 */
@Composable
internal fun FoodEntryList(
    foods: List<FoodEntryEntity>,
    viewModel: DashboardViewModel,
    onEditFood: (Long) -> Unit,
    onEditMeal: (String) -> Unit,
) {
    val expandedState = remember { mutableStateMapOf<String, Boolean>() }
    var target by remember { mutableStateOf<ActionTarget?>(null) }
    var action by remember { mutableStateOf<RowAction?>(null) }
    val close = { target = null; action = null }

    target?.let { row ->
        when (action) {
            null -> ActionMenu(
                row = row,
                onAction = { action = it },
                onDelete = {
                    if (row.mealId != null) viewModel.deleteMeal(row.mealId) else viewModel.deleteFood(row.entryId)
                    close()
                },
                onDismiss = close,
            )
            RowAction.RENAME -> NameDialog(
                title = if (row.mealId != null) "Rename meal" else "Rename item",
                initialName = row.name,
                confirmLabel = "Rename",
                onConfirm = { name ->
                    if (row.mealId != null) viewModel.renameMeal(row.mealId, name)
                    else viewModel.renameFood(row.entryId, name)
                    close()
                },
                onDismiss = close,
            )
            RowAction.SAVE -> NameDialog(
                title = "Save meal",
                initialName = row.name,
                confirmLabel = "Save",
                onConfirm = { name ->
                    if (row.mealId != null) viewModel.saveMealFromGroup(row.mealId, name)
                    else viewModel.saveMealFromEntry(row.entryId, name)
                    close()
                },
                onDismiss = close,
            )
            RowAction.LOG -> LogToDayDialogs(
                onLog = { date, factor ->
                    row.mealId?.let { viewModel.logMealToDate(it, date, factor) }
                    close()
                },
                onDismiss = close,
            )
        }
    }

    if (foods.isEmpty()) {
        Hint("No food logged yet")
        return
    }

    remember(foods) { foods.toDisplayItems() }.forEach { displayItem ->
        HorizontalDivider()
        when (displayItem) {
            is FoodDisplayItem.Standalone -> {
                val entry = displayItem.entry
                EntryRow(
                    entry = entry,
                    onEdit = { onEditFood(entry.id) },
                    onDelete = { viewModel.deleteFood(entry.id) },
                    onActions = { target = ActionTarget(null, entry.id, entry.name) },
                    showActionsButton = true,
                )
            }

            is FoodDisplayItem.Group -> {
                val mealId = displayItem.mealId
                val isExpanded = expandedState[mealId] == true
                MealRow(
                    meal = displayItem,
                    onToggle = { expandedState[mealId] = !isExpanded },
                    onActions = { target = ActionTarget(mealId, 0, displayItem.mealName.orEmpty()) },
                )
                if (isExpanded) {
                    Column(modifier = Modifier.padding(start = 16.dp)) {
                        TextButton(onClick = { onEditMeal(mealId) }) { Text("Edit meal") }
                        displayItem.items.forEach { entry ->
                            EntryRow(
                                entry = entry,
                                onEdit = { onEditFood(entry.id) },
                                onDelete = { viewModel.deleteFood(entry.id) },
                                onActions = { target = ActionTarget(null, entry.id, entry.name) },
                                showActionsButton = false,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionMenu(
    row: ActionTarget,
    onAction: (RowAction) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isMeal = row.mealId != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                row.name.ifBlank { if (isMeal) "Meal" else "Item" },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column {
                RowAction.entries.filter { isMeal || it != RowAction.LOG }.forEach { action ->
                    TextButton(onClick = { onAction(action) }, modifier = Modifier.fillMaxWidth()) {
                        Text(action.label)
                    }
                }
                TextButton(onClick = onDelete, modifier = Modifier.fillMaxWidth()) {
                    Text(if (isMeal) "Remove meal" else "Delete", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ListRow(onClick: () -> Unit, onLongClick: () -> Unit, content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
private fun EntryRow(
    entry: FoodEntryEntity,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onActions: () -> Unit,
    showActionsButton: Boolean,
) {
    ListRow(onClick = onEdit, onLongClick = onActions) {
        Column(modifier = Modifier.weight(1f)) {
            RowTitle(entry.name + entry.scaleSuffix())
            Hint("%,d kcal".format(entry.kcal.toInt()))
        }
        TextButton(onClick = onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
        if (showActionsButton) MoreActionsButton(entry.name, onActions)
    }
}

@Composable
private fun MealRow(meal: FoodDisplayItem.Group, onToggle: () -> Unit, onActions: () -> Unit) {
    ListRow(onClick = onToggle, onLongClick = onActions) {
        RowTitle(meal.mealName ?: "Meal · ${meal.items.size} items", Modifier.weight(1f))
        Hint("%,d kcal".format(meal.items.sumOf { it.kcal }.toInt()))
        MoreActionsButton(meal.mealName ?: "meal", onActions)
    }
}

@Composable
private fun RowTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

@Composable
private fun MoreActionsButton(name: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.semantics { contentDescription = "Actions for $name" }) {
        Text("⋮", style = MaterialTheme.typography.titleLarge)
    }
}
