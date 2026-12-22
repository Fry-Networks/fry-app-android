package com.frynetworks.fryapp.wallet.bridge

import android.content.Context
import android.os.Handler
import android.util.AndroidRuntimeException
import android.webkit.WebSettings
import android.webkit.WebView
import com.frynetworks.fryapp.wallet.BridgeErrorCode
import com.frynetworks.fryapp.wallet.BridgeException
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.runs
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Verifies that [WalletBridgeWebView.attachOrNull] degrades gracefully on WebView-less AOSP
 * environments (e.g. bare AOSP emulator / stripped ROMs where [WebView] construction throws
 * `WebViewFactory$MissingWebViewPackageException`, a subclass of [AndroidRuntimeException])
 * while preserving normal attachment on devices with a system WebView.
 */
class WalletBridgeWebViewFallbackTest {
    private lateinit var context: Context
    private lateinit var launcher: ExternalUriLauncher

    @Before
    fun setUp() {
        mockkConstructor(Handler::class)
        every { anyConstructed<Handler>().post(any()) } answers { firstArg<Runnable>().run(); true }
        context = mockk(relaxed = true)
        launcher = mockk(relaxed = true)
    }

    @After
    fun tearDown() = unmockkAll()

    @Test
    fun `attachOrNull catches AndroidRuntimeException and sets webViewUnavailable without crashing`() {
        val bridge = WalletBridgeWebView(context, launcher)
        bridge.webViewFactory = {
            throw AndroidRuntimeException("Failed to load WebView provider: No WebView installed")
        }

        assertFalse(bridge.webViewUnavailable.value)
        val attached = bridge.attachOrNull()

        assertNull(attached)
        assertFalse(bridge.isAttached)
        assertTrue(bridge.webViewUnavailable.value)
    }

    @Test
    fun `attachOrNull catches UnsatisfiedLinkError and sets webViewUnavailable without crashing`() {
        val bridge = WalletBridgeWebView(context, launcher)
        bridge.webViewFactory = {
            throw UnsatisfiedLinkError("libwebviewchromium.so not found")
        }

        val attached = bridge.attachOrNull()

        assertNull(attached)
        assertFalse(bridge.isAttached)
        assertTrue(bridge.webViewUnavailable.value)
    }

    @Test
    fun `attachOrNull attaches normally when system WebView is present`() {
        mockkConstructor(WebView::class)
        every { anyConstructed<WebView>().settings } returns mockk<WebSettings>(relaxed = true)
        every { anyConstructed<WebView>().webViewClient = any() } just runs
        every { anyConstructed<WebView>().webChromeClient = any() } just runs
        every { anyConstructed<WebView>().addJavascriptInterface(any(), any()) } just runs
        every { anyConstructed<WebView>().loadUrl(any<String>()) } just runs

        val bridge = WalletBridgeWebView(context, launcher)
        val attached = bridge.attachOrNull()

        assertNotNull(attached)
        assertTrue(bridge.isAttached)
        assertFalse(bridge.webViewUnavailable.value)
    }

    @Test
    fun `ping fails cleanly with BridgeException when system WebView is unavailable`() = runTest {
        val bridge = WalletBridgeWebView(context, launcher)
        bridge.webViewFactory = {
            throw AndroidRuntimeException("Failed to load WebView provider: No WebView installed")
        }

        assertNull(bridge.attachOrNull())
        val error = runCatching { bridge.ping() }.exceptionOrNull()

        assertTrue("Expected BridgeException, got $error", error is BridgeException)
        assertEquals(BridgeErrorCode.BRIDGE_RESET, (error as BridgeException).code)
    }
}
