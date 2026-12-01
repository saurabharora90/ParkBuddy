package dev.bongballe.parkbuddy.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.bongballe.parkbuddy.AppConfig
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class ParkingDiagnosticsRepositoryImpl(
  private val dataStore: DataStore<Preferences>,
  private val json: Json,
  private val appConfig: AppConfig,
) : ParkingDiagnosticsRepository {

  override suspend fun record(details: String) {
    if (!appConfig.isDebug) return

    dataStore.edit { preferences ->
      val entries = decodeEntries(preferences[ENTRIES_KEY]).toMutableList()
      entries += ParkingDiagnosticEntry(recordedAt = Clock.System.now(), details = details)
      preferences[ENTRIES_KEY] = json.encodeToString(entries.takeLast(MAX_RETAINED_ATTEMPTS))
    }
  }

  override suspend fun buildReport(): String {
    val entries = decodeEntries(dataStore.data.first()[ENTRIES_KEY])
    return buildString {
      appendLine("ParkBuddy parking diagnostic report")
      appendLine("Platform: ${appConfig.platformName}")
      appendLine("App: ${appConfig.versionName} (${appConfig.versionCode})")
      appendLine("Generated: ${Clock.System.now()}")
      appendLine("Contains precise recent parking locations. Shared only by the user.")
      appendLine()
      if (entries.isEmpty()) {
        appendLine("No parking attempts have been recorded in this debug build.")
      } else {
        entries.forEachIndexed { index, entry ->
          appendLine("===== Attempt ${index + 1} of ${entries.size} =====")
          appendLine("Recorded: ${entry.recordedAt}")
          appendLine(entry.details)
          appendLine()
        }
      }
    }
  }

  override suspend fun clear() {
    dataStore.edit { preferences -> preferences.remove(ENTRIES_KEY) }
  }

  private fun decodeEntries(value: String?): List<ParkingDiagnosticEntry> {
    if (value == null) return emptyList()
    return runCatching { json.decodeFromString<List<ParkingDiagnosticEntry>>(value) }
      .getOrElse { emptyList() }
  }

  private companion object {
    val ENTRIES_KEY = stringPreferencesKey("parking_diagnostic_entries")
    const val MAX_RETAINED_ATTEMPTS = 10
  }
}

@Serializable
private data class ParkingDiagnosticEntry(val recordedAt: Instant, val details: String)
