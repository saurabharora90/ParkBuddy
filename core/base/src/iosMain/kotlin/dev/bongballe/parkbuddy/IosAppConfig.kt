package dev.bongballe.parkbuddy

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.Platform
import platform.Foundation.NSBundle

@ContributesBinding(AppScope::class)
@Inject
@OptIn(ExperimentalNativeApi::class)
class IosAppConfig : AppConfig {
  override val versionName: String
    get() =
      NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String
        ?: "0.0.0"

  override val versionCode: Int
    get() =
      (NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleVersion") as? String)?.toIntOrNull()
        ?: 1

  override val isDebug: Boolean = Platform.isDebugBinary
  override val platformName: String = "iOS"
}
