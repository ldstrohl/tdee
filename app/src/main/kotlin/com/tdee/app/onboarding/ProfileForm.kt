package com.tdee.app.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedFilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tdee.app.data.UserProfileEntity
import com.tdee.app.ui.NumberField
import com.tdee.app.ui.SaveOnce
import com.tdee.app.ui.label
import com.tdee.app.ui.toPositiveOrNull
import com.tdee.domain.ActivityLevel
import com.tdee.domain.Sex
import com.tdee.domain.lbToKg
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

private const val CM_PER_INCH = 2.54

enum class GoalSelection { MAINTAIN, CUT, BULK }

/** The profile fields as typed, shared by onboarding and Edit Profile. */
data class ProfileFormState(
    val sex: Sex? = null,
    val birthYear: String = "",
    val heightFt: String = "",
    val heightIn: String = "",
    /** Asked at onboarding only; null in Edit Profile. */
    val currentWeightLb: String? = null,
    val activityLevel: ActivityLevel? = null,
    val goal: GoalSelection = GoalSelection.MAINTAIN,
    /** lb/week; only used when goal is CUT or BULK */
    val goalRateLbPerWeek: String = "0.5",
    /** Optional; lb */
    val goalWeightLb: String = "",
    /** Optional override; g/kg. Empty = use default 2.0 */
    val proteinGPerKg: String = "",
    /** Optional override; whole percent 0..100. Empty = use default 25%. Stored as 0..1 fraction. */
    val fatPct: String = "",
    /** True while the stored profile is loading. */
    val loading: Boolean = false,
) {
    val birthYearInt: Int? get() = birthYear.toIntOrNull()?.takeIf { it in 1900..2020 }

    val heightCm: Double? get() {
        val ft = heightFt.toIntOrNull()?.takeIf { it in 0..8 } ?: return null
        val inches = heightIn.toIntOrNull()?.takeIf { it in 0..11 } ?: return null
        return (ft * 12 + inches) * CM_PER_INCH
    }

    val currentWeightKg: Double? get() = currentWeightLb?.toPositiveOrNull()?.let(::lbToKg)

    /** Signed: negative for a cut. */
    val goalRateKgPerWeek: Double? get() = when (goal) {
        GoalSelection.MAINTAIN -> 0.0
        GoalSelection.CUT -> goalRateLbPerWeek.toPositiveOrNull()?.let { -lbToKg(it) }
        GoalSelection.BULK -> goalRateLbPerWeek.toPositiveOrNull()?.let(::lbToKg)
    }

    val proteinGPerKgDouble: Double? get() =
        if (proteinGPerKg.isBlank()) DEFAULT_PROTEIN_G_PER_KG else proteinGPerKg.toPositiveOrNull()

    /** Input is a whole percent (0..100); returns the stored 0..1 fraction. */
    val fatPctDouble: Double? get() =
        if (fatPct.isBlank()) DEFAULT_FAT_FRACTION
        else fatPct.toDoubleOrNull()?.takeIf { it in 0.0..100.0 }?.let { it / 100.0 }

    /**
     * Human-readable names of the fields that still need a valid value. Empty when the form is
     * complete. Drives the "Still needed: …" helper line.
     */
    val missingRequiredFields: List<String> get() = buildList {
        if (sex == null) add("Biological sex")
        if (birthYearInt == null) add("Birth year")
        if (heightCm == null) add("Height")
        if (currentWeightLb != null && currentWeightKg == null) add("Current weight")
        if (activityLevel == null) add("Activity level")
        if (goalRateKgPerWeek == null) add("Goal rate")
        if (proteinGPerKgDouble == null) add("Protein g/kg")
        if (fatPctDouble == null) add("Fat %")
    }

    val canSave: Boolean get() = !loading && missingRequiredFields.isEmpty()

    /** Writes the form into [base]. Call only when [canSave]. */
    fun applyTo(base: UserProfileEntity) = base.copy(
        sex = sex!!,
        birthYear = birthYearInt!!,
        heightCm = heightCm!!,
        activityLevel = activityLevel!!,
        goalRateKgPerWeek = goalRateKgPerWeek!!,
        goalWeightKg = goalWeightLb.toPositiveOrNull()?.let(::lbToKg),
        proteinGPerKg = proteinGPerKgDouble!!,
        fatPctOfCalories = fatPctDouble!!,
    )

    companion object {
        const val DEFAULT_PROTEIN_G_PER_KG = 2.0
        const val DEFAULT_FAT_FRACTION = 0.25
    }
}

/** Holds the form for onboarding and Edit Profile; [write] stores a complete form. */
abstract class ProfileFormViewModel(initial: ProfileFormState) : ViewModel() {

    protected val _form = MutableStateFlow(initial)
    val form: StateFlow<ProfileFormState> = _form.asStateFlow()

    private val saver = SaveOnce(viewModelScope)
    val saved: StateFlow<Boolean> = saver.saved

    fun setSex(sex: Sex) = _form.update { it.copy(sex = sex) }
    fun setBirthYear(v: String) = _form.update { it.copy(birthYear = v) }
    fun setHeightFt(v: String) = _form.update { it.copy(heightFt = v) }
    fun setHeightIn(v: String) = _form.update { it.copy(heightIn = v) }
    fun setCurrentWeightLb(v: String) = _form.update { it.copy(currentWeightLb = v) }
    fun setActivityLevel(level: ActivityLevel) = _form.update { it.copy(activityLevel = level) }
    fun setGoal(goal: GoalSelection) = _form.update { it.copy(goal = goal) }
    fun setGoalRateLbPerWeek(v: String) = _form.update { it.copy(goalRateLbPerWeek = v) }
    fun setGoalWeightLb(v: String) = _form.update { it.copy(goalWeightLb = v) }
    fun setProteinGPerKg(v: String) = _form.update { it.copy(proteinGPerKg = v) }
    fun setFatPct(v: String) = _form.update { it.copy(fatPct = v) }

    fun save() {
        val form = _form.value
        if (!form.canSave) return
        saver.run {
            write(form)
            true
        }
    }

    protected abstract suspend fun write(form: ProfileFormState)
}

/** The profile form. [onDone] runs after a save or a cancel; without it there is no Cancel button. */
@Composable
fun ProfileFormScreen(
    viewModel: ProfileFormViewModel,
    title: String,
    saveLabel: String,
    onDone: (() -> Unit)? = null,
) {
    val form by viewModel.form.collectAsState()
    val saved by viewModel.saved.collectAsState()
    LaunchedEffect(saved) {
        if (saved) onDone?.invoke()
    }
    if (form.loading) return

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text(title, style = MaterialTheme.typography.headlineSmall)

        ChoiceRow("Biological sex", Sex.entries, form.sex, viewModel::setSex)

        NumberField(
            "Birth year (e.g. 1990)", form.birthYear, viewModel::setBirthYear,
            keyboardType = KeyboardType.Number,
        )

        SectionLabel("Height")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val field = Modifier.weight(1f)
            NumberField("ft", form.heightFt, viewModel::setHeightFt, field, keyboardType = KeyboardType.Number)
            NumberField("in", form.heightIn, viewModel::setHeightIn, field, keyboardType = KeyboardType.Number)
        }

        form.currentWeightLb?.let { NumberField("Current weight (lb)", it, viewModel::setCurrentWeightLb) }

        ChoiceRow("Activity level", ActivityLevel.entries, form.activityLevel, viewModel::setActivityLevel)
        ChoiceRow("Goal", GoalSelection.entries, form.goal, viewModel::setGoal)

        if (form.goal != GoalSelection.MAINTAIN) {
            NumberField(
                if (form.goal == GoalSelection.CUT) "Loss rate (lb/week)" else "Gain rate (lb/week)",
                form.goalRateLbPerWeek,
                viewModel::setGoalRateLbPerWeek,
            )
        }

        NumberField("Goal weight (lb) — optional", form.goalWeightLb, viewModel::setGoalWeightLb)

        SectionLabel("Macro overrides (optional)")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val field = Modifier.weight(1f)
            NumberField("Protein g/kg", form.proteinGPerKg, viewModel::setProteinGPerKg, field, "2.0")
            NumberField("Fat (% of calories)", form.fatPct, viewModel::setFatPct, field, "e.g. 30")
        }

        if (form.missingRequiredFields.isNotEmpty()) {
            Text(
                "Still needed: ${form.missingRequiredFields.joinToString(", ")}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Button(
            onClick = viewModel::save,
            enabled = form.canSave,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(saveLabel)
        }
        if (onDone != null) {
            TextButton(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T : Enum<T>> ChoiceRow(title: String, options: List<T>, selected: T?, onSelect: (T) -> Unit) {
    SectionLabel(title)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { option ->
            ElevatedFilterChip(
                selected = option == selected,
                onClick = { onSelect(option) },
                label = { Text(option.label()) },
            )
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge)
}
