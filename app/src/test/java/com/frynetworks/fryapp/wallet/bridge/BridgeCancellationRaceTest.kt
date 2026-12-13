package com.frynetworks.fryapp.wallet.bridge

import com.frynetworks.fryapp.wallet.BridgeException
import com.frynetworks.fryapp.wallet.TxnToSign
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * Reproduces WalletBridgeWebView cancellation leak and wrong-shape JSON reply crashes:
 * 1. Cancelling a caller coroutine waiting on signTxns must remove the pending Deferred and
 *    dispatch a JS `cancel` message so neither Kotlin nor JS leaks the request.
 * 2. A reply where `signedB64` is a primitive/non-array must throw BridgeException, not ClassCastException.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BridgeCancellationRaceTest {

    private val harness = BridgePageHarness()

    @Before fun setUp() = harness.setUp()
    @After fun tearDown() = harness.tearDown()

    private fun pendingSize(): Int {
        val field = WalletBridgeWebView::class.java.getDeclaredField("pending").apply { isAccessible = true }
        return (field.get(harness.bridge) as ConcurrentHashMap<*, *>).size
    }

    @Test
    fun `cancelling signTxns removes pending entry and dispatches cancel to JS`() = runTest {
        harness.held = setOf("signTxns")
        val job = launch {
            harness.bridge.signTxns(listOf(listOf(TxnToSign("dHhu", sign = true))))
        }
        runCurrent()
        val signReq = harness.lastRequest("signTxns")
        val signId = signReq["id"].asString
        assertEquals(1, pendingSize())

        job.cancel()
        runCurrent()

        assertEquals("pending entry leaked after caller cancellation", 0, pendingSize())
        val cancelReq = harness.requests.firstOrNull { it["method"].asString == "cancel" }
        assertTrue("expected JS cancel request for cancelled signTxns, requests=${harness.requests}", cancelReq != null)
        assertEquals(signId, cancelReq!!["params"].asJsonObject["id"].asString)
    }

    @Test
    fun `malformed non-array signedB64 throws BridgeException instead of ClassCastException`() = runTest {
        harness.held = setOf("signTxns")
        var caught: Throwable? = null
        val job = launch {
            try {
                harness.bridge.signTxns(listOf(listOf(TxnToSign("dHhu", sign = true))))
            } catch (t: Throwable) {
                caught = t
            }
        }
        runCurrent()
        val signId = harness.lastRequest("signTxns")["id"].asString
        harness.reply(signId, """{"signedB64":"not-an-array"}""")
        runCurrent()
        job.join()

        assertTrue("expected BridgeException, got $caught", caught is BridgeException)
    }
}
