package dev.parkbuddy.feature.onboarding.di

import androidx.compose.material3.Text
import dev.bongballe.parkbuddy.core.navigation.NavEntryItem
import dev.bongballe.parkbuddy.core.navigation.Navigator
import dev.bongballe.parkbuddy.core.navigation.OnboardingRoute
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.IntoSet
import dev.zacsweers.metro.Provides

@ContributesTo(AppScope::class)
interface OnboardingEntryProvider {

  @Provides
  @IntoSet
  fun provideOnboardingRouteEntry(navigator: Navigator): NavEntryItem = {
    entry<OnboardingRoute> { Text("TODO: iOS onboarding") }
  }
}
