package com.tdee.app.dashboard

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.tdee.app.data.FoodEntryEntity
import com.tdee.app.insights.ChartType
import com.tdee.app.ui.Hint
import com.tdee.app.ui.PastDatePickerDialog
import com.tdee.app.ui.label
import java.time.LocalDate
import java.time.format.DateTimeFormatter

@Composable
fun DashboardScreen(
    viewModel: DashboardViewModel,
    onLogText: (LocalDate) -> Unit = {},
    onAddWeight: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onOpenInsights: () -> Unit = {},
    onCheckin: () -> Unit = {},
    onEditFood: (Long) -> Unit = {},
    onSavedMeals: (LocalDate) -> Unit = {},
    onSearchMeals: (LocalDate) -> Unit = {},
    onOpenChart: (ChartType) -> Unit = {},
    onEditMeal: (String) -> Unit = {},
) {
    val state by viewModel.state.collectAsState()
    val dayFoods by viewModel.dayFoods.collectAsState()
    val selectedDate by viewModel.selectedDate.collectAsState()
    val saveMealMessage by viewModel.saveMealMessage.collectAsState()

    val context = LocalContext.current
    LaunchedEffect(saveMealMessage) {
        saveMealMessage?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.clearSaveMealMessage()
        }
    }

    val today = remember { LocalDate.now() }
    val dateLabel = if (selectedDate == today) "Today"
        else selectedDate.format(DateTimeFormatter.ofPattern("EEE, MMM d"))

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
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Dashboard", style = MaterialTheme.typography.headlineSmall)
            Row {
                TextButton(onClick = onOpenInsights) { Text("Insights") }
                TextButton(onClick = onOpenSettings) { Text("Settings") }
            }
        }

        // Always-available on-demand entry point: check in or edit targets any time.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(onClick = onCheckin) { Text("Check in / adjust targets") }
        }

        // Day navigator — swipe the food card or use these buttons to view another day.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { viewModel.prevDay() }) { Text("◀") }
            TextButton(onClick = { showDatePicker = true }) { Text(dateLabel) }
            TextButton(
                onClick = { viewModel.nextDay() },
                enabled = selectedDate != today,
            ) { Text("▶") }
            if (selectedDate != today) {
                TextButton(onClick = { viewModel.goToToday() }) { Text("Today") }
            }
        }

        when (val s = state) {
            is DashboardUiState.Loading -> {
                Text("Loading…", style = MaterialTheme.typography.bodyMedium)
            }

            is DashboardUiState.Error -> {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        s.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = { viewModel.reload() }) { Text("Retry") }
                }
            }

            is DashboardUiState.Loaded -> {
                LoadedContent(s, onCheckin, onAddWeight, dateLabel, onOpenChart)
            }
        }

        // Food list for the selected day — reactive, updates immediately on add/delete.
        TodayFoodSection(
            foods = dayFoods,
            viewModel = viewModel,
            onLogText = { onLogText(selectedDate) },
            onEditFood = onEditFood,
            onSavedMeals = { onSavedMeals(selectedDate) },
            onSearchMeals = { onSearchMeals(selectedDate) },
            onEditMeal = onEditMeal,
        )

        // Weight logging entry point
        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Weight", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onAddWeight) { Text("View & log") }
            }
        }
    }
}

@Composable
private fun LoadedContent(
    s: DashboardUiState.Loaded,
    onCheckin: () -> Unit,
    onAddWeight: () -> Unit,
    dateLabel: String,
    onOpenChart: (ChartType) -> Unit,
) {
    if (s.checkinDue) {
        Nudge("Check-in due", "Review your TDEE and update targets.", "Check in", onCheckin)
    }

    // Weigh-in reminder: only when the last weigh-in is stale or missing.
    val daysSince = s.daysSinceLastWeighIn
    if (daysSince == null || daysSince > 3) {
        Nudge(
            title = "Weigh-in reminder",
            text = if (daysSince == null) {
                "Log a weigh-in to start your trend"
            } else {
                "No weigh-in for $daysSince days — logging one keeps your trend sharp"
            },
            action = "Log weight",
            onAction = onAddWeight,
        )
    }

    // TDEE card
    Card(modifier = Modifier.fillMaxWidth().clickable { onOpenChart(ChartType.EXPENDITURE) }) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "%,d kcal".format(s.tdeeKcal),
                    style = MaterialTheme.typography.headlineMedium,
                )
                if (s.calibrating) {
                    Text(
                        text = "Calibrating",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
            }
            Text("TDEE · ${s.tdeeMethod.label()}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    // Trend weight line
    Text(
        text = "Trend weight: %.1f lb".format(s.trendWeightLb),
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(horizontal = 4.dp),
    )

    // Selected-day card — consumed / target calories (reactive, reflects selected date)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(dateLabel, style = MaterialTheme.typography.titleMedium)
            val target = s.targets.calorieTargetKcal.toInt()
            Text(
                if (s.hasFood) "%,d / %,d kcal".format(s.consumed.kcal.toInt(), target)
                else "Target: %,d kcal".format(target),
                style = MaterialTheme.typography.bodyLarge,
            )
            if (!s.hasFood) Hint("No food logged yet")
        }
    }

    // Macros card — consumed vs target per macro
    Card(modifier = Modifier.fillMaxWidth().clickable { onOpenChart(ChartType.MACROS) }) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Macros", style = MaterialTheme.typography.titleMedium)
            MacroRow("Protein", s.consumed.proteinG, s.targets.proteinG)
            MacroRow("Fat", s.consumed.fatG, s.targets.fatG)
            MacroRow("Carbs", s.consumed.carbG, s.targets.carbG)
        }
    }
}

/** A card that asks the user to do something, with a button that opens the right screen. */
@Composable
private fun Nudge(title: String, text: String, action: String, onAction: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Hint(text)
            }
            TextButton(onClick = onAction) { Text(action) }
        }
    }
}

@Composable
private fun MacroRow(label: String, consumedG: Double, targetG: Double) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text("%d / %d g".format(consumedG.toInt(), targetG.toInt()), style = MaterialTheme.typography.bodyMedium)
    }
}

// ---------------------------------------------------------------------------
// Food section
// ---------------------------------------------------------------------------

@Composable
private fun TodayFoodSection(
    foods: List<FoodEntryEntity>,
    viewModel: DashboardViewModel,
    onLogText: () -> Unit,
    onEditFood: (Long) -> Unit,
    onSavedMeals: () -> Unit,
    onSearchMeals: () -> Unit,
    onEditMeal: (String) -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .pointerInput(Unit) {
                var totalDrag = 0f
                detectHorizontalDragGestures(
                    onDragStart = { totalDrag = 0f },
                    onDragEnd = {
                        val threshold = 80.dp.toPx()
                        if (totalDrag > threshold) viewModel.prevDay()
                        else if (totalDrag < -threshold) viewModel.nextDay()
                        totalDrag = 0f
                    },
                    onDragCancel = { totalDrag = 0f },
                ) { _, dragAmount ->
                    totalDrag += dragAmount
                }
            },
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Food", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onLogText) { Text("Add food") }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onSearchMeals) { Text("Search") }
                TextButton(onClick = onSavedMeals) { Text("Saved meals") }
            }

            FoodEntryList(foods, viewModel, onEditFood = onEditFood, onEditMeal = onEditMeal)
        }
    }
}
