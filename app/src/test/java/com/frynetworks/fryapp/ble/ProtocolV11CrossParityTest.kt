package com.frynetworks.fryapp.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import com.frynetworks.fryapp.domain.MinerKeyFormat
import com.frynetworks.fryapp.domain.MinerKeyInput
import com.frynetworks.fryapp.provisioning.DeviceCapabilities
import com.frynetworks.fryapp.provisioning.ProvStatus
import com.frynetworks.fryapp.provisioning.ProvisioningReducer
import com.frynetworks.fryapp.ui.provision.ProvisionErrorCopy
import com.frynetworks.fryapp.ui.settings.OLOSTEP_DISCLOSURE
import com.frynetworks.fryapp.util.AlgorandAddress
import com.frynetworks.fryapp.util.Sha512_256
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * Cross-protocol parity suite pinning `Fry-Networks/fry-app-android` against
 * `Fry-Networks/fry-firmware` v2 ESP32 firmware (`PROTOCOL.md` v1.1,
 * `src/esp32/ble_provisioning.cpp`, `src/esp32/olostep_ble.cpp`,
 * `lib/fry_core/device_status.cpp`, `lib/fry_core/olostep_optin.cpp`,
 * `lib/fry_ui/algo_address.cpp`, `lib/fry_ui/fry_validators.cpp`, and
 * `lib/fry_ui/display_model.cpp`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProtocolV11CrossParityTest {

    private val ownerKey = "FEM-TESTKEY0000000000000000000000001"
    private val boardKey = "FEM-TESTKEY0000000000000000000000002"
    private val walletMainnet1 = "HXWYLLZDPTM5OXS3DPARMTG52RSBMMCQNKT4L2LZRRXYPNAWJBT6VIW6WU"
    private val walletMainnet2 = "E2F2LT2INE75DBOYHQXTCTOP2PAP5MHAXQRXTTCCXFKHQTVG36DJONBQZE"
    private val walletZeroPubKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAY5HFKQ"

    // -------------------------------------------------------------------------
    // 1. GATT UUIDs 01-0B, MTU 185, ProvState 0..4, ProvError 0..13 & Titles
    // -------------------------------------------------------------------------

    @Test
    fun `GATT service, characteristics 01 through 0B, CCCD, and MTU match firmware PROTOCOL v1_1`() {
        assertEquals("46525900-0001-4000-8000-4652594e4554", FryGattContract.SERVICE_FRY.toString())
        assertEquals("46525901-0001-4000-8000-4652594e4554", FryGattContract.CHAR_WIFI_SSID.toString())
        assertEquals("46525902-0001-4000-8000-4652594e4554", FryGattContract.CHAR_WIFI_PASS.toString())
        assertEquals("46525903-0001-4000-8000-4652594e4554", FryGattContract.CHAR_WALLET.toString())
        assertEquals("46525904-0001-4000-8000-4652594e4554", FryGattContract.CHAR_DEVICE_NAME.toString())
        assertEquals("46525905-0001-4000-8000-4652594e4554", FryGattContract.CHAR_MINER_KEY.toString())
        assertEquals("46525906-0001-4000-8000-4652594e4554", FryGattContract.CHAR_STATUS.toString())
        assertEquals("46525907-0001-4000-8000-4652594e4554", FryGattContract.CHAR_FW_VERSION.toString())
        assertEquals("46525908-0001-4000-8000-4652594e4554", FryGattContract.CHAR_CHIP_TYPE.toString())
        assertEquals("46525909-0001-4000-8000-4652594e4554", FryGattContract.CHAR_MINER_KEY_WRITE.toString())
        assertEquals("4652590a-0001-4000-8000-4652594e4554", FryGattContract.CHAR_DEVICE_STATUS.toString())
        assertEquals("4652590b-0001-4000-8000-4652594e4554", FryGattContract.CHAR_OLOSTEP_OPT_IN.toString())
        assertEquals("00002902-0000-1000-8000-00805f9b34fb", FryGattContract.CCCD.toString())

        assertEquals(185, FryGattContract.REQUESTED_MTU)
        assertEquals(23, FryGattContract.DEFAULT_ATT_MTU)
        assertEquals(3, FryGattContract.ATT_WRITE_HEADER_BYTES)
    }

    @Test
    fun `ProvState 0 to 4 and ProvError 0 to 13 codes and titles match firmware display_model`() {
        val expectedStates = listOf(
            0 to ProvState.IDLE,
            1 to ProvState.PROVISIONING,
            2 to ProvState.CONNECTING,
            3 to ProvState.CONNECTED,
            4 to ProvState.ERROR,
        )
        assertEquals(expectedStates.size, ProvState.entries.size)
        for ((code, state) in expectedStates) {
            assertEquals(code, state.code)
            assertEquals(state, ProvState.fromCode(code))
        }

        // Exact parity with wt-fw/lib/fry_ui/display_model.cpp kErrTable + kErrUnknown
        val expectedErrors = listOf(
            Triple(0, ProvError.NONE, "Board reported an error"),
            Triple(1, ProvError.BAD_SSID, "Wi-Fi network not found"),
            Triple(2, ProvError.WIFI_AUTH_FAILED, "Wi-Fi password not accepted"),
            Triple(3, ProvError.NO_IP, "No IP address from the router"),
            Triple(4, ProvError.HARDWAREAPI_REGISTRATION_FAILED, "Registration not accepted yet"),
            Triple(5, ProvError.BAD_WALLET, "Wallet address rejected"),
            Triple(6, ProvError.KEY_REQUIRED, "Miner key needed"),
            Triple(7, ProvError.BAD_KEY, "Miner key rejected"),
            Triple(8, ProvError.KEY_LOCKED, "Miner key cannot be replaced"),
            Triple(9, ProvError.REG_UNAUTHORIZED, "Miner key not recognised"),
            Triple(10, ProvError.REG_FORBIDDEN, "Registration refused"),
            Triple(11, ProvError.REG_KEY_IN_USE, "Miner key active elsewhere"),
            Triple(12, ProvError.REG_REJECTED, "Registration rejected"),
            Triple(13, ProvError.UNREACHABLE, "Fry not reachable"),
        )
        assertEquals(expectedErrors.size, ProvError.entries.size)
        for ((code, err, fwTitle) in expectedErrors) {
            assertEquals(code, err.code)
            assertEquals(err, ProvError.fromCode(code))
            assertEquals("Title parity for error $code", fwTitle, ProvisionErrorCopy.title(err))
        }

        // BLE 06 status wire encoding [4][legacy][detail]: legacy byte is 4 for v1.1 codes 6..13
        for (code in 1..13) {
            val legacy = if (code <= 5) code else 4
            val wire = byteArrayOf(ProvState.ERROR.code.toByte(), legacy.toByte(), code.toByte())
            val decoded = ProvisioningReducer.fromStatusBytesDetailedOrNull(wire)
            assertEquals(ProvStatus(ProvState.ERROR, ProvError.fromCode(code)), decoded)
        }
    }

    // -------------------------------------------------------------------------
    // 2. BLE 0A PROTOCOL.md v1.1 JSON Schema (<=160B, states 0..4, errors 1..13, zero key leak)
    // -------------------------------------------------------------------------

    @Test
    fun `BLE 0A DeviceStatusJson parses firmware v1_1 payloads across states 0 to 4 and errors 1 to 13 within 160 bytes`() {
        val connectedPayload =
            """{"v":1,"proto":2,"caps":["key_write","error_reset","errs_v2","olostep"],"s":3,"e":0,"d":0,"k":1,"kc":1,"reg":202,"hb":12,"fw":"0.4.33","ota":"valid","enc":1}"""
        assertTrue("0A payload must be <=160 bytes (was ${connectedPayload.toByteArray(Charsets.UTF_8).size})",
            connectedPayload.toByteArray(Charsets.UTF_8).size <= 160)
        val connectedCaps = DeviceStatusJson.parse(connectedPayload.toByteArray(Charsets.UTF_8))
        assertEquals(2, connectedCaps.proto)
        assertEquals(setOf("key_write", "error_reset", "errs_v2", "olostep"), connectedCaps.caps)
        assertTrue(connectedCaps.keyWrite)
        assertTrue(connectedCaps.errorReset)
        assertEquals(true, connectedCaps.keyPresent)
        assertEquals(true, connectedCaps.keyConfirmed)
        assertEquals("0.4.33", connectedCaps.fw)
        assertEquals("valid", connectedCaps.ota)
        assertEquals(3, connectedCaps.state)
        assertEquals(0, connectedCaps.detail)
        assertEquals(1, connectedCaps.enc)

        val keyRequiredPayload =
            """{"v":1,"proto":2,"caps":["key_write","error_reset","errs_v2"],"s":4,"e":4,"d":6,"k":0,"kc":0,"reg":0,"hb":-1,"fw":"0.4.33","ota":"pending","enc":0}"""
        assertTrue(keyRequiredPayload.toByteArray(Charsets.UTF_8).size <= 160)
        val keyRequiredCaps = DeviceStatusJson.parse(keyRequiredPayload)
        assertEquals(2, keyRequiredCaps.proto)
        assertEquals(4, keyRequiredCaps.state)
        assertEquals(6, keyRequiredCaps.detail)
        assertEquals(false, keyRequiredCaps.keyPresent)
        assertEquals(false, keyRequiredCaps.keyConfirmed)
        assertEquals("pending", keyRequiredCaps.ota)
        assertEquals(0, keyRequiredCaps.enc)

        // Sweep all non-error states 0..3 and all error codes 1..13 with exact firmware JSON shape
        val otaStates = listOf("valid", "pending", "rolled_back")
        for (s in 0..3) {
            val ota = otaStates[s % otaStates.size]
            val json =
                """{"v":1,"proto":2,"caps":["key_write","error_reset","errs_v2"],"s":$s,"e":0,"d":0,"k":1,"kc":${if (s == 3) 1 else 0},"reg":${if (s == 3) 202 else 0},"hb":${if (s == 3) 12 else -1},"fw":"0.4.33","ota":"$ota","enc":1}"""
            assertTrue("state $s payload size ${json.length}", json.toByteArray(Charsets.UTF_8).size <= 160)
            assertFalse("0A must never contain a miner key", Regex("FEM-[A-Za-z0-9]{32}").containsMatchIn(json))
            val parsed = DeviceStatusJson.parse(json)
            assertEquals(s, parsed.state)
            assertEquals(0, parsed.detail)
            assertEquals(ota, parsed.ota)
            assertEquals(1, parsed.enc)
        }
        for (d in 1..13) {
            val legacy = if (d <= 5) d else 4
            val json =
                """{"v":1,"proto":2,"caps":["key_write","error_reset","errs_v2"],"s":4,"e":$legacy,"d":$d,"k":${if (d == 6) 0 else 1},"kc":0,"reg":0,"hb":-1,"fw":"0.4.33","ota":"valid","enc":0}"""
            assertTrue("error $d payload size ${json.length}", json.toByteArray(Charsets.UTF_8).size <= 160)
            assertFalse("0A must never contain a miner key", Regex("FEM-[A-Za-z0-9]{32}").containsMatchIn(json))
            val parsed = DeviceStatusJson.parse(json)
            assertEquals(4, parsed.state)
            assertEquals(d, parsed.detail)
            assertEquals(0, parsed.enc)
        }
    }

    @Test
    fun `BLE 0A falls back to PROTO_1 on null, empty, malformed, or proto-less JSON and never exposes keys`() {
        assertEquals(DeviceCapabilities.PROTO_1, DeviceStatusJson.parse(null as ByteArray?))
        assertEquals(DeviceCapabilities.PROTO_1, DeviceStatusJson.parse(ByteArray(0)))
        assertEquals(DeviceCapabilities.PROTO_1, DeviceStatusJson.parse(null as String?))
        assertEquals(DeviceCapabilities.PROTO_1, DeviceStatusJson.parse(""))
        assertEquals(DeviceCapabilities.PROTO_1, DeviceStatusJson.parse("{malformed"))
        assertEquals(DeviceCapabilities.PROTO_1, DeviceStatusJson.parse("[]"))
        assertEquals(DeviceCapabilities.PROTO_1, DeviceStatusJson.parse("""{"v":1,"s":3}"""))

        // Even if an unknown field tried to smuggle a miner key, DeviceCapabilities does not retain it.
        val injected =
            """{"v":1,"proto":2,"caps":["key_write"],"s":3,"e":0,"d":0,"k":1,"kc":1,"fw":"0.4.33","ota":"valid","minerKey":"$ownerKey"}"""
        val parsed = DeviceStatusJson.parse(injected)
        assertFalse(parsed.toString().contains(ownerKey))
    }

    // -------------------------------------------------------------------------
    // 3. FEM-[A-Za-z0-9]{32} Case-Preserved Validation + IOT- Legacy Guidance
    // -------------------------------------------------------------------------

    @Test
    fun `MinerKeyFormat matches firmware fry_validators on case preservation, zero-width stripping, and IOT rejection`() {
        val base36 = "FEM-0123456789ABCDEFGHIJKLMNOPQRSTUV"
        val upperHex = "FEM-DEADBEEF0123456789ABCDEF01234567"
        val lowerHex = "FEM-deadbeef0123456789abcdef01234567"
        // Exact mixed-case vector from wt-fw/test/test_ui_validators_crypto/test_main.cpp
        val mixedCase = "FEM-0123456789abcdefABCDEF0123456789"

        for (valid in listOf(base36, upperHex, lowerHex, mixedCase)) {
            assertEquals(36, valid.toByteArray(Charsets.US_ASCII).size)
            val parsed = MinerKeyFormat.parse(valid)
            assertEquals(MinerKeyInput.Valid(valid), parsed)
            assertEquals(valid, (parsed as MinerKeyInput.Valid).key)
        }

        // All 5 zero-width Unicode chars stripped identically to fry_validators.cpp::isZeroWidthUtf8
        val dirty = " \uFEFF\u200B${mixedCase.substring(0, 12)}\u200C\u200D${mixedCase.substring(12)}\u2060 \r\n\t"
        assertEquals(MinerKeyInput.Valid(mixedCase), MinerKeyFormat.parse(dirty))

        // Invalid shapes: wrong lengths (35 & 37), lowercase prefix, non-alnum, internal whitespace, missing prefix
        val invalidKeys = listOf(
            "FEM-" + "A".repeat(31), // 35 bytes
            "FEM-" + "A".repeat(33), // 37 bytes
            "fem-0123456789abcdefABCDEF0123456789",
            "Fem-0123456789abcdefABCDEF0123456789",
            "FEM-0123456789abcde-ABCDEF0123456789",
            "FEM-0123456789abcde_ABCDEF0123456789",
            "FEM-0123456789abcdef ABCDEF012345678",
            "0123456789abcdefABCDEF0123456789",
        )
        for (bad in invalidKeys) {
            assertTrue("Expected Invalid for $bad", MinerKeyFormat.parse(bad) is MinerKeyInput.Invalid)
        }

        // Legacy IOT- rejection maps to FEM-<same 32 chars> preserving case + canonical guidance
        val legacyMixed = "IOT-0123456789abcdefABCDEF0123456789"
        assertEquals(MinerKeyInput.LegacyIot(mixedCase), MinerKeyFormat.parse(legacyMixed))
        assertEquals(
            "IOT- keys are now FEM- keys: use FEM- with the same 32 characters",
            MinerKeyFormat.LEGACY_GUIDANCE,
        )
    }

    // -------------------------------------------------------------------------
    // 4. 58-Char Algorand Base32 SHA-512/256 Checksum Parity with algo_address.cpp
    // -------------------------------------------------------------------------

    @Test
    fun `Sha512_256 and AlgorandAddress match firmware algo_address NIST vectors, mainnet addresses, and bit-flip rejections`() {
        fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

        // NIST FIPS 180-4 SHA-512/256 vectors (matching test_sha512_256_nist_vectors in wt-fw)
        assertEquals(
            "c672b8d1ef56ed28ab87c3622c5114069bdd3ad7b8f9737498d0c01ecef0967a",
            Sha512_256.digest(ByteArray(0)).toHex(),
        )
        assertEquals(
            "53048e2681941ef99b2e29b76b4c7dabe4c2d0c634fc6d46e0e2f13107e7af23",
            Sha512_256.digest("abc".toByteArray(Charsets.US_ASCII)).toHex(),
        )

        // Real mainnet addresses + 32-zero-byte public key address
        for (valid in listOf(walletMainnet1, walletMainnet2, walletZeroPubKey)) {
            assertEquals(58, valid.length)
            assertTrue("Expected valid Algorand address: $valid", AlgorandAddress.isValid(valid))
        }

        // Deterministic firmware vector from wt-fw/test/test_ui_validators_crypto/test_main.cpp:
        // pub[i] = (i * 37 + 11) & 0xFF
        val fwPub = ByteArray(32) { i -> ((i * 37 + 11) and 0xFF).toByte() }
        val fwDigest = Sha512_256.digest(fwPub)
        val fwRaw36 = fwPub + fwDigest.copyOfRange(28, 32)
        val fwAddr = base32Encode(fwRaw36)
        assertEquals(58, fwAddr.length)
        assertTrue("Deterministic firmware pubkey address must validate: $fwAddr", AlgorandAddress.isValid(fwAddr))

        // Single-bit flips in public key bytes AND checksum bytes must all fail validation
        for (byteIndex in listOf(0, 7, 15, 31, 32, 33, 34, 35)) {
            for (bit in listOf(0, 3, 7)) {
                val mutated = fwRaw36.copyOf()
                mutated[byteIndex] = (mutated[byteIndex].toInt() xor (1 shl bit)).toByte()
                val mutatedAddr = base32Encode(mutated)
                assertEquals(58, mutatedAddr.length)
                assertFalse(
                    "Single-bit flip at byte=$byteIndex bit=$bit must fail checksum",
                    AlgorandAddress.isValid(mutatedAddr),
                )
            }
        }

        // Length (57 / 59) and non-Base32 chars ('0', '1', '8', '9', lowercase) must fail
        assertFalse(AlgorandAddress.isValid(walletMainnet1.dropLast(1)))
        assertFalse(AlgorandAddress.isValid(walletMainnet1 + "A"))
        for (badChar in listOf('0', '1', '8', '9', 'a')) {
            val corrupted = walletMainnet1.substring(0, 10) + badChar + walletMainnet1.substring(11)
            assertFalse("Non-Base32 char '$badChar' must fail", AlgorandAddress.isValid(corrupted))
        }
        assertFalse(AlgorandAddress.isValid(walletMainnet1.lowercase()))
    }

    // -------------------------------------------------------------------------
    // 5. Wi-Fi SSID 1..32 UTF-8 Bytes & WPA 8..63 / Open 0 Bounds
    // -------------------------------------------------------------------------

    @Test
    fun `Wi-Fi SSID 1 to 32 UTF-8 bytes and WPA 8 to 63 or open 0 bounds match firmware wire encoding`() {
        val ssid1Byte = "A"
        val ssid32Ascii = "12345678901234567890123456789012"
        val ssid30Utf8 = "\u2603".repeat(10) // 10 * 3 UTF-8 bytes = 30 <= 32
        val ssid33Utf8 = "\u2603".repeat(11) // 11 * 3 UTF-8 bytes = 33 > 32 firmware limit

        assertEquals(1, ssid1Byte.toByteArray(Charsets.UTF_8).size)
        assertEquals(32, ssid32Ascii.toByteArray(Charsets.UTF_8).size)
        assertEquals(30, ssid30Utf8.toByteArray(Charsets.UTF_8).size)
        assertEquals(33, ssid33Utf8.toByteArray(Charsets.UTF_8).size)

        val passOpen = ""
        val passWpaMin = "12345678"
        val passWpaMax = "123456789012345678901234567890123456789012345678901234567890123"
        val passRawPmkHex64 = "0123456789abcdefABCDEF01234567890123456789abcdefABCDEF0123456789"

        assertEquals(0, passOpen.toByteArray(Charsets.UTF_8).size)
        assertEquals(8, passWpaMin.toByteArray(Charsets.UTF_8).size)
        assertEquals(63, passWpaMax.toByteArray(Charsets.UTF_8).size)
        assertEquals(64, passRawPmkHex64.toByteArray(Charsets.UTF_8).size)

        val validPairs = listOf(
            ssid1Byte to passOpen,
            ssid32Ascii to passWpaMin,
            ssid30Utf8 to passWpaMax,
            ssid32Ascii to passRawPmkHex64,
        )
        for ((ssid, pass) in validPairs) {
            val steps = ProvisioningReducer.plan(ssid, pass, walletMainnet1)
            assertEquals(
                listOf(FryGattContract.CHAR_WIFI_SSID, FryGattContract.CHAR_WIFI_PASS, FryGattContract.CHAR_WALLET),
                steps.map { it.characteristic },
            )
            assertArrayEquals(ssid.toByteArray(Charsets.UTF_8), steps[0].value)
            assertArrayEquals(pass.toByteArray(Charsets.UTF_8), steps[1].value)
            assertArrayEquals(walletMainnet1.toByteArray(Charsets.UTF_8), steps[2].value)
            assertEquals(58, steps[2].value.size)
        }

        // Invalid wallet rejected before any WriteStep is created
        assertThrows(IllegalArgumentException::class.java) {
            ProvisioningReducer.plan(ssid32Ascii, passWpaMin, walletMainnet1.dropLast(1))
        }

        // Firmware rejects empty or >32-byte SSID with BAD_SSID (1) and bad WPA with WIFI_AUTH_FAILED (2)
        assertEquals(
            ProvStatus(ProvState.ERROR, ProvError.BAD_SSID),
            ProvisioningReducer.fromStatusBytesDetailedOrNull(byteArrayOf(4, 1, 1)),
        )
        assertEquals(
            ProvStatus(ProvState.ERROR, ProvError.WIFI_AUTH_FAILED),
            ProvisioningReducer.fromStatusBytesDetailedOrNull(byteArrayOf(4, 2, 2)),
        )
    }

    // -------------------------------------------------------------------------
    // 6. BleProvisioner Write Order (0B -> 09 -> 01 -> 02 -> 03) & Olostep Consent Parity
    // -------------------------------------------------------------------------

    @Test
    fun `Olostep consent disclosure text matches firmware fry_validators byte-for-byte`() {
        // Exact string from wt-fw/lib/fry_ui/fry_validators.cpp kOlostepDisclosure
        val fwOlostepDisclosure =
            "When enabled, this device relays third-party web requests through your IP, including authenticated partner sessions. " +
                "It is opt-in and reversible. It never uses your own accounts, sessions, or stored credentials."
        assertEquals(fwOlostepDisclosure, OLOSTEP_DISCLOSURE)
    }

    @Test
    fun `BleProvisioner writes 0B after pairing then 09, 01, 02, 03 when owner key and Olostep opt-in are set`() = runTest {
        val board = OlostepCapableGattBoard(backgroundScope, boardKey = "", statusJson = v11StatusJson(k = 0))

        val events = runProvisionSession(board, ownerKey = ownerKey, olostepOptIn = true)

        assertTrue("Unexpected failure: $events", events.none { it is ProvisionEvent.Failed })
        assertEquals(1, board.createBondCalls)
        assertEquals(0, board.cleartextKeyWrites)
        assertEquals(0, board.cleartextOlostepOnWrites)
        assertEquals(
            listOf(
                FryGattContract.CHAR_OLOSTEP_OPT_IN,
                FryGattContract.CHAR_MINER_KEY_WRITE,
                FryGattContract.CHAR_WIFI_SSID,
                FryGattContract.CHAR_WIFI_PASS,
                FryGattContract.CHAR_WALLET,
            ),
            board.writes.map { it.first },
        )
        assertArrayEquals(byteArrayOf(0x01), board.written(FryGattContract.CHAR_OLOSTEP_OPT_IN))
        assertEquals(ownerKey, board.written(FryGattContract.CHAR_MINER_KEY_WRITE)?.toString(Charsets.US_ASCII))
        assertTrue("Expected KeyReadBack: $events", events.any { it is ProvisionEvent.KeyReadBack })
    }

    @Test
    fun `BleProvisioner pairs before writing 0B ON when no owner key is sent, and skips 0B ON if link stays unencrypted`() = runTest {
        // Case A: No owner key, Olostep ON, pairing + enc==1 succeeds -> 0B(0x01) -> 01 -> 02 -> 03
        val encryptedBoard = OlostepCapableGattBoard(backgroundScope, boardKey = boardKey, statusJson = v11StatusJson(k = 1))
        val okEvents = runProvisionSession(encryptedBoard, ownerKey = null, olostepOptIn = true)

        assertTrue("Unexpected failure: $okEvents", okEvents.none { it is ProvisionEvent.Failed })
        assertEquals(1, encryptedBoard.createBondCalls)
        assertEquals(0, encryptedBoard.cleartextOlostepOnWrites)
        assertEquals(
            listOf(
                FryGattContract.CHAR_OLOSTEP_OPT_IN,
                FryGattContract.CHAR_WIFI_SSID,
                FryGattContract.CHAR_WIFI_PASS,
                FryGattContract.CHAR_WALLET,
            ),
            encryptedBoard.writes.map { it.first },
        )
        assertArrayEquals(byteArrayOf(0x01), encryptedBoard.written(FryGattContract.CHAR_OLOSTEP_OPT_IN))

        // Case B: Pairing declined -> 0B ON refused/skipped, never sent in clear, provisioning continues
        val declinedBoard = OlostepCapableGattBoard(backgroundScope, boardKey = boardKey, statusJson = v11StatusJson(k = 1)).apply {
            pairingDeclined = true
        }
        val declinedEvents = runProvisionSession(declinedBoard, ownerKey = null, olostepOptIn = true)

        assertTrue("Best-effort 0B skip must not fail provisioning: $declinedEvents", declinedEvents.none { it is ProvisionEvent.Failed })
        assertEquals(0, declinedBoard.cleartextOlostepOnWrites)
        assertNull(declinedBoard.written(FryGattContract.CHAR_OLOSTEP_OPT_IN))
        assertEquals(
            listOf(FryGattContract.CHAR_WIFI_SSID, FryGattContract.CHAR_WIFI_PASS, FryGattContract.CHAR_WALLET),
            declinedBoard.writes.map { it.first },
        )

        // Case C: Board does not report enc==1 -> 0B ON refused/skipped, provisioning continues
        val noEncBoard = OlostepCapableGattBoard(backgroundScope, boardKey = boardKey, statusJson = v11StatusJson(k = 1)).apply {
            reportsEnc = false
        }
        val noEncEvents = runProvisionSession(noEncBoard, ownerKey = null, olostepOptIn = true)

        assertTrue("Best-effort 0B skip must not fail provisioning: $noEncEvents", noEncEvents.none { it is ProvisionEvent.Failed })
        assertEquals(0, noEncBoard.cleartextOlostepOnWrites)
        assertNull(noEncBoard.written(FryGattContract.CHAR_OLOSTEP_OPT_IN))
        assertEquals(
            listOf(FryGattContract.CHAR_WIFI_SSID, FryGattContract.CHAR_WIFI_PASS, FryGattContract.CHAR_WALLET),
            noEncBoard.writes.map { it.first },
        )
    }

    @Test
    fun `BleProvisioner sends 0B OFF (0x00) on unencrypted link without pairing, and skips cleanly when 0B is absent`() = runTest {
        // Olostep OFF (0x00) is accepted on any link (olostep_optin.cpp) without triggering pairing
        val boardWith0B = OlostepCapableGattBoard(backgroundScope, boardKey = boardKey, statusJson = v11StatusJson(k = 1))
        val offEvents = runProvisionSession(boardWith0B, ownerKey = null, olostepOptIn = false)

        assertTrue("Unexpected failure: $offEvents", offEvents.none { it is ProvisionEvent.Failed })
        assertEquals(0, boardWith0B.createBondCalls)
        assertEquals(
            listOf(
                FryGattContract.CHAR_OLOSTEP_OPT_IN,
                FryGattContract.CHAR_WIFI_SSID,
                FryGattContract.CHAR_WIFI_PASS,
                FryGattContract.CHAR_WALLET,
            ),
            boardWith0B.writes.map { it.first },
        )
        assertArrayEquals(byteArrayOf(0x00), boardWith0B.written(FryGattContract.CHAR_OLOSTEP_OPT_IN))

        // Absent 0B (older firmware modeled by FakeGattBoard) skips 0B without error even with owner key
        val legacyBoard = FakeGattBoard(backgroundScope, boardKey = "", statusJson = v11StatusJson(k = 0))
        val legacyEvents = BleProvisioner(legacyBoard.context)
            .provision("AA:BB:CC:DD:EE:FF", "HomeNet", "12345678", walletMainnet1, ownerKey, true)
            .transformWhile { event ->
                emit(event)
                when (event) {
                    is ProvisionEvent.Failed, is ProvisionEvent.KeyReadBack, ProvisionEvent.Handoff -> false
                    is ProvisionEvent.StatusUpdate -> event.status.state != ProvState.ERROR
                    else -> true
                }
            }
            .toList()
        assertTrue("Absent 0B must not fail provisioning: $legacyEvents", legacyEvents.none { it is ProvisionEvent.Failed })
        assertEquals(
            listOf(
                FryGattContract.CHAR_MINER_KEY_WRITE,
                FryGattContract.CHAR_WIFI_SSID,
                FryGattContract.CHAR_WIFI_PASS,
                FryGattContract.CHAR_WALLET,
            ),
            legacyBoard.writes.map { it.first },
        )
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun v11StatusJson(k: Int): String =
        """{"v":1,"proto":2,"caps":["key_write","error_reset","errs_v2","olostep"],"s":0,"e":0,"d":0,"k":$k,"kc":0,"reg":0,"hb":-1,"fw":"0.4.33","ota":"valid"}"""

    private suspend fun runProvisionSession(
        board: OlostepCapableGattBoard,
        ownerKey: String?,
        olostepOptIn: Boolean,
    ): List<ProvisionEvent> =
        BleProvisioner(board.context)
            .provision("AA:BB:CC:DD:EE:FF", "HomeNet", "12345678", walletMainnet1, ownerKey, olostepOptIn)
            .transformWhile { event ->
                emit(event)
                when (event) {
                    is ProvisionEvent.Failed, is ProvisionEvent.KeyReadBack, ProvisionEvent.Handoff -> false
                    is ProvisionEvent.StatusUpdate ->
                        !(event.status.state == ProvState.ERROR ||
                            (event.status.state == ProvState.CONNECTED && board.written(FryGattContract.CHAR_MINER_KEY_WRITE) == null))
                    else -> true
                }
            }
            .toList()

    /** RFC 4648 Base32 encoder without padding, mirroring `wt-fw/lib/fry_ui/algo_address.cpp::base32Encode`. */
    private fun base32Encode(src: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val out = StringBuilder((src.size * 8 + 4) / 5)
        var buf = 0
        var bits = 0
        for (b in src) {
            buf = ((buf shl 8) or (b.toInt() and 0xFF)) and 0xFFFF
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.append(alphabet[(buf ushr bits) and 31])
            }
        }
        if (bits > 0) out.append(alphabet[(buf shl (5 - bits)) and 31])
        return out.toString()
    }

    /**
     * Self-contained fake GATT board exposing all v1.1 characteristics `01`–`0B`, including
     * [FryGattContract.CHAR_OLOSTEP_OPT_IN], to verify encrypted-link enforcement and exact write order.
     */
    @Suppress("DEPRECATION")
    private class OlostepCapableGattBoard(
        private val scope: CoroutineScope,
        boardKey: String,
        statusJson: String?,
    ) {
        private val values = HashMap<UUID, ByteArray?>().apply {
            put(FryGattContract.CHAR_DEVICE_NAME, "FRY-ESP32-2C41AA".toByteArray())
            put(FryGattContract.CHAR_CHIP_TYPE, "ESP32".toByteArray())
            put(FryGattContract.CHAR_FW_VERSION, "0.4.33".toByteArray())
            put(FryGattContract.CHAR_MINER_KEY, boardKey.toByteArray())
            put(FryGattContract.CHAR_DEVICE_STATUS, statusJson?.toByteArray())
        }

        @Volatile var bondState = BluetoothDevice.BOND_NONE
        var pairingDeclined = false
        var reportsEnc = true
        var linkEncrypted = false
        var createBondCalls = 0
        var cleartextKeyWrites = 0
        var cleartextOlostepOnWrites = 0

        val writes = mutableListOf<Pair<UUID, ByteArray>>()
        val context: Context = mockk()

        private lateinit var callback: BluetoothGattCallback
        private val gatt: BluetoothGatt = mockk(relaxed = true)
        private val staged = HashMap<UUID, ByteArray>()
        private val chars = HashMap<UUID, BluetoothGattCharacteristic>()

        fun written(uuid: UUID): ByteArray? = writes.lastOrNull { it.first == uuid }?.second

        init {
            val all = listOf(
                FryGattContract.CHAR_DEVICE_NAME,
                FryGattContract.CHAR_CHIP_TYPE,
                FryGattContract.CHAR_FW_VERSION,
                FryGattContract.CHAR_MINER_KEY,
                FryGattContract.CHAR_DEVICE_STATUS,
                FryGattContract.CHAR_STATUS,
                FryGattContract.CHAR_WIFI_SSID,
                FryGattContract.CHAR_WIFI_PASS,
                FryGattContract.CHAR_WALLET,
                FryGattContract.CHAR_MINER_KEY_WRITE,
                FryGattContract.CHAR_OLOSTEP_OPT_IN,
            )
            for (u in all) {
                val c = mockk<BluetoothGattCharacteristic>(relaxed = true)
                every { c.uuid } returns u
                every { c.value } answers {
                    if (u == FryGattContract.CHAR_DEVICE_STATUS) statusValue() else values[u]
                }
                every { c.setValue(any<ByteArray>()) } answers {
                    staged[u] = firstArg()
                    true
                }
                chars[u] = c
            }

            val status = chars.getValue(FryGattContract.CHAR_STATUS)
            val cccd = mockk<BluetoothGattDescriptor>(relaxed = true)
            every { cccd.characteristic } returns status
            every { status.getDescriptor(FryGattContract.CCCD) } returns cccd

            val service = mockk<BluetoothGattService>()
            every { service.getCharacteristic(any()) } answers { chars[firstArg()] }

            every { gatt.getService(FryGattContract.SERVICE_FRY) } returns service
            every { gatt.discoverServices() } answers {
                callback.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
                true
            }
            every { gatt.requestMtu(any()) } answers {
                callback.onMtuChanged(gatt, firstArg(), BluetoothGatt.GATT_SUCCESS)
                true
            }
            every { gatt.readCharacteristic(any()) } answers {
                callback.onCharacteristicRead(gatt, firstArg(), BluetoothGatt.GATT_SUCCESS)
                true
            }
            every { gatt.setCharacteristicNotification(any(), any()) } returns true
            every { gatt.writeDescriptor(any<BluetoothGattDescriptor>()) } answers {
                callback.onDescriptorWrite(gatt, firstArg(), BluetoothGatt.GATT_SUCCESS)
                true
            }
            every { gatt.writeCharacteristic(any<BluetoothGattCharacteristic>()) } answers {
                val c = firstArg<BluetoothGattCharacteristic>()
                val u = c.uuid
                val payload = staged.getValue(u).copyOf()
                if (u == FryGattContract.CHAR_MINER_KEY_WRITE && !linkEncrypted) cleartextKeyWrites++
                if (u == FryGattContract.CHAR_OLOSTEP_OPT_IN && payload.contentEquals(byteArrayOf(0x01)) && !linkEncrypted) {
                    cleartextOlostepOnWrites++
                }
                writes += u to payload
                if (u == FryGattContract.CHAR_MINER_KEY_WRITE && linkEncrypted) {
                    values[FryGattContract.CHAR_MINER_KEY] = payload
                }
                scope.launch {
                    callback.onCharacteristicWrite(gatt, c, BluetoothGatt.GATT_SUCCESS)
                    if (u == FryGattContract.CHAR_WALLET) {
                        values[FryGattContract.CHAR_STATUS] = byteArrayOf(ProvState.CONNECTED.code.toByte())
                        callback.onCharacteristicChanged(gatt, chars.getValue(FryGattContract.CHAR_STATUS))
                    }
                }
                true
            }

            val device = mockk<BluetoothDevice>()
            every { device.connectGatt(any(), any(), any(), any()) } answers {
                callback = thirdArg()
                linkEncrypted = (bondState == BluetoothDevice.BOND_BONDED)
                callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
                gatt
            }
            every { device.bondState } answers { bondState }
            every { device.createBond() } answers {
                createBondCalls++
                bondState = BluetoothDevice.BOND_BONDING
                scope.launch {
                    delay(100L)
                    bondState = if (pairingDeclined) BluetoothDevice.BOND_NONE else BluetoothDevice.BOND_BONDED
                    if (!pairingDeclined) linkEncrypted = true
                }
                true
            }

            val adapter = mockk<BluetoothAdapter>()
            every { adapter.getRemoteDevice(any<String>()) } returns device
            val manager = mockk<BluetoothManager>()
            every { manager.adapter } returns adapter
            every { context.getSystemService(Context.BLUETOOTH_SERVICE) } returns manager
        }

        private fun statusValue(): ByteArray? {
            val json = values[FryGattContract.CHAR_DEVICE_STATUS]?.toString(Charsets.UTF_8) ?: return null
            if (!reportsEnc || !json.endsWith("}")) return json.toByteArray()
            return (json.dropLast(1) + ",\"enc\":${if (linkEncrypted) 1 else 0}}").toByteArray()
        }
    }
}
