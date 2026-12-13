package com.frynetworks.fryapp.data.dashboard.repo.impl

import com.frynetworks.fryapp.data.DeviceDao
import com.frynetworks.fryapp.data.dashboard.api.DashboardApi
import com.frynetworks.fryapp.data.dashboard.db.AssetTotalsCacheDao
import com.frynetworks.fryapp.data.dashboard.db.AssetTotalsCacheEntity
import com.frynetworks.fryapp.data.dashboard.db.MinerDetailCacheDao
import com.frynetworks.fryapp.data.dashboard.db.MinerDetailCacheEntity
import com.frynetworks.fryapp.data.dashboard.db.RemoteMinerDao
import com.frynetworks.fryapp.data.dashboard.db.RemoteMinerEntity
import com.frynetworks.fryapp.data.dashboard.db.RewardSummaryCacheDao
import com.frynetworks.fryapp.data.dashboard.db.RewardSummaryCacheEntity
import com.frynetworks.fryapp.fakes.FakeMinerRepository
import com.frynetworks.fryapp.fakes.FakeRewardsRepository
import com.frynetworks.fryapp.fakes.TestSession
import com.frynetworks.fryapp.fakes.fixedClock
import com.frynetworks.fryapp.network.dashboard.SessionEvent
import com.frynetworks.fryapp.network.dashboard.SessionEventBus
import com.frynetworks.fryapp.ui.miners.MinersViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import retrofit2.Response

/**
 * Reproduces stale-user cache poisoning races on sign-out / account switch:
 * 1. An in-flight MinerRepositoryImpl.refresh() that resolves after the user signed out (or switched
 *    wallets) must NOT write the previous user's rows into Room or fleet state.
 * 2. An in-flight RewardsRepositoryImpl.refreshAssetTotals() resolving after sign-out must NOT
 *    write the previous user's totals into Room.
 * 3. MinersViewModel must cancel an in-flight refresh when SessionEvent.Expired arrives so it does
 *    not overwrite `loaded`/`lastRefreshAt` after the session was cleared.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MinerRefreshSignOutRaceTest {

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun tearDown() = Dispatchers.resetMain()

    private fun jsonResp(body: String) = Response.success(body.toResponseBody("application/json".toMediaType()))

    @Test
    fun `in-flight MinerRepositoryImpl refresh resolving after sign-out does not poison Room cache`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var currentAddr: String? = "USER_A"
        val api = mockk<DashboardApi>()
        coEvery { api.listDevices(any()) } coAnswers {
            gate.await()
            jsonResp("""{"miner_keys":[{"miner_key":"FEM-USER-A-MINER"}]}""")
        }
        val remoteDao = mockk<RemoteMinerDao>(relaxed = true)
        every { remoteDao.observeAll() } returns emptyFlow()
        val detailDao = mockk<MinerDetailCacheDao>(relaxed = true)
        val summaryDao = mockk<RewardSummaryCacheDao>(relaxed = true)
        val deviceDao = mockk<DeviceDao>(relaxed = true)
        val rewards = FakeRewardsRepository()

        val repo = MinerRepositoryImpl(
            api = api,
            remoteDao = remoteDao,
            detailDao = detailDao,
            summaryDao = summaryDao,
            deviceDao = deviceDao,
            rewards = rewards,
            sessionAddress = { currentAddr },
        )

        val job = async { repo.refresh() }
        runCurrent()
        // User A signs out and cache is cleared while listDevices is in flight
        currentAddr = null
        repo.clearCache()
        gate.complete(Unit)
        job.await()

        coVerify(exactly = 0) { remoteDao.upsertAll(any<List<RemoteMinerEntity>>()) }
        coVerify(exactly = 0) { detailDao.upsertAll(any<List<MinerDetailCacheEntity>>()) }
    }

    @Test
    fun `in-flight RewardsRepositoryImpl refreshAssetTotals resolving after sign-out does not poison Room cache`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var currentAddr: String? = "USER_A"
        val api = mockk<DashboardApi>()
        coEvery { api.assetTotals(any()) } coAnswers {
            gate.await()
            jsonResp("""{"totals":{"924268058":100}}""")
        }
        val summaryDao = mockk<RewardSummaryCacheDao>(relaxed = true)
        val totalsDao = mockk<AssetTotalsCacheDao>(relaxed = true)
        val repo = RewardsRepositoryImpl(api = api, summaryDao = summaryDao, totalsDao = totalsDao, sessionAddress = { currentAddr })

        val job = async { repo.refreshAssetTotals() }
        runCurrent()
        currentAddr = null
        repo.clearCache()
        gate.complete(Unit)
        job.await()

        coVerify(exactly = 0) { totalsDao.upsert(any<AssetTotalsCacheEntity>()) }
    }

    @Test
    fun `MinersViewModel cancels in-flight refresh on SessionEvent Expired`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var refreshCancelled = false
        val session = TestSession.signedIn()
        val bus = SessionEventBus()
        val backingMiners = FakeMinerRepository()
        val miners = object : com.frynetworks.fryapp.data.dashboard.repo.MinerRepository by backingMiners {
            override suspend fun refresh() {
                try {
                    gate.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    refreshCancelled = true
                    throw e
                }
            }
        }
        val rewards = FakeRewardsRepository()
        val vm = MinersViewModel(miners, rewards, session, bus, fixedClock(1_757_592_000_000L))

        assertEquals(true, vm.uiState.value.isRefreshing)
        bus.emit(SessionEvent.Expired)

        assertEquals("in-flight refresh should be cancelled on SessionEvent.Expired", true, refreshCancelled)
        assertFalse(vm.uiState.value.isRefreshing)
        assertFalse(vm.uiState.value.signedIn)
        assertNull(vm.uiState.value.error)
    }
}
