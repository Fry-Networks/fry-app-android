package com.frynetworks.fryapp.wifi

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import com.frynetworks.fryapp.auth.FingerprintBinder
import com.frynetworks.fryapp.auth.SignOutUseCase
import com.frynetworks.fryapp.ble.BleScanner
import com.frynetworks.fryapp.data.SettingsRepository
import com.frynetworks.fryapp.fakes.FakeMinerRepository
import com.frynetworks.fryapp.fakes.FakeRewardsRepository
import com.frynetworks.fryapp.fakes.FakeStakeRepository
import com.frynetworks.fryapp.fakes.TestSession
import com.frynetworks.fryapp.fakes.fixedClock
import com.frynetworks.fryapp.ui.miners.detail.MinerDetailViewModel
import com.frynetworks.fryapp.ui.settings.SettingsViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

/**
 * Reproduces defensive lifecycle and UI concurrency bugs:
 * 1. WifiProvisioner receiving an empty/null JSON body from GET /info must emit SoftApEvent.Failed (not NPE).
 * 2. BleScanner.scan() must survive stopScan() throwing IllegalStateException when Bluetooth turns off mid-scan.
 * 3. SettingsViewModel.rebindDevice() must reset busy=false even if binder.rebind() throws unexpectedly.
 * 4. MinerDetailViewModel.runAction() must clear any unconsumed previous actionMessage before running a new action.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WifiAndUiHygieneRaceTest {

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun tearDown() = Dispatchers.resetMain()

    @SuppressLint("NewApi")
    @Test
    fun `WifiProvisioner emits Failed instead of NPE when GET info returns empty body`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody(""))
        server.start()
        mockkConstructor(WifiNetworkSpecifier.Builder::class, NetworkRequest.Builder::class)
        try {
            every { anyConstructed<WifiNetworkSpecifier.Builder>().setSsid(any()) } answers { self as WifiNetworkSpecifier.Builder }
            every { anyConstructed<WifiNetworkSpecifier.Builder>().build() } returns mockk(relaxed = true)
            every { anyConstructed<NetworkRequest.Builder>().addTransportType(any()) } answers { self as NetworkRequest.Builder }
            every { anyConstructed<NetworkRequest.Builder>().removeCapability(any()) } answers { self as NetworkRequest.Builder }
            every { anyConstructed<NetworkRequest.Builder>().setNetworkSpecifier(any<android.net.NetworkSpecifier>()) } answers { self as NetworkRequest.Builder }
            every { anyConstructed<NetworkRequest.Builder>().build() } returns mockk(relaxed = true)

            val redirecting = object : SocketFactory() {
                override fun createSocket(): Socket = object : Socket() {
                    override fun connect(endpoint: SocketAddress, timeout: Int) =
                        super.connect(InetSocketAddress(server.hostName, server.port), timeout)
                }
                override fun createSocket(host: String?, port: Int): Socket = createSocket()
                override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = createSocket()
                override fun createSocket(host: InetAddress?, port: Int): Socket = createSocket()
                override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = createSocket()
            }
            val network = mockk<Network>()
            every { network.socketFactory } returns redirecting
            val connectivity = mockk<ConnectivityManager>(relaxed = true)
            every { connectivity.requestNetwork(any<NetworkRequest>(), any<ConnectivityManager.NetworkCallback>(), any<Int>()) } answers {
                secondArg<ConnectivityManager.NetworkCallback>().onAvailable(network)
            }
            val context = mockk<Context>(relaxed = true)
            every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns connectivity

            val events = WifiProvisioner(context).joinAndProvision("FRY-SETUP-ABCDEF", "home", "secret", "WALLET", null, null).toList()

            assertTrue("expected SoftApEvent.Failed, got $events", events.singleOrNull() is SoftApEvent.Failed)
        } finally {
            unmockkConstructor(WifiNetworkSpecifier.Builder::class, NetworkRequest.Builder::class)
            server.shutdown()
        }
    }

    @Test
    fun `BleScanner survives stopScan throwing IllegalStateException when BT adapter turns off`() = runTest {
        mockkConstructor(ScanFilter.Builder::class, ScanSettings.Builder::class, android.os.ParcelUuid::class)
        try {
            every { anyConstructed<ScanFilter.Builder>().setServiceUuid(any()) } answers { self as ScanFilter.Builder }
            every { anyConstructed<ScanFilter.Builder>().build() } returns mockk(relaxed = true)
            every { anyConstructed<ScanSettings.Builder>().setScanMode(any()) } answers { self as ScanSettings.Builder }
            every { anyConstructed<ScanSettings.Builder>().build() } returns mockk(relaxed = true)

            val leScanner = mockk<BluetoothLeScanner>(relaxed = true)
            every { leScanner.startScan(any<List<ScanFilter>>(), any<ScanSettings>(), any<ScanCallback>()) } returns Unit
            every { leScanner.stopScan(any<ScanCallback>()) } throws IllegalStateException("BT Adapter is not turned ON")
            val adapter = mockk<BluetoothAdapter>()
            every { adapter.bluetoothLeScanner } returns leScanner
            val manager = mockk<BluetoothManager>()
            every { manager.adapter } returns adapter
            val context = mockk<Context>()
            every { context.getSystemService(Context.BLUETOOTH_SERVICE) } returns manager

            // Letting the 15 s scan window complete triggers awaitClose -> stopScan().
            // If Bluetooth turned off mid-scan, stopScan() throws IllegalStateException; the flow must finish cleanly.
            val found = BleScanner(context).scan().toList()
            assertEquals(emptyList<Any>(), found)
        } finally {
            unmockkConstructor(ScanFilter.Builder::class, ScanSettings.Builder::class, android.os.ParcelUuid::class)
        }
    }

    @Test
    fun `SettingsViewModel rebindDevice resets busy false if rebind throws unexpectedly`() = runTest {
        val settingsRepo = mockk<SettingsRepository>(relaxed = true)
        every { settingsRepo.getDefaultWallet() } returns ""
        every { settingsRepo.getOlostepOptIn() } returns false
        val session = TestSession.signedIn()
        val signOut = mockk<SignOutUseCase>(relaxed = true)
        val binder = mockk<FingerprintBinder>()
        coEvery { binder.rebind() } throws RuntimeException("keystore unavailable")
        val vm = SettingsViewModel(settingsRepo, session, signOut, binder, FakeMinerRepository(), FakeRewardsRepository())

        vm.rebindDevice()

        assertFalse("busy must be reset after rebind failure", vm.account.value.busy)
        assertTrue("user should see failure message", vm.account.value.message != null)
    }

    @Test
    fun `MinerDetailViewModel clears stale actionMessage before running a new action`() = runTest {
        val key = "FEM-ABCDEFGHIJKLMNOPQRSTUVWXYZ012345"
        val miners = FakeMinerRepository()
        val rewards = FakeRewardsRepository()
        val stakes = FakeStakeRepository().apply {
            withdrawResponse = com.frynetworks.fryapp.data.dashboard.model.StakeSubmitResponse(success = true, message = "ok", txId = "WITHDRAWTX123456")
        }
        val session = TestSession.signedIn()
        val vm = MinerDetailViewModel(key, miners, rewards, stakes, session, fixedClock(1_757_592_000_000L))

        // First action sets a custom actionMessage ("Withdrawal submitted (tx WITHDRAW…).") and is NOT yet consumed.
        vm.withdraw(com.frynetworks.fryapp.domain.StakeContext.Registration)
        assertTrue(vm.uiState.value.actionMessage!!.startsWith("Withdrawal submitted"))

        // Second action runs before snackbar was consumed — must show "Miner renamed.", NOT the stale withdrawal message!
        vm.rename("Garage Miner")
        assertEquals("Miner renamed.", vm.uiState.value.actionMessage)
    }
}
