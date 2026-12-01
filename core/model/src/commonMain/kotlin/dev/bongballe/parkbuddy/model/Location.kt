package dev.bongballe.parkbuddy.model

import kotlin.time.Instant
import kotlinx.serialization.Serializable

@Serializable
data class Location(
  val latitude: Double,
  val longitude: Double,
  val horizontalAccuracyMeters: Double? = null,
  val bearingDegrees: Double? = null,
  val speedMetersPerSecond: Double? = null,
  val measuredAt: Instant? = null,
)
