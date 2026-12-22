package com.frynetworks.fryapp.wallet.bridge

import android.view.View
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * Keeps the bridge WebView attached to the view hierarchy for the Activity's lifetime. It is
 * 1 dp and nearly transparent rather than GONE so Chromium keeps its timers and WebSocket alive
 * while the user is over in Pera/Defly approving a request.
 *
 * When the device lacks a system WebView provider ([WalletBridgeWebView.webViewUnavailable]),
 * degrades gracefully without crashing cold start.
 */
@Composable
fun BridgeHost(bridge: WalletBridgeWebView) {
    // A renderer crash bumps the generation: re-keying disposes the dead view and attaches a fresh one.
    val generation by bridge.generation.collectAsState()
    val webViewUnavailable by bridge.webViewUnavailable.collectAsState()
    if (webViewUnavailable) return
    key(generation) {
        AndroidView(
            factory = { ctx -> bridge.attachOrNull() ?: View(ctx) },
            modifier = Modifier.size(1.dp).alpha(0.01f).testTag("wallet_bridge_host"),
        )
    }
}
