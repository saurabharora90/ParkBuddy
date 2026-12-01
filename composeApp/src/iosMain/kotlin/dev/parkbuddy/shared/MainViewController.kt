package dev.parkbuddy.shared

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.window.ComposeUIViewController
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import dev.bongballe.parkbuddy.core.navigation.LocalResultEventBus
import dev.bongballe.parkbuddy.core.navigation.MainRoute
import dev.bongballe.parkbuddy.core.navigation.ResultEventBus
import dev.bongballe.parkbuddy.theme.ParkBuddyTheme
import dev.parkbuddy.composeapp.MainScreen
import dev.parkbuddy.composeapp.NavigatorImpl
import dev.parkbuddy.feature.settings.SettingsScreen
import dev.zacsweers.metrox.viewmodel.LocalMetroViewModelFactory

fun makeMainViewController(graph: IosAppGraph) = ComposeUIViewController {
  val navigator = graph.navigator as NavigatorImpl
  val resultBus = remember { ResultEventBus() }

  CompositionLocalProvider(
    LocalMetroViewModelFactory provides graph.metroViewModelFactory,
    LocalResultEventBus provides resultBus,
  ) {
    ParkBuddyTheme {
      NavDisplay(
        backStack = navigator.backStack,
        onBack = { navigator.goBack() },
        entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator()),
        entryProvider =
          entryProvider {
            graph.entryBuilders.forEach { builder -> this.builder() }
            entry<MainRoute> { key ->
              MainScreen(
                initialTab = key.tab,
                navigator = navigator,
                settingScreenContent = { SettingsScreen(navigator = navigator) },
              )
            }
          },
      )
    }
  }
}
