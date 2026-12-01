package dev.parkbuddy.feature.settings

interface BugReportSharer {
  fun share(subject: String, report: String)
}
