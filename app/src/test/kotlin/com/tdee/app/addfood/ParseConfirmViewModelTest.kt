package com.tdee.app.addfood

import androidx.room.Room
import com.tdee.app.data.mealEntries
import com.tdee.app.data.foodEntriesForDate
import com.tdee.app.data.AppDatabase
import com.tdee.app.data.CurrentUser
import com.tdee.app.data.TdeeRepository
import com.tdee.app.data.UserProfileEntity
import com.tdee.app.data.WeightEntryEntity
import com.tdee.app.data.WeightSource
import com.tdee.domain.ActivityLevel
import com.tdee.domain.Sex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * Unit tests for [ParseConfirmViewModel]: parse populates the editable list, edits + saveAll
 * persist the expected entries, and invalid items (blank name / invalid kcal) are skipped on save.
 *
 * Robolectric + in-memory Room, fixed clock (noon 2026-06-21 UTC) and fake [CurrentUser], matching
 * the harness in AddWeightViewModelTest.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ParseConfirmViewModelTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: TdeeRepository
    private lateinit var vm: ParseConfirmViewModel

    private val zone = ZoneOffset.UTC
    private val fixedNow = Instant.parse("2026-06-21T12:00:00Z")
    private val fixedClock = Clock.fixed(fixedNow, zone)

    private val userId = "parse-confirm-test-user"
    private val fakeCurrentUser = CurrentUser { userId }

    private val testDispatcher = UnconfinedTestDispatcher()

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

        val now = fixedNow
        db.userProfileDao().upsert(
            UserProfileEntity(
                userId = userId,
                sex = Sex.MALE,
                birthYear = 1990,
                heightCm = 175.0,
                activityLevel = ActivityLevel.MODERATE,
                goalRateKgPerWeek = 0.0,
                goalWeightKg = null,
                proteinGPerKg = 2.0,
                fatPctOfCalories = 0.25,
                dayStartHour = 0,
                smoothingWindowDays = 14,
                tdeeWindowDays = 14,
                createdAt = now,
                updatedAt = now,
            )
        )
        db.weightEntryDao().insert(
            WeightEntryEntity(
                userId = userId,
                timestamp = now,
                weightKg = 80.0,
                source = WeightSource.MANUAL,
                createdAt = now,
            )
        )

        repo = TdeeRepository(
            profileDao = db.userProfileDao(),
            weightDao = db.weightEntryDao(),
            foodDao = db.foodEntryDao(),
            targetDao = db.targetPeriodDao(),
            savedMealDao = db.savedMealDao(),
            currentUser = fakeCurrentUser,
            zone = zone,
            clock = fixedClock,
            ioDispatcher = testDispatcher,
        )

        vm = ParseConfirmViewModel(LocalHeuristicFoodParser(), repo)
    }

    @After
    fun teardown() {
        // Let the ViewModel coroutines this test started finish before the dispatcher goes away —
        // one still live at the next `Dispatchers.setMain` fails an unrelated test with
        // "Dispatchers.Main is used concurrently with setting it" (see DashboardViewModelTest).
        testDispatcher.scheduler.advanceUntilIdle()
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `parse populates the editable item list`() = runTest {
        vm.setText("2 eggs and oatmeal")
        vm.parse()

        val items = vm.state.value.items
        assertEquals(2, items.size)
        assertEquals("2 eggs", items[0].name)
        assertEquals("oatmeal", items[1].name)
        // Placeholder parser yields blank numbers.
        assertEquals("", items[0].kcal)
    }

    @Test
    fun `editing fields and saveAll writes the entries with edited values`() = runTest {
        vm.setText("2 eggs and oatmeal")
        vm.parse()

        vm.setKcal(0, "150")
        vm.setProteinG(0, "12")
        vm.setKcal(1, "200")
        vm.setCarbG(1, "40")

        vm.saveAll()
        vm.saved.filter { it }.first()

        val entries = repo.foodEntriesForDate(LocalDate.now(fixedClock)).sortedBy { it.name }
        assertEquals(2, entries.size)

        val eggs = entries.first { it.name == "2 eggs" }
        assertEquals(150.0, eggs.kcal, 0.001)
        assertEquals(12.0, eggs.proteinG, 0.001)

        val oats = entries.first { it.name == "oatmeal" }
        assertEquals(200.0, oats.kcal, 0.001)
        assertEquals(40.0, oats.carbG, 0.001)
    }

    @Test
    fun `invalid items are skipped on save`() = runTest {
        vm.setText("a, b, c")
        vm.parse()
        assertEquals(3, vm.state.value.items.size)

        // Item 0: valid (name from parse + kcal).
        vm.setKcal(0, "100")
        // Item 1: blank name, kcal set → invalid.
        vm.setName(1, "")
        vm.setKcal(1, "100")
        // Item 2: name present but kcal blank → invalid (left as parsed: blank kcal).

        vm.saveAll()
        vm.saved.filter { it }.first()

        val entries = repo.foodEntriesForDate(LocalDate.now(fixedClock))
        assertEquals(1, entries.size)
        assertEquals("a", entries[0].name)
        assertEquals(100.0, entries[0].kcal, 0.001)
    }

    @Test
    fun `canSave is false until at least one item is valid`() = runTest {
        vm.setText("apple")
        vm.parse()
        // Parsed item has blank kcal → not yet valid.
        assertFalse(vm.state.value.canSave)

        vm.setKcal(0, "95")
        assertTrue(vm.state.value.canSave)
    }

    @Test
    fun `addItem and removeItem mutate the list`() = runTest {
        vm.setText("apple")
        vm.parse()
        assertEquals(1, vm.state.value.items.size)

        vm.addItem()
        assertEquals(2, vm.state.value.items.size)

        vm.removeItem(0)
        assertEquals(1, vm.state.value.items.size)
    }

    // -----------------------------------------------------------------------
    // Meal totals
    // -----------------------------------------------------------------------

    @Test
    fun `totalKcal sums kcal of valid items only`() = runTest {
        vm.setText("a and b and c")
        vm.parse()
        assertEquals(3, vm.state.value.items.size)

        // Item 0: valid
        vm.setKcal(0, "100")
        // Item 1: valid
        vm.setKcal(1, "200")
        // Item 2: kcal blank → invalid → excluded from totals

        assertEquals(300.0, vm.state.value.totalKcal, 0.001)
    }

    @Test
    fun `totalProteinG sums protein of valid items using parsed value or 0`() = runTest {
        vm.setText("a and b")
        vm.parse()

        vm.setKcal(0, "100")
        vm.setProteinG(0, "20")
        vm.setKcal(1, "200")
        // item 1 proteinG left blank → 0

        assertEquals(20.0, vm.state.value.totalProteinG, 0.001)
    }

    @Test
    fun `totals are zero when no items are valid`() = runTest {
        vm.setText("apple")
        vm.parse()
        // kcal is blank → not valid
        assertEquals(0.0, vm.state.value.totalKcal, 0.001)
        assertEquals(0.0, vm.state.value.totalProteinG, 0.001)
        assertEquals(0.0, vm.state.value.totalFatG, 0.001)
        assertEquals(0.0, vm.state.value.totalCarbG, 0.001)
    }

    // -----------------------------------------------------------------------
    // Per-item multiplier (factor)
    // -----------------------------------------------------------------------

    @Test
    fun `setFactor scales totals live without losing the base value`() = runTest {
        vm.setText("apple")
        vm.parse()
        vm.setKcal(0, "100")
        vm.setProteinG(0, "10")

        vm.setFactor(0, "1.5")

        assertEquals(150.0, vm.state.value.totalKcal, 0.001)
        assertEquals(15.0, vm.state.value.totalProteinG, 0.001)
        // Base (unscaled) value is preserved so the factor is re-adjustable.
        assertEquals("100", vm.state.value.items[0].kcal)

        // Re-adjusting the factor recomputes from the same base value (not lossy).
        vm.setFactor(0, "0.5")
        assertEquals(50.0, vm.state.value.totalKcal, 0.001)
    }

    @Test
    fun `factor text of Infinity falls back to the default 1point0 factor`() = runTest {
        vm.setText("apple")
        vm.parse()
        vm.setKcal(0, "100")

        vm.setFactor(0, "Infinity")

        // Non-finite input is rejected; factor falls back to 1.0 rather than propagating Infinity
        // (which would throw JSONException in Converters.fromSavedMealItems on save).
        assertEquals(100.0, vm.state.value.totalKcal, 0.001)

        vm.saveAll()
        vm.saved.filter { it }.first()

        val entries = repo.foodEntriesForDate(LocalDate.now(fixedClock))
        assertEquals(100.0, entries[0].kcal, 0.001)
    }

    @Test
    fun `default factor of 1 does not change totals`() = runTest {
        vm.setText("apple")
        vm.parse()
        vm.setKcal(0, "100")

        assertEquals(100.0, vm.state.value.totalKcal, 0.001)
    }

    @Test
    fun `saveAll applies each item's factor to the persisted kcal and macros`() = runTest {
        vm.setText("apple and banana")
        vm.parse()
        vm.setKcal(0, "100")
        vm.setProteinG(0, "10")
        vm.setFactor(0, "1.5")
        vm.setKcal(1, "200")
        // banana keeps the default factor of 1 (no scaling)

        vm.saveAll()
        vm.saved.filter { it }.first()

        val entries = repo.foodEntriesForDate(LocalDate.now(fixedClock))
        val apple = entries.first { it.name == "apple" }
        val banana = entries.first { it.name == "banana" }
        assertEquals(150.0, apple.kcal, 0.001)
        assertEquals(15.0, apple.proteinG, 0.001)
        assertEquals(200.0, banana.kcal, 0.001)
    }

    // -----------------------------------------------------------------------
    // saveAll uses addFoodGroup (shared mealId)
    // -----------------------------------------------------------------------

    @Test
    fun `saveAll writes all valid items sharing a single mealId`() = runTest {
        vm.setText("apple and banana")
        vm.parse()

        vm.setKcal(0, "95")
        vm.setKcal(1, "105")

        vm.saveAll()
        vm.saved.filter { it }.first()

        val entries = repo.foodEntriesForDate(LocalDate.now(fixedClock))
        assertEquals(2, entries.size)
        val mealIds = entries.map { it.mealId }.distinct()
        assertEquals("All entries should share one mealId", 1, mealIds.size)
        assertNotNull("mealId should not be null", mealIds[0])
    }

    @Test
    fun `saveAll shares mealId only across valid items (invalid items excluded)`() = runTest {
        vm.setText("a, b, c")
        vm.parse()

        // Item 0: valid
        vm.setKcal(0, "100")
        // Item 1: invalid (blank kcal)
        // Item 2: valid
        vm.setKcal(2, "200")

        vm.saveAll()
        vm.saved.filter { it }.first()

        val entries = repo.foodEntriesForDate(LocalDate.now(fixedClock))
        assertEquals(2, entries.size)
        val mealIds = entries.map { it.mealId }.distinct()
        assertEquals(1, mealIds.size)
        assertNotNull(mealIds[0])
    }

    // -----------------------------------------------------------------------
    // Append mode: targetMealId routes saveAll through addItemsToMeal
    // -----------------------------------------------------------------------

    @Test
    fun `in append mode saveAll adds items to the existing meal instead of creating a new one`() = runTest {
        // Log an initial meal via a non-append VM.
        vm.setText("burger")
        vm.parse()
        vm.setKcal(0, "500")
        vm.saveAll()
        vm.saved.filter { it }.first()
        val existingMealId = repo.foodEntriesForDate(LocalDate.now(fixedClock)).first().mealId!!

        val appendVm = ParseConfirmViewModel(LocalHeuristicFoodParser(), repo, existingMealId)
        assertTrue(appendVm.state.value.appendMode)

        appendVm.setText("fries")
        appendVm.parse()
        appendVm.setKcal(0, "300")

        appendVm.saveAll()
        appendVm.saved.filter { it }.first()

        val entries = repo.foodEntriesForDate(LocalDate.now(fixedClock))
        assertEquals(2, entries.size)
        val mealIds = entries.map { it.mealId }.distinct()
        assertEquals("No new mealId should be created; items join the existing meal", listOf(existingMealId), mealIds)
    }

    @Test
    fun `non-append mode leaves appendMode false`() = runTest {
        assertFalse(vm.state.value.appendMode)
    }

    @Test
    fun `saveAll in append mode does not report success when the target meal has no active entries`() = runTest {
        // Meal exists but every entry in it was soft-deleted (e.g. the user deleted them, or the
        // whole meal, from elsewhere while this append screen was still open with a stale mealId).
        vm.setText("burger")
        vm.parse()
        vm.setKcal(0, "500")
        vm.saveAll()
        vm.saved.filter { it }.first()
        val existingMealId = repo.foodEntriesForDate(LocalDate.now(fixedClock)).first().mealId!!
        repo.softDeleteMeal(existingMealId)

        val appendVm = ParseConfirmViewModel(LocalHeuristicFoodParser(), repo, existingMealId)
        appendVm.setText("fries")
        appendVm.parse()
        appendVm.setKcal(0, "300")

        appendVm.saveAll()
        // Wait for the save coroutine to finish: the failure path surfaces an error banner.
        appendVm.state.filter { it.mealSaveError != null }.first()

        // addItemsToMeal is documented as a no-op when the meal has no active entries: nothing
        // was persisted...
        assertEquals(0, repo.mealEntries(existingMealId).size)
        // ...so the screen must not tell the user the save succeeded — `saved` staying false is
        // what keeps ParseConfirmScreen from navigating away.
        assertFalse(appendVm.saved.value)
    }

    // -----------------------------------------------------------------------
    // saveAllIndividually logs items ungrouped (no shared mealId/mealName)
    // -----------------------------------------------------------------------

    @Test
    fun `saveAllIndividually saves valid items ungrouped and sets saved`() = runTest {
        vm.setText("apple and banana")
        vm.parse()
        vm.setKcal(0, "95")
        vm.setKcal(1, "105")

        vm.saveAllIndividually()
        vm.saved.filter { it }.first()

        val entries = repo.foodEntriesForDate(LocalDate.now(fixedClock))
        assertEquals(2, entries.size)
        assertTrue(entries.all { it.mealId == null && it.mealName == null })
    }

    @Test
    fun `saveAllIndividually skips invalid items`() = runTest {
        vm.setText("a, b, c")
        vm.parse()

        vm.setKcal(0, "100")
        // Item 1: blank name, kcal set -> invalid.
        vm.setName(1, "")
        vm.setKcal(1, "100")
        // Item 2: kcal left blank -> invalid.

        vm.saveAllIndividually()
        vm.saved.filter { it }.first()

        val entries = repo.foodEntriesForDate(LocalDate.now(fixedClock))
        assertEquals(1, entries.size)
        assertEquals("a", entries[0].name)
        assertNull(entries[0].mealId)
    }

    @Test
    fun `saveAllIndividually is a no-op when nothing is valid`() = runTest {
        vm.setText("apple")
        vm.parse()
        // kcal left blank -> invalid.

        vm.saveAllIndividually()

        assertFalse(vm.saved.value)
        assertEquals(0, repo.foodEntriesForDate(LocalDate.now(fixedClock)).size)
    }

    // -----------------------------------------------------------------------
    // saveAll(mealName) stamps mealName on the group (N3 / N5)
    // -----------------------------------------------------------------------

    @Test
    fun `saveAll with mealName stamps that name on all group entries`() = runTest {
        vm.setText("apple and banana")
        vm.parse()
        vm.setKcal(0, "95")
        vm.setKcal(1, "105")

        vm.saveAll("Lunch")
        vm.saved.filter { it }.first()

        val entries = repo.foodEntriesForDate(LocalDate.now(fixedClock))
        assertEquals(2, entries.size)
        assertTrue(entries.all { it.mealName == "Lunch" })
    }

    @Test
    fun `saveAll with blank mealName stores null mealName`() = runTest {
        vm.setText("apple")
        vm.parse()
        vm.setKcal(0, "95")

        vm.saveAll("   ")
        vm.saved.filter { it }.first()

        val entries = repo.foodEntriesForDate(LocalDate.now(fixedClock))
        assertEquals(1, entries.size)
        assertNull(entries[0].mealName)
    }

    // -----------------------------------------------------------------------
    // saveMealAndAdd saves to library AND adds group (N5)
    // -----------------------------------------------------------------------

    @Test
    fun `saveMealAndAdd saves to library and adds group with that mealName`() = runTest {
        vm.setText("oats and egg")
        vm.parse()
        vm.setKcal(0, "300")
        vm.setKcal(1, "70")

        vm.saveMealAndAdd("Breakfast")
        vm.saved.filter { it }.first()

        // Group was added to today's log
        val entries = repo.foodEntriesForDate(LocalDate.now(fixedClock))
        assertEquals(2, entries.size)
        assertTrue(entries.all { it.mealName == "Breakfast" })

        // Also saved to the library
        val meals = repo.observeSavedMeals().first()
        assertEquals(1, meals.size)
        assertEquals("Breakfast", meals[0].name)
    }

    // -----------------------------------------------------------------------
    // saveAsMeal / saveMealAndAdd surface mealSaveError on blank name / no items
    // -----------------------------------------------------------------------

    @Test
    fun `saveAsMeal with blank name sets mealSaveError and does not save`() = runTest {
        vm.setText("apple")
        vm.parse()
        vm.setKcal(0, "95")

        vm.saveAsMeal("   ")

        assertEquals("Enter a meal name before saving.", vm.state.value.mealSaveError)
        assertTrue(repo.observeSavedMeals().first().isEmpty())
    }

    @Test
    fun `saveAsMeal with no valid items sets mealSaveError and does not save`() = runTest {
        vm.setText("apple")
        vm.parse()
        // kcal left blank -> no valid items.

        vm.saveAsMeal("Snack")

        assertEquals("Add at least one item before saving.", vm.state.value.mealSaveError)
        assertTrue(repo.observeSavedMeals().first().isEmpty())
    }

    @Test
    fun `saveAsMeal success clears a prior mealSaveError`() = runTest {
        vm.setText("apple")
        vm.parse()
        vm.saveAsMeal("Snack") // fails: no valid items yet

        vm.setKcal(0, "95")
        vm.saveAsMeal("Snack")
        vm.mealSaved.filter { it }.first()

        assertNull(vm.state.value.mealSaveError)
    }

    @Test
    fun `saveMealAndAdd with blank name sets mealSaveError and does not save or add`() = runTest {
        vm.setText("apple")
        vm.parse()
        vm.setKcal(0, "95")

        vm.saveMealAndAdd("")

        assertEquals("Enter a meal name before saving.", vm.state.value.mealSaveError)
        assertTrue(repo.observeSavedMeals().first().isEmpty())
        assertEquals(0, repo.foodEntriesForDate(LocalDate.now(fixedClock)).size)
    }

    @Test
    fun `saveMealAndAdd with no valid items sets mealSaveError and does not save or add`() = runTest {
        vm.setText("apple")
        vm.parse()
        // kcal left blank -> no valid items.

        vm.saveMealAndAdd("Snack")

        assertEquals("Add at least one item before saving.", vm.state.value.mealSaveError)
        assertTrue(repo.observeSavedMeals().first().isEmpty())
        assertEquals(0, repo.foodEntriesForDate(LocalDate.now(fixedClock)).size)
    }

    // -----------------------------------------------------------------------
    // Parse failures surface as a dismissible error (and clear on a later success)
    // -----------------------------------------------------------------------

    @Test
    fun `parse failure sets parseError and clears items`() = runTest {
        val failing = object : FoodParser {
            override suspend fun parse(text: String, imageJpeg: ByteArray?): ParseResult =
                ParseResult.Failure(ParseErrorKind.NO_KEY, "Add an API key in Settings.")
        }
        val failVm = ParseConfirmViewModel(failing, repo)

        failVm.setText("2 eggs")
        failVm.parse()

        assertEquals("Add an API key in Settings.", failVm.state.value.parseError)
        assertTrue(failVm.state.value.items.isEmpty())
        assertFalse(failVm.state.value.parsing)
    }

    @Test
    fun `a successful parse clears a prior parseError`() = runTest {
        vm.setText("2 eggs and oatmeal")
        vm.parse()

        assertNull(vm.state.value.parseError)
        assertEquals(2, vm.state.value.items.size)
    }

    // -----------------------------------------------------------------------
    // Parser-suggested meal name is carried into state
    // -----------------------------------------------------------------------

    @Test
    fun `parse carries the parser's mealName into state`() = runTest {
        val named = object : FoodParser {
            override suspend fun parse(text: String, imageJpeg: ByteArray?): ParseResult =
                ParseResult.Success(emptyList(), mealName = "Eggs & oatmeal")
        }
        val namedVm = ParseConfirmViewModel(named, repo)

        namedVm.setText("2 eggs and oatmeal")
        namedVm.parse()

        assertEquals("Eggs & oatmeal", namedVm.state.value.mealName)
    }

    @Test
    fun `suggestedMealName follows the whole typed text until the parser names the meal`() = runTest {
        val named = object : FoodParser {
            override suspend fun parse(text: String, imageJpeg: ByteArray?): ParseResult =
                ParseResult.Success(emptyList(), mealName = "Eggs & oatmeal")
        }
        val namedVm = ParseConfirmViewModel(named, repo)

        // One keystroke at a time, as from a keyboard: the name must not stick at the first one.
        listOf("2", "2 e", "2 eggs and oatmeal").forEach(namedVm::setText)
        assertEquals("2 eggs and oatmeal", namedVm.state.value.suggestedMealName)

        namedVm.parse()
        assertEquals("Eggs & oatmeal", namedVm.state.value.suggestedMealName)
    }

    @Test
    fun `parse with no mealName leaves state mealName null`() = runTest {
        vm.setText("2 eggs and oatmeal")
        vm.parse()

        assertNull(vm.state.value.mealName)
    }
}
