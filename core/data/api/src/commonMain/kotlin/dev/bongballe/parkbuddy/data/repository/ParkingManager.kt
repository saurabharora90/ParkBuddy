package dev.bongballe.parkbuddy.data.repository

import co.touchlab.kermit.Logger
import dev.bongballe.parkbuddy.analytics.AnalyticsTracker
import dev.bongballe.parkbuddy.model.Geometry
import dev.bongballe.parkbuddy.model.Location
import dev.bongballe.parkbuddy.model.ParkedLocation
import dev.bongballe.parkbuddy.model.ParkingSpot
import dev.bongballe.parkbuddy.model.StreetSide
import dev.bongballe.parkbuddy.util.LocationUtils
import dev.bongballe.parkbuddy.util.centerLocation
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlinx.coroutines.flow.first

@SingleIn(AppScope::class)
@Inject
class ParkingManager(
  private val locationRepository: LocationRepository,
  private val repository: ParkingRepository,
  private val preferencesRepository: PreferencesRepository,
  private val diagnosticsRepository: ParkingDiagnosticsRepository,
  private val reminderRepository: ReminderRepository,
  private val notificationManager: ReminderNotificationManager,
  private val analyticsTracker: AnalyticsTracker,
) {

  internal data class ParkingSpotMatch(
    val spot: ParkingSpot,
    val confidence: Double,
    val centerlineDistanceMeters: Double?,
    val curbsideDistanceMeters: Double,
    val sideMatched: Boolean?,
    val bearingDeltaDegrees: Double?,
  )

  internal sealed interface ParkingMatchDecision {
    data class Matched(val match: ParkingSpotMatch) : ParkingMatchDecision

    data class Ambiguous(val candidates: List<ParkingSpotMatch>) : ParkingMatchDecision

    data object NoMatch : ParkingMatchDecision
  }

  private data class ParkingMatchEvaluation(
    val decision: ParkingMatchDecision,
    val candidates: List<ParkingSpotMatch>,
    val reason: String,
  )

  suspend fun processParkingEvent() {
    log.d { "processParkingEvent: started" }

    // Remove previous parking information
    markCarMoved()

    val locationResult = locationRepository.getCurrentLocation()
    val location = locationResult.getOrNull()
    if (location == null) {
      if (locationResult.exceptionOrNull() is LocationRepository.PermissionException) {
        log.d { "processParkingEvent: location unavailable, reason=permission_denied" }
        recordDiagnostics("decision=no_match\nreason=location_permission_denied")
        analyticsTracker.logEvent("parking_event_no_permission")
      } else if (locationResult.exceptionOrNull() is LocationRepository.EmptyLocation) {
        log.d { "processParkingEvent: location unavailable, reason=empty_location" }
        recordDiagnostics("decision=no_match\nreason=empty_location")
        analyticsTracker.logEvent("parking_event_location_empty")
        notificationManager.sendLocationFailureNotification()
      } else {
        log.d {
          "processParkingEvent: location unavailable, reason=${locationResult.exceptionOrNull()}"
        }
        recordDiagnostics(
          "decision=no_match\nreason=location_error\nerror=${locationResult.exceptionOrNull()}"
        )
      }
      return
    }
    log.d { "processParkingEvent: location=${location.toMatchDebugString()}" }

    val allSpots = repository.getAllSpots().first()
    val evaluation = evaluateParkingMatch(location, allSpots)
    recordDiagnostics(evaluation.toDiagnosticReport(location, allSpots.size))
    when (val decision = evaluation.decision) {
      is ParkingMatchDecision.Matched -> {
        val matchingSpot = decision.match.spot
        analyticsTracker.logEvent(
          "parking_event_success",
          mapOf(
            "has_time_limit" to matchingSpot.timeline.isNotEmpty().toString(),
            "match_confidence" to decision.match.confidence.toString(),
          ),
        )
        park(spot = matchingSpot, detectedLocation = location, showNotification = true)
      }

      is ParkingMatchDecision.Ambiguous -> {
        analyticsTracker.logEvent(
          "parking_event_ambiguous_match",
          mapOf(
            "candidate_count" to decision.candidates.size.toString(),
            "top_confidence" to decision.candidates.firstOrNull()?.confidence.toString(),
          ),
        )
        notificationManager.sendParkingMatchConfirmationNotification(
          candidates = decision.candidates.map { match -> match.toConfirmationCandidate() },
          detectedLocation = location,
        )
      }

      ParkingMatchDecision.NoMatch -> {
        analyticsTracker.logEvent("parking_event_no_match")
        notificationManager.sendParkingMatchFailureNotification()
      }
    }
  }

  suspend fun parkHere(spot: ParkingSpot) {
    val location = spot.geometry.centerLocation() ?: return
    park(spot = spot, detectedLocation = location, showNotification = false)
  }

  suspend fun confirmParkingSpot(spotId: String, detectedLocation: Location) {
    val spot = repository.getAllSpots().first().firstOrNull { it.objectId == spotId } ?: return
    park(spot = spot, detectedLocation = detectedLocation, showNotification = true)
  }

  private suspend fun park(
    spot: ParkingSpot,
    detectedLocation: Location,
    showNotification: Boolean,
  ) {
    val parkedLocation =
      ParkedLocation(
        spotId = spot.objectId,
        location = detectedLocation,
        parkedAt = Clock.System.now(),
      )

    preferencesRepository.setParkedLocation(parkedLocation)
    reminderRepository.scheduleReminders(spot, showNotification)
  }

  suspend fun markCarMoved() {
    preferencesRepository.clearParkedLocation()
    reminderRepository.clearAllReminders()
  }

  /**
   * Finds the best matching parking spot for the given location using two-phase matching.
   *
   * Phase 1 ("Which block?"): Find the closest street centerline. This comparison is between
   * different streets/blocks whose centerlines are far apart, so distance works reliably here.
   *
   * Phase 2 ("Which side?"): For the matched CNN, use a cross-product against the centerline to
   * determine LEFT vs RIGHT. The cross product is the correct geometric tool for this because even
   * 1 meter of being on the correct side of the centerline gives the right answer, unlike distance
   * which fails on narrow streets where both curbside lines are within GPS error.
   *
   * Falls back to direct curbside-distance matching for spots without a centerline (e.g., virtual
   * regulation-only or meter-only segments).
   *
   * GPS error cloud ╱ ╲ ────L───●───R──── ← narrow street: L and R curbside lines are ~8m apart │
   * centerline
   *
   * cross product of centerline direction × GPS offset → unambiguous
   */
  internal fun findMatchingSpot(location: Location, spots: List<ParkingSpot>): ParkingSpot? =
    findMatchingCandidates(location, spots).firstOrNull()?.spot

  internal fun decideParkingMatch(
    location: Location,
    spots: List<ParkingSpot>,
  ): ParkingMatchDecision = evaluateParkingMatch(location, spots).decision

  private fun evaluateParkingMatch(
    location: Location,
    spots: List<ParkingSpot>,
  ): ParkingMatchEvaluation {
    val candidates = findMatchingCandidates(location, spots)
    log.d {
      "decideParkingMatch: location=${location.toMatchDebugString()}, spots=${spots.size}, " +
        "candidates=${candidates.size}, top=${candidates.toTopCandidatesDebugString()}"
    }

    val best =
      candidates.firstOrNull()
        ?: run {
          log.d { "decideParkingMatch: decision=no_match, reason=no_candidates" }
          return ParkingMatchEvaluation(
            decision = ParkingMatchDecision.NoMatch,
            candidates = candidates,
            reason = "no_candidates",
          )
        }
    if (best.confidence < MIN_AUTO_MATCH_CONFIDENCE) {
      log.d {
        "decideParkingMatch: decision=no_match, reason=low_confidence, " +
          "min=$MIN_AUTO_MATCH_CONFIDENCE, best=${best.toDebugString()}"
      }
      return ParkingMatchEvaluation(
        decision = ParkingMatchDecision.NoMatch,
        candidates = candidates,
        reason = "low_confidence",
      )
    }

    val second = candidates.getOrNull(1)
    val competingCenterline = candidates.firstOrNull { candidate ->
      candidate.spot.sweepingCnn != best.spot.sweepingCnn &&
        candidate.centerlineDistanceMeters != null
    }
    val bestCenterlineDistance = best.centerlineDistanceMeters
    val centerlineGap =
      competingCenterline?.centerlineDistanceMeters?.let { competingDistance ->
        bestCenterlineDistance?.let { competingDistance - it }
      }
    if (
      competingCenterline != null &&
        centerlineGap != null &&
        centerlineGap <= competingCenterlineAmbiguityThreshold(location)
    ) {
      log.d {
        "decideParkingMatch: decision=ambiguous, reason=competing_centerline, " +
          "threshold=${competingCenterlineAmbiguityThreshold(location).roundToPlaces(1)}m, " +
          "best=${best.toDebugString()}, competing=${competingCenterline.toDebugString()}"
      }
      return ParkingMatchEvaluation(
        decision = ParkingMatchDecision.Ambiguous(candidates.take(MAX_AMBIGUOUS_CANDIDATES)),
        candidates = candidates,
        reason = "competing_centerline",
      )
    }

    if (second != null && best.confidence - second.confidence < MIN_AUTO_MATCH_CONFIDENCE_GAP) {
      log.d {
        "decideParkingMatch: decision=ambiguous, reason=confidence_gap, " +
          "gap=${(best.confidence - second.confidence).roundToPlaces(1)}, " +
          "minGap=$MIN_AUTO_MATCH_CONFIDENCE_GAP, best=${best.toDebugString()}, " +
          "second=${second.toDebugString()}"
      }
      return ParkingMatchEvaluation(
        decision = ParkingMatchDecision.Ambiguous(candidates.take(MAX_AMBIGUOUS_CANDIDATES)),
        candidates = candidates,
        reason = "confidence_gap",
      )
    }

    log.d { "decideParkingMatch: decision=matched, match=${best.toDebugString()}" }
    return ParkingMatchEvaluation(
      decision = ParkingMatchDecision.Matched(best),
      candidates = candidates,
      reason = "confident_match",
    )
  }

  internal fun findMatchingCandidates(
    location: Location,
    spots: List<ParkingSpot>,
  ): List<ParkingSpotMatch> {
    // Centerline threshold is larger because the user is at the curb (~half a street width
    // from center). Wide 4-lane streets can be 15m+ across.
    // We use a high threshold (40m) here to tolerate heavy urban GPS drift (urban canyon effect)
    // when the user first steps out of the car. Since we select the absolute minimum distance,
    // this simply acts as a safe net without introducing false positives.
    val centerlineThresholdMeters =
      ((location.horizontalAccuracyMeters ?: 20.0) + 20.0).coerceIn(40.0, 80.0)

    // Fallback threshold for spots without centerlines (e.g., virtual regulation segments)
    val curbsideThresholdMeters =
      ((location.horizontalAccuracyMeters ?: 10.0) + 10.0).coerceIn(20.0, 50.0)
    val accuracyPenalty =
      location.horizontalAccuracyMeters
        ?.coerceAtMost(MAX_ACCURACY_PENALTY_METERS)
        ?.times(ACCURACY_CONFIDENCE_PENALTY) ?: 0.0

    // Split spots into those with centerline data (can do cross-product side matching)
    // and those without (fall back to direct curbside distance)
    val withCenterline = mutableMapOf<String, MutableList<ParkingSpot>>()
    val withoutCenterline = mutableListOf<ParkingSpot>()

    for (spot in spots) {
      val cnn = spot.sweepingCnn
      if (cnn != null && spot.centerlineGeometry != null) {
        withCenterline.getOrPut(cnn) { mutableListOf() }.add(spot)
      } else {
        withoutCenterline.add(spot)
      }
    }

    val matches = mutableListOf<ParkingSpotMatch>()

    // Phase 1: Score every nearby centerline instead of committing to the single nearest one.
    // In dense SF geometry, two candidate centerlines can be within the same GPS error cloud.
    data class CenterlineMatch(val cnn: String, val distance: Double, val centerline: Geometry)

    val centerlineMatches = withCenterline.mapNotNull { (cnn, cnnSpots) ->
      val centerline = cnnSpots.firstOrNull()?.centerlineGeometry ?: return@mapNotNull null
      val dist =
        LocationUtils.calculateDistanceToPolyline(location.latitude, location.longitude, centerline)
      if (dist < centerlineThresholdMeters) CenterlineMatch(cnn, dist, centerline) else null
    }

    // Phase 2: For each nearby centerline, use cross product to score the correct side.
    for (centerlineMatch in centerlineMatches) {
      val cnnSpots = withCenterline[centerlineMatch.cnn].orEmpty()
      val determinedSide =
        LocationUtils.determineSide(
          location.latitude,
          location.longitude,
          centerlineMatch.centerline,
        )
      val bearingDelta =
        location.bearingDegrees?.let { bearing ->
          LocationUtils.bearingDeltaToPolyline(
            location.latitude,
            location.longitude,
            bearing,
            centerlineMatch.centerline,
          )
        }
      val bearingScore =
        when {
          bearingDelta == null -> 0.0
          // Bearing/course can be stale at Bluetooth disconnect or reflect walking after parking.
          // Keep it on the match for diagnostics, but do not let it decide the saved street.
          else -> 0.0
        }

      for (spot in cnnSpots) {
        val curbsideDistance =
          LocationUtils.calculateDistanceToPolyline(
            location.latitude,
            location.longitude,
            spot.geometry,
          )
        val sideMatched = spot.sweepingSide == determinedSide
        val sideScore =
          when {
            cnnSpots.size == 1 -> 0.0
            sideMatched -> SIDE_MATCH_BONUS
            else -> SIDE_MISMATCH_PENALTY
          }
        val confidence =
          CENTERLINE_BASE_CONFIDENCE -
            centerlineMatch.distance * CENTERLINE_DISTANCE_PENALTY -
            curbsideDistance * CURBSIDE_DISTANCE_PENALTY + sideScore - accuracyPenalty +
            bearingScore
        matches.add(
          ParkingSpotMatch(
            spot = spot,
            confidence = confidence,
            centerlineDistanceMeters = centerlineMatch.distance,
            curbsideDistanceMeters = curbsideDistance,
            sideMatched = if (cnnSpots.size == 1) null else sideMatched,
            bearingDeltaDegrees = bearingDelta,
          )
        )
      }
    }

    // Fallback: spots without centerline data use direct curbside distance
    for (spot in withoutCenterline) {
      val curbsideDistance =
        LocationUtils.calculateDistanceToPolyline(
          location.latitude,
          location.longitude,
          spot.geometry,
        )
      if (curbsideDistance < curbsideThresholdMeters) {
        val confidence =
          CURBSIDE_BASE_CONFIDENCE -
            curbsideDistance * CURBSIDE_ONLY_DISTANCE_PENALTY -
            accuracyPenalty
        matches.add(
          ParkingSpotMatch(
            spot = spot,
            confidence = confidence,
            centerlineDistanceMeters = null,
            curbsideDistanceMeters = curbsideDistance,
            sideMatched = null,
            bearingDeltaDegrees = null,
          )
        )
      }
    }

    return matches.sortedWith(
      compareByDescending<ParkingSpotMatch> { it.confidence }
        .thenBy { it.centerlineDistanceMeters ?: Double.MAX_VALUE }
        .thenBy { it.curbsideDistanceMeters }
    )
  }

  private fun competingCenterlineAmbiguityThreshold(location: Location): Double =
    (location.horizontalAccuracyMeters ?: DEFAULT_CENTERLINE_AMBIGUITY_METERS).coerceIn(
      MIN_CENTERLINE_AMBIGUITY_METERS,
      MAX_CENTERLINE_AMBIGUITY_METERS,
    )

  private fun ParkingSpotMatch.toConfirmationCandidate(): ParkingConfirmationCandidate {
    val streetName = spot.streetName ?: "Unknown street"
    val block = spot.blockLimits?.takeIf { it.isNotBlank() }
    val side = spot.sweepingSide?.let { side -> if (side == StreetSide.LEFT) "LEFT" else "RIGHT" }
    val distance = "${curbsideDistanceMeters.roundToInt()}m away"
    val subtitle = listOfNotNull(block, side, distance).joinToString(" · ")
    return ParkingConfirmationCandidate(
      spotId = spot.objectId,
      title = streetName,
      subtitle = subtitle.ifBlank { "Tap to confirm" },
      actionLabel = compactActionLabel(streetName, block, side),
    )
  }

  private fun compactActionLabel(streetName: String, block: String?, side: String?): String {
    val shortStreet =
      streetName
        .replace(" Street", "")
        .replace(" St", "")
        .replace(" Avenue", "")
        .replace(" Ave", "")
        .replace(" Boulevard", "")
        .replace(" Blvd", "")
    val compactSide = side?.firstOrNull()?.toString()
    val blockStart = block?.substringBefore("-")?.takeIf { it.isNotBlank() }
    return listOfNotNull(shortStreet, compactSide, blockStart).joinToString(" ").take(24)
  }

  private fun Location.toMatchDebugString(): String {
    val ageSeconds = measuredAt?.let { (Clock.System.now() - it).inWholeSeconds }
    return "lat=${latitude.roundToPlaces(5)}, lng=${longitude.roundToPlaces(5)}, " +
      "accuracy=${horizontalAccuracyMeters?.roundToPlaces(1)}m, " +
      "bearing=${bearingDegrees?.roundToPlaces(0)}, " +
      "speed=${speedMetersPerSecond?.roundToPlaces(1)}mps, " +
      "age=${ageSeconds?.let { "${it}s" } ?: "unknown"}"
  }

  private fun List<ParkingSpotMatch>.toTopCandidatesDebugString(): String =
    take(MAX_DEBUG_CANDIDATES).joinToString(" | ") { match -> match.toDebugString() }

  private fun ParkingMatchEvaluation.toDiagnosticReport(
    location: Location,
    spotCount: Int,
  ): String = buildString {
    val decisionName =
      when (decision) {
        is ParkingMatchDecision.Matched -> "matched"
        is ParkingMatchDecision.Ambiguous -> "ambiguous"
        ParkingMatchDecision.NoMatch -> "no_match"
      }
    appendLine("decision=$decisionName")
    appendLine("reason=$reason")
    appendLine("location=${location.toMatchDebugString()}")
    appendLine("searched_spots=$spotCount")
    appendLine("candidate_count=${candidates.size}")
    appendLine("top_candidates:")
    if (candidates.isEmpty()) {
      appendLine("  none")
    } else {
      candidates.take(MAX_DEBUG_CANDIDATES).forEachIndexed { index, match ->
        appendLine("  ${index + 1}. ${match.toDebugString()}")
      }
    }
  }

  private suspend fun recordDiagnostics(details: String) {
    runCatching { diagnosticsRepository.record(details) }
      .onFailure { error -> log.w(error) { "Failed to persist parking diagnostics" } }
  }

  private fun ParkingSpotMatch.toDebugString(): String {
    val spot = spot
    return "id=${spot.objectId}, street=${spot.streetName ?: "unknown"}, " +
      "block=${spot.blockLimits ?: "unknown"}, side=${spot.sweepingSide?.name ?: "unknown"}, " +
      "cnn=${spot.sweepingCnn ?: "none"}, confidence=${confidence.roundToPlaces(1)}, " +
      "centerline=${centerlineDistanceMeters?.roundToPlaces(1)}m, " +
      "curb=${curbsideDistanceMeters.roundToPlaces(1)}m, " +
      "sideMatched=${sideMatched ?: "n/a"}, " +
      "bearingDelta=${bearingDeltaDegrees?.roundToPlaces(0) ?: "n/a"}, " +
      "knownRules=${spot.hasKnownParkingRules}"
  }

  private fun Double.roundToPlaces(places: Int): Double {
    val multiplier = 10.0.pow(places)
    return round(this * multiplier) / multiplier
  }

  private companion object {
    private val log = Logger.withTag("ParkingManager")
    const val CENTERLINE_BASE_CONFIDENCE = 100.0
    const val CURBSIDE_BASE_CONFIDENCE = 70.0
    const val CENTERLINE_DISTANCE_PENALTY = 2.0
    const val CURBSIDE_DISTANCE_PENALTY = 0.25
    const val CURBSIDE_ONLY_DISTANCE_PENALTY = 2.0
    const val ACCURACY_CONFIDENCE_PENALTY = 0.35
    const val MAX_ACCURACY_PENALTY_METERS = 80.0
    const val SIDE_MATCH_BONUS = 18.0
    const val SIDE_MISMATCH_PENALTY = -18.0
    const val MIN_AUTO_MATCH_CONFIDENCE = 55.0
    const val MIN_AUTO_MATCH_CONFIDENCE_GAP = 12.0
    const val DEFAULT_CENTERLINE_AMBIGUITY_METERS = 10.0
    const val MIN_CENTERLINE_AMBIGUITY_METERS = 8.0
    const val MAX_CENTERLINE_AMBIGUITY_METERS = 20.0
    const val MAX_AMBIGUOUS_CANDIDATES = 3
    const val MAX_DEBUG_CANDIDATES = 5
  }
}
