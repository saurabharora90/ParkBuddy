package dev.bongballe.parkbuddy.model

import kotlin.time.Instant

/** Represents the current status of parking restrictions for a specific time. */
sealed class ParkingRestrictionState {
  abstract val nextCleaning: Instant?

  /** Street cleaning is currently in progress. */
  data class CleaningActive(val cleaningEnd: Instant, override val nextCleaning: Instant?) :
    ParkingRestrictionState()

  /** No restrictions apply (except maybe street cleaning). */
  data class Unrestricted(override val nextCleaning: Instant?) : ParkingRestrictionState()

  /**
   * The app has auxiliary data for this span, but no source that proves the active parking rule.
   */
  data class Unknown(override val nextCleaning: Instant?) : ParkingRestrictionState()

  /** User is in their permit zone, only street cleaning applies. */
  data class PermitSafe(override val nextCleaning: Instant?) : ParkingRestrictionState()

  /** Time limit is currently active. */
  data class ActiveTimed(
    val expiry: Instant,
    val paymentRequired: Boolean,
    override val nextCleaning: Instant?,
  ) : ParkingRestrictionState()

  /** Time limit will start in the future. */
  data class PendingTimed(
    val startsAt: Instant,
    val expiry: Instant,
    val paymentRequired: Boolean,
    override val nextCleaning: Instant?,
  ) : ParkingRestrictionState()

  /** Parking is prohibited right now (No Parking, No Stopping, Tow Away, etc.). */
  data class Forbidden(val reason: ProhibitionReason, override val nextCleaning: Instant?) :
    ParkingRestrictionState()

  /** A prohibition is coming (tow zone starts at 7 AM, commercial zone at noon, etc.). */
  data class ForbiddenUpcoming(
    val reason: ProhibitionReason,
    val startsAt: Instant,
    override val nextCleaning: Instant?,
  ) : ParkingRestrictionState()
}
