package dev.bongballe.parkbuddy.fakes

import dev.bongballe.parkbuddy.data.repository.ParkingDiagnosticsRepository

class FakeParkingDiagnosticsRepository : ParkingDiagnosticsRepository {
  val entries = mutableListOf<String>()

  override suspend fun record(details: String) {
    entries += details
  }

  override suspend fun buildReport(): String = entries.joinToString("\n\n")

  override suspend fun clear() {
    entries.clear()
  }
}
