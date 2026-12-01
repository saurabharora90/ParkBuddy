package dev.bongballe.parkbuddy.analytics

/**
 * Protocol that the Swift-side Firebase tracker conforms to. Passed into the KMP graph at init time
 * from ParkBuddyApp.swift.
 */
interface NativeAnalyticsTracker {
  fun logEvent(name: String, params: Map<String, Any?>)

  fun setUserProperty(name: String, value: String?)

  fun logNonFatal(throwable: Throwable, message: String?)

  fun setCustomKey(key: String, value: String)
}

/**
 * Bridges from the KMP AnalyticsTracker interface to the Swift-provided NativeAnalyticsTracker
 * implementation (Firebase iOS SDK).
 */
class IosAnalyticsTracker(private val native: NativeAnalyticsTracker) : AnalyticsTracker {

  override fun logEvent(name: String, params: Map<String, Any?>) {
    native.logEvent(name, params)
  }

  override fun setUserProperty(name: String, value: String?) {
    native.setUserProperty(name, value)
  }

  override fun logNonFatal(throwable: Throwable, message: String?) {
    native.logNonFatal(throwable, message)
  }

  override fun setCustomKey(key: String, value: String) {
    native.setCustomKey(key, value)
  }
}
