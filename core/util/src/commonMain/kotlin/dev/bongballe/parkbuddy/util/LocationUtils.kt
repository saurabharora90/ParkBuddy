package dev.bongballe.parkbuddy.util

import dev.bongballe.parkbuddy.model.Geometry
import dev.bongballe.parkbuddy.model.StreetSide
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sqrt

object LocationUtils {
  private const val EARTH_RADIUS = 6371000.0

  fun calculateDistanceToPolyline(latitude: Double, longitude: Double, geometry: Geometry): Double {
    val points = geometry.coordinates
    if (points.isEmpty()) return Double.MAX_VALUE

    var minDistance = Double.MAX_VALUE
    for (i in 0 until points.size - 1) {
      val p1 = points[i]
      val p2 = points[i + 1]
      if (p1.size < 2 || p2.size < 2) continue
      val dist = distanceToSegment(latitude, longitude, p1[1], p1[0], p2[1], p2[0])
      if (dist < minDistance) {
        minDistance = dist
      }
    }
    return minDistance
  }

  /**
   * Determine which side of the street centerline the point is on.
   *
   * Projects the point onto the closest segment of the polyline, then uses the cross product of
   * that segment's direction vector with the point-to-segment vector. This is accurate even on
   * curved streets because it uses the local tangent at the closest point rather than a single
   * first-to-last vector.
   *
   * centerline direction ──► ╲ ╲ cross > 0 → LEFT ╲ ─────────●──────────── centerline ╱ ╱ cross < 0
   * → RIGHT ╱
   */
  fun determineSide(latitude: Double, longitude: Double, lineGeometry: Geometry): StreetSide {
    val coords = lineGeometry.coordinates
    if (coords.size < 2) return StreetSide.RIGHT

    var bestSegIdx = 0
    var bestDist = Double.MAX_VALUE

    for (i in 0 until coords.size - 1) {
      val a = coords[i]
      val b = coords[i + 1]
      if (a.size < 2 || b.size < 2) continue
      val dist = distanceToSegment(latitude, longitude, a[1], a[0], b[1], b[0])
      if (dist < bestDist) {
        bestDist = dist
        bestSegIdx = i
      }
    }

    val p1 = coords[bestSegIdx]
    val p2 = coords[bestSegIdx + 1]
    if (p1.size < 2 || p2.size < 2) return StreetSide.RIGHT

    val lngFactor = cos(toRadians((p1[1] + p2[1]) / 2.0))
    val dx = (p2[0] - p1[0]) * lngFactor
    val dy = p2[1] - p1[1]
    val px = (longitude - p1[0]) * lngFactor
    val py = latitude - p1[1]

    val cross = dx * py - dy * px
    return if (cross > 0) StreetSide.LEFT else StreetSide.RIGHT
  }

  /**
   * Returns the absolute bearing delta between the user's heading and the closest polyline segment.
   *
   * Street centerline direction is treated as reversible: driving east and west on the same street
   * both count as aligned. A result near 0 means the heading follows the street; near 90 means it
   * is probably a cross-street or stale heading.
   */
  fun bearingDeltaToPolyline(
    latitude: Double,
    longitude: Double,
    bearingDegrees: Double,
    geometry: Geometry,
  ): Double? {
    val coords = geometry.coordinates
    if (coords.size < 2) return null

    var bestSegIdx = 0
    var bestDist = Double.MAX_VALUE

    for (i in 0 until coords.size - 1) {
      val a = coords[i]
      val b = coords[i + 1]
      if (a.size < 2 || b.size < 2) continue
      val dist = distanceToSegment(latitude, longitude, a[1], a[0], b[1], b[0])
      if (dist < bestDist) {
        bestDist = dist
        bestSegIdx = i
      }
    }

    val p1 = coords[bestSegIdx]
    val p2 = coords[bestSegIdx + 1]
    if (p1.size < 2 || p2.size < 2) return null

    val meanLat = toRadians((p1[1] + p2[1]) / 2.0)
    val dx = (p2[0] - p1[0]) * cos(meanLat)
    val dy = p2[1] - p1[1]
    if (dx == 0.0 && dy == 0.0) return null

    val segmentBearing = normalizeDegrees(atan2(dx, dy) * 180.0 / PI)
    val directionalDelta = abs(normalizeDegrees(bearingDegrees - segmentBearing + 180.0) - 180.0)
    return minOf(directionalDelta, 180.0 - directionalDelta)
  }

  /**
   * Returns the reversible bearing delta between two polylines.
   *
   * A result near 0 means the polylines run in the same street direction, even if one is digitized
   * opposite the other. A result near 90 means the candidate is likely a cross street.
   */
  fun polylineBearingDelta(first: Geometry, second: Geometry): Double? {
    val firstVector = directionVector(first) ?: return null
    val secondVector = directionVector(second) ?: return null
    val dot = firstVector.first * secondVector.first + firstVector.second * secondVector.second
    val firstLen =
      sqrt(firstVector.first * firstVector.first + firstVector.second * firstVector.second)
    val secondLen =
      sqrt(secondVector.first * secondVector.first + secondVector.second * secondVector.second)
    if (firstLen == 0.0 || secondLen == 0.0) return null

    val cosine = (abs(dot) / (firstLen * secondLen)).coerceIn(-1.0, 1.0)
    return acos(cosine) * 180.0 / PI
  }

  private fun distanceToSegment(
    lat: Double,
    lng: Double,
    lat1: Double,
    lng1: Double,
    lat2: Double,
    lng2: Double,
  ): Double {
    val rLat1 = toRadians(lat1)
    val rLat2 = toRadians(lat2)
    val rLat = toRadians(lat)

    val dx = (toRadians(lng2) - toRadians(lng1)) * cos((rLat1 + rLat2) / 2)
    val dy = toRadians(lat2) - rLat1
    val x = (toRadians(lng) - toRadians(lng1)) * cos((rLat1 + rLat) / 2)
    val y = toRadians(lat) - rLat1

    val dot = x * dx + y * dy
    val lenSq = dx * dx + dy * dy
    val param = if (lenSq != 0.0) dot / lenSq else -1.0

    val xx: Double
    val yy: Double
    if (param < 0) {
      xx = 0.0
      yy = 0.0
    } else if (param > 1) {
      xx = dx
      yy = dy
    } else {
      xx = dx * param
      yy = dy * param
    }

    val diffX = x - xx
    val diffY = y - yy
    return sqrt(diffX * diffX + diffY * diffY) * EARTH_RADIUS
  }

  private fun directionVector(geometry: Geometry): Pair<Double, Double>? {
    val pts = geometry.coordinates
    if (pts.size < 2) return null

    var dxTotal = 0.0
    var dyTotal = 0.0
    for (i in 0 until pts.size - 1) {
      val a = pts[i]
      val b = pts[i + 1]
      if (a.size < 2 || b.size < 2) continue
      val meanLat = (toRadians(a[1]) + toRadians(b[1])) / 2
      dxTotal += (b[0] - a[0]) * cos(meanLat)
      dyTotal += b[1] - a[1]
    }

    return if (dxTotal == 0.0 && dyTotal == 0.0) null else dxTotal to dyTotal
  }

  fun polylineLength(geometry: Geometry): Double {
    val pts = geometry.coordinates
    var total = 0.0
    for (i in 0 until pts.size - 1) {
      val a = pts[i]
      val b = pts[i + 1]
      if (a.size < 2 || b.size < 2) continue
      val dLat = toRadians(b[1]) - toRadians(a[1])
      val dLng = (toRadians(b[0]) - toRadians(a[0])) * cos((toRadians(a[1]) + toRadians(b[1])) / 2)
      total += sqrt(dLat * dLat + dLng * dLng) * EARTH_RADIUS
    }
    return total
  }

  private fun normalizeDegrees(value: Double): Double {
    val normalized = value % 360.0
    return if (normalized < 0) normalized + 360.0 else normalized
  }
}
