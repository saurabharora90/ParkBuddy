package dev.parkbuddy.feature.reminders

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.bongballe.parkbuddy.DispatcherType
import dev.bongballe.parkbuddy.data.repository.ParkingManager
import dev.bongballe.parkbuddy.data.repository.ParkingNotificationActions
import dev.bongballe.parkbuddy.model.Location
import dev.bongballe.parkbuddy.qualifier.WithDispatcherType
import dev.bongballe.parkbuddy.qualifier.WithScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.android.BroadcastReceiverKey
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@ContributesIntoMap(AppScope::class, binding<BroadcastReceiver>())
@BroadcastReceiverKey
@Inject
class ParkingConfirmationReceiver(
  private val parkingManager: ParkingManager,
  @WithScope(AppScope::class) private val coroutineScope: CoroutineScope,
  @WithDispatcherType(DispatcherType.IO) private val ioDispatcher: CoroutineDispatcher,
) : BroadcastReceiver() {

  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != ParkingNotificationActions.ACTION_CONFIRM_PARKING) return

    val spotId = intent.getStringExtra(ParkingNotificationActions.EXTRA_SPOT_ID) ?: return
    val latitude = intent.getDoubleExtra(ParkingNotificationActions.EXTRA_LATITUDE, Double.NaN)
    val longitude = intent.getDoubleExtra(ParkingNotificationActions.EXTRA_LONGITUDE, Double.NaN)
    if (latitude.isNaN() || longitude.isNaN()) return

    val pendingResult = goAsync()
    coroutineScope.launch(ioDispatcher) {
      try {
        parkingManager.confirmParkingSpot(spotId, Location(latitude, longitude))
      } finally {
        pendingResult.finish()
      }
    }
  }
}
