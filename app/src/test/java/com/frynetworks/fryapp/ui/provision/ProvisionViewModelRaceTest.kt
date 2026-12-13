package com.frynetworks.fryapp.ui.provision

import com.frynetworks.fryapp.ble.BleDeviceInfo
import com.frynetworks.fryapp.ble.BleProvisioner
import com.frynetworks.fryapp.ble.ProvState
import com.frynetworks.fryapp.ble.ProvisionEvent
import com.frynetworks.fryapp.data.Device
import com.frynetworks.fryapp.data.DeviceRepository
import com.frynetworks.fryapp.data.SettingsRepository
import com.frynetworks.fryapp.data.Transport
import com.frynetworks.fryapp.data.keys.KeyCheckResult
import com.frynetworks.fryapp.data.keys.KeyChecker
import com.frynetworks.fryapp.provisioning.HandoffOutcome
import com.frynetworks.fryapp.provisioning.HandoffWatcher
import com.frynetworks.fryapp.provisioning.ProvStatus
import com.frynetworks.fryapp.wifi.WifiProvisioner
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Reproduces ProvisionViewModel state-clobber and key-checker crash bugs:
 * 1. A late Handoff/Failed event emitted after StatusUpdate(CONNECTED) must NEVER clobber
 *    ProvisionUiState.Success or overwrite the persisted CONNECTED device status back to CONNECTING.
 * 2. An unexpected exception thrown by KeyChecker must become KeyCheckResult.Unverifiable instead of crashing viewModelScope.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProvisionViewModelRaceTest {

    private val wallet = "HXWYLLZDPTM5OXS3DPARMTG52RSBMMCQNKT4L2LZRRXYPNAWJBT6VIW6WU"
    private val boardKey = "FEM-TESTKEY0000000000000000000000002"

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `late Handoff after Connected does not clobber Success or downgrade persisted device status`() = runTest {
        val persisted = mutableListOf<Device>()
        val repo = mockk<DeviceRepository>()
        coEvery { repo.upsert(any()) } answers { persisted += firstArg<Device>() }
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.hasOlostepChoice() } returns false
        val ble = mockk<BleProvisioner>()
        every { ble.provision(any(), any(), any(), any()) } returns flow {
            emit(ProvisionEvent.DeviceInfo(BleDeviceInfo("FRY-ESP32-1", "ESP32", "0.4.0", boardKey)))
            emit(ProvisionEvent.StatusUpdate(ProvStatus(ProvState.CONNECTED)))
            emit(ProvisionEvent.Handoff)
        }
        val wifi = mockk<WifiProvisioner>(relaxed = true)
        var handoffCalls = 0
        val watcher = HandoffWatcher { handoffCalls++; HandoffOutcome.NOT_SEEN }
        val vm = ProvisionViewModel(ble, wifi, repo, settings, ProvisionServices(handoff = watcher))

        vm.submit("AA:BB:CC:DD:EE:FF", Transport.BLE, "lab", "pass", wallet)

        assertEquals(ProvisionUiState.Success(boardKey), vm.state.value)
        assertEquals("handoff watcher must not be invoked after Connected", 0, handoffCalls)
        assertEquals("persisted device status must stay CONNECTED (3)", listOf(3), persisted.map { it.status })
    }

    @Test
    fun `KeyChecker throwing an unexpected exception yields Unverifiable instead of crashing`() = runTest {
        val ble = mockk<BleProvisioner>(relaxed = true)
        val wifi = mockk<WifiProvisioner>(relaxed = true)
        val repo = mockk<DeviceRepository>(relaxed = true)
        val settings = mockk<SettingsRepository>(relaxed = true)
        val failingChecker = KeyChecker { throw RuntimeException("unexpected parser crash") }
        val vm = ProvisionViewModel(ble, wifi, repo, settings, ProvisionServices(keyChecker = failingChecker))

        vm.checkKey(boardKey)

        val done = vm.keyCheck.value as? KeyCheckUi.Done
        assertTrue("expected KeyCheckUi.Done(Unverifiable), got ${vm.keyCheck.value}", done?.result is KeyCheckResult.Unverifiable)
    }
}
