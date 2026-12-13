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
}
