import SwiftUI
import ParkBuddyShared
import BackgroundTasks

// TODO: Add Firebase iOS SDK via SPM.
// import FirebaseCore

@main
struct ParkBuddyApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) var delegate

    var body: some Scene {
        WindowGroup {
            ComposeViewControllerRepresentable()
                .ignoresSafeArea(.all)
        }
    }
}

class AppDelegate: NSObject, UIApplicationDelegate {
    static var graph: IosAppGraph?

    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        // TODO: FirebaseApp.configure() once Firebase SPM is added.

        let nativeTracker = FirebaseAnalyticsTrackerImpl()
        let tracker = IosAnalyticsTracker(native: nativeTracker)
        AppDelegate.graph = IosAppGraphCompanion.shared.create(analyticsTracker: tracker)

        BGTaskScheduler.shared.register(
            forTaskWithIdentifier: "dev.parkbuddy.datarefresh",
            using: nil
        ) { task in
            self.handleDataRefresh(task: task as! BGAppRefreshTask)
        }

        return true
    }

    func applicationDidEnterBackground(_ application: UIApplication) {
        scheduleDataRefresh()
    }

    private func scheduleDataRefresh() {
        let request = BGAppRefreshTaskRequest(identifier: "dev.parkbuddy.datarefresh")
        request.earliestBeginDate = Date(timeIntervalSinceNow: 60 * 60) // 1 hour
        try? BGTaskScheduler.shared.submit(request)
    }

    private func handleDataRefresh(task: BGAppRefreshTask) {
        scheduleDataRefresh()
        // Without SKIE, suspend functions export as completion handlers.
        // Re-enable SKIE for async/await syntax once it supports Kotlin 2.3.20.
        AppDelegate.graph?.parkingRepository.refreshData(
            completionHandler: { _, _ in
                task.setTaskCompleted(success: true)
            }
        )
    }
}

struct ComposeViewControllerRepresentable: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        return MainViewControllerKt.makeMainViewController(graph: AppDelegate.graph!)
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}
