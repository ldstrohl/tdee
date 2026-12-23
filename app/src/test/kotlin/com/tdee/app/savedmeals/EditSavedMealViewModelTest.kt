package com.tdee.app.savedmeals

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.tdee.app.data.AppDatabase
import com.tdee.app.data.CurrentUser
import com.tdee.app.data.NewFoodItem
import com.tdee.app.data.SavedMealEntity
import com.tdee.app.data.SavedMealItem
import com.tdee.app.data.TdeeRepository
import com.tdee.app.data.UserProfileEntity
import com.tdee.domain.ActivityLevel
import com.tdee.domain.Sex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * Tests for [EditSavedMealViewModel] (rename, edit, scale, add and remove items of a saved meal) and
 * for [SavedMealItemForm] validation. Uses an in-memory Room database and a fixed [Clock].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EditSavedMealViewModelTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: TdeeRepository

    private val zone = ZoneOffset.UTC
    private val fixedNow = Instant.parse("2026-06-21T12:00:00Z")
    private val fixedClock = Clock.fixed(fixedNow, zone)

    private val userId = "edit-saved-meal-test-user"
    private val fakeCurrentUser = CurrentUser { userId }

    private val testDispatcher = UnconfinedTestDispatcher()

    /**
     * ViewModels created by a test. Each one starts eager `stateIn` collectors on its
     * viewModelScope; if they are still live when the next test calls `Dispatchers.setMain`,
     * the Main dispatcher is being reset while in use and an unrelated test fails with
     * "Dispatchers.Main is used concurrently with setting it". Clearing them in teardown
     * cancels those scopes, so tests stop leaking coroutines into each other.
     */
    private val viewModelStore = ViewModelStore()
    private var viewModelKey = 0

    @Suppress("UNCHECKED_CAST")
    private fun viewModel(savedMealId: Long): EditSavedMealViewModel {
        val factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                EditSavedMealViewModel(repo, savedMealId) as T
        }
        return ViewModelProvider(viewModelStore, factory)[
            "vm-${viewModelKey++}", EditSavedMealViewModel::class.java,
        ]
    }

    @Before
    fun setup() = runTest {
        Dispatchers.setMain(testDispatcher)

        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        ).allowMainThreadQueries()
            // Room runs queries and invalidation-tracker callbacks on its own executors, so a
            // Flow emission can dispatch to Main on a thread the test scheduler cannot drain —
            // after the test ended, colliding with the next test's Dispatchers.setMain. Running
            // both executors inline keeps all of that on the test thread.
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()

        db.userProfileDao().upsert(
            UserProfileEntity(
                userId = userId,
                sex = Sex.MALE,
                birthYear = 1990,
                heightCm = 175.0,
                activityLevel = ActivityLevel.MODERATE,
                goalRateKgPerWeek = -0.25,
                goalWeightKg = 75.0,
                dayStartHour = 0,
                createdAt = fixedNow,
                updatedAt = fixedNow,
            )
        )

        repo = TdeeRepository(
            profileDao = db.userProfileDao(),
            weightDao = db.weightEntryDao(),
            foodDao = db.foodEntryDao(),
            targetDao = db.targetPeriodDao(),
            trendCacheDao = db.weightTrendCacheDao(),
            savedMealDao = db.savedMealDao(),
            currentUser = fakeCurrentUser,
            zone = zone,
            clock = fixedClock,
            ioDispatcher = testDispatcher,
        )
    }

    @After
    fun teardown() {
        // Order matters. Cancel the ViewModel scopes first, then let the dispatcher drain so
        // those cancellations actually unwind, and only then close the database. Closing it
        // while a collector is still mid-query throws from a coroutine nobody is awaiting, which
        // resurfaces as an unrelated test failing with UncaughtExceptionsBeforeTest.
        viewModelStore.clear()
        testDispatcher.scheduler.advanceUntilIdle()
        db.close()
        Dispatchers.resetMain()
    }

    private suspend fun seedMeal(): Long = repo.saveMeal(
        "Breakfast",
        listOf(
            NewFoodItem("Oats", 300.0, 10.0, 5.0, 55.0, 80.0),
            NewFoodItem("Banana", 105.0, 1.3, 0.4, 27.0, null),
        ),
    )

    private suspend fun stored(id: Long): SavedMealEntity = repo.observeSavedMeal(id).first()!!

    @Test
    fun `rename trims, ignores blank, and keeps the items`() = runTest {
        val id = seedMeal()
        val before = stored(id)
        val vm = viewModel(id)

        vm.rename("  Big breakfast ")
        assertEquals(before.copy(name = "Big breakfast"), stored(id))
        vm.rename("  ")
        assertEquals("Big breakfast", stored(id).name)
        assertEquals("Big breakfast", vm.meal.value?.name)
    }

    @Test
    fun `replaceItem, scaleItem and addItem change only the addressed item`() = runTest {
        val id = seedMeal()
        val (oats, banana) = stored(id).items
        val vm = viewModel(id)

        val porridge = oats.copy(name = "Porridge", kcal = 350.0)
        vm.replaceItem(0, porridge)
        assertEquals(listOf(porridge, banana), stored(id).items)

        vm.scaleItem(1, 2.0)
        assertEquals(SavedMealItem("Banana", 210.0, 2.6, 0.8, 54.0, null, factor = 2.0), stored(id).items[1])
        assertEquals(porridge, stored(id).items[0])

        val milk = SavedMealItem("Milk", 100.0, 8.0, 2.0, 12.0, 240.0)
        vm.addItem(milk)
        assertEquals(milk, stored(id).items[2])
    }

    @Test
    fun `removeItem keeps the last item`() = runTest {
        val id = seedMeal()
        val vm = viewModel(id)

        vm.removeItem(0)
        assertEquals(listOf("Banana"), stored(id).items.map { it.name })
        vm.removeItem(0)
        assertEquals(listOf("Banana"), stored(id).items.map { it.name })
    }

    @Test
    fun `an edited saved meal changes later logs but not earlier ones`() = runTest {
        val id = seedMeal()
        val earlier = repo.logSavedMeal(id)
        val vm = viewModel(id)

        vm.rename("Lunch")
        vm.removeItem(1)
        val later = repo.logSavedMeal(id)

        val old = repo.observeMealEntries(earlier).first()
        assertEquals(listOf("Oats", "Banana"), old.map { it.name })
        assertEquals("Breakfast", old.first().mealName)
        val new = repo.observeMealEntries(later).first()
        assertEquals(listOf("Oats"), new.map { it.name })
        assertEquals("Lunch", new.first().mealName)
    }

    // ---- Item dialog form ----

    @Test
    fun `form round-trips an item, including unknown serving and scale factor`() {
        val item = SavedMealItem("Banana", 157.5, 2.0, 0.6, 40.5, null, factor = 1.5)
        assertEquals(item, SavedMealItemForm(item).toItem())
    }

    @Test
    fun `form needs a name and valid non-negative numbers, and reads blank macros as zero`() {
        val form = SavedMealItemForm(name = " Egg ", kcal = "70")
        assertEquals(SavedMealItem("Egg", 70.0, 0.0, 0.0, 0.0, null), form.toItem())

        assertNull(form.copy(name = " ").toItem())
        assertNull(form.copy(kcal = "").toItem())
        assertNull(form.copy(kcal = "NaN").toItem())
        assertNull(form.copy(proteinG = "-1").toItem())
        assertNull(form.copy(grams = "x").toItem())
    }
}
