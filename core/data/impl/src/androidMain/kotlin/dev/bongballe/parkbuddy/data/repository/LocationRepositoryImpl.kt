package dev.bongballe.parkbuddy.data.repository

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location as AndroidLocation
import androidx.core.app.ActivityCompat
import co.touchlab.kermit.Logger
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import dev.bongballe.parkbuddy.model.Location
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlin.math.pow
import kotlin.math.round
import kotlin.time.Instant
import kotlinx.coroutines.tasks.await

@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class LocationRepositoryImpl(private val context: Context) : LocationRepository {

  override suspend fun getCurrentLocation(): Result<Location> {
    if (
      ActivityCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) !=
        PackageManager.PERMISSION_GRANTED
    ) {
      log.d { "getCurrentLocation: permission denied" }
      return Result.failure(LocationRepository.PermissionException())
    }

    log.d {
      "getCurrentLocation: requesting fresh high-accuracy fix, timeout=${FRESH_LOCATION_TIMEOUT_MS}ms"
    }
    val locationClient = LocationServices.getFusedLocationProviderClient(context)
    val cts = CancellationTokenSource()
    val request =
      CurrentLocationRequest.Builder()
        .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
        .setMaxUpdateAgeMillis(0)
        .setDurationMillis(FRESH_LOCATION_TIMEOUT_MS)
        .build()

    val location: AndroidLocation? = locationClient.getCurrentLocation(request, cts.token).await()

    if (location == null) {
      log.d { "getCurrentLocation: empty result from fused provider" }
      return Result.failure(LocationRepository.EmptyLocation())
    }

    val parkBuddyLocation =
      Location(
        latitude = location.latitude,
        longitude = location.longitude,
        horizontalAccuracyMeters = location.accuracy.takeIf { location.hasAccuracy() }?.toDouble(),
        bearingDegrees = location.bearing.takeIf { location.hasBearing() }?.toDouble(),
        speedMetersPerSecond = location.speed.takeIf { location.hasSpeed() }?.toDouble(),
        measuredAt = location.time.takeIf { it > 0 }?.let { Instant.fromEpochMilliseconds(it) },
      )
    log.d(
      "getCurrentLocation: received fix, provider=${location.provider}, " +
        "lat=${parkBuddyLocation.latitude.roundToPlaces(5)}, " +
        "lng=${parkBuddyLocation.longitude.roundToPlaces(5)}, " +
        "accuracy=${parkBuddyLocation.horizontalAccuracyMeters?.roundToPlaces(1)}m, " +
        "bearing=${parkBuddyLocation.bearingDegrees?.roundToPlaces(0)}, " +
        "speed=${parkBuddyLocation.speedMetersPerSecond?.roundToPlaces(1)}mps, " +
        "elapsedRealtimeNanos=${location.elapsedRealtimeNanos.takeIf { it > 0L }}"
    )
    return Result.success(parkBuddyLocation)
  }

  private fun Double.roundToPlaces(places: Int): Double {
    val multiplier = 10.0.pow(places)
    return round(this * multiplier) / multiplier
  }

  private companion object {
    private val log = Logger.withTag("LocationRepository")
    const val FRESH_LOCATION_TIMEOUT_MS = 5_000L
  }
}
