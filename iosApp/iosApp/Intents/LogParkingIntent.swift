import AppIntents
import ParkBuddyShared

struct LogParkingIntent: AppIntent {
    static var title: LocalizedStringResource = "Log Parking"
    static var description: IntentDescription = "Logs your current parking location"

    func perform() async throws -> some IntentResult {
        // Without SKIE, suspend functions export as completion handlers.
        // Re-enable SKIE for async/await syntax once it supports Kotlin 2.3.20.
        await withCheckedContinuation { continuation in
            AppDelegate.graph?.parkingManager.processParkingEvent(
                completionHandler: { _ in
                    continuation.resume()
                }
            )
        }
        return .result()
    }
}

struct ParkBuddyShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: LogParkingIntent(),
            phrases: [
                "Log parking with \(.applicationName)",
                "Park with \(.applicationName)"
            ],
            shortTitle: "Log Parking",
            systemImageName: "car.fill"
        )
    }
}
