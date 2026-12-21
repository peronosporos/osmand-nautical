package net.osmand.plus.plugins.nautical.dr.viewmodel

import androidx.lifecycle.viewModelScope
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import net.osmand.plus.OsmandApplication
import net.osmand.plus.plugins.nautical.dr.engine.FixSource
import net.osmand.plus.plugins.nautical.network.LivePerformanceData
import net.osmand.plus.plugins.nautical.repository.SailingPerformanceRepository
import net.osmand.plus.settings.backend.TestOsmandSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeadReckoningViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private fun testApp(): OsmandApplication {
        val app = mockk<OsmandApplication>(relaxed = true)
        // The view model reads persisted DR state through OsmandSettings
        // preference fields, which mockk cannot intercept; a real settings
        // object over an in-memory SettingsAPI provides the defaults.
        every { app.settings } returns TestOsmandSettings.create(app)
        return app
    }

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `viewModel should start in GPS mode when repository has data`() = runTest(testDispatcher) {
        val repo = mockk<SailingPerformanceRepository>()
        val flow = MutableStateFlow(LivePerformanceData(latitude = 50.0, longitude = 0.0))
        every { repo.livePerformanceData } returns flow
        
        val app = testApp()
        val viewModel = DeadReckoningViewModel(app, repo)
        
        try {
            // Run the queued collectors without fast-forwarding virtual time:
            // the watchdog and projection loops reschedule forever, so
            // advanceUntilIdle would never return.
            testDispatcher.scheduler.runCurrent()
            
            val state = viewModel.uiState.value
            assertEquals(FixSource.GPS, state.source)
            assertEquals(50.0, state.latitude ?: 0.0, 0.0001)
        } finally {
            // The watchdog schedules itself every second on the shared test
            // scheduler. runTest keeps advancing the scheduler until idle
            // after the body completes, and the re-arming delay would keep
            // it busy forever (the 10s timeout cannot preempt a
            // non-suspending spin). Kill the scope before that happens.
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun `viewModel should transition to DR after 3 seconds of GPS loss`() = runTest(testDispatcher) {
        val repo = mockk<SailingPerformanceRepository>()
        val now = System.currentTimeMillis()
        // The last valid fix is already older than the 3 second staleness
        // window. The watchdog compares real timestamps, so virtual time
        // cannot be used to age the fix.
        val flow = MutableStateFlow(
            LivePerformanceData(latitude = 50.0, longitude = 0.0, timestamp = now - 5000)
        )
        every { repo.livePerformanceData } returns flow
        
        val app = testApp()
        val viewModel = DeadReckoningViewModel(app, repo)

        try {
            testDispatcher.scheduler.runCurrent()
            assertEquals(FixSource.GPS, viewModel.uiState.value.source)

            // Simulate GPS loss: coordinates stop arriving.
            flow.value = LivePerformanceData(latitude = null, longitude = null, timestamp = now - 4000)

            // The staleness branch fires on the next collect pass (the last
            // valid fix is more than 3 seconds old) and the projection
            // coroutine publishes the dead reckoning state.
            testDispatcher.scheduler.runCurrent()

            assertEquals(FixSource.DEAD_RECKONING, viewModel.uiState.value.source)
        } finally {
            // Same scheduler hazard as the GPS test: the projection loop
            // and the watchdog re-arm forever on the test scheduler.
            viewModel.viewModelScope.cancel()
        }
    }

    private fun persistedDrApp(startTime: Long, persistTime: Long): OsmandApplication {
        val app = mockk<OsmandApplication>(relaxed = true)
        val settings = TestOsmandSettings.create(app)
        every { app.settings } returns settings
        if (startTime != 0L) settings.NAUTICAL_DR_START_TIME.set(startTime)
        if (persistTime != 0L) settings.NAUTICAL_DR_LAST_PERSIST_TIME.set(persistTime)
        settings.NAUTICAL_DR_LAST_LAT.set(37.9)
        settings.NAUTICAL_DR_LAST_LON.set(23.7)
        return app
    }

    @Test
    fun `viewModel should resume a recently persisted long-running DR session`() = runTest(testDispatcher) {
        // A session ten minutes old is beyond the old five-minute SESSION
        // window, but the persisted fix was written 20 s ago: recovery must
        // work for long sessions, which is where a crash hurts most.
        val repo = mockk<SailingPerformanceRepository>()
        every { repo.livePerformanceData } returns MutableStateFlow(LivePerformanceData())
        val now = System.currentTimeMillis()
        val app = persistedDrApp(startTime = now - 600_000L, persistTime = now - 20_000L)

        val viewModel = DeadReckoningViewModel(app, repo)

        try {
            testDispatcher.scheduler.runCurrent()
            assertEquals(FixSource.DEAD_RECKONING, viewModel.uiState.value.source)
            assertEquals(37.9, viewModel.uiState.value.latitude ?: 0.0, 0.0001)
            assertEquals(23.7, viewModel.uiState.value.longitude ?: 0.0, 0.0001)
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun `viewModel should not resume when the persisted fix itself is stale`() = runTest(testDispatcher) {
        val repo = mockk<SailingPerformanceRepository>()
        every { repo.livePerformanceData } returns MutableStateFlow(LivePerformanceData())
        val now = System.currentTimeMillis()
        val app = persistedDrApp(startTime = now - 1_200_000L, persistTime = now - 600_000L)

        val viewModel = DeadReckoningViewModel(app, repo)

        try {
            testDispatcher.scheduler.runCurrent()
            assertEquals(FixSource.GPS, viewModel.uiState.value.source)
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun `viewModel should fall back to session start for legacy persisted fixes`() = runTest(testDispatcher) {
        // A fix persisted by a version that did not yet record the persist
        // time (preference absent/zero) keeps the old behavior: recovery is
        // gated on the session age instead.
        val repo = mockk<SailingPerformanceRepository>()
        every { repo.livePerformanceData } returns MutableStateFlow(LivePerformanceData())
        val now = System.currentTimeMillis()
        val app = persistedDrApp(startTime = now - 60_000L, persistTime = 0L)

        val viewModel = DeadReckoningViewModel(app, repo)

        try {
            testDispatcher.scheduler.runCurrent()
            assertEquals(FixSource.DEAD_RECKONING, viewModel.uiState.value.source)
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun `resumed session charges the crash gap on its first step`() = runTest(testDispatcher) {
        val repo = mockk<SailingPerformanceRepository>()
        val now = System.currentTimeMillis()
        // Telemetry provides a 1 m/s due-north vector but no GPS fix, so
        // the only motion comes from the projection. The persisted fix is
        // 20 s old: the first resumed step must advance it by the FULL
        // crash gap (about 20 m north), not by one nominal second.
        val flow = MutableStateFlow(
            LivePerformanceData(
                latitude = null,
                longitude = null,
                speedThroughWater = 1.0,
                headingTrue = 0.0
            )
        )
        every { repo.livePerformanceData } returns flow
        val app = persistedDrApp(startTime = now - 600_000L, persistTime = now - 20_000L)

        val viewModel = DeadReckoningViewModel(app, repo)

        try {
            testDispatcher.scheduler.runCurrent()
            val state = viewModel.uiState.value
            assertEquals(FixSource.DEAD_RECKONING, state.source)
            // Great-circle destination from (37.9, 23.7) bearing 0 at
            // 1 m/s for 20 s (37.90017986); the tolerance also covers
            // scheduler jitter between fixture setup and the first
            // projection step. The pre-fix behavior, a nominal 1 s step
            // (37.90000899, about 1 m), misses this band by an order of
            // magnitude.
            assertEquals(37.90018, state.latitude ?: 0.0, 0.00005)
            // Due-north along the meridian leaves the longitude unchanged.
            assertEquals(23.7, state.longitude ?: 0.0, 0.000001)
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }
}
