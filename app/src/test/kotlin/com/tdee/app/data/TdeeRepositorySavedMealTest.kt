package com.tdee.app.data

import androidx.room.Room
import com.tdee.domain.ActivityLevel
import com.tdee.domain.Sex
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Tests for saved-meal library operations in [TdeeRepository]:
 *   - [TdeeRepository.saveMeal] + [TdeeRepository.observeSavedMeals] round-trip
 *   - JSON round-trip for items with null grams
 *   - [TdeeRepository.saveMealFromGroup] snapshots a group
 *   - [TdeeRepository.saveMealFromEntry] snapshots a standalone entry as a one-item meal
 *   - [TdeeRepository.logSavedMeal] inserts a new group matching saved items, optionally scaled
 *   - [TdeeRepository.repeatMeal] creates a distinct new group with same (or scaled) item values
 *   - [TdeeRepository.repeatEntry] re-inserts a standalone copy, optionally scaled
 *   - [TdeeRepository.foodEntriesForDate] returns the right day's entries
 *
 * Uses an in-memory Room v4 database, a fake [CurrentUser], and a fixed [Clock].
 * Fixed "now" = 2026-06-21T12:00:00Z → log-day 2026-06-21 (dayStartHour=0, UTC).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TdeeRepositorySavedMealTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: TdeeRepository

    private val zone = ZoneOffset.UTC
    private val fixedNow = Instant.parse("2026-06-21T12:00:00Z")
    private val fixedClock = Clock.fixed(fixedNow, zone)

    private val userId = "saved-meal-test-user"
    private val fakeCurrentUser = CurrentUser { userId }

    @Before
    fun setup() = runTest {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()

        db.userProfileDao().upsert(makeProfile(userId))

        repo = TdeeRepository(
            profileDao = db.userProfileDao(),
            weightDao = db.weightEntryDao(),
            foodDao = db.foodEntryDao(),
            targetDao = db.targetPeriodDao(),
            savedMealDao = db.savedMealDao(),
            currentUser = fakeCurrentUser,
            zone = zone,
            clock = fixedClock,
        )
    }

    @After
    fun teardown() {
        db.close()
    }

    // -----------------------------------------------------------------------
    // saveMeal + observeSavedMeals round-trip
    // -----------------------------------------------------------------------

    @Test
    fun `saveMeal and observeSavedMeals round-trip preserves all item fields`() = runTest {
        val id = repo.saveMeal(
            name = "Breakfast",
            items = listOf(
                FoodItem("Oats", 300.0, 10.0, 5.0, 55.0, 80.0),
                FoodItem("Banana", 105.0, 1.3, 0.4, 27.0, null),
            ),
        )

        val meals = repo.observeSavedMeals().first()
        assertEquals(1, meals.size)
        val meal = meals[0]
        assertEquals(id, meal.id)
        assertEquals("Breakfast", meal.name)
        assertEquals(userId, meal.userId)
        assertEquals(2, meal.items.size)

        val oats = meal.items[0]
        assertEquals("Oats", oats.name)
        assertEquals(300.0, oats.kcal, 0.001)
        assertEquals(10.0, oats.proteinG, 0.001)
        assertEquals(5.0, oats.fatG, 0.001)
        assertEquals(55.0, oats.carbG, 0.001)
        assertEquals(80.0, oats.grams!!, 0.001)

        val banana = meal.items[1]
        assertEquals("Banana", banana.name)
        assertNull("null grams should survive JSON round-trip", banana.grams)
    }

    @Test
    fun `saveMeal sets createdAt to clock instant`() = runTest {
        repo.saveMeal("Lunch", listOf(FoodItem("Chicken", 250.0, 30.0, 5.0, 0.0, null)))

        val meals = repo.observeSavedMeals().first()
        assertEquals(fixedNow, meals[0].createdAt)
    }

    @Test
    fun `observeSavedMeals returns meals newest first`() = runTest {
        // Two meals inserted at same fixed clock — second insert gets higher auto-id.
        repo.saveMeal("First", listOf(FoodItem("A", 100.0, 0.0, 0.0, 0.0, null)))
        repo.saveMeal("Second", listOf(FoodItem("B", 200.0, 0.0, 0.0, 0.0, null)))

        val meals = repo.observeSavedMeals().first()
        assertEquals(2, meals.size)
        // DESC by createdAt; equal timestamps → higher id first.
        assertEquals("Second", meals[0].name)
        assertEquals("First", meals[1].name)
    }

    @Test
    fun `Converters round-trips FoodItem factor`() {
        val converters = Converters()
        val items = listOf(
            FoodItem("Oats", 300.0, 10.0, 5.0, 55.0, 80.0, factor = 2.0),
        )

        val json = converters.fromSavedMealItems(items)
        val decoded = converters.toSavedMealItems(json)

        assertEquals(2.0, decoded[0].factor, 0.001)
    }

    @Test
    fun `Converters decodes legacy JSON without a factor key to factor 1point0`() {
        val converters = Converters()
        val legacyJson = """[{"name":"Oats","kcal":300.0,"proteinG":10.0,"fatG":5.0,"carbG":55.0}]"""

        val decoded = converters.toSavedMealItems(legacyJson)

        assertEquals(1.0, decoded[0].factor, 0.001)
    }

    @Test
    fun `deleteSavedMeal removes the meal`() = runTest {
        val id = repo.saveMeal("ToDelete", listOf(FoodItem("X", 100.0, 0.0, 0.0, 0.0, null)))
        repo.deleteSavedMeal(id)

        val meals = repo.observeSavedMeals().first()
        assertTrue(meals.isEmpty())
    }

    // -----------------------------------------------------------------------
    // saveMealFromGroup
    // -----------------------------------------------------------------------

    @Test
    fun `saveMealFromGroup snapshots the group's items`() = runTest {
        val mealId = repo.addFoodGroup(
            listOf(
                FoodItem("Rice", 200.0, 4.0, 1.0, 44.0, 150.0, factor = 2.0),
                FoodItem("Chicken", 250.0, 30.0, 5.0, 0.0, null),
            ),
        )

        repo.saveMealFromGroup("Rice and Chicken", mealId)

        val meals = repo.observeSavedMeals().first()
        assertEquals(1, meals.size)
        assertEquals("Rice and Chicken", meals[0].name)
        assertEquals(2, meals[0].items.size)
        assertEquals("Rice", meals[0].items[0].name)
        assertEquals("Chicken", meals[0].items[1].name)
        assertEquals("saveMealFromGroup should snapshot the entity's scaleFactor",
            2.0, meals[0].items[0].factor, 0.001)
        assertEquals(1.0, meals[0].items[1].factor, 0.001)
    }

    @Test
    fun `saveMealFromGroup with unknown mealId saves nothing and returns null`() = runTest {
        val result = repo.saveMealFromGroup("Ghost", "no-such-meal-id")

        assertNull("Unknown mealId should return null, not an id", result)
        val meals = repo.observeSavedMeals().first()
        assertTrue("No saved meal should be inserted", meals.isEmpty())
    }

    // -----------------------------------------------------------------------
    // saveMealFromEntry
    // -----------------------------------------------------------------------

    @Test
    fun `saveMealFromEntry snapshots the standalone entry as a one-item meal`() = runTest {
        repo.addFood(name = "Apple", kcal = 95.0, proteinG = 0.5, fatG = 0.3, carbG = 25.0, grams = 180.0,
            factor = 1.5)
        val entry = db.foodEntryDao().getActive(userId).first()

        repo.saveMealFromEntry("My Apple", entry.id)

        val meals = repo.observeSavedMeals().first()
        assertEquals(1, meals.size)
        assertEquals("My Apple", meals[0].name)
        assertEquals(1, meals[0].items.size)
        val item = meals[0].items[0]
        assertEquals("Apple", item.name)
        assertEquals(95.0, item.kcal, 0.001)
        assertEquals(180.0, item.grams!!, 0.001)
        assertEquals("saveMealFromEntry should snapshot the entity's scaleFactor",
            1.5, item.factor, 0.001)
    }

    @Test
    fun `saveMealFromEntry with unknown entryId saves nothing and returns null`() = runTest {
        val result = repo.saveMealFromEntry("Ghost", 9999L)

        assertNull("Unknown entryId should return null, not an id", result)
        val meals = repo.observeSavedMeals().first()
        assertTrue("No saved meal should be inserted", meals.isEmpty())
    }

    // -----------------------------------------------------------------------
    // logSavedMeal
    // -----------------------------------------------------------------------

    @Test
    fun `logSavedMeal inserts a new food group matching saved meal items`() = runTest {
        val savedId = repo.saveMeal(
            "Dinner",
            listOf(
                FoodItem("Pasta", 350.0, 12.0, 3.0, 68.0, 200.0),
            ),
        )

        val newMealId = repo.logSavedMeal(savedId)

        assertNotNull(newMealId)
        assertTrue("Returned mealId should be non-blank", newMealId.isNotBlank())

        val entries = db.foodEntryDao().getActive(userId)
        assertEquals(1, entries.size)
        assertEquals("Pasta", entries[0].name)
        assertEquals(350.0, entries[0].kcal, 0.001)
        assertEquals(newMealId, entries[0].mealId)
    }

    @Test
    fun `logSavedMeal returns empty string for unknown savedMealId`() = runTest {
        val result = repo.logSavedMeal(9999L)
        assertEquals("", result)
        assertTrue(db.foodEntryDao().getActive(userId).isEmpty())
    }

    @Test
    fun `logSavedMeal with factor scales kcal and macros`() = runTest {
        val savedId = repo.saveMeal(
            "Dinner",
            listOf(FoodItem("Pasta", 350.0, 12.0, 3.0, 68.0, 200.0)),
        )

        repo.logSavedMeal(savedId, factor = 1.5)

        val entries = db.foodEntryDao().getActive(userId)
        assertEquals(1, entries.size)
        assertEquals(525.0, entries[0].kcal, 0.001)
        assertEquals(18.0, entries[0].proteinG, 0.001)
        assertEquals(4.5, entries[0].fatG, 0.001)
        assertEquals(102.0, entries[0].carbG, 0.001)
        assertEquals(300.0, entries[0].grams, 0.001)
    }

    @Test
    fun `logSavedMeal scaleFactor is item factor times meal multiplier`() = runTest {
        val savedId = repo.saveMeal(
            "Dinner",
            listOf(FoodItem("Pasta", 350.0, 12.0, 3.0, 68.0, 200.0, factor = 2.0)),
        )

        repo.logSavedMeal(savedId, factor = 1.5)

        val entries = db.foodEntryDao().getActive(userId)
        assertEquals(1, entries.size)
        assertEquals(3.0, entries[0].scaleFactor, 0.001)
        assertEquals(525.0, entries[0].kcal, 0.001)
    }

    @Test
    fun `logSavedMeal with default factor 1point0 leaves values unchanged`() = runTest {
        val savedId = repo.saveMeal(
            "Dinner",
            listOf(FoodItem("Pasta", 350.0, 12.0, 3.0, 68.0, 200.0)),
        )

        repo.logSavedMeal(savedId)

        val entries = db.foodEntryDao().getActive(userId)
        assertEquals(350.0, entries[0].kcal, 0.001)
    }

    // -----------------------------------------------------------------------
    // repeatMeal
    // -----------------------------------------------------------------------

    @Test
    fun `repeatMeal creates a distinct new group with same item values`() = runTest {
        val originalMealId = repo.addFoodGroup(
            listOf(
                FoodItem("Oats", 300.0, 10.0, 5.0, 55.0, null),
                FoodItem("Egg", 70.0, 6.0, 5.0, 0.0, null),
            ),
        )

        val newMealId = repo.repeatMeal(originalMealId)

        assertNotEquals("New mealId should differ from original", originalMealId, newMealId)

        val allActive = db.foodEntryDao().getActive(userId)
        assertEquals("4 entries total (2 original + 2 repeated)", 4, allActive.size)

        val repeated = allActive.filter { it.mealId == newMealId }
        assertEquals(2, repeated.size)
        val names = repeated.map { it.name }.toSet()
        assertTrue(names.contains("Oats"))
        assertTrue(names.contains("Egg"))
        assertEquals(300.0, repeated.first { it.name == "Oats" }.kcal, 0.001)
    }

    @Test
    fun `repeatMeal with factor scales every item`() = runTest {
        val originalMealId = repo.addFoodGroup(
            listOf(FoodItem("Oats", 300.0, 10.0, 5.0, 55.0, null)),
        )

        val newMealId = repo.repeatMeal(originalMealId, factor = 2.0)

        val repeated = db.foodEntryDao().getActive(userId).filter { it.mealId == newMealId }
        assertEquals(1, repeated.size)
        assertEquals(600.0, repeated[0].kcal, 0.001)
        assertEquals(20.0, repeated[0].proteinG, 0.001)
    }

    // -----------------------------------------------------------------------
    // repeatEntry
    // -----------------------------------------------------------------------

    @Test
    fun `repeatEntry inserts a standalone copy with null mealId`() = runTest {
        repo.addFood(name = "Apple", kcal = 95.0, proteinG = 0.5, fatG = 0.3, carbG = 25.0)
        val original = db.foodEntryDao().getActive(userId).first()

        repo.repeatEntry(original.id)

        val allActive = db.foodEntryDao().getActive(userId)
        assertEquals(2, allActive.size)
        val copy = allActive.first { it.id != original.id }
        assertEquals("Apple", copy.name)
        assertEquals(95.0, copy.kcal, 0.001)
        assertNull("Repeated standalone entry must have null mealId", copy.mealId)
    }

    @Test
    fun `repeatEntry with factor scales the copy`() = runTest {
        repo.addFood(name = "Apple", kcal = 100.0, proteinG = 2.0, fatG = 0.0, carbG = 20.0)
        val original = db.foodEntryDao().getActive(userId).first()

        repo.repeatEntry(original.id, factor = 0.5)

        val copy = db.foodEntryDao().getActive(userId).first { it.id != original.id }
        assertEquals(50.0, copy.kcal, 0.001)
        assertEquals(1.0, copy.proteinG, 0.001)
        assertEquals(10.0, copy.carbG, 0.001)
    }

    @Test
    fun `repeatEntry scaleFactor is source entry scaleFactor times repeat factor`() = runTest {
        repo.addFoodGroup(listOf(FoodItem("Apple", 100.0, 2.0, 0.0, 20.0, null, factor = 2.0)))
        val original = db.foodEntryDao().getActive(userId).first()
        assertEquals(2.0, original.scaleFactor, 0.001)

        repo.repeatEntry(original.id, factor = 1.5)

        val copy = db.foodEntryDao().getActive(userId).first { it.id != original.id }
        assertEquals(3.0, copy.scaleFactor, 0.001)
    }

    // -----------------------------------------------------------------------
    // mealName propagation (N3)
    // -----------------------------------------------------------------------

    @Test
    fun `logSavedMeal stamps the saved meal name onto the logged group`() = runTest {
        val savedId = repo.saveMeal(
            "Lunch",
            listOf(FoodItem("Sandwich", 400.0, 20.0, 15.0, 45.0, null)),
        )

        repo.logSavedMeal(savedId)

        val entries = db.foodEntryDao().getActive(userId)
        assertEquals(1, entries.size)
        assertEquals("Lunch", entries[0].mealName)
    }

    @Test
    fun `repeatMeal preserves mealName from the source group`() = runTest {
        val originalMealId = repo.addFoodGroup(
            listOf(FoodItem("Oats", 300.0, 10.0, 5.0, 55.0, null)),
            mealName = "Morning Oats",
        )

        val newMealId = repo.repeatMeal(originalMealId)

        val repeated = db.foodEntryDao().getActive(userId).filter { it.mealId == newMealId }
        assertEquals(1, repeated.size)
        assertEquals("Morning Oats", repeated[0].mealName)
    }

    @Test
    fun `repeatMeal with null mealName keeps mealName null`() = runTest {
        val originalMealId = repo.addFoodGroup(
            listOf(FoodItem("Egg", 70.0, 6.0, 5.0, 0.0, null)),
        )

        val newMealId = repo.repeatMeal(originalMealId)

        val repeated = db.foodEntryDao().getActive(userId).filter { it.mealId == newMealId }
        assertEquals(1, repeated.size)
        assertNull(repeated[0].mealName)
    }

    @Test
    fun `concurrent saved meal edits are all kept`() = runTest {
        val id = repo.saveMeal("Snack", emptyList())
        withContext(Dispatchers.Default) {
            repeat(20) { n ->
                launch { repo.updateSavedMeal(id) { it.copy(items = it.items + FoodItem("$n", 1.0, 0.0, 0.0, 0.0, null)) } }
            }
        }
        assertEquals(20, repo.observeSavedMeal(id).first()!!.items.size)
    }

    // -----------------------------------------------------------------------
    // foodEntriesForDate
    // -----------------------------------------------------------------------

    @Test
    fun `foodEntriesForDate returns entries only on the requested day`() = runTest {
        // today: 2026-06-21 (fixedNow = 2026-06-21T12:00:00Z)
        val today = LocalDate.of(2026, 6, 21)
        val yesterday = today.minusDays(1)

        repo.addFood(
            name = "TodayFood", kcal = 300.0, proteinG = 0.0, fatG = 0.0, carbG = 0.0,
            loggedDate = today,
        )
        repo.addFood(
            name = "YesterdayFood", kcal = 200.0, proteinG = 0.0, fatG = 0.0, carbG = 0.0,
            loggedDate = yesterday,
        )

        val todayEntries = repo.foodEntriesForDate(today)
        val yesterdayEntries = repo.foodEntriesForDate(yesterday)

        assertEquals(1, todayEntries.size)
        assertEquals("TodayFood", todayEntries[0].name)

        assertEquals(1, yesterdayEntries.size)
        assertEquals("YesterdayFood", yesterdayEntries[0].name)
    }

    @Test
    fun `foodEntriesForDate excludes soft-deleted entries`() = runTest {
        val today = LocalDate.of(2026, 6, 21)
        repo.addFood(name = "Kept", kcal = 100.0, proteinG = 0.0, fatG = 0.0, carbG = 0.0,
            loggedDate = today)
        repo.addFood(name = "Deleted", kcal = 200.0, proteinG = 0.0, fatG = 0.0, carbG = 0.0,
            loggedDate = today)

        val deletedEntry = db.foodEntryDao().getActive(userId).first { it.name == "Deleted" }
        repo.softDeleteFood(deletedEntry.id)

        val entries = repo.foodEntriesForDate(today)
        assertEquals(1, entries.size)
        assertEquals("Kept", entries[0].name)
    }

    // -----------------------------------------------------------------------
    // observeFoodEntriesForDate (reactive)
    // -----------------------------------------------------------------------

    @Test
    fun `observeFoodEntriesForDate returns entries only on the requested day`() = runTest {
        val today = LocalDate.of(2026, 6, 21)
        val yesterday = today.minusDays(1)

        repo.addFood(name = "TodayFood", kcal = 300.0, proteinG = 0.0, fatG = 0.0, carbG = 0.0,
            loggedDate = today)
        repo.addFood(name = "YesterdayFood", kcal = 200.0, proteinG = 0.0, fatG = 0.0, carbG = 0.0,
            loggedDate = yesterday)

        val todayEntries = repo.observeFoodEntriesForDate(today).first()
        val yesterdayEntries = repo.observeFoodEntriesForDate(yesterday).first()

        assertEquals(1, todayEntries.size)
        assertEquals("TodayFood", todayEntries[0].name)

        assertEquals(1, yesterdayEntries.size)
        assertEquals("YesterdayFood", yesterdayEntries[0].name)
    }

    @Test
    fun `observeFoodEntriesForDate emits reactively when a new entry is added`() = runTest {
        val today = LocalDate.of(2026, 6, 21)

        // Initially empty.
        val initial = repo.observeFoodEntriesForDate(today).first()
        assertTrue(initial.isEmpty())

        // Add an entry and confirm the flow emits the update.
        repo.addFood(name = "Lunch", kcal = 500.0, proteinG = 0.0, fatG = 0.0, carbG = 0.0,
            loggedDate = today)

        val updated = repo.observeFoodEntriesForDate(today)
            .filter { it.isNotEmpty() }
            .first()
        assertEquals(1, updated.size)
        assertEquals("Lunch", updated[0].name)
    }

    // -----------------------------------------------------------------------
    // logSavedMeal to a prior date
    // -----------------------------------------------------------------------

    @Test
    fun `logSavedMeal with prior date lands the group on that day`() = runTest {
        val savedId = repo.saveMeal(
            "Breakfast",
            listOf(FoodItem("Oats", 300.0, 10.0, 5.0, 55.0, null)),
        )

        val yesterday = LocalDate.of(2026, 6, 20)
        repo.logSavedMeal(savedId, yesterday)

        val yesterdayEntries = repo.foodEntriesForDate(yesterday)
        assertEquals(1, yesterdayEntries.size)
        assertEquals("Oats", yesterdayEntries[0].name)

        // Today should have no entries.
        val today = LocalDate.of(2026, 6, 21)
        val todayEntries = repo.foodEntriesForDate(today)
        assertTrue(todayEntries.isEmpty())
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private fun makeProfile(uid: String) = UserProfileEntity(
        userId = uid,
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
}
