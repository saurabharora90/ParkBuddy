package dev.bongballe.parkbuddy

interface AppConfig {
  val versionName: String
  val versionCode: Int

  val isDebug: Boolean
  val platformName: String
}
