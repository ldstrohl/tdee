package com.tdee.app.editprofile

import androidx.lifecycle.viewModelScope
import com.tdee.app.data.TdeeRepository
import com.tdee.app.data.UserProfileEntity
import com.tdee.app.onboarding.GoalSelection
import com.tdee.app.onboarding.ProfileFormState
import com.tdee.app.onboarding.ProfileFormViewModel
import com.tdee.app.ui.formatFactor
import com.tdee.domain.kgToLb
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** Edits the stored profile. Fields the form does not show keep their stored values. */
class EditProfileViewModel(private val repo: TdeeRepository) :
    ProfileFormViewModel(ProfileFormState(loading = true)) {

    init {
        viewModelScope.launch { _form.value = storedProfile().toFormState() }
    }

    private suspend fun storedProfile() = repo.observeProfile().filterNotNull().first()

    override suspend fun write(form: ProfileFormState) = repo.updateProfile(form.applyTo(storedProfile()))
}

private fun UserProfileEntity.toFormState(): ProfileFormState {
    val inches = (heightCm / 2.54).roundToInt()
    val goal = when {
        goalRateKgPerWeek > 0.0 -> GoalSelection.BULK
        goalRateKgPerWeek < 0.0 -> GoalSelection.CUT
        else -> GoalSelection.MAINTAIN
    }
    return ProfileFormState(
        sex = sex,
        birthYear = birthYear.toString(),
        heightFt = (inches / 12).toString(),
        heightIn = (inches % 12).toString(),
        activityLevel = activityLevel,
        goal = goal,
        goalRateLbPerWeek =
            if (goal == GoalSelection.MAINTAIN) "0.5" else "%.2f".format(kgToLb(abs(goalRateKgPerWeek))),
        goalWeightLb = goalWeightKg?.let { "%.1f".format(kgToLb(it)) }.orEmpty(),
        // The defaults show as blank fields.
        proteinGPerKg =
            if (proteinGPerKg == ProfileFormState.DEFAULT_PROTEIN_G_PER_KG) "" else proteinGPerKg.toString(),
        fatPct =
            if (fatPctOfCalories == ProfileFormState.DEFAULT_FAT_FRACTION) "" else formatFactor(fatPctOfCalories * 100),
    )
}
