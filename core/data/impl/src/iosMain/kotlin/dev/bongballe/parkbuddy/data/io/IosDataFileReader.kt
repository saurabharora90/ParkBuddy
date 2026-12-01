package dev.bongballe.parkbuddy.data.io

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import okio.BufferedSource
import okio.FileSystem
import okio.GzipSink
import okio.GzipSource
import okio.Path.Companion.toPath
import okio.buffer
import platform.Foundation.NSBundle
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory

@OptIn(ExperimentalForeignApi::class)
class IosDataFileReader(
  private val subdirectory: String,
  private val ioDispatcher: CoroutineDispatcher,
) : DataFileReader {

  private val dataDir: String
    get() = NSHomeDirectory() + "/Documents/$subdirectory"

  override suspend fun read(fileName: String): BufferedSource =
    withContext(ioDispatcher) {
      val diskPath = "$dataDir/$fileName"
      if (NSFileManager.defaultManager.fileExistsAtPath(diskPath)) {
        return@withContext GzipSource(FileSystem.SYSTEM.source(diskPath.toPath())).buffer()
      }

      val name = fileName.removeSuffix(".gz").removeSuffix(".json")
      val bundlePath =
        NSBundle.mainBundle.pathForResource("$name.json", "gz")
          ?: error("Bundled asset missing: $fileName (looked for $name.json.gz in main bundle)")
      GzipSource(FileSystem.SYSTEM.source(bundlePath.toPath())).buffer()
    }

  override suspend fun deleteAll() {
    withContext(ioDispatcher) {
      val fm = NSFileManager.defaultManager
      val dir = dataDir
      if (fm.fileExistsAtPath(dir)) {
        fm.contentsOfDirectoryAtPath(dir, error = null)?.forEach { entry ->
          fm.removeItemAtPath("$dir/$entry", error = null)
        }
      }
    }
  }

  override suspend fun write(fileName: String, content: String) {
    withContext(ioDispatcher) {
      val fm = NSFileManager.defaultManager
      fm.createDirectoryAtPath(
        dataDir,
        withIntermediateDirectories = true,
        attributes = null,
        error = null,
      )
      val sink = GzipSink(FileSystem.SYSTEM.sink("$dataDir/$fileName".toPath())).buffer()
      try {
        sink.writeUtf8(content)
      } finally {
        sink.close()
      }
    }
  }
}
