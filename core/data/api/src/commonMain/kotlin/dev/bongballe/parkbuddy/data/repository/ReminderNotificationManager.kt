package dev.bongballe.parkbuddy.data.repository

import dev.bongballe.parkbuddy.model.Location

interface ReminderNotificationManager {
  fun showSpotFoundNotification(title: String, contentText: String, bigText: String)

  fun sendLocationFailureNotification()

  fun sendParkingMatchFailureNotification()

  fun sendParkingMatchConfirmationNotification(
    candidates: List<ParkingConfirmationCandidate>,
    detectedLocation: Location,
  )

  fun cancelAll()
}

data class ParkingConfirmationCandidate(
  val spotId: String,
  val title: String,
  val subtitle: String,
  val actionLabel: String,
)

object ParkingNotificationActions {
  const val ACTION_CONFIRM_PARKING = "dev.parkbuddy.action.CONFIRM_PARKING"
  const val EXTRA_SPOT_ID = "dev.parkbuddy.extra.SPOT_ID"
  const val EXTRA_LATITUDE = "dev.parkbuddy.extra.LATITUDE"
  const val EXTRA_LONGITUDE = "dev.parkbuddy.extra.LONGITUDE"
}
