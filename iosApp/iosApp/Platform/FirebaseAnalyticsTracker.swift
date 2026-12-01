import ParkBuddyShared

// TODO: Add Firebase iOS SDK via SPM and replace with real implementation.
// import FirebaseAnalytics
// import FirebaseCrashlytics

class FirebaseAnalyticsTrackerImpl: NativeAnalyticsTracker {

    func logEvent(name: String, params: [String: Any]) {
        // Analytics.logEvent(name, parameters: params.compactMapValues { $0 })
    }

    func setUserProperty(name: String, value: String?) {
        // Analytics.setUserProperty(value, forName: name)
    }

    func logNonFatal(throwable: KotlinThrowable, message: String?) {
        // let error = NSError(domain: "dev.parkbuddy", code: 0, userInfo: [NSLocalizedDescriptionKey: message ?? "Unknown"])
        // Crashlytics.crashlytics().record(error: error)
    }

    func setCustomKey(key: String, value: String) {
        // Crashlytics.crashlytics().setCustomValue(value, forKey: key)
    }
}
