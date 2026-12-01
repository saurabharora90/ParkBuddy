package dev.bongballe.parkbuddy.data.sf.di

import dev.bongballe.parkbuddy.DispatcherType
import dev.bongballe.parkbuddy.data.io.DataFileReader
import dev.bongballe.parkbuddy.data.io.IosDataFileReader
import dev.bongballe.parkbuddy.qualifier.WithDispatcherType
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher

@ContributesTo(AppScope::class)
interface IosSfFileReaderProvider {

  @Provides
  @SingleIn(AppScope::class)
  fun provideDataFileReader(
    @WithDispatcherType(DispatcherType.IO) ioDispatcher: CoroutineDispatcher
  ): DataFileReader = IosDataFileReader("sf-data", ioDispatcher)
}
