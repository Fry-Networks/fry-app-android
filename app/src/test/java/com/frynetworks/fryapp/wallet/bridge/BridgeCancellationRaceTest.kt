package com.frynetworks.fryapp.wallet.bridge

import android.os.Handler
import android.webkit.RenderProcessGoneDetail
import com.frynetworks.fryapp.wallet.BridgeErrorCode
import com.frynetworks.fryapp.wallet.BridgeException
import com.frynetworks.fryapp.wallet.TxnToSign
import com.frynetworks.fryapp.wallet.WalletVendor
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun `outer withTimeout propagates TimeoutCancellationException instead of BridgeException`() = runTest {
        harness.held = setOf("signTxns")
        var caught: Throwable? = null
        try {
            withTimeout(50L) {
                harness.bridge.signTxns(listOf(listOf(TxnToSign("dHhu", sign = true))))
            }
        } catch (t: Throwable) {
            caught = t
        }

        assertTrue("expected TimeoutCancellationException to propagate, got $caught", caught is TimeoutCancellationException)
        assertEquals("pending entry leaked after outer timeout", 0, pendingSize())
    }

    @Test
    fun `queued evaluateJavascript is skipped after cancellation and crash while detached fails deferred directly`() = runTest {
        // Warm up init first while Handler runs synchronously.
        harness.held = emptySet()
        harness.bridge.reconnect(WalletVendor.PERA)
        val baselineRequests = harness.requests.size

        // Now queue mainHandler posts to deterministic-test interleavings.
        val queued = mutableListOf<Runnable>()
        every { anyConstructed<Handler>().post(any()) } answers {
            queued += firstArg<Runnable>()
            true
        }

        // Case 1: Caller cancels before mainHandler drains -> evaluateJavascript must NOT run.
        val job = launch {
            harness.bridge.signTxns(listOf(listOf(TxnToSign("dHhu", sign = true))))
        }
        runCurrent()
        assertEquals(1, queued.size)
        job.cancel()
        runCurrent()
        queued.removeAt(0).run()
        assertEquals(
            "cancelled call must not evaluateJavascript after pending entry was removed",
            baselineRequests,
            harness.requests.count { it["method"].asString == "signTxns" } + baselineRequests,
        )

        // Case 2: pending entry dropped while webView becomes null before post runs -> deferred fails directly.
        queued.clear()
        val pendingField = WalletBridgeWebView::class.java.getDeclaredField("pending").apply { isAccessible = true }
        val pendingMap = pendingField.get(harness.bridge) as ConcurrentHashMap<*, *>
        val webViewField = WalletBridgeWebView::class.java.getDeclaredField("webView").apply { isAccessible = true }

        val callResult = async {
            runCatching { harness.bridge.signTxns(listOf(listOf(TxnToSign("dHhu", sign = true)))) }.exceptionOrNull()
        }
        runCurrent()
        assertEquals(1, queued.size)
        // Simulate pre-fix race window: entry removed from map + webView cleared before posted runnable runs.
        pendingMap.clear()
        webViewField.set(harness.bridge, null)
        queued.removeAt(0).run()
        runCurrent()

        assertTrue("deferred hung instead of failing directly when webView became null", callResult.isCompleted)
        val err = callResult.await()
        assertTrue("expected BRIDGE_RESET, got $err", err is BridgeException && err.code == BridgeErrorCode.BRIDGE_RESET)
    }

    @Test
    fun `stale ready event received while detached does not pre-complete ready for next WebView`() = runTest {
        val detail = mockk<RenderProcessGoneDetail>()
        every { detail.didCrash() } returns true
        harness.client.onRenderProcessGone(harness.webView, detail)
        assertFalse(harness.bridge.isAttached)

        // Stale ready arrives before a replacement WebView is attached.
        harness.native.onMessage("""{"event":"ready","version":"1"}""")

        // Replacement WebView attaches but has NOT signalled ready yet.
        harness.bridge.attach()
        val caller = launch { harness.bridge.reconnect(WalletVendor.PERA) }
        runCurrent()

        assertFalse("caller should still wait for the newly attached WebView to signal ready", caller.isCompleted)
        assertTrue("init must not fire before the attached page is ready", harness.requests.none { it["method"].asString == "init" })

        // Now the attached WebView signals ready -> call succeeds.
        harness.native.onMessage("""{"event":"ready","version":"1"}""")
        runCurrent()
        caller.join()
        assertTrue(harness.requests.any { it["method"].asString == "reconnect" })
    }

    @Test
    fun `malformed non-primitive JSON in connect reconnect ping and buildOptIn does not throw ClassCast or UnsupportedOperation`() = runTest {
        harness.held = setOf("connect", "reconnect", "ping", "buildOptIn")

        // connect -> {"address":{"nested":1}} => BridgeException(NOT_CONNECTED)
        val connectErr = async { runCatching { harness.bridge.connect(WalletVendor.PERA) }.exceptionOrNull() }
        runCurrent()
        harness.reply(harness.lastRequest("connect")["id"].asString, """{"address":{"nested":1}}""")
        val cErr = connectErr.await()
        assertTrue("expected BridgeException(NOT_CONNECTED), got $cErr", cErr is BridgeException && cErr.code == BridgeErrorCode.NOT_CONNECTED)

        // reconnect -> {"address":[1,2]} => null
        val reconnectRes = async { harness.bridge.reconnect(WalletVendor.PERA) }
        runCurrent()
        harness.reply(harness.lastRequest("reconnect")["id"].asString, """{"address":[1,2]}""")
        assertNull("expected null for non-primitive reconnect address", reconnectRes.await())

        // ping -> {"ok":{"x":1}} => false
        val pingRes = async { harness.bridge.ping() }
        runCurrent()
        harness.reply(harness.lastRequest("ping")["id"].asString, """{"ok":{"x":1}}""")
        assertFalse("expected false for non-primitive ping ok", pingRes.await())

        // buildOptIn -> {"txnB64":{"bad":true}} => BridgeException(UNKNOWN)
        val optInErr = async { runCatching { harness.bridge.buildOptIn("ADDR", 123L) }.exceptionOrNull() }
        runCurrent()
        harness.reply(harness.lastRequest("buildOptIn")["id"].asString, """{"txnB64":{"bad":true}}""")
        val oErr = optInErr.await()
        assertTrue("expected BridgeException(UNKNOWN), got $oErr", oErr is BridgeException && oErr.code == BridgeErrorCode.UNKNOWN)
    }

    @Test
    fun `sanitizeUrlForLog strips query and fragment in release builds while preserving debug output`() {
        val raw = "https://appassets.androidplatform.net/assets/bridge/bridge.html?topic=secret123&key=abc#frag"
        assertEquals(
            "https://appassets.androidplatform.net/assets/bridge/bridge.html",
            WalletBridgeWebView.sanitizeUrlForLog(raw, debug = false),
        )
        assertEquals(raw, WalletBridgeWebView.sanitizeUrlForLog(raw, debug = true))
        assertEquals(
            "wc:topic@1",
            WalletBridgeWebView.sanitizeUrlForLog("wc:topic@1?bridge=https://x.test&key=secret#part", debug = false),
        )
    }
}
