package com.frynetworks.fryapp.ui.miners.stake

import com.frynetworks.fryapp.data.dashboard.model.Product
import com.frynetworks.fryapp.data.dashboard.model.ProductReward
import com.frynetworks.fryapp.data.dashboard.model.ProductStake
import com.frynetworks.fryapp.data.dashboard.model.ProductTokens
import com.frynetworks.fryapp.domain.FryAsset
import com.frynetworks.fryapp.domain.StakeContext
import com.frynetworks.fryapp.fakes.FakeAlgodRepository
import com.frynetworks.fryapp.fakes.FakeMinerRepository
import com.frynetworks.fryapp.fakes.FakeRewardsRepository
import com.frynetworks.fryapp.fakes.FakeStakeRepository
import com.frynetworks.fryapp.fakes.FakeWalletBridge
import com.frynetworks.fryapp.fakes.OptInBlobs
import com.frynetworks.fryapp.fakes.TEST_ADDRESS
import com.frynetworks.fryapp.fakes.TestSession
import com.frynetworks.fryapp.fakes.fixedClock
import com.frynetworks.fryapp.wallet.TxnToSign
import com.frynetworks.fryapp.wallet.WalletBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.math.BigDecimal

/**
 * Reproduces the StakeViewModel.optIn() re-entrancy and mid-submit cancellation race:
 * While runOptIn() is suspended inside bridge.submit(), uiState.state remained StakeState.OptInRequired,
 * leaving canCancel=true and optIn() unguarded — a second tap or cancel() killed the in-flight submit!
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StakeOptInRaceTest {

    private val key = "FEM-ABCDEFGHIJKLMNOPQRSTUVWXYZ012345"
    private val asset = FryAsset.TFRY
    private val blob = OptInBlobs.signed(asset.id)
    private val blobId = OptInBlobs.txId(blob)

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `double-tapping optIn or calling cancel while opt-in submit is in flight is ignored`() = runTest {
        val miners = FakeMinerRepository().apply {
            products = mapOf(
                key to Product(
                    key = "FEM",
                    reward = ProductReward(
                        stake = ProductStake(stakeOne = BigDecimal("5"), stakeTwo = BigDecimal("20"), register = BigDecimal("40"), node = BigDecimal("100")),
                        tokens = ProductTokens(stake = "tFRY", reward = "tFRY", register = "tFRY", node = "fNODE"),
                    ),
                ),
            )
        }
        val rewards = FakeRewardsRepository().apply { priceTable = mapOf(asset.id to BigDecimal("0.5")) }
        val stakes = FakeStakeRepository()
        val algod = FakeAlgodRepository()
        val session = TestSession.signedIn()
        val fake = FakeWalletBridge().apply { reconnectAddress = TEST_ADDRESS }

        val submitGate = CompletableDeferred<Unit>()
        var optInSubmits = 0
        var optInCancelled = false
        val bridge: WalletBridge = object : WalletBridge by fake {
            override suspend fun signTxns(groups: List<List<TxnToSign>>): List<List<String?>> {
                val only = groups.singleOrNull()?.singleOrNull()
                return if (only != null && only.txnB64.startsWith("optin|")) listOf(listOf(blob)) else fake.signTxns(groups)
            }

            override suspend fun submit(signedB64: List<String>, waitRounds: Int): List<String> {
                if (signedB64.singleOrNull() == blob) {
                    optInSubmits++
                    try {
                        submitGate.await()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        optInCancelled = true
                        throw e
                    }
                    algod.markOptedIn(asset.id, 200_000_000L)
                    return listOf(blobId)
                }
                return listOf("STAKETX")
            }
        }

        val vm = StakeViewModel(miners, rewards, stakes, algod, bridge, session, fixedClock(1_757_592_000_000L), openUri = {})
        vm.start(key, StakeContext.Registration, byod = false)
        vm.confirm()

        // First tap starts optIn() and suspends inside submit() (note pendingSummary is now null!).
        vm.optIn()
        assertEquals(1, optInSubmits)
        assertFalse("canCancel must be false while opt-in is in flight", vm.uiState.value.canCancel)

        // Rapid second tap AND cancel attempt while submit is in flight must BOTH be ignored!
        vm.optIn()
        vm.cancel()
        assertFalse("in-flight opt-in must not be cancelled by double-tap or cancel()", optInCancelled)
        assertEquals("second tap must not start a duplicate opt-in", 1, optInSubmits)

        submitGate.complete(Unit)
        assertEquals(1, optInSubmits)
    }
}
