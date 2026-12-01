package dev.parkbuddy.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.bongballe.parkbuddy.AppConfig
import dev.bongballe.parkbuddy.data.repository.ParkingDiagnosticsRepository
import dev.bongballe.parkbuddy.data.repository.PreferencesRepository
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@ContributesIntoMap(AppScope::class)
@ViewModelKey(SettingsViewModel::class)
@Inject
class SettingsViewModel(
  private val preferencesRepository: PreferencesRepository,
  private val appConfig: AppConfig,
  private val diagnosticsRepository: ParkingDiagnosticsRepository,
  private val bugReportSharer: BugReportSharer,
) : ViewModel() {

  val uiState: StateFlow<SettingsUiState> =
    preferencesRepository.isAutoTrackingEnabled
      .map { isAutoTrackingEnabled ->
        SettingsUiState(
          isAutoTrackingEnabled = isAutoTrackingEnabled,
          appVersion = "V${appConfig.versionName}",
          showDebugMenu = appConfig.isDebug,
        )
      }
      .stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = SettingsUiState(appVersion = "V${appConfig.versionName}"),
      )

  fun setAutoTrackingEnabled(enabled: Boolean) {
    viewModelScope.launch { preferencesRepository.setAutoTrackingEnabled(enabled) }
  }

  fun buyMeACoffee() {
    // implement this before release -> Github sponsors?
  }

  fun emailBugReport() {
    viewModelScope.launch {
      bugReportSharer.share(
        subject = "ParkBuddy parking detection report",
        report = diagnosticsRepository.buildReport(),
      )
    }
  }
}

data class SettingsUiState(
  val isAutoTrackingEnabled: Boolean = true,
  val appVersion: String = "",
  val showDebugMenu: Boolean = false,
)
