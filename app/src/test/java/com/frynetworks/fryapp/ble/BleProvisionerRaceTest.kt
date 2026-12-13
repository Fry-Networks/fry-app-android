package com.frynetworks.fryapp.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reproduces BLE provisioning concurrency and lifecycle races:
 * 1. Immediate GATT disconnect right after WALLET write ack (before coroutine resumes) must emit Handoff, not Failed.
 * 2. Disconnect during LINK_HOLD_AFTER_CONNECTED_MS after terminal CONNECTED must not emit spurious Handoff/Failed.
 * 3. BleProvisioner.provision() flow must close cleanly once its session ends instead of hanging in awaitClose forever.
 * 4. connectGatt returning null must emit ProvisionEvent.Failed rather than crashing with NPE.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BleProvisionerRaceTest {

    private val boardKey = "FEM-TESTKEY0000000000000000000000002"
    private val wallet = "HXWYLLZDPTM5OXS3DPARMTG52RSBMMCQNKT4L2LZRRXYPNAWJBT6VIW6WU"

    @Test
    fun `immediate disconnect right after WALLET write ack emits Handoff instead of Failed`() = runTest {
        val board = FakeGattBoard(backgroundScope, boardKey, statusJson = null, mtuGranted = true)
        // Override writeCharacteristic so WALLET ack is immediately followed on the same callback turn
        // by STATE_DISCONNECTED (board drops BLE as soon as it acks the commit write, before the
        // coroutine thread resumes past opMutex.withLock).
        every { board.gatt.writeCharacteristic(any<BluetoothGattCharacteristic>()) } answers {
            val c = firstArg<BluetoothGattCharacteristic>()
            val u = c.uuid
            if (u == FryGattContract.CHAR_WALLET) {
                board.callback.onCharacteristicWrite(board.gatt, c, BluetoothGatt.GATT_SUCCESS)
                board.callback.onConnectionStateChange(board.gatt, 19, BluetoothProfile.STATE_DISCONNECTED)
            } else {
                board.callback.onCharacteristicWrite(board.gatt, c, BluetoothGatt.GATT_SUCCESS)
            }
            true
        }

        val events = withTimeoutOrNull(10_000) {
            BleProvisioner(board.context).provision("AA:BB:CC:DD:EE:FF", "lab", "pass", wallet).toList()
        }

        assertNotNull("provision flow should complete cleanly after handoff", events)
        assertTrue("expected Handoff, got $events", events!!.any { it is ProvisionEvent.Handoff })
        assertFalse("must not emit Failed on post-wallet disconnect: $events", events.any { it is ProvisionEvent.Failed })
    }

    @Test
    fun `disconnect during post-Connected link hold does not emit spurious Handoff`() = runTest {
        val board = FakeGattBoard(backgroundScope, boardKey, statusJson = null, mtuGranted = true)
        val events = mutableListOf<ProvisionEvent>()

        val collector = launch {
            BleProvisioner(board.context).provision("AA:BB:CC:DD:EE:FF", "lab", "pass", wallet).collect { event ->
                events += event
                if (event is ProvisionEvent.StatusUpdate && event.status.state == ProvState.CONNECTED) {
                    // Board drops BLE during the 5 s LINK_HOLD_AFTER_CONNECTED_MS window.
                    board.callback.onConnectionStateChange(board.gatt, 19, BluetoothProfile.STATE_DISCONNECTED)
                }
            }
        }
        val completed = withTimeoutOrNull(20_000) { collector.join(); true }

        assertNotNull("provision flow should terminate cleanly after Connected", completed)
        assertTrue("expected Connected status, got $events", events.any { it is ProvisionEvent.StatusUpdate && it.status.state == ProvState.CONNECTED })
        assertFalse("post-Connected disconnect must not emit spurious Handoff: $events", events.any { it is ProvisionEvent.Handoff })
        assertFalse("post-Connected disconnect must not emit spurious Failed: $events", events.any { it is ProvisionEvent.Failed })
    }

    @Test
    fun `provision flow completes cleanly on terminal Connected without hanging in awaitClose`() = runTest {
        val board = FakeGattBoard(backgroundScope, boardKey, statusJson = null, mtuGranted = true)

        val events = withTimeoutOrNull(20_000) {
            BleProvisioner(board.context).provision("AA:BB:CC:DD:EE:FF", "lab", "pass", wallet).toList()
        }

        assertNotNull("provision flow hung in awaitClose after terminal Connected", events)
        assertTrue(events!!.any { it is ProvisionEvent.StatusUpdate && it.status.state == ProvState.CONNECTED })
    }

    @Test
    fun `connectGatt returning null emits Failed instead of crashing`() = runTest {
        val device = mockk<BluetoothDevice>()
        every { device.bondState } returns BluetoothDevice.BOND_NONE
        every { device.connectGatt(any(), any(), any(), any()) } returns null
        val adapter = mockk<BluetoothAdapter>()
        every { adapter.getRemoteDevice(any<String>()) } returns device
        val manager = mockk<BluetoothManager>()
        every { manager.adapter } returns adapter
        val context = mockk<Context>()
        every { context.getSystemService(Context.BLUETOOTH_SERVICE) } returns manager

        val events = withTimeoutOrNull(10_000) {
            BleProvisioner(context).provision("AA:BB:CC:DD:EE:FF", "lab", "pass", wallet).toList()
        }

        assertNotNull("flow should terminate cleanly when connectGatt returns null", events)
        assertEquals(1, events!!.filterIsInstance<ProvisionEvent.Failed>().size)
    }

    @Test
    fun `stale disconnect from retired GATT after status-133 retry does not abort healthy retry connection`() = runTest {
        val board = FakeGattBoard(backgroundScope, boardKey, statusJson = null, mtuGranted = true)
        every { board.gatt.discoverServices() } answers {
            board.callback.onServicesDiscovered(board.gatt, BluetoothGatt.GATT_SUCCESS)
            true
        }
        val retiredGatt = mockk<BluetoothGatt>(relaxed = true)
        val manager = board.context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val device = manager.adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
        var attempts = 0
        every { device.connectGatt(any(), any(), any(), any()) } answers {
            attempts++
            val cb = thirdArg<android.bluetooth.BluetoothGattCallback>()
            board.callback = cb
            if (attempts == 1) {
                // First connectGatt fails with transient GATT status 133 on retiredGatt.
                cb.onConnectionStateChange(retiredGatt, 133, BluetoothProfile.STATE_DISCONNECTED)
                retiredGatt
            } else {
                // Second connectGatt succeeds on board.gatt; then a stale disconnect arrives for retiredGatt!
                cb.onConnectionStateChange(board.gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
                cb.onConnectionStateChange(retiredGatt, 19, BluetoothProfile.STATE_DISCONNECTED)
                board.gatt
            }
        }

        val events = withTimeoutOrNull(20_000) {
            BleProvisioner(board.context).provision("AA:BB:CC:DD:EE:FF", "lab", "pass", wallet).toList()
        }

        assertNotNull("provision flow should complete after status-133 retry", events)
        assertEquals(2, attempts)
        assertTrue("expected Connected after retry, got $events", events!!.any { it is ProvisionEvent.StatusUpdate && it.status.state == ProvState.CONNECTED })
        assertFalse("stale retiredGatt disconnect must not emit Failed: $events", events.any { it is ProvisionEvent.Failed })
    }

    @Test
    fun `late callback from first session after stale-bond retry is dropped`() = runTest {
        val board = FakeGattBoard(backgroundScope, boardKey, statusJson = null, mtuGranted = true)
        every { board.gatt.discoverServices() } answers {
            board.callback.onServicesDiscovered(board.gatt, BluetoothGatt.GATT_SUCCESS)
            true
        }
        board.bondState = BluetoothDevice.BOND_BONDED
        board.staleBond = true
        val firstGatt = mockk<BluetoothGatt>(relaxed = true)
        val manager = board.context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val device = manager.adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
        var firstCallback: android.bluetooth.BluetoothGattCallback? = null
        var attempts = 0
        every { device.connectGatt(any(), any(), any(), any()) } answers {
            attempts++
            val cb = thirdArg<android.bluetooth.BluetoothGattCallback>()
            board.callback = cb
            if (attempts == 1) {
                firstCallback = cb
                // First session drops bond and fails with status 22.
                board.bondState = BluetoothDevice.BOND_NONE
                cb.onConnectionStateChange(firstGatt, 22, BluetoothProfile.STATE_DISCONNECTED)
                firstGatt
            } else {
                // Retry session starts; now a late bogus ERROR status notification fires on firstCallback!
                val errChar = mockk<BluetoothGattCharacteristic>(relaxed = true)
                every { errChar.uuid } returns FryGattContract.CHAR_STATUS
                every { errChar.value } returns byteArrayOf(4, 2) // ProvState.ERROR
                firstCallback?.onCharacteristicChanged(firstGatt, errChar)
                cb.onConnectionStateChange(board.gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
                board.gatt
            }
        }

        val events = withTimeoutOrNull(20_000) {
            BleProvisioner(board.context).provision("AA:BB:CC:DD:EE:FF", "lab", "pass", wallet).toList()
        }

        assertNotNull("retry session should complete cleanly", events)
        assertEquals(2, attempts)
        assertTrue("expected Connected from retry session, got $events", events!!.any { it is ProvisionEvent.StatusUpdate && it.status.state == ProvState.CONNECTED })
        assertFalse(
            "late ERROR notification from retired first session must not leak into retry flow: $events",
            events.any { it is ProvisionEvent.StatusUpdate && it.status.state == ProvState.ERROR },
        )
    }
}
