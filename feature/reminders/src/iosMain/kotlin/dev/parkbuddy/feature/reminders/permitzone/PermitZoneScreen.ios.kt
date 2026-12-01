package dev.parkbuddy.feature.reminders.permitzone

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier

@Composable
actual fun PermitZoneScreen(modifier: Modifier, viewModel: PermitZoneViewModel) {
  val availableZones by viewModel.availableZones.collectAsState()
  val selectedZone by viewModel.selectedZone.collectAsState()
  val permitSpotCount by viewModel.permitSpotCount.collectAsState()
  val permitSpots by viewModel.permitSpots.collectAsState()
  val reminders by viewModel.reminders.collectAsState()
  val isZonePickerExpanded by viewModel.isZonePickerExpanded.collectAsState()

  PermitZoneContent(
    availableZones = availableZones,
    selectedZone = selectedZone,
    permitSpotCount = permitSpotCount,
    permitSpots = permitSpots,
    reminders = reminders,
    isZonePickerExpanded = isZonePickerExpanded,
    onZonePickerExpandedChange = viewModel::setZonePickerExpanded,
    onZoneSelect = viewModel::selectZone,
    onAddReminder = viewModel::addReminder,
    onRemoveReminder = viewModel::removeReminder,
    modifier = modifier,
  )
}
