# ParkBuddy Pro: In-App Purchase Plan

## Goal

Monetize ParkBuddy with a one-time "Pro" unlock ($9.99). Free users get the full map, Bluetooth
parking detection, and spot information. Pro users get smart reminders (meter expiry, time limits,
street cleaning alarms, tow-away warnings). The upsell happens at the moment of highest intent:
right after we detect the user parked and can show them exactly what they'd be protected from.

## Pricing & Model

One-time non-consumable IAP. No subscription. "Cheaper than one parking ticket. Lasts forever."

## Free vs. Pro

### Free

- Full interactive map with all restriction types, color-coded
- Tap any block to see restriction details
- Bluetooth auto-detection (app knows when user parked)
- "You parked here" notification showing the spot and its restrictions
- Parked location saved and visible on map with live restriction state
- Manual "I parked here" from map tap
- Permit zone selection and browsing

### Pro ($9.99 one-time)

- Everything in Free
- Timed reminders before meter expiry and time-limit violations
- Street cleaning alarms (night-before and morning-of)
- Tow-away zone warnings
- Expiry countdown alarms (15 min before + at expiry)

## Core Principle: Demonstrate Value Before Asking

Free users experience the full detection pipeline. The app detects their Bluetooth disconnect,
pinpoints their curbside location, identifies the restriction, and tells them about it. The only
thing gated is the follow-through: scheduling alarms that fire later. This means the user
understands exactly what they're paying for before they ever see a paywall.

## Gate Architecture

### Single gate point

The gate lives in `ParkingManager.park()`, the method that runs after a spot is matched (whether
from Bluetooth auto-detect or manual map tap). This is the bottleneck through which every parking
event flows.

Behavior by user tier:

- **Pro user**: `park()` saves location and calls `reminderRepository.scheduleReminders()` (existing
  behavior, unchanged).
- **Free user, auto-detected (Bluetooth)**: `park()` saves location and calls a new notification
  method that shows the detected spot's restrictions with an upgrade prompt.
- **Free user, manual park**: `park()` saves location. The map UI shows the restriction details
  inline. An upgrade prompt appears in the bottom sheet where reminders would normally display.

### What stays untouched

- `BluetoothConnectionReceiver`: no gate here. Always fires for all users. The receiver's existing
  checks (correct device address, auto-tracking enabled) remain the only guards.
- `ParkingRestrictionEvaluator`: pure function, called freely regardless of tier. The restriction
  state is part of the free experience.
- `ReminderRepositoryImpl`: no awareness of Pro/free. It schedules alarms when told to. The
  decision to call it (or not) belongs to `ParkingManager`.
- All Room/Retrofit/data sync code: untouched.

### Entitlement storage

The Pro unlock state is stored as a boolean in `PreferencesRepository` (`isProUnlocked`). This is
the source of truth for runtime gate checks. It must be readable synchronously from DataStore (no
network call) because it's checked in the Bluetooth disconnect path which runs in a time-limited
`goAsync()` coroutine.

On app launch, a billing verification step reconciles the local flag with the platform billing
service (Google Play Billing, or future App Store). If the platform says "purchased" and local says
"not unlocked", flip it (handles restore/reinstall). If the platform says "not purchased" and local
says "unlocked", flip it (handles refund). This reconciliation is fire-and-forget on a background
coroutine; it does not block app startup.

## Billing Abstraction

Since we're preparing for KMP, the billing layer must be platform-agnostic at the interface level.

### Interface (lives in `:core:data:api`, pure Kotlin)

```
BillingRepository
  purchaseState: Flow<PurchaseState>   // Purchased, NotPurchased, Pending
  launchPurchaseFlow(activityContext)   // platform-specific context parameter
  restorePurchases(): Boolean
  verifyAndReconcile()                 // called on app launch
```

`PurchaseState` is a sealed type in `:core:model`. No Android imports. No Play Billing types leak
into the interface.

The `activityContext` parameter for `launchPurchaseFlow` is the one platform-specific concern. In
KMP, this would be `expect/actual`'d or passed as an opaque type. For now, it's `Activity` on
Android, and the interface can use a generic type or an `Any` parameter that the impl casts. The
exact typing strategy should align with whatever pattern the KMP migration establishes for other
platform-context dependencies (like `Context` for DataStore, `AlarmManager` for reminders, etc.).

### Implementation (lives in `:core:data:impl`, Android-specific)

Wraps Google Play Billing Library. Handles:
- `BillingClient` connection lifecycle
- `queryPurchasesAsync` for non-consumable product
- `launchBillingFlow` with `ProductDetails`
- `PurchasesUpdatedListener` callback
- Purchase acknowledgment (required by Google within 3 days)
- Mapping Play Billing states to the platform-agnostic `PurchaseState`

When KMP lands, this impl moves to an `androidMain` source set and an iOS impl wraps StoreKit 2.

## Paywall Surfaces

### 1. Upgrade notification (highest conversion, auto-detected parks)

After Bluetooth-triggered parking, free users receive a notification:

> **Parked on Valencia St (2hr limit)**
> ParkBuddy detected your car. Unlock Pro to get reminded before time runs out.

The notification content adapts to the restriction state:
- `ActiveTimed`: "You have until {time}. Get reminded before it expires."
- `Unrestricted`/`PermitSafe` with cleaning: "Street cleaning {day} at {time}. Get reminded."
- `Forbidden`/`CleaningActive`: show the urgent warning as-is (free), no upsell on danger states.
- No restrictions at all: show basic "parked here" confirmation, no upsell.

Tapping the notification opens the app to the paywall.

### 2. Map bottom sheet (manual park)

When a free user taps "I parked here", the bottom sheet shows restriction details (free) but where
reminders would normally appear, show an upgrade card:

> "Get reminded 15 minutes before your time expires."
> [Unlock Pro - $9.99]

### 3. Settings screen

Replace the "Buy me a coffee" row with a "ParkBuddy Pro" section:
- If not purchased: shows price and a purchase button
- If purchased: shows "Pro (Unlocked)" status
- Always shows "Restore Purchase" row (required by Google Play policy)

### 4. Permit zone screen (optional, low priority)

When configuring reminders in the zone screen, free users see the reminder time picker but with a
lock icon. Tapping it opens the paywall. This is lower priority because users who reach the zone
config screen are already power users likely to convert from surface 1 or 2.

## Notification Deep-Link

The upgrade notification needs to open the app and present the paywall. Implementation approach:

- The notification's `PendingIntent` targets the existing `MainActivity` with an intent extra
  (e.g., `"open_paywall" = true`).
- `MainActivity.onCreate()` reads the extra and passes it down as initial state.
- The paywall composable (a bottom sheet or dialog) appears over whichever tab the user was on.
- No new Activity, no new navigation route. Just a boolean flag that triggers the sheet.

The exact mechanism for passing this intent extra into Compose state should follow whatever pattern
the app uses for other deep-links or intent-driven navigation. If a more structured deep-link
system exists by then, use that instead.

## Testing Strategy

### Unit tests (no mocks, real fakes)

- **`ParkingManager` gate logic**: Verify that when `isProUnlocked = false`, `scheduleReminders` is
  NOT called and the upgrade notification IS sent. When `isProUnlocked = true`, `scheduleReminders`
  IS called. Use existing `FakeReminderRepository` and `FakePreferencesRepository`.
- **`BillingRepository` reconciliation**: Verify that `verifyAndReconcile()` correctly flips the
  local `isProUnlocked` flag based on platform purchase state. Use a `FakeBillingRepository`.
- **Notification content**: Verify the upgrade notification text adapts correctly to each
  `ParkingRestrictionState` variant.

### What doesn't need new tests

- `ParkingRestrictionEvaluator`: unchanged, already tested.
- `ReminderRepositoryImpl`: unchanged, already tested.
- `BluetoothConnectionReceiver`: unchanged in behavior.

## Files to Create

| File | Module | Purpose |
|------|--------|---------|
| `PurchaseState.kt` | `:core:model` | Sealed type: `Purchased`, `NotPurchased`, `Pending` |
| `BillingRepository.kt` | `:core:data:api` | Platform-agnostic billing interface |
| `BillingRepositoryImpl.kt` | `:core:data:impl` | Android Play Billing wrapper |
| `FakeBillingRepository.kt` | `:core:testing` | Test fake |
| `UpgradeSheet.kt` | `:core:shared-ui` | Paywall bottom sheet composable (reused across screens) |

## Files to Modify

| File | Change |
|------|--------|
| `PreferencesRepository.kt` | Add `isProUnlocked: Flow<Boolean>`, `setProUnlocked(Boolean)` |
| `PreferencesRepositoryImpl.kt` | Add DataStore key and implementation |
| `FakePreferencesRepository.kt` | Add matching `MutableStateFlow` |
| `ParkingManager.kt` | Gate `scheduleReminders` call, add upgrade notification branch |
| `ReminderNotificationManager.kt` | Add `showUpgradeNotification(spot, state)` method |
| `ReminderNotificationManagerImpl.kt` | Implement upgrade notification with deep-link PendingIntent |
| `FakeReminderNotificationManager.kt` | Add stub |
| `SettingsViewModel.kt` | Replace `buyMeACoffee()` with Pro purchase/restore, add `isProUnlocked` to state |
| `SettingsScreen.kt` | Replace coffee section with Pro section + restore purchase row |
| `SettingsUiState.kt` | Add `isProUnlocked: Boolean` |
| `MapViewModel.kt` | Expose `isProUnlocked` in `State` for bottom sheet upgrade prompt |
| `MapScreen.kt` | Show upgrade card in bottom sheet when not Pro |
| `MainActivity.kt` | Read `open_paywall` intent extra, pass to paywall sheet |
| `build.gradle.kts` (`:core:data:impl`) | Add Play Billing dependency |
| `ParkingManagerTest.kt` | Add gate logic tests |

## KMP Migration Notes

When the project moves to KMP:

- `PurchaseState`, `BillingRepository` (interface), and the gate logic in `ParkingManager` are
  already pure Kotlin with no platform imports. They move to `commonMain` as-is.
- `BillingRepositoryImpl` becomes an `expect/actual` split: `androidMain` wraps Play Billing,
  `iosMain` wraps StoreKit 2.
- The `activityContext` parameter on `launchPurchaseFlow` needs the same `expect/actual` treatment
  as other platform-context dependencies. Don't invent a pattern for this now; follow whatever
  convention the KMP migration establishes for `Context`/`UIViewController` passing.
- `PreferencesRepository` already abstracts DataStore. If KMP uses `multiplatform-settings` or
  similar, `isProUnlocked` migrates with everything else.
- The paywall composable can be Compose Multiplatform if the UI layer goes that route.
- Notification APIs are inherently platform-specific. The `ReminderNotificationManager` interface
  already isolates this; iOS would get its own impl using `UNUserNotificationCenter`.

## Open Questions

1. **Trial period?** Give free users 3 free auto-detected parks with full reminders before gating?
   Increases conversion but adds state tracking complexity (park count in DataStore). Decide before
   implementation.
2. **Promo pricing?** Launch at $4.99 for early adopters, raise to $9.99 later? Google Play supports
   introductory pricing for IAPs.
3. **Analytics events?** We should track: `paywall_shown(source)`, `paywall_dismissed`,
   `purchase_started`, `purchase_completed`, `purchase_failed(reason)`, `restore_started`,
   `restore_completed(found)`. Decide on naming convention before implementation.
