package com.tdee.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.tdee.app.addfood.EditFoodEntryScreen
import com.tdee.app.addfood.EditFoodEntryViewModel
import com.tdee.app.addfood.ParseConfirmScreen
import com.tdee.app.addfood.ParseConfirmViewModel
import com.tdee.app.addweight.AddWeightScreen
import com.tdee.app.addweight.AddWeightViewModel
import com.tdee.app.checkin.CheckinScreen
import com.tdee.app.checkin.CheckinViewModel
import com.tdee.app.dashboard.DashboardScreen
import com.tdee.app.dashboard.DashboardViewModel
import com.tdee.app.data.catching
import com.tdee.app.di.AppContainer
import com.tdee.app.editmeal.EditMealScreen
import com.tdee.app.editmeal.EditMealViewModel
import com.tdee.app.editprofile.EditProfileViewModel
import com.tdee.app.insights.ChartDetailScreen
import com.tdee.app.insights.ChartType
import com.tdee.app.insights.HelpScreen
import com.tdee.app.insights.InsightsScreen
import com.tdee.app.insights.InsightsViewModel
import com.tdee.app.onboarding.OnboardingViewModel
import com.tdee.app.onboarding.ProfileFormScreen
import com.tdee.app.savedmeals.EditSavedMealScreen
import com.tdee.app.savedmeals.EditSavedMealViewModel
import com.tdee.app.savedmeals.SavedMealsScreen
import com.tdee.app.savedmeals.SavedMealsViewModel
import com.tdee.app.search.MealSearchScreen
import com.tdee.app.search.MealSearchViewModel
import com.tdee.app.settings.BackupRoute
import com.tdee.app.settings.LlmSettingsScreen
import com.tdee.app.settings.LlmSettingsViewModel
import com.tdee.app.settings.SettingsRoute
import com.tdee.app.ui.theme.TdeeTheme
import com.tdee.app.weight.WeightScreen
import com.tdee.app.weight.WeightViewModel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.time.LocalDate

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge()
        val container = (application as TdeeApplication).container
        setContent {
            val themePreference by container.themeStore.preference.collectAsState()
            TdeeTheme(preference = themePreference) {
                Surface { App(container) }
            }
        }
    }
}

@Composable
private fun App(container: AppContainer) {
    // Null until the first database read, so onboarding does not flash at every start.
    val hasProfile by remember {
        container.repository.observeProfile().map { it != null }.distinctUntilChanged()
    }.collectAsState(initial = null)

    when (hasProfile) {
        null -> Unit
        false -> ProfileFormScreen(
            viewModel = viewModel { OnboardingViewModel(container.repository) },
            title = "Set up your profile",
            saveLabel = "Get started",
        )
        true -> {
            LaunchedEffect(Unit) {
                catching {
                    val source = container.healthConnectSource
                    if (source.isAvailable() && source.hasReadPermission()) {
                        container.healthConnectSyncManager.sync(fullHistory = false)
                    }
                }
            }
            AppNavHost(container)
        }
    }
}

private fun NavBackStackEntry.arg(name: String): String = arguments!!.getString(name)!!

private fun NavBackStackEntry.dateArg(): LocalDate = LocalDate.parse(arg("date"))

@Composable
private fun AppNavHost(container: AppContainer) {
    val repo = container.repository
    val nav = rememberNavController()
    val back: () -> Unit = { nav.popBackStack() }

    NavHost(navController = nav, startDestination = "dashboard") {
        composable("dashboard") {
            val vm = viewModel { DashboardViewModel(repo) }
            LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.reload() }
            DashboardScreen(
                viewModel = vm,
                onLogText = { date -> nav.navigate("log_text/$date") },
                onAddWeight = { nav.navigate("weight") },
                onOpenSettings = { nav.navigate("settings") },
                onOpenInsights = { nav.navigate("insights") },
                onCheckin = { nav.navigate("checkin") },
                onEditFood = { id -> nav.navigate("edit_food/$id") },
                onSavedMeals = { date -> nav.navigate("saved_meals/$date") },
                onSearchMeals = { date -> nav.navigate("meal_search/$date") },
                onOpenChart = { type -> nav.navigate("chart_detail/$type") },
                onEditMeal = { mealId -> nav.navigate("edit_meal/$mealId") },
            )
        }
        composable("checkin") {
            CheckinScreen(viewModel = viewModel { CheckinViewModel(repo) }, onDone = back)
        }
        composable("insights") {
            InsightsScreen(
                viewModel = viewModel { InsightsViewModel(repo) },
                onBack = back,
                onHelp = { nav.navigate("help") },
                onMaximize = { type -> nav.navigate("chart_detail/$type") },
            )
        }
        composable("chart_detail/{type}") { entry ->
            ChartDetailScreen(
                viewModel = viewModel { InsightsViewModel(repo) },
                type = ChartType.valueOf(entry.arg("type")),
                onBack = back,
            )
        }
        composable("help") { HelpScreen(onBack = back) }
        composable("settings") {
            val theme by container.themeStore.preference.collectAsState()
            SettingsRoute(
                current = theme,
                onSelect = container.themeStore::set,
                onBack = back,
                onEditProfile = { nav.navigate("edit_profile") },
                onMealParsing = { nav.navigate("llm_settings") },
                onBackup = { nav.navigate("backup") },
            )
        }
        composable("backup") { BackupRoute(onBack = back) }
        composable("llm_settings") {
            LlmSettingsScreen(viewModel = viewModel { LlmSettingsViewModel(container.llmSettingsStore) }, onBack = back)
        }
        composable("edit_profile") {
            ProfileFormScreen(
                viewModel = viewModel { EditProfileViewModel(repo) },
                title = "Edit profile",
                saveLabel = "Save",
                onDone = back,
            )
        }
        composable("log_text/{date}") { entry ->
            ParseConfirmScreen(
                viewModel = viewModel {
                    ParseConfirmViewModel(
                        container.foodParser,
                        repo,
                        productLookup = container.productLookupService,
                        initialDate = entry.dateArg(),
                    )
                },
                onDone = back,
            )
        }
        composable("log_text_append/{mealId}") { entry ->
            ParseConfirmScreen(
                viewModel = viewModel {
                    ParseConfirmViewModel(
                        container.foodParser, repo, entry.arg("mealId"), container.productLookupService,
                    )
                },
                onDone = back,
            )
        }
        composable("weight") {
            val vm = viewModel {
                WeightViewModel(repo, container.healthConnectSyncManager, container.healthConnectSource)
            }
            LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.reload() }
            WeightScreen(
                viewModel = vm,
                onBack = back,
                onLogManual = { nav.navigate("add_weight") },
                onExpandChart = { nav.navigate("chart_detail/${ChartType.TREND}") },
            )
        }
        composable("add_weight") {
            AddWeightScreen(viewModel = viewModel { AddWeightViewModel(repo) }, onDone = back)
        }
        composable("edit_food/{foodId}") { entry ->
            EditFoodEntryScreen(
                viewModel = viewModel { EditFoodEntryViewModel(repo, entry.arg("foodId").toLong()) },
                onDone = back,
            )
        }
        composable("edit_meal/{mealId}") { entry ->
            val mealId = entry.arg("mealId")
            EditMealScreen(
                viewModel = viewModel { EditMealViewModel(repo, mealId) },
                onBack = back,
                onEditFood = { id -> nav.navigate("edit_food/$id") },
                onAddItems = { nav.navigate("log_text_append/$mealId") },
            )
        }
        composable("saved_meals/{date}") { entry ->
            SavedMealsScreen(
                viewModel = viewModel { SavedMealsViewModel(repo, entry.dateArg()) },
                onBack = back,
                onEditMeal = { id -> nav.navigate("edit_saved_meal/$id") },
            )
        }
        composable("edit_saved_meal/{savedMealId}") { entry ->
            EditSavedMealScreen(
                viewModel = viewModel { EditSavedMealViewModel(repo, entry.arg("savedMealId").toLong()) },
                onBack = back,
            )
        }
        composable("meal_search/{date}") { entry ->
            MealSearchScreen(viewModel = viewModel { MealSearchViewModel(repo, entry.dateArg()) }, onBack = back)
        }
    }
}
