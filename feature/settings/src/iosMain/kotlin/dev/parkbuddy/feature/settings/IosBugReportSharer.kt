package dev.parkbuddy.feature.settings

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIApplication
import platform.UIKit.UIViewController

@ContributesBinding(AppScope::class)
@Inject
class IosBugReportSharer : BugReportSharer {
  override fun share(subject: String, report: String) {
    val activityController =
      UIActivityViewController(
        activityItems = listOf("$subject\n\n$report"),
        applicationActivities = null,
      )
    topViewController()
      ?.presentViewController(activityController, animated = true, completion = null)
  }

  private fun topViewController(): UIViewController? {
    var current = UIApplication.sharedApplication.keyWindow?.rootViewController
    while (current?.presentedViewController != null) {
      current = current.presentedViewController
    }
    return current
  }
}
