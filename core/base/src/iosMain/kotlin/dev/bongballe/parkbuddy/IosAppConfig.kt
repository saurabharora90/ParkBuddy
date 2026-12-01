package dev.bongballe.parkbuddy

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import platform.Foundation.NSBundle

@ContributesBinding(AppScope::class)
@Inject
class IosAppConfig : AppConfig {
  override val versionName: String
    get() =
      NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String
        ?: "0.0.0"

  override val versionCode: Int
    get() =
      (NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleVersion") as? String)?.toIntOrNull()
        ?: 1
}
