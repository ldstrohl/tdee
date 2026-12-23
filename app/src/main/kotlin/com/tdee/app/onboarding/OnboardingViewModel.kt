package com.tdee.app.onboarding

import com.tdee.app.data.TdeeRepository
import com.tdee.app.data.UserProfileEntity
import com.tdee.domain.ActivityLevel
import com.tdee.domain.Sex
import java.time.Instant

/** First-run setup: creates the profile and logs the starting weight. */
class OnboardingViewModel(private val repo: TdeeRepository) :
    ProfileFormViewModel(ProfileFormState(currentWeightLb = "")) {

    override suspend fun write(form: ProfileFormState) {
        val now = Instant.now()
        // The form and the repository overwrite every placeholder here except the timestamps.
        val blank = UserProfileEntity(
            userId = "",
            sex = Sex.MALE,
            birthYear = 0,
            heightCm = 0.0,
            activityLevel = ActivityLevel.SEDENTARY,
            goalRateKgPerWeek = 0.0,
            goalWeightKg = null,
            dayStartHour = 0,
            createdAt = now,
            updatedAt = now,
        )
        repo.saveProfileAndSeedWeight(form.applyTo(blank), seedWeightKg = form.currentWeightKg!!)
    }
}
