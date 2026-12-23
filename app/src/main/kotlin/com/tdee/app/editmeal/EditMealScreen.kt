package com.tdee.app.editmeal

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
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tdee.app.ui.Hint
import com.tdee.app.ui.LogToDayDialogs
import com.tdee.app.ui.MealMultiplierDialog
import com.tdee.app.ui.ScreenHeader
import com.tdee.app.ui.formatDate

@Composable
fun EditMealScreen(
    viewModel: EditMealViewModel,
    onBack: () -> Unit,
    onEditFood: (Long) -> Unit,
    onAddItems: () -> Unit,
) {
    val entries by viewModel.entries.collectAsState()
    val loggedToDate by viewModel.loggedToDate.collectAsState()

    var scalingMeal by remember { mutableStateOf(false) }
    var scalingItemId by remember { mutableStateOf<Long?>(null) }
    var loggingToDay by remember { mutableStateOf(false) }

    if (scalingMeal) {
        MealMultiplierDialog(
            onConfirm = { factor -> viewModel.scaleMeal(factor); scalingMeal = false },
            onDismiss = { scalingMeal = false },
        )
    }
    scalingItemId?.let { id ->
        MealMultiplierDialog(
            onConfirm = { factor -> viewModel.scaleItem(id, factor); scalingItemId = null },
            onDismiss = { scalingItemId = null },
        )
    }

    if (loggingToDay) {
        LogToDayDialogs(
            onLog = { date, factor -> viewModel.logToDate(date, factor); loggingToDay = false },
            onDismiss = { loggingToDay = false },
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
        ScreenHeader(entries.firstOrNull()?.mealName ?: "Meal", onBack)

        Text(
            "%,d kcal".format(entries.sumOf { it.kcal }.toInt()),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { scalingMeal = true }) { Text("Scale meal") }
            TextButton(onClick = { loggingToDay = true }) { Text("Log to another day") }
            TextButton(onClick = onAddItems) { Text("Add items") }
        }
        loggedToDate?.let {
            Hint("Logged to " + formatDate(it))
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                entries.forEachIndexed { index, entry ->
                    if (index > 0) HorizontalDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onEditFood(entry.id) }
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                entry.name,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Hint("%,d kcal".format(entry.kcal.toInt()))
                        }
                        TextButton(onClick = { scalingItemId = entry.id }) { Text("Scale") }
                    }
                }
            }
        }
    }
}
