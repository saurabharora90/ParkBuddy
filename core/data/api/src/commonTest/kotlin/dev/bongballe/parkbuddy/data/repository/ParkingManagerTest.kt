package dev.bongballe.parkbuddy.data.repository

import com.google.common.truth.Truth.assertThat
import dev.bongballe.parkbuddy.fakes.FakeAnalyticsTracker
import dev.bongballe.parkbuddy.fakes.FakeLocationRepository
import dev.bongballe.parkbuddy.fakes.FakeParkingDiagnosticsRepository
import dev.bongballe.parkbuddy.fakes.FakeParkingRepository
import dev.bongballe.parkbuddy.fakes.FakePreferencesRepository
import dev.bongballe.parkbuddy.fakes.FakeReminderNotificationManager
import dev.bongballe.parkbuddy.fakes.FakeReminderRepository
import dev.bongballe.parkbuddy.fixtures.createSpot
import dev.bongballe.parkbuddy.model.Geometry
import dev.bongballe.parkbuddy.model.Location
import dev.bongballe.parkbuddy.model.ParkingSpot
import dev.bongballe.parkbuddy.model.StreetSide
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ParkingManagerTest {

  // ~4m from the default spot coordinates, within the 7m threshold
  private val nearbyUserLocation = Location(37.77487, -122.41937)

  private class TestContext {
    val locationRepository = FakeLocationRepository()
    val parkingRepository = FakeParkingRepository()
    val preferencesRepository = FakePreferencesRepository()
    val diagnosticsRepository = FakeParkingDiagnosticsRepository()
    val reminderRepository = FakeReminderRepository()
    val notificationManager = FakeReminderNotificationManager()
    val analyticsTracker = FakeAnalyticsTracker()

    val parkingManager =
      ParkingManager(
        locationRepository = locationRepository,
        repository = parkingRepository,
        preferencesRepository = preferencesRepository,
        diagnosticsRepository = diagnosticsRepository,
        reminderRepository = reminderRepository,
        notificationManager = notificationManager,
        analyticsTracker = analyticsTracker,
      )
  }

  @Test
  fun `processParkingEvent sends location failure notification when location is empty`() = runTest {
    val context = TestContext()
    context.locationRepository.locationResult = Result.failure(LocationRepository.EmptyLocation())

    context.parkingManager.processParkingEvent()

    assertThat(context.notificationManager.locationFailureNotificationSent).isTrue()
    assertThat(context.diagnosticsRepository.entries.single()).contains("reason=empty_location")
  }

  @Test
  fun `processParkingEvent silently returns when location permission denied`() = runTest {
    val context = TestContext()
    context.locationRepository.locationResult =
      Result.failure(LocationRepository.PermissionException())

    context.parkingManager.processParkingEvent()

    assertThat(context.notificationManager.locationFailureNotificationSent).isFalse()
    assertThat(context.notificationManager.parkingMatchFailureNotificationSent).isFalse()
    assertThat(context.preferencesRepository.parkedLocation.value).isNull()
  }

  @Test
  fun `processParkingEvent sends notification when no spots in permit zone`() = runTest {
    val context = TestContext()
    context.locationRepository.locationResult = Result.success(Location(37.7749, -122.4194))
    context.parkingRepository.setUserPermitZone("A")
    context.parkingRepository.setSpots(emptyList())

    context.parkingManager.processParkingEvent()

    assertThat(context.notificationManager.parkingMatchFailureNotificationSent).isTrue()
  }

  @Test
  fun `processParkingEvent success when matching spot found in permit zone`() = runTest {
    val context = TestContext()
    // User is approx 4m from the line
    val userLocation = nearbyUserLocation
    context.locationRepository.locationResult = Result.success(userLocation)
    context.parkingRepository.setUserPermitZone("A")

    val spot =
      createSpot(id = "1", zone = "A", lat = 37.7749, lng = -122.4194, side = StreetSide.RIGHT)
    context.parkingRepository.setSpots(listOf(spot))

    context.parkingManager.processParkingEvent()

    val parkedLocation = context.preferencesRepository.parkedLocation.value
    assertThat(parkedLocation?.spotId).isEqualTo("1")
    assertThat(context.reminderRepository.scheduledSpot).isEqualTo(spot)
  }

  @Test
  fun `processParkingEvent success when matching spot found outside permit zone`() = runTest {
    val context = TestContext()
    val userLocation = nearbyUserLocation
    context.locationRepository.locationResult = Result.success(userLocation)
    context.parkingRepository.setUserPermitZone("B") // Different zone

    val spot =
      createSpot(id = "1", zone = "A", lat = 37.7749, lng = -122.4194, side = StreetSide.RIGHT)
    context.parkingRepository.setSpots(listOf(spot))

    context.parkingManager.processParkingEvent()

    val parkedLocation = context.preferencesRepository.parkedLocation.value
    assertThat(parkedLocation?.spotId).isEqualTo("1")
    assertThat(context.reminderRepository.scheduledSpot).isEqualTo(spot)
  }

  @Test
  fun `processParkingEvent does not prefer farther permit zone spot over closer match`() = runTest {
    val context = TestContext()
    context.parkingRepository.setUserPermitZone("A")
    context.locationRepository.locationResult = Result.success(Location(37.775, -122.419))

    val actualStreet =
      Geometry("LineString", listOf(listOf(-122.420, 37.775), listOf(-122.418, 37.775)))
    val permitStreet =
      Geometry("LineString", listOf(listOf(-122.420, 37.77518), listOf(-122.418, 37.77518)))

    val actualSpot =
      createSpot(
        id = "actual",
        zone = "B",
        cnn = "actual-cnn",
        geometry = actualStreet,
        centerlineGeometry = actualStreet,
      )
    val fartherPermitSpot =
      createSpot(
        id = "permit",
        zone = "A",
        cnn = "permit-cnn",
        geometry = permitStreet,
        centerlineGeometry = permitStreet,
      )

    context.parkingRepository.setSpots(listOf(fartherPermitSpot, actualSpot))

    context.parkingManager.processParkingEvent()

    assertThat(context.preferencesRepository.parkedLocation.value?.spotId).isEqualTo("actual")
  }

  @Test
  fun `processParkingEvent success when matching spot found and no permit zone set`() = runTest {
    val context = TestContext()
    val userLocation = nearbyUserLocation
    context.locationRepository.locationResult = Result.success(userLocation)
    context.parkingRepository.setUserPermitZone(null)

    val spot =
      createSpot(id = "1", zone = "A", lat = 37.7749, lng = -122.4194, side = StreetSide.RIGHT)
    context.parkingRepository.setSpots(listOf(spot))

    context.parkingManager.processParkingEvent()

    val parkedLocation = context.preferencesRepository.parkedLocation.value
    assertThat(parkedLocation?.spotId).isEqualTo("1")
  }

  @Test
  fun `processParkingEvent success and unrestricted when no time limit and no permit`() = runTest {
    val context = TestContext()
    val userLocation = nearbyUserLocation
    context.locationRepository.locationResult = Result.success(userLocation)
    context.parkingRepository.setUserPermitZone(null)

    val spot =
      createSpot(
        id = "1",
        zone = null,
        lat = 37.7749,
        lng = -122.4194,
        side = StreetSide.RIGHT,
        limitMinutes = null,
      )
    context.parkingRepository.setSpots(listOf(spot))

    context.parkingManager.processParkingEvent()

    val parkedLocation = context.preferencesRepository.parkedLocation.value
    assertThat(parkedLocation?.spotId).isEqualTo("1")
  }

  @Test
  fun `processParkingEvent picks closest spot when multiple match`() = runTest {
    val context = TestContext()
    context.locationRepository.locationResult = Result.success(nearbyUserLocation)
    context.parkingRepository.setUserPermitZone("A")

    // Spot 1 is extremely close (Winner)
    val spot1 =
      createSpot(id = "1", zone = "A", lat = 37.774871, lng = -122.419371, side = StreetSide.RIGHT)
    // Spot 2 is a few meters away
    val spot2 =
      createSpot(id = "2", zone = "A", lat = 37.7750, lng = -122.4195, side = StreetSide.RIGHT)

    context.parkingRepository.setSpots(listOf(spot1, spot2))

    context.parkingManager.processParkingEvent()

    assertThat(context.preferencesRepository.parkedLocation.value?.spotId).isEqualTo("1")
  }

  @Test
  fun `processParkingEvent fails when spot is too far away`() = runTest {
    val context = TestContext()
    // User is approx 25m away from the spot (beyond the 20m curbside threshold)
    val userLocation = Location(37.7747, -122.4192)
    context.locationRepository.locationResult = Result.success(userLocation)

    val spot = createSpot(id = "1", lat = 37.7749, lng = -122.4194)
    context.parkingRepository.setSpots(listOf(spot))

    context.parkingManager.processParkingEvent()

    assertThat(context.preferencesRepository.parkedLocation.value).isNull()
    assertThat(context.notificationManager.parkingMatchFailureNotificationSent).isTrue()
  }

  @Test
  fun `parkHere uses spot center and suppresses notification`() = runTest {
    val context = TestContext()
    val spot = createSpot(id = "1", zone = "A", lat = 37.7749, lng = -122.4194)

    context.parkingManager.parkHere(spot)

    val parkedLocation = context.preferencesRepository.parkedLocation.value
    assertThat(parkedLocation?.spotId).isEqualTo("1")
    assertThat(parkedLocation?.location?.latitude).isWithin(0.000001).of(37.774905)
    assertThat(parkedLocation?.location?.longitude).isWithin(0.000001).of(-122.419395)
    assertThat(context.reminderRepository.scheduledSpot).isEqualTo(spot)
    assertThat(context.reminderRepository.lastShowNotificationValue).isFalse()
  }

  @Test
  fun `markCarMoved clears data`() = runTest {
    val context = TestContext()
    context.parkingManager.markCarMoved()

    assertThat(context.preferencesRepository.parkedLocation.value).isNull()
    assertThat(context.reminderRepository.clearAllRemindersCalled).isTrue()
  }

  // ── Two-phase matching: centerline + cross product ──
  //
  // These tests simulate a narrow street (e.g., Bryant St or Colin P Kelly Jr) where L and R
  // curbside polylines are close together. The centerline runs west→east at lat 37.775:
  //
  //   North (37.7751)   ← LEFT curbside (offset ~5m north of center)
  //   ──────────────────── centerline at 37.775
  //   South (37.7749)   ← RIGHT curbside (offset ~5m south of center)
  //
  // A GPS point north of center should match LEFT, south should match RIGHT, regardless of which
  // curbside polyline is numerically closer.

  private val narrowStreetCenterline =
    Geometry(
      type = "LineString",
      coordinates =
        listOf(listOf(-122.420, 37.775), listOf(-122.419, 37.775), listOf(-122.418, 37.775)),
    )

  // LEFT curbside: ~5m north of centerline
  private val leftCurbside =
    Geometry(
      type = "LineString",
      coordinates =
        listOf(listOf(-122.420, 37.77504), listOf(-122.419, 37.77504), listOf(-122.418, 37.77504)),
    )

  // RIGHT curbside: ~5m south of centerline
  private val rightCurbside =
    Geometry(
      type = "LineString",
      coordinates =
        listOf(listOf(-122.420, 37.77496), listOf(-122.419, 37.77496), listOf(-122.418, 37.77496)),
    )

  private fun narrowStreetSpots(): Pair<ParkingSpot, ParkingSpot> {
    val leftSpot =
      createSpot(
        id = "left",
        cnn = "999",
        side = StreetSide.LEFT,
        geometry = leftCurbside,
        centerlineGeometry = narrowStreetCenterline,
      )
    val rightSpot =
      createSpot(
        id = "right",
        cnn = "999",
        side = StreetSide.RIGHT,
        geometry = rightCurbside,
        centerlineGeometry = narrowStreetCenterline,
      )
    return leftSpot to rightSpot
  }

  @Test
  fun `findMatchingSpot picks LEFT side when user is north of centerline`() {
    val context = TestContext()
    val (leftSpot, rightSpot) = narrowStreetSpots()

    // User is ~3m north of centerline (on the LEFT side of the street)
    val userLocation = Location(37.77503, -122.419)

    val result = context.parkingManager.findMatchingSpot(userLocation, listOf(leftSpot, rightSpot))

    assertThat(result?.objectId).isEqualTo("left")
  }

  @Test
  fun `findMatchingSpot picks RIGHT side when user is south of centerline`() {
    val context = TestContext()
    val (leftSpot, rightSpot) = narrowStreetSpots()

    // User is ~3m south of centerline (on the RIGHT side of the street)
    val userLocation = Location(37.77497, -122.419)

    val result = context.parkingManager.findMatchingSpot(userLocation, listOf(leftSpot, rightSpot))

    assertThat(result?.objectId).isEqualTo("right")
  }

  @Test
  fun `findMatchingSpot uses cross product even when GPS is closer to wrong curbside`() {
    val context = TestContext()
    val (leftSpot, rightSpot) = narrowStreetSpots()

    // User is barely north of centerline (~1m). On a 10m wide street, the LEFT curbside is ~5m
    // away but the RIGHT curbside is ~4m away. Pure distance matching would pick RIGHT (wrong).
    // Cross product correctly identifies this as LEFT.
    val userLocation = Location(37.77501, -122.419)

    val result = context.parkingManager.findMatchingSpot(userLocation, listOf(leftSpot, rightSpot))

    assertThat(result?.objectId).isEqualTo("left")
  }

  @Test
  fun `findMatchingCandidates ranks side match above side mismatch`() {
    val context = TestContext()
    val (leftSpot, rightSpot) = narrowStreetSpots()

    val userLocation = Location(37.77501, -122.419)

    val results =
      context.parkingManager.findMatchingCandidates(userLocation, listOf(leftSpot, rightSpot))

    assertThat(results.map { it.spot.objectId }).containsExactly("left", "right").inOrder()
    assertThat(results.first().sideMatched).isTrue()
    assertThat(results.first().confidence).isGreaterThan(results.last().confidence)
  }

  @Test
  fun `decideParkingMatch returns ambiguous for similarly plausible parallel streets`() {
    val context = TestContext()
    val southStreet =
      Geometry("LineString", listOf(listOf(-122.420, 37.775), listOf(-122.418, 37.775)))
    val northStreet =
      Geometry("LineString", listOf(listOf(-122.420, 37.77508), listOf(-122.418, 37.77508)))
    val southSpot =
      createSpot(
        id = "south",
        cnn = "south-cnn",
        geometry = southStreet,
        centerlineGeometry = southStreet,
      )
    val northSpot =
      createSpot(
        id = "north",
        cnn = "north-cnn",
        geometry = northStreet,
        centerlineGeometry = northStreet,
      )

    val decision =
      context.parkingManager.decideParkingMatch(
        Location(37.77504, -122.419),
        listOf(southSpot, northSpot),
      )

    assertThat(decision).isInstanceOf(ParkingManager.ParkingMatchDecision.Ambiguous::class.java)
  }

  @Test
  fun `processParkingEvent sends confirmation notification for ambiguous match`() = runTest {
    val context = TestContext()
    context.locationRepository.locationResult = Result.success(Location(37.77504, -122.419))

    val southStreet =
      Geometry("LineString", listOf(listOf(-122.420, 37.775), listOf(-122.418, 37.775)))
    val northStreet =
      Geometry("LineString", listOf(listOf(-122.420, 37.77508), listOf(-122.418, 37.77508)))
    context.parkingRepository.setSpots(
      listOf(
        createSpot(
          id = "south",
          cnn = "south-cnn",
          geometry = southStreet,
          centerlineGeometry = southStreet,
        ),
        createSpot(
          id = "north",
          cnn = "north-cnn",
          geometry = northStreet,
          centerlineGeometry = northStreet,
        ),
      )
    )

    context.parkingManager.processParkingEvent()

    val notification = context.notificationManager.lastParkingMatchConfirmationNotification
    assertThat(notification).isNotNull()
    assertThat(notification?.first?.map { it.spotId }).containsExactly("south", "north")
    assertThat(context.preferencesRepository.parkedLocation.value).isNull()
    assertThat(context.notificationManager.parkingMatchFailureNotificationSent).isFalse()
  }

  @Test
  fun `decideParkingMatch asks for confirmation when main street is close at intersection`() {
    val context = TestContext()
    val nineteenthCenterline =
      Geometry("LineString", listOf(listOf(-122.420, 37.76025), listOf(-122.418, 37.76025)))
    val missionCenterline =
      Geometry("LineString", listOf(listOf(-122.4192, 37.761), listOf(-122.4192, 37.7595)))
    val nineteenthSpot =
      createSpot(
          id = "19th-right",
          cnn = "19th-cnn",
          side = StreetSide.RIGHT,
          geometry =
            Geometry("LineString", listOf(listOf(-122.420, 37.76029), listOf(-122.418, 37.76029))),
          centerlineGeometry = nineteenthCenterline,
        )
        .copy(streetName = "19th St", blockLimits = "3400-3426")
    val missionSpot =
      createSpot(
          id = "mission-left",
          cnn = "mission-cnn",
          side = StreetSide.LEFT,
          geometry =
            Geometry("LineString", listOf(listOf(-122.41915, 37.761), listOf(-122.41915, 37.7595))),
          centerlineGeometry = missionCenterline,
        )
        .copy(streetName = "Mission St", blockLimits = "2201-2299")

    val decision =
      context.parkingManager.decideParkingMatch(
        Location(
          latitude = 37.76028,
          longitude = -122.4192,
          horizontalAccuracyMeters = 10.0,
          bearingDegrees = 0.0,
        ),
        listOf(nineteenthSpot, missionSpot),
      )

    assertThat(decision).isInstanceOf(ParkingManager.ParkingMatchDecision.Ambiguous::class.java)
  }

  @Test
  fun `ambiguous match notification candidates include street block side and action label`() =
    runTest {
      val context = TestContext()
      context.locationRepository.locationResult =
        Result.success(Location(37.77504, -122.419, horizontalAccuracyMeters = 10.0))

      val southStreet =
        Geometry("LineString", listOf(listOf(-122.420, 37.775), listOf(-122.418, 37.775)))
      val northStreet =
        Geometry("LineString", listOf(listOf(-122.420, 37.77508), listOf(-122.418, 37.77508)))
      context.parkingRepository.setSpots(
        listOf(
          createSpot(
              id = "south",
              cnn = "south-cnn",
              side = StreetSide.RIGHT,
              geometry = southStreet,
              centerlineGeometry = southStreet,
            )
            .copy(streetName = "Brannan St", blockLimits = "1-99"),
          createSpot(
              id = "north",
              cnn = "north-cnn",
              side = StreetSide.LEFT,
              geometry = northStreet,
              centerlineGeometry = northStreet,
            )
            .copy(streetName = "Brannan St", blockLimits = "100-198"),
        )
      )

      context.parkingManager.processParkingEvent()

      val candidates =
        checkNotNull(context.notificationManager.lastParkingMatchConfirmationNotification).first
      assertThat(candidates.map { it.subtitle }).contains("1-99 · RIGHT · 4m away")
      assertThat(candidates.map { it.actionLabel }).contains("Brannan R 1")
    }

  @Test
  fun `findMatchingSpot returns single side when only one exists for CNN`() {
    val context = TestContext()
    val (leftSpot, _) = narrowStreetSpots()

    // Only LEFT side exists. User is on the right side, but we should still return the only
    // available spot.
    val userLocation = Location(37.77497, -122.419)

    val result = context.parkingManager.findMatchingSpot(userLocation, listOf(leftSpot))

    assertThat(result?.objectId).isEqualTo("left")
  }

  @Test
  fun `findMatchingSpot picks closest CNN when multiple streets are nearby`() {
    val context = TestContext()

    // Street A at lat 37.775
    val streetACenterline =
      Geometry("LineString", listOf(listOf(-122.420, 37.775), listOf(-122.418, 37.775)))
    val streetALeft =
      createSpot(
        id = "A-left",
        cnn = "100",
        side = StreetSide.LEFT,
        geometry =
          Geometry("LineString", listOf(listOf(-122.420, 37.77504), listOf(-122.418, 37.77504))),
        centerlineGeometry = streetACenterline,
      )

    // Street B at lat 37.776 (one block north, ~111m away)
    val streetBCenterline =
      Geometry("LineString", listOf(listOf(-122.420, 37.776), listOf(-122.418, 37.776)))
    val streetBLeft =
      createSpot(
        id = "B-left",
        cnn = "200",
        side = StreetSide.LEFT,
        geometry =
          Geometry("LineString", listOf(listOf(-122.420, 37.77604), listOf(-122.418, 37.77604))),
        centerlineGeometry = streetBCenterline,
      )

    // User is near street A
    val userLocation = Location(37.77503, -122.419)

    val result =
      context.parkingManager.findMatchingSpot(userLocation, listOf(streetALeft, streetBLeft))

    assertThat(result?.objectId).isEqualTo("A-left")
  }

  @Test
  fun `findMatchingSpot falls back to curbside distance for spots without centerline`() {
    val context = TestContext()

    // Regulation-only spot with no centerline (e.g., meter_12345)
    val orphanSpot = createSpot(id = "orphan", lat = 37.775, lng = -122.419, cnn = "orphan")

    // User is ~4m away
    val userLocation = Location(37.77504, -122.419)

    val result = context.parkingManager.findMatchingSpot(userLocation, listOf(orphanSpot))

    assertThat(result?.objectId).isEqualTo("orphan")
  }

  @Test
  fun `findMatchingSpot returns null when all spots are too far`() {
    val context = TestContext()
    val (leftSpot, rightSpot) = narrowStreetSpots()

    // User is 50m away
    val userLocation = Location(37.776, -122.419)

    val result = context.parkingManager.findMatchingSpot(userLocation, listOf(leftSpot, rightSpot))

    assertThat(result).isNull()
  }

  @Test
  fun `findMatchingSpot prefers centerline match over curbside fallback`() {
    val context = TestContext()
    val (leftSpot, rightSpot) = narrowStreetSpots()

    // Also add an orphan spot that happens to be slightly closer by curbside distance
    val orphanSpot =
      createSpot(
        id = "orphan",
        cnn = "orphan_cnn",
        geometry =
          Geometry("LineString", listOf(listOf(-122.419, 37.77502), listOf(-122.4189, 37.77502))),
      )

    val userLocation = Location(37.77503, -122.419)

    val result =
      context.parkingManager.findMatchingSpot(userLocation, listOf(leftSpot, rightSpot, orphanSpot))

    // Should pick left via centerline+cross-product, not the orphan via curbside distance
    assertThat(result?.objectId).isEqualTo("left")
  }
}
