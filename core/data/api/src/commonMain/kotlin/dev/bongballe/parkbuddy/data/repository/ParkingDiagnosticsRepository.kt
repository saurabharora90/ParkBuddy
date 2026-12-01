package dev.bongballe.parkbuddy.data.repository

interface ParkingDiagnosticsRepository {
  suspend fun record(details: String)

  suspend fun buildReport(): String

  suspend fun clear()
}
