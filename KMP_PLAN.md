# Park Buddy - KMP Migration Plan

This document outlines the strategy for migrating the existing Android-only codebase to
**Kotlin Multiplatform (KMP)**.

## Goals

1.  Share 95% of business logic, data models, and network/database code between Android and iOS.
2.  Use **Compose Multiplatform (CMP)** for shared UI where possible (settings, common components).
3.  Maintain a thin native iOS shell in Swift for platform-specific integrations (Maps, Shortcuts,
    Background Tasks).
4.  Modernize the build system using **Slack Foundry** convention plugins and **Metro** DI.

## Phase 1: Preparation & Tooling ✅ DONE

- [x] Configure root `build.gradle.kts` with KMP plugins.
- [x] Set up Version Catalog (`libs.versions.toml`) for KMP dependencies.
- [x] Integrate **Slack Foundry** for consistent build configurations across modules.
- [x] Replace Hilt with **Metro** (Zac Sweers) for multiplatform-friendly DI.
- [x] Establish source set structure (`commonMain`, `androidMain`, `iosMain`).

## Phase 2: Core Model & Base ✅ DONE

- [x] Move `core:model` to KMP.
- [x] Move `core:base` (Dispatchers, Result types) to KMP.
- [x] Port `core:network` to **Ktor** (shared client, platform-specific engines).

## Phase 3: Data & Storage ✅ DONE

### Phase 3a: Room KMP + Logging ✅ DONE
Migrated `:core:data:api` and `:core:data:sf-impl` to KMP.
Room entities, DAOs, TypeConverters, Ktor API, and repository moved to
`commonMain`. Room DB builder stays in `androidMain` (needs `Context`).
Replaced `android.util.Log` with Kermit 2.1.0 for KMP logging.
Added `@ConstructedBy` + `expect object ParkBuddyDatabaseConstructor` for
Room KMP constructor generation. Tests in `androidHostTest` source set.

| Change | Details |
|--------|---------|
| Room KMP | `@ConstructedBy`, `BundledSQLiteDriver`, `expect object` constructor pattern |
| Logging | `android.util.Log` → Kermit (`Logger.withTag()`, `log.d {}`) |
| Formatting | Spotless (broken on Gradle 9) → `com.ncorti.ktfmt.gradle` plugin |
| Foundry workaround | `globalCiAndroidHostTest` aggregate task in root `build.gradle.kts` for KMP Android host tests |

### Phase 3b: DataStore KMP + Platform abstractions for core/data/impl ✅ DONE
Converted `core/data/impl` to `com.android.kotlin.multiplatform.library`.
Extracted `AlarmScheduler` interface to decouple `ReminderRepositoryImpl`
from Android's `AlarmManager`/`PendingIntent`/`Intent` APIs. Migrated
`PreferencesRepositoryImpl` from `Context.dataStore` to DI-injected
`DataStore<Preferences>` using KMP's `PreferenceDataStoreFactory.createWithPath()`.

| Destination | What |
|-------------|------|
| `core/data/api` | `AlarmScheduler`, `ReminderRepository` |
| `core/data/impl` | `ReminderRepositoryImpl` (shared), `PreferencesRepositoryImpl` (shared) |
| `core/bluetooth` | `BluetoothManager` (expect/actual) |

## Phase 4: Features & Compose Multiplatform ✅ DONE

Migrated features to CMP. Business logic (ViewModels) and shared UI moved to
`commonMain`. Platform-specific UI (Maps, Permissions) stays in `androidMain`/`iosMain`.

| Feature | KMP Status |
|---------|------------|
| `core/shared-ui` | `ParkBuddyButton`, `SquircleIcon`, `NestedScaffold`, dialogs all in commonMain. |
| `feature/settings` | 100% CMP: SettingsViewModel + SettingsScreen in commonMain. |
| `feature/map` | MapViewModel in commonMain. MapScreen (Google Maps Compose) in androidMain. |
| `feature/onboarding` | ViewModels + animations in commonMain. Permission screens in androidMain. |
| `feature/reminders` | PermitZoneViewModel + shared cards/dialogs in commonMain. Receivers in androidMain. |

Build tooling changes:
- **Detekt 2.0** (alpha.2): Migrated from `io.gitlab.arturbosch.detekt` to `dev.detekt` plugin.
  Compose rules now work on KMP `commonMain` sources via `detektMainJvm` tasks (type resolution).
  Config rewritten for 2.0 compatibility (renamed rules, type fixes). compose-rules bumped to 0.5.6.
  Custom `ciDetekt` aggregate task in root `build.gradle.kts` replaces Foundry's broken `globalCiDetekt`.
- **Foundry detekt workaround**: `foundry.auto-apply.detekt=false`, detekt applied manually in
  root `subprojects` block via `pluginManager.withPlugin` (Foundry 0.35.0 still has issues with
  pure KMP/Detekt 2.0 type resolution wiring).
- **Foundry CI Unit Test workaround**: `foundry.ci-unit-test.enable=false` in ALL KMP modules.
  Foundry 0.35.0's "KMP support" attempts to reference a non-existent `testImplementation` 
  configuration in KMP library and pure KMP modules, causing sync failures.
- **AndroidManifest.xml**: Restored manifests for `feature/onboarding` (permissions) and
  `feature/reminders` (permissions + BroadcastReceiver declarations) at `src/androidMain/`.
  KMP's `com.android.kotlin.multiplatform.library` disables android resources by default.
- **TOML cleanup**: Removed unused compose BOM bundles (`compose`, `compose-debug`) and
  individual entries (`compose-animation`, `compose-runtime`, `compose-ui-tooling`,
  `compose-ui-tooling-preview`). App module now declares only the 3 compose deps it needs
  (`material3`, `material-icons`, `compose-ui`) plus the BOM.
- **Pre-commit hook**: Already migrated from Spotless to ktfmt in `.githooks/pre-commit`.
  Bootstrap script configures `core.hooksPath`.

### Phase 5: iOS app shell
SwiftUI entry point importing the shared KMP framework.
Native screens for map (MapKit), onboarding (permissions + Shortcuts),
Bluetooth selection. `LogParkingIntent` AppIntent for Shortcuts automation.
Wire iOS `actual` implementations for all expect declarations
(`CLLocationManager`, `UNNotificationRequest`, `BGAppRefreshTask`, etc.).

## Open Migration Tasks

- [ ] **CMP Maps on iOS**: Investigate `kmp-maps` (Software Mansion) for sharing map logic on iOS.
- [ ] **CMP Navigation on iOS**: Finalize navigation strategy for iOS (Compose vs Native shell).
- [ ] **Crashlytics iOS**: Wire up Firebase Crashlytics to report KMP/Swift crashes.
- [ ] **Performance testing**: Audit startup time and memory usage on iOS simulator.
