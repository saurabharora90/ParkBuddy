package dev.bongballe.parkbuddy.data.sf.repository

import co.touchlab.kermit.Logger
import dev.bongballe.parkbuddy.DispatcherType
import dev.bongballe.parkbuddy.data.io.DataFileReader
import dev.bongballe.parkbuddy.data.repository.ParkingRepository
import dev.bongballe.parkbuddy.data.repository.utils.TimelineResolver
import dev.bongballe.parkbuddy.data.sf.BlockfaceRateParser
import dev.bongballe.parkbuddy.data.sf.CoordinateMatcher
import dev.bongballe.parkbuddy.data.sf.DayParser
import dev.bongballe.parkbuddy.data.sf.SegmentGeometry
import dev.bongballe.parkbuddy.data.sf.TimeParser
import dev.bongballe.parkbuddy.data.sf.database.ParkingDao
import dev.bongballe.parkbuddy.data.sf.database.entity.ParkingSpotEntity
import dev.bongballe.parkbuddy.data.sf.database.entity.SweepingScheduleEntity
import dev.bongballe.parkbuddy.data.sf.database.entity.UserPreferencesEntity
import dev.bongballe.parkbuddy.data.sf.database.model.PopulatedParkingSpot
import dev.bongballe.parkbuddy.data.sf.io.SfDataFiles
import dev.bongballe.parkbuddy.data.sf.model.MeterPolicyResponse
import dev.bongballe.parkbuddy.data.sf.model.MeterScheduleResponse
import dev.bongballe.parkbuddy.data.sf.model.ParkingRegulation
import dev.bongballe.parkbuddy.data.sf.model.StreetCenterlineResponse
import dev.bongballe.parkbuddy.data.sf.model.arcgis.ArcGisBlockfaceAttrs
import dev.bongballe.parkbuddy.data.sf.model.arcgis.ArcGisBlockfaceRateAttrs
import dev.bongballe.parkbuddy.data.sf.model.arcgis.ArcGisCleaningAttrs
import dev.bongballe.parkbuddy.data.sf.model.arcgis.ArcGisFeature
import dev.bongballe.parkbuddy.data.sf.model.arcgis.ArcGisFeatureResponse
import dev.bongballe.parkbuddy.data.sf.model.arcgis.ArcGisMeterAttrs
import dev.bongballe.parkbuddy.data.sf.model.arcgis.ArcGisRegulationAttrs
import dev.bongballe.parkbuddy.data.sf.model.arcgis.toLineGeometry
import dev.bongballe.parkbuddy.data.sf.model.toParkingRegulation
import dev.bongballe.parkbuddy.data.sf.model.toStreetSide
import dev.bongballe.parkbuddy.data.sf.network.SfOpenDataApi
import dev.bongballe.parkbuddy.data.sf.network.SfmtaArcGisApi
import dev.bongballe.parkbuddy.data.sf.network.fetchAllArcGis
import dev.bongballe.parkbuddy.model.Geometry
import dev.bongballe.parkbuddy.model.IntervalSource
import dev.bongballe.parkbuddy.model.IntervalType
import dev.bongballe.parkbuddy.model.ParkingInterval
import dev.bongballe.parkbuddy.model.ParkingSpot
import dev.bongballe.parkbuddy.model.ProhibitionReason
import dev.bongballe.parkbuddy.model.StreetSide
import dev.bongballe.parkbuddy.model.SweepingSchedule
import dev.bongballe.parkbuddy.model.Weekday
import dev.bongballe.parkbuddy.qualifier.WithDispatcherType
import dev.bongballe.parkbuddy.util.LocationUtils
import dev.bongballe.parkbuddy.util.toRadians
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlin.math.cos
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalTime
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.okio.decodeFromBufferedSource

@OptIn(ExperimentalSerializationApi::class)
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class ParkingRepositoryImpl(
  private val dao: ParkingDao,
  private val arcGis: SfmtaArcGisApi,
  private val socrata: SfOpenDataApi,
  private val fileReader: DataFileReader,
  private val json: Json,
  @WithDispatcherType(DispatcherType.IO) private val ioDispatcher: CoroutineDispatcher,
) : ParkingRepository {

  private data class UnifiedSegmentContext(
    val cnn: String,
    val side: StreetSide,
    var centerline: Geometry? = null,
    var curbsideGeometry: Geometry? = null,
    var streetName: String? = null,
    var blockLimits: String? = null,
    var neighborhood: String? = null,
    var regulation: ParkingRegulation? = null,
    val rppAreas: MutableSet<String> = mutableSetOf(),
    val candidateIntervals: MutableList<ParkingInterval> = mutableListOf(),
    val sweepingSchedules: MutableList<ArcGisFeature<ArcGisCleaningAttrs>> = mutableListOf(),
    val meterPolicies: MutableList<MeterPolicyResponse> = mutableListOf(),
    val meterSchedules: MutableList<MeterScheduleResponse> = mutableListOf(),
    val meterEvidence: MutableList<MeterEvidence> = mutableListOf(),
  )

  companion object {
    private val log = Logger.withTag("ParkingRepository")
    private const val MATCHING_THRESHOLD_METERS = 20.0
    private const val REGULATION_ALIGNMENT_THRESHOLD_DEGREES = 35.0
    private const val MIN_METER_SPLIT_ADDRESS_GAP = 10
    private const val API_BATCH_LIMIT = 5000
    private val RPP_EXCEPTION_REGEX = Regex("Except Area ([A-Z])", RegexOption.IGNORE_CASE)
    private val FALLBACK_METER_FLAGS = setOf("M", "T")
  }

  override suspend fun hasSpots(): Boolean = dao.getSpotCount() > 0

  override fun getAllSpots(): Flow<List<ParkingSpot>> =
    dao.getAllSpots().map { it.map { e -> e.toDomainModel() } }

  override fun getSpotsByZone(zone: String): Flow<List<ParkingSpot>> =
    dao.getSpotsByZone(zone).map { it.map { e -> e.toDomainModel() } }

  override fun countSpotsByZone(zone: String): Flow<Int> = dao.countSpotsByZone(zone)

  override fun getAllPermitZones(): Flow<List<String>> =
    dao.getAllRppZonesInternal().map {
      it.flatMap { s -> s.split(",") }.filter { s -> s.isNotBlank() }.distinct().sorted()
    }

  override fun getUserPermitZone(): Flow<String?> = dao.getUserPreferences().map { it?.rppZone }

  override suspend fun setUserPermitZone(zone: String?) {
    val existing = dao.getUserPreferences().first() ?: UserPreferencesEntity(1, null)
    dao.upsertUserPreferences(existing.copy(rppZone = zone))
  }

  private data class ProcessingResult(
    val spots: List<ParkingSpotEntity>,
    val sweepingSchedules: List<SweepingScheduleEntity>,
    val hasParkingData: Boolean,
  )

  private data class ExclusionKey(val cnn: String, val side: StreetSide?)

  // ── Internal pipeline: read downloaded JSON files and rebuild DB ──

  internal suspend fun readFilesAndBuildDb(): Boolean = coroutineScope {
    withContext(ioDispatcher) {
      log.d { "readFilesAndBuildDb: reading local data files" }

      val centerlinesD = async {
        readSocrataFile<StreetCenterlineResponse>(SfDataFiles.CENTERLINES)
      }
      val cleaningD = async { readArcGisFile<ArcGisCleaningAttrs>(SfDataFiles.CLEANING) }
      val blockfacesD = async { readArcGisFile<ArcGisBlockfaceAttrs>(SfDataFiles.BLOCKFACES) }
      val metersD = async { readArcGisFile<ArcGisMeterAttrs>(SfDataFiles.METERS) }
      val regsTimedD = async {
        readArcGisFile<ArcGisRegulationAttrs>(SfDataFiles.REGULATIONS_TIMED)
      }
      val regsOtherD = async {
        readArcGisFile<ArcGisRegulationAttrs>(SfDataFiles.REGULATIONS_OTHER)
      }
      val ratesD = async { readArcGisFile<ArcGisBlockfaceRateAttrs>(SfDataFiles.BLOCKFACE_RATES) }
      val policiesD = async { readSocrataFile<MeterPolicyResponse>(SfDataFiles.METER_POLICIES) }
      val schedulesD = async { readSocrataFile<MeterScheduleResponse>(SfDataFiles.METER_SCHEDULES) }
      val exclusionsD = async { readExclusions() }

      val centerlines = centerlinesD.await()
      val cleaning = cleaningD.await()
      val blockfaces = blockfacesD.await()
      val meters = metersD.await()
      val regsTimed = regsTimedD.await()
      val regsOther = regsOtherD.await()
      val rates = ratesD.await()
      val policies = policiesD.await()
      val schedules = schedulesD.await()
      val exclusions = exclusionsD.await()
      log.d {
        "readFilesAndBuildDb: centerlines=${centerlines.size}, cleaning=${cleaning.size}, " +
          "blockfaces=${blockfaces.size}, meters=${meters.size}, " +
          "regsTimed=${regsTimed.size}, regsOther=${regsOther.size}, " +
          "rates=${rates.size}, policies=${policies.size}, schedules=${schedules.size}, " +
          "exclusions=${exclusions.size}"
      }

      buildDbFromData(
        centerlines,
        cleaning,
        blockfaces,
        meters,
        regsTimed,
        regsOther,
        rates,
        policies,
        schedules,
        exclusions,
      )
    }
  }

  override suspend fun refreshData(): Boolean = coroutineScope {
    log.d { "refreshData: downloading from network" }

    // Download all sources in parallel and write each to disk as it completes.
    val centerlinesDeferred = async {
      downloadAndSaveSocrata(SfDataFiles.CENTERLINES) { l, o -> socrata.getStreetCenterlines(l, o) }
    }
    val cleaningDeferred = async {
      downloadAndSaveArcGis(SfDataFiles.CLEANING) { o, l -> arcGis.getStreetCleaning(o, l) }
    }
    val blockfacesDeferred = async {
      downloadAndSaveArcGis(SfDataFiles.BLOCKFACES) { o, l -> arcGis.getMeteredBlockfaces(o, l) }
    }
    val metersDeferred = async {
      downloadAndSaveArcGis(SfDataFiles.METERS) { o, l -> arcGis.getMeters(o, l) }
    }
    val regsTimedDeferred = async {
      downloadAndSaveArcGis(SfDataFiles.REGULATIONS_TIMED) { o, l ->
        arcGis.getTimeLimitedRegulations(o, l)
      }
    }
    val regsOtherDeferred = async {
      downloadAndSaveArcGis(SfDataFiles.REGULATIONS_OTHER) { o, l ->
        arcGis.getOtherRegulations(o, l)
      }
    }
    val ratesDeferred = async {
      downloadAndSaveArcGis(SfDataFiles.BLOCKFACE_RATES) { o, l -> arcGis.getBlockfaceRates(o, l) }
    }
    val policiesDeferred = async {
      downloadAndSaveSocrata(SfDataFiles.METER_POLICIES) { l, o -> socrata.getMeterPolicies(l, o) }
    }
    val schedulesDeferred = async {
      downloadAndSaveSocrata(SfDataFiles.METER_SCHEDULES) { l, o ->
        socrata.getMeterSchedules(l, o)
      }
    }
    // Await all downloads
    val centerlinesOk = centerlinesDeferred.await()
    val cleaningOk = cleaningDeferred.await()
    val blockfacesOk = blockfacesDeferred.await()
    val metersOk = metersDeferred.await()
    val regsTimedOk = regsTimedDeferred.await()
    val regsOtherOk = regsOtherDeferred.await()
    val ratesOk = ratesDeferred.await()
    val policiesOk = policiesDeferred.await()
    val schedulesOk = schedulesDeferred.await()

    if (!cleaningOk || !blockfacesOk || !metersOk) {
      log.w { "refreshData: critical download failed, aborting" }
      return@coroutineScope false
    }
    if (!centerlinesOk || !regsTimedOk || !regsOtherOk || !ratesOk || !policiesOk || !schedulesOk) {
      log.w { "refreshData: some downloads failed, proceeding with available data" }
    }

    log.d { "refreshData: downloads complete, building DB from local files" }
    val success = readFilesAndBuildDb()
    if (success) {
      fileReader.deleteAll()
      log.d { "refreshData: cleaned up temporary data files" }
    }
    success
  }

  // ── Local file reading ──

  private suspend inline fun <reified T> readArcGisFile(fileName: String): List<ArcGisFeature<T>> {
    val source = fileReader.read(fileName)
    return try {
      json.decodeFromBufferedSource<ArcGisFeatureResponse<T>>(source).features
    } finally {
      source.close()
    }
  }

  private suspend inline fun <reified T> readSocrataFile(fileName: String): List<T> {
    val source = fileReader.read(fileName)
    return try {
      json.decodeFromBufferedSource<List<T>>(source)
    } finally {
      source.close()
    }
  }

  private suspend fun readExclusions(): Set<ExclusionKey> {
    val source =
      try {
        fileReader.read(SfDataFiles.EXCLUSIONS)
      } catch (_: IllegalStateException) {
        return emptySet()
      } catch (_: kotlinx.io.IOException) {
        return emptySet()
      }
    return try {
      json.decodeFromBufferedSource<List<ExclusionEntry>>(source).mapTo(mutableSetOf()) {
        ExclusionKey(it.cnn, it.side?.toExclusionSide())
      }
    } finally {
      source.close()
    }
  }

  // ── Network download + save to disk ──

  private suspend inline fun <reified T> downloadAndSaveArcGis(
    fileName: String,
    crossinline fetch: suspend (offset: Int, limit: Int) -> ArcGisFeatureResponse<T>,
  ): Boolean {
    return try {
      val features = fetchAllArcGis { o, l -> fetch(o, l) }
      val response = ArcGisFeatureResponse(features, exceededTransferLimit = false)
      fileReader.write(fileName, json.encodeToString(response))
      log.d { "downloadAndSaveArcGis: $fileName -> ${features.size} features" }
      true
    } catch (e: kotlinx.io.IOException) {
      log.w(e) { "downloadAndSaveArcGis: failed for $fileName" }
      false
    }
  }

  private suspend inline fun <reified T> downloadAndSaveSocrata(
    fileName: String,
    crossinline fetch: suspend (limit: Int, offset: Int) -> List<T>,
  ): Boolean {
    return try {
      val all = fetchAllSocrata { l, o -> fetch(l, o) }
      fileReader.write(fileName, json.encodeToString(all))
      log.d { "downloadAndSaveSocrata: $fileName -> ${all.size} records" }
      true
    } catch (e: kotlinx.io.IOException) {
      log.w(e) { "downloadAndSaveSocrata: failed for $fileName" }
      false
    }
  }

  private data class BlockfaceInfo(
    val geometry: Geometry,
    val streetName: String,
    val side: StreetSide?,
    val addrRange: String?,
  )

  private data class MeterEvidence(val address: Int, val latitude: Double?, val longitude: Double?)

  private data class AddressRange(val from: Int, val to: Int) {
    val low: Int = minOf(from, to)
    val high: Int = maxOf(from, to)

    fun contains(address: Int): Boolean = address in low..high

    fun display(from: Int = low, to: Int = high): String = "$from-$to"
  }

  private data class MeterSplit(
    val openRange: String,
    val meteredRange: String,
    val openGeometry: Geometry,
    val meteredGeometry: Geometry,
  )

  private suspend fun buildDbFromData(
    centerlines: List<StreetCenterlineResponse>,
    cleaningFeatures: List<ArcGisFeature<ArcGisCleaningAttrs>>,
    blockfaceFeatures: List<ArcGisFeature<ArcGisBlockfaceAttrs>>,
    meterFeatures: List<ArcGisFeature<ArcGisMeterAttrs>>,
    timeLimitedRegs: List<ArcGisFeature<ArcGisRegulationAttrs>>,
    otherRegs: List<ArcGisFeature<ArcGisRegulationAttrs>>,
    blockfaceRateFeatures: List<ArcGisFeature<ArcGisBlockfaceRateAttrs>>,
    allMeterPolicies: List<MeterPolicyResponse>,
    allMeterSchedules: List<MeterScheduleResponse>,
    exclusionKeys: Set<ExclusionKey> = emptySet(),
  ): Boolean {
    val result =
      withContext(ioDispatcher) {
        val unifiedContexts = mutableMapOf<Pair<String, StreetSide>, UnifiedSegmentContext>()

        // ── Build geometry backbone from street centerlines (authoritative) ──
        // Classcode 1 = freeways, 6 = ramps. Exclude from the backbone so regulations
        // and meters near highway overpasses can't spatially match onto freeway CNNs.
        val nonParkableClasscodes = setOf("1", "6")
        val geometrySources = mutableListOf<SegmentGeometry>()
        for (cl in centerlines) {
          if (cl.cnn.isBlank()) continue
          if (cl.classcode in nonParkableClasscodes) continue
          val geom = cl.line ?: continue
          if (geom.coordinates.size < 2) continue
          geometrySources.add(
            SegmentGeometry(
              cnn = cl.cnn,
              geometry = geom,
              streetName = cl.streetname,
              neighborhood = cl.nhood,
            )
          )
        }

        // ── Index sweeping data (scheduling only, geometry comes from centerlines) ──
        val cleaningByCnnSide =
          mutableMapOf<String, MutableList<ArcGisFeature<ArcGisCleaningAttrs>>>()

        for (f in cleaningFeatures) {
          val cnn = f.attributes.cnn ?: continue
          val sideStr = f.attributes.cnnRightLeft ?: continue
          cleaningByCnnSide.getOrPut("$cnn:$sideStr") { mutableListOf() }.add(f)
        }

        // ── Index blockface geometry ──
        val blockfaceIndex = mutableMapOf<Long, BlockfaceInfo>()
        for (f in blockfaceFeatures) {
          val bfId = f.attributes.blockfaceId?.toLong() ?: continue
          val geom = f.geometry?.toLineGeometry() ?: continue
          val from = f.attributes.fromAddrNo?.toInt()
          val to = f.attributes.toAddrNo?.toInt()
          val side =
            when (f.attributes.strSegOrientation?.uppercase()) {
              "L" -> StreetSide.LEFT
              "R" -> StreetSide.RIGHT
              else -> null
            }
          blockfaceIndex[bfId] =
            BlockfaceInfo(
              geom,
              f.attributes.streetName.orEmpty(),
              side,
              if (from != null && to != null) "$from-$to" else null,
            )
        }

        // ── Build meter bridges ──
        val filteredMeters = meterFeatures.filter { m ->
          m.attributes.activeMeterFlag != "U" && m.attributes.activeMeterFlag != "L"
        }
        val blockfaceToCnn = mutableMapOf<Long, String>()
        for (m in filteredMeters) {
          val bfId = m.attributes.blockfaceId?.toLong() ?: continue
          val cnn = m.attributes.cnn ?: continue
          blockfaceToCnn.getOrPut(bfId) { cnn }
        }

        val matcher = CoordinateMatcher(geometrySources)

        // ── Seed sweeping contexts from cleaning data ──
        for ((cnnSide, features) in cleaningByCnnSide) {
          val colonIdx = cnnSide.lastIndexOf(':')
          val cnn = cnnSide.substring(0, colonIdx)
          val sideStr = cnnSide.substring(colonIdx + 1)
          val side = sideStr.toStreetSide()
          val ctx = unifiedContexts.getOrPut(cnn to side) { UnifiedSegmentContext(cnn, side) }
          ctx.sweepingSchedules.addAll(features)
          if (ctx.centerline == null) {
            ctx.centerline = matcher.getGeometryByCnn(cnn)
            val first = features.first().attributes
            ctx.streetName = first.corridor ?: first.streetName
          }
          if (ctx.blockLimits == null) {
            val a = features.first().attributes
            val (from, to) =
              if (side == StreetSide.LEFT) a.leftFromAddr to a.leftToAddr
              else a.rightFromAddr to a.rightToAddr
            if (from != null && to != null) ctx.blockLimits = "$from-$to"
          }
        }

        // ── Index meter schedules ──
        val meterPoliciesByPostId = mutableMapOf<String, MutableList<MeterPolicyResponse>>()
        for (p in allMeterPolicies) {
          if (p.postId.isBlank()) continue
          meterPoliciesByPostId.getOrPut(p.postId) { mutableListOf() }.add(p)
        }

        val meterSchedulesByPostId = mutableMapOf<String, MutableList<MeterScheduleResponse>>()
        for (s in allMeterSchedules) {
          val pid = s.postId ?: continue
          if (pid in meterPoliciesByPostId) continue
          if (DayParser.parseMeterDays(s.daysApplied) == null) continue
          meterSchedulesByPostId.getOrPut(pid) { mutableListOf() }.add(s)
        }

        val blockfaceRatesByBfId = mutableMapOf<Long, ArcGisBlockfaceRateAttrs>()
        for (f in blockfaceRateFeatures) {
          val bfId = f.attributes.blockfaceId ?: continue
          blockfaceRatesByBfId[bfId] = f.attributes
        }

        // ── Merge meter data into existing contexts (or create new ones) ──
        //
        // A blockface can span multiple CNN segments. Spatially match each blockface
        // against the CNN backbone to find ALL overlapping CNNs, then merge meter data
        // into each one. This prevents sweeping-only CNN segments from appearing as
        // separate lines when they're physically covered by a metered blockface.
        val metersByBlockface =
          filteredMeters
            .mapNotNull { meter ->
              meter.attributes.blockfaceId?.let { bfId -> bfId.toLong() to meter }
            }
            .groupBy({ it.first }, { it.second })

        for ((bfId, meters) in metersByBlockface) {
          val bf = blockfaceIndex[bfId] ?: continue
          val bfSide = bf.side ?: StreetSide.RIGHT

          val explicitCnn = blockfaceToCnn[bfId]
          val spatialMatches =
            matcher
              .matchPolyline(bf.geometry, MATCHING_THRESHOLD_METERS)
              .filter { it.side == bfSide }
              .map { it.cnn }
          val addressMatchedMetersByCnn =
            findAddressMatchedMetersByCnn(unifiedContexts, meters, bfSide, bf.streetName)
          val addressMatchedCnns = addressMatchedMetersByCnn.keys
          val allCnns = buildSet {
            // Meter records often carry one STREET_SEG_CTRLN_ID even when the metered blockface
            // geometry spans multiple centerline CNNs. Treat it as a hint, then keep all
            // spatially-overlapping CNNs so schedules are not collapsed onto a single segment.
            if (explicitCnn != null) add(explicitCnn)
            addAll(spatialMatches)
            addAll(addressMatchedCnns)
          }

          val targetIds = if (allCnns.isNotEmpty()) allCnns else setOf("bf_$bfId")

          for (segId in targetIds) {
            val ctx =
              unifiedContexts.getOrPut(segId to bfSide) {
                UnifiedSegmentContext(segId, bfSide).apply {
                  streetName = bf.streetName.ifEmpty { meters.first().attributes.streetName }
                  centerline = matcher.getGeometryByCnn(segId)
                }
              }

            if (ctx.curbsideGeometry == null) ctx.curbsideGeometry = bf.geometry
            if (ctx.blockLimits == null) bf.addrRange?.let { ctx.blockLimits = it }
            ctx.regulation = ParkingRegulation.METERED

            if (ctx.sweepingSchedules.isEmpty()) {
              val sideStr = if (bfSide == StreetSide.LEFT) "L" else "R"
              cleaningByCnnSide["$segId:$sideStr"]?.let { ctx.sweepingSchedules.addAll(it) }
            }

            val contextMeters =
              filterMetersForContext(
                ctx,
                if (segId in addressMatchedCnns) checkNotNull(addressMatchedMetersByCnn[segId])
                else meters,
              )

            for (m in contextMeters) {
              val pid = m.attributes.postId ?: continue
              val policies = meterPoliciesByPostId[pid].orEmpty()
              val schedules = meterSchedulesByPostId[pid].orEmpty()
              var hasMeterEvidence = false
              if (policies.isNotEmpty()) {
                ctx.meterPolicies.addAll(policies)
                hasMeterEvidence = true
              }
              if (ctx.meterPolicies.isEmpty()) {
                if (schedules.isNotEmpty()) {
                  ctx.meterSchedules.addAll(schedules)
                  hasMeterEvidence = true
                }
              }
              if (hasMeterEvidence) {
                m.attributes.streetNum?.toInt()?.let { address ->
                  ctx.meterEvidence.add(
                    MeterEvidence(
                      address = address,
                      latitude = m.attributes.latitude ?: m.geometry?.y,
                      longitude = m.attributes.longitude ?: m.geometry?.x,
                    )
                  )
                }
              }
            }

            val hasFallbackMeterEvidence = contextMeters.any {
              it.attributes.activeMeterFlag in FALLBACK_METER_FLAGS
            }
            if (
              hasFallbackMeterEvidence &&
                ctx.meterPolicies.isEmpty() &&
                ctx.meterSchedules.isEmpty()
            ) {
              val rateAttrs = blockfaceRatesByBfId[bfId]
              val rateIntervals =
                BlockfaceRateParser.parse(rateAttrs?.rateSched, ctx.rppAreas.toList())
              ctx.candidateIntervals.addAll(rateIntervals)
            }
          }
        }

        // ── Spatial-match regulations against backbone ──
        val allRegulations = timeLimitedRegs + otherRegs
        for (f in allRegulations) {
          val attrs = f.attributes
          val poly = f.geometry?.toLineGeometry() ?: continue
          val regulation = attrs.regulation ?: continue

          val regType = regulation.toParkingRegulation()
          val isForbiddenReg =
            regType == ParkingRegulation.NO_PARKING || regType == ParkingRegulation.NO_STOPPING

          val rawOverlaps = matcher.matchPolyline(poly, MATCHING_THRESHOLD_METERS)
          var overlaps = rawOverlaps.filter { match ->
            val bearingDelta = LocationUtils.polylineBearingDelta(poly, match.geometry)
            bearingDelta == null || bearingDelta <= REGULATION_ALIGNMENT_THRESHOLD_DEGREES
          }

          if (rawOverlaps.isNotEmpty() && overlaps.isEmpty()) continue

          // Filter partial-block no-parking regulations per CNN. A driveway, hydrant, or bus
          // stop covers a small fraction of a block and should not make the whole block Forbidden.
          if (isForbiddenReg && attrs.lengthFt != null && attrs.lengthFt > 0) {
            val regLength = LocationUtils.polylineLength(poly)
            overlaps = overlaps.filter { match ->
              val blockLength = LocationUtils.polylineLength(match.geometry)
              blockLength <= 0 || (regLength / blockLength) >= 0.4
            }
          }

          val contexts =
            if (overlaps.isEmpty()) {
              val vCnn = "reg_${attrs.objectId}"
              val key = vCnn to StreetSide.RIGHT
              listOf(
                unifiedContexts.getOrPut(key) {
                  UnifiedSegmentContext(vCnn, StreetSide.RIGHT).apply {
                    curbsideGeometry = poly
                    val coord = poly.coordinates.firstOrNull()
                    if (coord != null && coord.size >= 2) {
                      matcher.findClosestSegment(coord[1], coord[0])?.let { closest ->
                        this.streetName = closest.streetName
                      } ?: run { this.streetName = "Unknown Street" }
                    } else {
                      this.streetName = "Unknown Street"
                    }
                  }
                }
              )
            } else {
              overlaps.map { match ->
                unifiedContexts.getOrPut(match.cnn to match.side) {
                  UnifiedSegmentContext(match.cnn, match.side).apply { centerline = match.geometry }
                }
              }
            }

          for (ctx in contexts) {
            if (ctx.curbsideGeometry == null) ctx.curbsideGeometry = poly

            val incoming = regulation.toParkingRegulation()
            val current = ctx.regulation
            if (current == null || incoming.rank() > current.rank()) ctx.regulation = incoming

            listOfNotNull(attrs.rppArea1, attrs.rppArea2, attrs.rppArea3)
              .filter { it.isNotBlank() && it != " " && it != "0" }
              .forEach { ctx.rppAreas.add(it.trim()) }
            attrs.exceptions?.let { e ->
              RPP_EXCEPTION_REGEX.findAll(e).forEach {
                ctx.rppAreas.add(it.groupValues[1].uppercase())
              }
            }

            attachSweepingIfMissing(ctx, cleaningByCnnSide)

            val limit = TimeParser.parseTimeLimitHours(attrs.hrLimit)
            val days = DayParser.parseRegulationDays(attrs.days)
            val start =
              TimeParser.parseRegulationTime(attrs.hrsBegin)
                ?: TimeParser.parseSimpleAmPm(attrs.fromTime)
                ?: continue
            val end =
              TimeParser.parseRegulationTime(attrs.hrsEnd)
                ?: TimeParser.parseSimpleAmPm(attrs.toTime)
                ?: continue
            val (normStart, normEnd) = TimeParser.normalizeWindow(start, end)

            val intervalType = regulationToIntervalType(incoming, limit) ?: continue
            ctx.candidateIntervals.add(
              ParkingInterval(
                type = intervalType,
                days = days,
                startTime = normStart,
                endTime = normEnd,
                exemptPermitZones = permitExemptZonesFor(intervalType, ctx.rppAreas.toList()),
                source = IntervalSource.REGULATION,
              )
            )
          }
        }

        // ── Apply CNN-based exclusions (no-parking overrides from exclusions.json) ──
        // Only apply to contexts that have no real regulation/meter data. If one side of a
        // CNN has meters and the other is sweeping-only, only the sweeping-only side gets excluded.
        for ((_, ctx) in unifiedContexts) {
          val isExcluded =
            ExclusionKey(ctx.cnn, null) in exclusionKeys ||
              ExclusionKey(ctx.cnn, ctx.side) in exclusionKeys
          if (!isExcluded) continue
          val hasRealData =
            ctx.candidateIntervals.isNotEmpty() ||
              ctx.meterPolicies.isNotEmpty() ||
              ctx.meterSchedules.isNotEmpty()
          if (hasRealData) continue
          ctx.candidateIntervals.add(
            ParkingInterval(
              type = IntervalType.Forbidden(ProhibitionReason.NO_PARKING),
              days = DayOfWeek.entries.toSet(),
              startTime = LocalTime(0, 0),
              endTime = LocalTime(23, 59),
              source = IntervalSource.REGULATION,
            )
          )
        }

        // ── Resolve timelines and build entities ──
        val spots = mutableListOf<ParkingSpotEntity>()
        val sweeping = mutableListOf<SweepingScheduleEntity>()

        for ((_, ctx) in unifiedContexts) {
          if (ctx.streetName.isNullOrEmpty()) {
            ctx.streetName = matcher.getStreetNameByCnn(ctx.cnn)
          }
          if (ctx.streetName == "Unknown Street") continue

          val hasAnyData =
            ctx.regulation != null ||
              ctx.meterPolicies.isNotEmpty() ||
              ctx.meterSchedules.isNotEmpty() ||
              ctx.candidateIntervals.isNotEmpty() ||
              ctx.sweepingSchedules.isNotEmpty()
          if (!hasAnyData) continue

          val hasRealData =
            ctx.candidateIntervals.isNotEmpty() ||
              ctx.meterPolicies.isNotEmpty() ||
              ctx.meterSchedules.isNotEmpty()
          if (!hasRealData && isZeroAddressRange(ctx.blockLimits)) continue

          val geom =
            when {
              ctx.centerline != null ->
                CoordinateMatcher.offsetGeometry(checkNotNull(ctx.centerline), ctx.side)

              ctx.curbsideGeometry != null -> ctx.curbsideGeometry
              else -> null
            } ?: continue

          val sId = "cnn_${ctx.cnn}_${ctx.side.name}"

          val meterIntervals =
            when {
              ctx.meterPolicies.isNotEmpty() ->
                parseMeterPoliciesToIntervals(ctx.meterPolicies, ctx.rppAreas.toList())

              ctx.meterSchedules.isNotEmpty() ->
                parseMeterSchedulesToIntervals(ctx.meterSchedules, ctx.rppAreas.toList())

              else -> emptyList()
            }

          // Retroactively apply RPP exemptions to candidate intervals that were created
          // before regulations ran (e.g., BlockfaceRateParser intervals from the meter merge).
          val rppList = ctx.rppAreas.toList()
          val candidatesWithRpp =
            ctx.candidateIntervals.map { interval ->
              if (interval.exemptPermitZones.isEmpty() && rppList.isNotEmpty()) {
                interval.copy(exemptPermitZones = permitExemptZonesFor(interval.type, rppList))
              } else {
                interval
              }
            }
          val allCandidates = candidatesWithRpp + meterIntervals
          val timeline = TimelineResolver.resolve(allCandidates)

          val realCnn =
            if (ctx.cnn.startsWith("bf_")) {
              val bfId = ctx.cnn.removePrefix("bf_").toLongOrNull()
              bfId?.let { blockfaceToCnn[it] } ?: ctx.cnn
            } else {
              ctx.cnn
            }

          val split = if (meterIntervals.isNotEmpty()) meterSplitForContext(ctx, geom) else null
          if (split == null) {
            addSweepingSchedules(sId, ctx.sweepingSchedules, sweeping)
            spots.add(
              ParkingSpotEntity(
                sId,
                geom,
                ctx.centerline,
                ctx.streetName?.toTitleCase(),
                ctx.blockLimits,
                ctx.neighborhood,
                ctx.rppAreas.toList().sorted(),
                hasRealData,
                timeline,
                realCnn,
                ctx.side,
              )
            )
          } else {
            val openId = "${sId}_${split.openRange.replace("-", "_")}"
            val meteredId = "${sId}_${split.meteredRange.replace("-", "_")}"
            addSweepingSchedules(openId, ctx.sweepingSchedules, sweeping)
            addSweepingSchedules(meteredId, ctx.sweepingSchedules, sweeping)
            spots.add(
              ParkingSpotEntity(
                openId,
                split.openGeometry,
                ctx.centerline,
                ctx.streetName?.toTitleCase(),
                split.openRange,
                ctx.neighborhood,
                ctx.rppAreas.toList().sorted(),
                candidatesWithRpp.isNotEmpty(),
                TimelineResolver.resolve(candidatesWithRpp),
                realCnn,
                ctx.side,
              )
            )
            spots.add(
              ParkingSpotEntity(
                meteredId,
                split.meteredGeometry,
                ctx.centerline,
                ctx.streetName?.toTitleCase(),
                split.meteredRange,
                ctx.neighborhood,
                ctx.rppAreas.toList().sorted(),
                true,
                timeline,
                realCnn,
                ctx.side,
              )
            )
          }
        }
        log.d { "buildDbFromData: spots=${spots.size}, sweeping=${sweeping.size}" }
        ProcessingResult(spots, sweeping, spots.isNotEmpty())
      }

    if (result.hasParkingData) {
      dao.replaceAllData(result.spots, result.sweepingSchedules)
      log.d { "buildDbFromData: DB write complete" }
    }
    return result.hasParkingData
  }

  // ── Meter schedule parsing ──

  private data class ParsedMeterEntry(
    val days: Set<DayOfWeek>,
    val start: LocalTime,
    val end: LocalTime,
    val limitMinutes: Int,
    val isTow: Boolean,
    val isCommercial: Boolean,
  )

  private fun meterEntriesToIntervals(
    entries: List<ParsedMeterEntry>,
    rppAreas: List<String>,
  ): List<ParkingInterval> {
    val grouped =
      entries
        .groupBy { listOf(it.start, it.end, it.limitMinutes, it.isTow, it.isCommercial) }
        .map { (_, group) ->
          val mergedDays = group.flatMap { it.days }.toSet()
          group.first().copy(days = mergedDays)
        }

    return grouped.map { m ->
      val type =
        when {
          m.isTow -> IntervalType.Forbidden(ProhibitionReason.TOW_AWAY)
          m.isCommercial -> IntervalType.Restricted(ProhibitionReason.COMMERCIAL)
          else -> IntervalType.Metered(m.limitMinutes)
        }
      ParkingInterval(
        type = type,
        days = m.days,
        startTime = m.start,
        endTime = m.end,
        exemptPermitZones = permitExemptZonesFor(type, rppAreas),
        source = if (m.isTow) IntervalSource.TOW else IntervalSource.METER,
      )
    }
  }

  private fun parseMeterPoliciesToIntervals(
    policies: List<MeterPolicyResponse>,
    rppAreas: List<String>,
  ): List<ParkingInterval> {
    val entries = policies.mapNotNull { p ->
      val day = DayParser.parseMeterDays(p.dayOfWeek)?.singleOrNull() ?: return@mapNotNull null
      if (p.scheduleType.equals("FREE", true)) return@mapNotNull null
      val rawStart = TimeParser.parsePolicyTime(p.startTime) ?: return@mapNotNull null
      val rawEnd = TimeParser.parsePolicyTime(p.endTime) ?: return@mapNotNull null
      val (start, end) = TimeParser.normalizeWindow(rawStart, rawEnd)
      val rawLimit = p.timeLimitMinutes?.filter { it.isDigit() }?.toIntOrNull() ?: 0
      val windowMinutes = windowDurationMinutes(start, end)
      val capLower = p.capColor?.lowercase().orEmpty()

      ParsedMeterEntry(
        days = setOf(day),
        start = start,
        end = end,
        limitMinutes = if (rawLimit >= windowMinutes) 0 else rawLimit,
        isTow = p.scheduleType.equals("TOW", true),
        isCommercial = capLower in setOf("yellow", "red", "orange"),
      )
    }
    return meterEntriesToIntervals(entries, rppAreas)
  }

  private fun parseMeterSchedulesToIntervals(
    responses: List<MeterScheduleResponse>,
    rppAreas: List<String>,
  ): List<ParkingInterval> {
    val entries = responses.mapNotNull { r ->
      val days = DayParser.parseMeterDays(r.daysApplied) ?: return@mapNotNull null
      val rawStart = TimeParser.parseMeterTime(r.fromTime) ?: return@mapNotNull null
      val rawEnd = TimeParser.parseMeterTime(r.toTime) ?: return@mapNotNull null
      val (start, end) = TimeParser.normalizeWindow(rawStart, rawEnd)
      val rawLimit = r.timeLimit?.filter { it.isDigit() }?.toIntOrNull() ?: 0
      val windowMinutes = windowDurationMinutes(start, end)
      val colorPrefix = r.appliedColorRule?.substringBefore("-")?.trim()?.lowercase()

      ParsedMeterEntry(
        days = days,
        start = start,
        end = end,
        limitMinutes = if (rawLimit >= windowMinutes) 0 else rawLimit,
        isTow = r.scheduleType?.contains("Tow", true) == true,
        isCommercial = colorPrefix in setOf("yellow", "red", "orange"),
      )
    }
    return meterEntriesToIntervals(entries, rppAreas)
  }

  private fun windowDurationMinutes(start: LocalTime, end: LocalTime): Int {
    val s = start.hour * 60 + start.minute
    val e = end.hour * 60 + end.minute
    return if (e > s) e - s else (1440 - s + e)
  }

  private fun findAddressMatchedMetersByCnn(
    contexts: Map<Pair<String, StreetSide>, UnifiedSegmentContext>,
    meters: List<ArcGisFeature<ArcGisMeterAttrs>>,
    side: StreetSide,
    streetName: String,
  ): Map<String, List<ArcGisFeature<ArcGisMeterAttrs>>> {
    val normalizedStreet = normalizeStreetName(streetName)
    if (normalizedStreet.isEmpty()) return emptyMap()

    val metersByAddress = meters.mapNotNull { meter ->
      meter.attributes.streetNum?.toInt()?.let { it to meter }
    }
    if (metersByAddress.isEmpty()) return emptyMap()

    return contexts.values
      .asSequence()
      .filter { it.side == side }
      .filter { it.sweepingSchedules.isNotEmpty() }
      .filter { normalizeStreetName(it.streetName.orEmpty()) == normalizedStreet }
      .mapNotNull { ctx ->
        val range = parseAddressRange(ctx.blockLimits) ?: return@mapNotNull null
        val matchingMeters =
          metersByAddress.filter { (address, _) -> range.contains(address) }.map { it.second }
        if (matchingMeters.isEmpty()) null else ctx.cnn to matchingMeters
      }
      .toMap()
  }

  private fun filterMetersForContext(
    ctx: UnifiedSegmentContext,
    meters: List<ArcGisFeature<ArcGisMeterAttrs>>,
  ): List<ArcGisFeature<ArcGisMeterAttrs>> {
    val range = parseAddressRange(ctx.blockLimits) ?: return meters
    val addressBearingMeters = meters.filter { it.attributes.streetNum != null }
    if (addressBearingMeters.isEmpty()) return meters

    return addressBearingMeters.filter { meter ->
      meter.attributes.streetNum?.toInt()?.let { range.contains(it) } == true
    }
  }

  private fun meterSplitForContext(ctx: UnifiedSegmentContext, geometry: Geometry): MeterSplit? {
    val range = parseAddressRange(ctx.blockLimits) ?: return null
    if (range.high == range.low) return null

    val evidence = ctx.meterEvidence.filter { range.contains(it.address) }
    if (evidence.isEmpty()) return null

    val firstMeterAddress = evidence.minOf { it.address }
    val addressGap = firstMeterAddress - range.low
    if (addressGap < MIN_METER_SPLIT_ADDRESS_GAP) return null

    val addressStep = if (range.low % 2 == firstMeterAddress % 2) 2 else 1
    val openEnd = firstMeterAddress - addressStep
    if (openEnd < range.low || firstMeterAddress > range.high) return null

    val projectedFraction =
      evidence
        .filter { it.address == firstMeterAddress }
        .mapNotNull { evidencePoint ->
          val lat = evidencePoint.latitude ?: return@mapNotNull null
          val lng = evidencePoint.longitude ?: return@mapNotNull null
          projectFractionOnGeometry(lat, lng, geometry)
        }
        .minOrNull()
    val addressFraction = addressGap.toDouble() / (range.high - range.low).toDouble()
    val splitFraction = (projectedFraction ?: addressFraction).coerceIn(0.05, 0.95)
    val splitGeometry = splitGeometryAtFraction(geometry, splitFraction) ?: return null

    val lowAddressesBeforeSplit = projectedFraction == null || splitFraction >= 0.5
    val openRange = range.display(range.low, openEnd)
    val meteredRange = range.display(firstMeterAddress, range.high)

    return if (lowAddressesBeforeSplit) {
      MeterSplit(
        openRange = openRange,
        meteredRange = meteredRange,
        openGeometry = splitGeometry.first,
        meteredGeometry = splitGeometry.second,
      )
    } else {
      MeterSplit(
        openRange = openRange,
        meteredRange = meteredRange,
        openGeometry = splitGeometry.second,
        meteredGeometry = splitGeometry.first,
      )
    }
  }

  private fun splitGeometryAtFraction(
    geometry: Geometry,
    fraction: Double,
  ): Pair<Geometry, Geometry>? {
    val coords = geometry.coordinates
    if (coords.size < 2) return null

    val totalLength = geometryLengthUnits(coords)
    if (totalLength <= 0.0) return null

    val target = totalLength * fraction.coerceIn(0.0, 1.0)
    var traversed = 0.0
    for (i in 0 until coords.size - 1) {
      val a = coords[i]
      val b = coords[i + 1]
      if (a.size < 2 || b.size < 2) continue
      val segmentLength = segmentLengthUnits(a, b)
      if (segmentLength <= 0.0) continue

      if (traversed + segmentLength >= target) {
        val t = ((target - traversed) / segmentLength).coerceIn(0.0, 1.0)
        val splitPoint = listOf(a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t)
        val before = coords.take(i + 1) + listOf(splitPoint)
        val after = listOf(splitPoint) + coords.drop(i + 1)
        return Geometry(geometry.type, before) to Geometry(geometry.type, after)
      }

      traversed += segmentLength
    }

    return null
  }

  private fun projectFractionOnGeometry(
    latitude: Double,
    longitude: Double,
    geometry: Geometry,
  ): Double? {
    val coords = geometry.coordinates
    if (coords.size < 2) return null

    val totalLength = geometryLengthUnits(coords)
    if (totalLength <= 0.0) return null

    var traversed = 0.0
    var bestDistance = Double.MAX_VALUE
    var bestFraction = 0.0

    for (i in 0 until coords.size - 1) {
      val a = coords[i]
      val b = coords[i + 1]
      if (a.size < 2 || b.size < 2) continue
      val segmentLength = segmentLengthUnits(a, b)
      if (segmentLength <= 0.0) continue

      val meanLat = (toRadians(a[1]) + toRadians(b[1])) / 2
      val dx = (b[0] - a[0]) * cos(meanLat)
      val dy = b[1] - a[1]
      val px = (longitude - a[0]) * cos(meanLat)
      val py = latitude - a[1]
      val t = ((px * dx + py * dy) / (dx * dx + dy * dy)).coerceIn(0.0, 1.0)
      val projX = dx * t
      val projY = dy * t
      val distance = (px - projX) * (px - projX) + (py - projY) * (py - projY)
      if (distance < bestDistance) {
        bestDistance = distance
        bestFraction = (traversed + segmentLength * t) / totalLength
      }

      traversed += segmentLength
    }

    return bestFraction
  }

  private fun geometryLengthUnits(coords: List<List<Double>>): Double {
    var total = 0.0
    for (i in 0 until coords.size - 1) {
      val a = coords[i]
      val b = coords[i + 1]
      if (a.size < 2 || b.size < 2) continue
      total += segmentLengthUnits(a, b)
    }
    return total
  }

  private fun segmentLengthUnits(a: List<Double>, b: List<Double>): Double {
    val meanLat = (toRadians(a[1]) + toRadians(b[1])) / 2
    val dx = (b[0] - a[0]) * cos(meanLat)
    val dy = b[1] - a[1]
    return sqrt(dx * dx + dy * dy)
  }

  private fun parseAddressRange(blockLimits: String?): AddressRange? {
    val parts = blockLimits?.split("-") ?: return null
    if (parts.size != 2) return null
    val from = parts[0].trim().toIntOrNull() ?: return null
    val to = parts[1].trim().toIntOrNull() ?: return null
    return AddressRange(from, to)
  }

  private fun normalizeStreetName(streetName: String): String =
    streetName.uppercase().replace(Regex("[^A-Z0-9]+"), " ").trim()

  private fun String.toExclusionSide(): StreetSide? =
    when (trim().uppercase()) {
      "L",
      "LEFT" -> StreetSide.LEFT

      "R",
      "RIGHT" -> StreetSide.RIGHT

      else -> null
    }

  private fun isZeroAddressRange(blockLimits: String?): Boolean {
    val range = parseAddressRange(blockLimits) ?: return false
    return range.from == 0 && range.to == 0
  }

  // ── Regulation mapping ──

  private fun ParkingRegulation.rank(): Int =
    when (this) {
      ParkingRegulation.TIME_LIMITED -> 100
      ParkingRegulation.RPP_ONLY -> 95
      ParkingRegulation.PAY_OR_PERMIT -> 90
      ParkingRegulation.PAID_PLUS_PERMIT -> 85
      ParkingRegulation.METERED -> 80
      ParkingRegulation.LOADING_ZONE -> 50
      ParkingRegulation.COMMERCIAL_ONLY -> 40
      ParkingRegulation.GOVERNMENT_ONLY -> 30
      ParkingRegulation.NO_OVERNIGHT -> 25
      ParkingRegulation.NO_OVERSIZED -> 20
      ParkingRegulation.NO_PARKING -> 10
      ParkingRegulation.NO_STOPPING -> 5
      ParkingRegulation.UNKNOWN -> 0
    }

  private fun regulationToIntervalType(reg: ParkingRegulation, limitMinutes: Int): IntervalType? =
    when (reg) {
      ParkingRegulation.TIME_LIMITED ->
        if (limitMinutes > 0) IntervalType.Limited(limitMinutes) else null

      ParkingRegulation.PAY_OR_PERMIT,
      ParkingRegulation.PAID_PLUS_PERMIT -> IntervalType.Metered(limitMinutes)

      ParkingRegulation.RPP_ONLY ->
        if (limitMinutes > 0) IntervalType.Limited(limitMinutes)
        else IntervalType.Restricted(ProhibitionReason.RESIDENTIAL_PERMIT)

      ParkingRegulation.METERED -> IntervalType.Metered(limitMinutes)
      ParkingRegulation.COMMERCIAL_ONLY -> IntervalType.Restricted(ProhibitionReason.COMMERCIAL)
      ParkingRegulation.LOADING_ZONE -> IntervalType.Restricted(ProhibitionReason.LOADING_ZONE)
      ParkingRegulation.NO_PARKING -> IntervalType.Forbidden(ProhibitionReason.NO_PARKING)
      ParkingRegulation.NO_STOPPING -> IntervalType.Forbidden(ProhibitionReason.TOW_AWAY)
      ParkingRegulation.NO_OVERNIGHT -> IntervalType.Forbidden(ProhibitionReason.NO_OVERNIGHT)
      ParkingRegulation.GOVERNMENT_ONLY -> null
      ParkingRegulation.NO_OVERSIZED -> null
      ParkingRegulation.UNKNOWN -> null
    }

  private fun permitExemptZonesFor(type: IntervalType, rppAreas: List<String>): List<String> =
    when (type) {
      is IntervalType.Limited,
      is IntervalType.Metered -> rppAreas

      is IntervalType.Restricted ->
        if (type.reason == ProhibitionReason.RESIDENTIAL_PERMIT) rppAreas else emptyList()

      is IntervalType.Forbidden,
      is IntervalType.Open -> emptyList()
    }

  // ── Sweeping helpers ──

  private fun attachSweepingIfMissing(
    ctx: UnifiedSegmentContext,
    cleaningByCnnSide: Map<String, List<ArcGisFeature<ArcGisCleaningAttrs>>>,
  ) {
    if (ctx.sweepingSchedules.isNotEmpty()) return
    val sideStr = if (ctx.side == StreetSide.LEFT) "L" else "R"
    cleaningByCnnSide["${ctx.cnn}:$sideStr"]?.let { ctx.sweepingSchedules.addAll(it) }
  }

  private fun addSweepingSchedules(
    sId: String,
    features: List<ArcGisFeature<ArcGisCleaningAttrs>>,
    out: MutableList<SweepingScheduleEntity>,
  ) {
    data class Key(val weekday: Weekday, val fromHour: Int, val toHour: Int)
    data class Flags(
      var week1: Boolean = false,
      var week2: Boolean = false,
      var week3: Boolean = false,
      var week4: Boolean = false,
      var week5: Boolean = false,
      var holidays: Boolean = false,
    )

    val merged = mutableMapOf<Key, Flags>()
    for (f in features) {
      val a = f.attributes
      val weekday = parseWeekday(a.weekday) ?: continue
      val key = Key(weekday, parseCleaningHour(a.fromHour), parseCleaningHour(a.toHour))
      val flags = merged.getOrPut(key) { Flags() }
      if (a.week1 == "Y") flags.week1 = true
      if (a.week2 == "Y") flags.week2 = true
      if (a.week3 == "Y") flags.week3 = true
      if (a.week4 == "Y") flags.week4 = true
      if (a.week5 == "Y") flags.week5 = true
      if (a.holidays == "Y") flags.holidays = true
    }

    for ((key, flags) in merged) {
      out.add(
        SweepingScheduleEntity(
          sId,
          key.weekday,
          key.fromHour,
          key.toHour,
          flags.week1,
          flags.week2,
          flags.week3,
          flags.week4,
          flags.week5,
          flags.holidays,
        )
      )
    }
  }

  private fun parseWeekday(s: String?): Weekday? =
    when (s?.lowercase()?.take(3)) {
      "mon" -> Weekday.Mon
      "tue" -> Weekday.Tues
      "wed" -> Weekday.Wed
      "thu" -> Weekday.Thu
      "fri" -> Weekday.Fri
      "sat" -> Weekday.Sat
      "sun" -> Weekday.Sun
      "hol" -> Weekday.Holiday
      else -> null
    }

  private fun parseCleaningHour(s: String?): Int = TimeParser.parsePolicyTime(s)?.hour ?: 0

  // ── Network helpers ──

  private suspend fun <T> fetchAllSocrata(fetch: suspend (Int, Int) -> List<T>): List<T> {
    val all = mutableListOf<T>()
    var o = 0
    while (true) {
      val b =
        try {
          fetch(API_BATCH_LIMIT, o)
        } catch (e: kotlinx.io.IOException) {
          log.w(e) { "Socrata fetch failed at offset $o" }
          break
        }
      if (b.isEmpty()) break
      all.addAll(b)
      o += API_BATCH_LIMIT
    }
    return all
  }

  // ── Domain model mapping ──

  private fun PopulatedParkingSpot.toDomainModel(): ParkingSpot =
    ParkingSpot(
      objectId = spot.objectId,
      geometry = spot.geometry,
      centerlineGeometry = spot.centerlineGeometry,
      streetName = spot.streetName,
      blockLimits = spot.blockLimits,
      neighborhood = spot.neighborhood,
      rppAreas = spot.rppAreas,
      hasKnownParkingRules = spot.hasKnownParkingRules,
      sweepingCnn = spot.sweepingCnn,
      sweepingSide = spot.sweepingSide,
      sweepingSchedules =
        schedules
          .map {
            SweepingSchedule(
              it.weekday,
              it.fromHour,
              it.toHour,
              it.week1,
              it.week2,
              it.week3,
              it.week4,
              it.week5,
              it.holidays,
            )
          }
          .sortedWith(compareBy({ it.weekday.ordinal }, { it.fromHour })),
      timeline = spot.timeline,
    )
}

private val LOWERCASE_WORDS = setOf("of", "the", "and", "at", "in", "on", "to", "de", "la", "el")
private val ORDINAL_REGEX = Regex("^0*(\\d+)(st|nd|rd|th)$", RegexOption.IGNORE_CASE)

private fun String.toTitleCase(): String =
  lowercase()
    .split(' ')
    .mapIndexed { i, word ->
      val ordinal = ORDINAL_REGEX.matchEntire(word)
      when {
        ordinal != null -> "${ordinal.groupValues[1]}${ordinal.groupValues[2]}"
        i > 0 && word in LOWERCASE_WORDS -> word
        else -> word.replaceFirstChar { it.uppercase() }
      }
    }
    .joinToString(" ")

@Serializable
private data class ExclusionEntry(
  val cnn: String,
  val street: String = "",
  val side: String? = null,
)
