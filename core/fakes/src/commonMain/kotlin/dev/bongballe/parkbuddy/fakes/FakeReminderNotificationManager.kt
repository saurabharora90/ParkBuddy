package dev.bongballe.parkbuddy.fakes

import dev.bongballe.parkbuddy.data.repository.ParkingConfirmationCandidate
import dev.bongballe.parkbuddy.data.repository.ReminderNotificationManager
import dev.bongballe.parkbuddy.model.Location

class FakeReminderNotificationManager : ReminderNotificationManager {
  var lastSpotFoundNotification: Triple<String, String, String>? = null
  var lastParkingMatchConfirmationNotification:
    Pair<List<ParkingConfirmationCandidate>, Location>? =
    null
  var locationFailureNotificationSent = false
  var parkingMatchFailureNotificationSent = false
  var cancelAllCalled = false

  override fun showSpotFoundNotification(title: String, contentText: String, bigText: String) {
    lastSpotFoundNotification = Triple(title, contentText, bigText)
  }

  override fun sendLocationFailureNotification() {
    locationFailureNotificationSent = true
  }

  override fun sendParkingMatchFailureNotification() {
    parkingMatchFailureNotificationSent = true
  }

  override fun sendParkingMatchConfirmationNotification(
    candidates: List<ParkingConfirmationCandidate>,
    detectedLocation: Location,
  ) {
    lastParkingMatchConfirmationNotification = candidates to detectedLocation
  }

  override fun cancelAll() {
    cancelAllCalled = true
  }
}
