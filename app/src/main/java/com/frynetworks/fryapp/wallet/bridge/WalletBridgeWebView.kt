package com.frynetworks.fryapp.wallet.bridge

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AndroidRuntimeException
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.VisibleForTesting
import androidx.webkit.WebViewAssetLoader
import com.frynetworks.fryapp.BuildConfig
import com.frynetworks.fryapp.network.dashboard.DashboardConfig
import com.frynetworks.fryapp.wallet.BridgeErrorCode
import com.frynetworks.fryapp.wallet.BridgeEvent
import com.frynetworks.fryapp.wallet.BridgeException
import com.frynetworks.fryapp.wallet.TxnSummary
import com.frynetworks.fryapp.wallet.TxnToSign
import com.frynetworks.fryapp.wallet.WalletAccount
import com.frynetworks.fryapp.wallet.WalletBridge
import com.frynetworks.fryapp.wallet.WalletVendor
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The invisible signing bridge: one WebView (application context, attached by [BridgeHost]) that
 * loads `assets/bridge/bridge.html` through [WebViewAssetLoader] on an https origin and runs the
 * official Pera/Defly SDKs. Kotlin talks JSON-RPC to it ([BridgeProtocol]); wallet deep links the
 * page would `window.open` are routed to [ExternalUriLauncher] instead (see [launch] for which).
 *
 * The WebView never navigates anywhere else, never sees the dashboard cookies (those live in the
 * OkHttp jar) and exposes only three `@JavascriptInterface` methods that carry no secrets.
 */
@Singleton
class WalletBridgeWebView @Inject constructor(
    @ApplicationContext private val context: Context,
    private val uriLauncher: ExternalUriLauncher,
) : WalletBridge {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject?>>()
    /** Ids of the `signTxns` calls in flight: a wallet is opened for a sign redirect only while one is. */
    private val signing = ConcurrentHashMap.newKeySet<String>()
    private val _events = MutableSharedFlow<BridgeEvent>(extraBufferCapacity = 32)
    override val events: Flow<BridgeEvent> = _events

    private val stateLock = Any()
    @Volatile private var webView: WebView? = null
    @Volatile private var ready = CompletableDeferred<Unit>()
    @Volatile private var initialized = false

    /** One init at a time: a caller that arrives while it is in flight waits for it instead of racing ahead of it. */
    private val initMutex = Mutex()

    /** Counts page resets, so an init that finished across a crash cannot mark the replacement page initialised. */
    @Volatile private var resets = 0

    private val crashTimes = ArrayDeque<Long>()
    @Volatile private var reattachQueued = false

    @VisibleForTesting
    internal var clock: () -> Long = System::currentTimeMillis
    @VisibleForTesting
    internal var webViewFactory: (Context) -> WebView = { WebView(it) }
    @Volatile private var currentVendor: WalletVendor? = null
    @Volatile var stubMode: Boolean = false

    val isAttached: Boolean get() = webView != null

    private val _generation = MutableStateFlow(0)

    /** Moves on after every renderer crash, once the dead WebView is reset: the host view re-attaches a fresh one. */
    val generation: StateFlow<Int> = _generation.asStateFlow()

    private val _webViewUnavailable = MutableStateFlow(false)

    /** True when the device lacks a working system WebView provider (e.g. bare WebView-less AOSP image). */
    val webViewUnavailable: StateFlow<Boolean> = _webViewUnavailable.asStateFlow()

    /**
     * Defensive wrapper around [attach] for AOSP ROMs or environments without a system WebView
     * provider (where constructing [WebView] throws `WebViewFactory$MissingWebViewPackageException`,
     * an [AndroidRuntimeException], or [UnsatisfiedLinkError]). Normal devices with a system
     * WebView behave identically to [attach]; WebView-less environments set [webViewUnavailable]
     * and return null instead of crashing on cold start.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun attachOrNull(): WebView? {
        return try {
            attach().also { _webViewUnavailable.value = false }
        } catch (e: AndroidRuntimeException) {
            Log.w(TAG, "System WebView unavailable; wallet signing bridge disabled (${e.javaClass.simpleName}: ${e.message})")
            _webViewUnavailable.value = true
            null
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "System WebView native library unavailable; wallet signing bridge disabled (${e.message})")
            _webViewUnavailable.value = true
            null
        }
    }

    /** Creates (once) and returns the WebView; must be called on the main thread by the host view. */
    @SuppressLint("SetJavaScriptEnabled")
    fun attach(): WebView {
        webView?.let { existing ->
            (existing.parent as? ViewGroup)?.removeView(existing)
            return existing
        }
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
            .build()
        val wv = webViewFactory(context)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = true
        }
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                assetLoader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                val scheme = url.scheme?.lowercase()
                if (scheme != "http" && scheme != "https") {
                    launch(BridgeEvent.OpenUri(url.toString(), currentVendor))
                    return true
                }
                // Only the bridge page itself may load; everything else is blocked.
                return url.host != BRIDGE_HOST
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                Log.w(TAG, "bridge renderer gone (crashed=${detail.didCrash()}); resetting")
                resetAfterCrash(view)
                return true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                Log.i(TAG, "bridge page finished: $url")
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                val loggedUrl = sanitizeUrlForLog(request.url?.toString(), BuildConfig.DEBUG)
                Log.w(TAG, "bridge resource error ${error.errorCode} ${error.description} for $loggedUrl")
            }
        }
        wv.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                if (BuildConfig.DEBUG) {
                    Log.i(TAG, "console[${consoleMessage.messageLevel()}] ${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})")
                }
                return true
            }
        }
        wv.addJavascriptInterface(NativeInterface(), "FryNative")
        synchronized(stateLock) {
            webView = wv
        }
        wv.loadUrl(BRIDGE_URL)
        return wv
    }

    private fun resetAfterCrash(dead: WebView) {
        (dead.parent as? ViewGroup)?.removeView(dead)
        runCatching { dead.destroy() }
        // A late callback for an older view must not tear down the newer one that replaced it.
        val old = synchronized(stateLock) {
            val current = webView
            if (current != null && dead !== current) return
            webView = null
            initialized = false
            resets++
            val prevReady = ready
            ready = CompletableDeferred()
            prevReady
        }
        val boom = BridgeException(BridgeErrorCode.BRIDGE_RESET, "The wallet bridge was reset")
        pending.keys.toList().forEach { key -> pending.remove(key)?.completeExceptionally(boom) }
        // Callers parked on the old page fail now instead of waiting out the ready timeout.
        old.completeExceptionally(boom)
        scheduleReattach()
    }

    /** Bumps [generation] (last step of a reset); after repeated quick crashes the bump is delayed, doubling up to a cap. */
    private fun scheduleReattach() {
        val now = clock()
        val delayMillis = synchronized(crashTimes) {
            crashTimes.removeAll { now - it >= CRASH_WINDOW_MS }
            crashTimes.addLast(now)
            val crashes = crashTimes.size
            if (crashes <= FREE_CRASHES) 0L else (REATTACH_BACKOFF_MS shl (crashes - FREE_CRASHES - 1).coerceAtMost(10)).coerceAtMost(REATTACH_BACKOFF_MAX_MS)
        }
        if (delayMillis == 0L) {
            _generation.update { it + 1 }
            return
        }
        if (reattachQueued) return
        reattachQueued = true
        mainHandler.postDelayed({
            reattachQueued = false
            _generation.update { it + 1 }
        }, delayMillis)
    }

    inner class NativeInterface {
        @JavascriptInterface
        fun onMessage(json: String) {
            // A message that cannot be decoded is ignored: nothing may throw out of a @JavascriptInterface method.
            when (val m = runCatching { BridgeProtocol.decode(json) }.getOrNull()) {
                is BridgeMessage.Reply -> pending.remove(m.id)?.let { d ->
                    if (m.error == null) d.complete(m.result)
                    else d.completeExceptionally(BridgeException(m.error.code, m.error.message, m.error.detail))
                }
                is BridgeMessage.Event -> {
                    if (m.event is BridgeEvent.Ready) {
                        val target = synchronized(stateLock) {
                            if (webView == null) null else ready
                        }
                        if (target != null && !target.isCompleted) target.complete(Unit)
                    }
                    if (m.event is BridgeEvent.OpenUri) launch(m.event, m.event.vendor ?: currentVendor)
                    else _events.tryEmit(m.event)
                }
                null -> Log.w(TAG, "ignoring unrecognised bridge message")
            }
        }

        @JavascriptInterface
        fun openUri(uri: String) {
            launch(BridgeEvent.OpenUri(uri, currentVendor))
        }

        @JavascriptInterface
        fun log(level: String, message: String) {
            if (BuildConfig.DEBUG) Log.d(TAG, "[$level] $message")
        }
    }

    /**
     * Hands a wallet deep link from the page to [uriLauncher] and reports it as [event] (OD-35).
     * Pairing (`wc:`) and http(s) links go through as they always did. A sign redirect
     * (`perawallet-wc://`, `defly-wc://`, …) is a bare scheme the SDK emits whatever the session's
     * peer is, so it opens a wallet only while a `signTxns` call is in flight, and only the wallet
     * the connected WalletConnect session is paired with (its peer name/url, read from the page).
     */
    private fun launch(event: BridgeEvent.OpenUri, launchVendor: WalletVendor? = event.vendor) {
        val scheme = SCHEME.find(event.uri)?.groupValues?.get(1)?.lowercase()
        if (scheme == null || scheme in PASS_THROUGH_SCHEMES) {
            uriLauncher.open(event.uri, launchVendor)
            _events.tryEmit(event)
            return
        }
        if (signing.isEmpty()) return dropLaunch(scheme, "no sign request pending")
        mainHandler.post {
            val wv = webView ?: return@post dropLaunch(scheme, "bridge not attached")
            wv.evaluateJavascript(PEER_QUERY) { result ->
                val vendor = sessionVendor(result)
                when {
                    signing.isEmpty() -> dropLaunch(scheme, "sign request already finished")
                    vendor == null -> dropLaunch(scheme, "session wallet unknown")
                    scheme !in vendor.signSchemes() -> dropLaunch(scheme, "not the session wallet (${vendor.id})")
                    else -> {
                        uriLauncher.open(event.uri, vendor)
                        _events.tryEmit(BridgeEvent.OpenUri(event.uri, vendor))
                    }
                }
            }
        }
    }

    /** Logs the scheme and reason only: the full URI can carry a WalletConnect topic. */
    private fun dropLaunch(scheme: String, reason: String) {
        Log.i(TAG, "wallet launch dropped: scheme=$scheme reason=$reason")
    }

    private suspend fun ensureReady(): Int {
        awaitPageReady()
        return initMutex.withLock {
            synchronized(stateLock) {
                if (initialized) return@withLock resets
            }
            // Re-check readiness inside the lock in case a renderer crash replaced the WebView
            // while we waited to acquire initMutex.
            awaitPageReady()
            val epoch = synchronized(stateLock) {
                if (initialized) return@withLock resets
                resets
            }
            // Failed, timed out or cancelled: the flag stays false, so the next call sends init again.
            call(
                "init",
                mapOf("algodServer" to DashboardConfig.ALGOD_URL, "stub" to stubMode),
                15_000L,
                skipReady = true,
                expectedEpoch = epoch,
            )
            synchronized(stateLock) {
                if (resets == epoch) initialized = true
                epoch
            }
        }
    }

    private suspend fun awaitPageReady() {
        val currentReady = synchronized(stateLock) {
            if (webView == null) {
                val msg = if (_webViewUnavailable.value) {
                    "System WebView is unavailable on this device"
                } else {
                    "The wallet bridge is not attached"
                }
                throw BridgeException(BridgeErrorCode.BRIDGE_RESET, msg)
            }
            ready
        }
        withTimeoutOrNull(READY_TIMEOUT_MS) { currentReady.await() }
            ?: throw BridgeException(BridgeErrorCode.TIMEOUT, "The wallet bridge did not become ready")
    }

    private suspend fun call(
        method: String,
        params: Map<String, Any?>,
        timeoutMs: Long,
        skipReady: Boolean = false,
        expectedEpoch: Int? = null,
    ): JsonObject {
        val callEpoch = if (!skipReady) ensureReady() else expectedEpoch
        val id = UUID.randomUUID().toString()
        val script = BridgeProtocol.dispatchScript(BridgeProtocol.encodeRequest(id, method, params))
        val deferred = CompletableDeferred<JsonObject?>()
        return try {
            pending[id] = deferred
            if (method == "signTxns") signing += id
            mainHandler.post {
                val wv = synchronized(stateLock) {
                    if (callEpoch != null && resets != callEpoch) null else webView
                }
                if (wv == null) {
                    pending.remove(id, deferred)
                    deferred.completeExceptionally(BridgeException(BridgeErrorCode.BRIDGE_RESET, "The wallet bridge is not attached"))
                } else if (pending[id] === deferred) {
                    wv.evaluateJavascript(script, null)
                }
            }
            val result = withTimeoutOrNull(timeoutMs) { deferred.await() ?: JsonObject() }
            if (result == null) {
                cancelPendingOnPage(id, deferred)
                throw BridgeException(BridgeErrorCode.TIMEOUT, "The wallet did not answer in time ($method)")
            }
            result
        } catch (e: CancellationException) {
            // Only connect/signTxns register cancellable timers in bridge.mjs; pending itself is always cleaned in finally.
            if (method == "connect" || method == "signTxns") cancelPendingOnPage(id, deferred)
            throw e
        } finally {
            pending.remove(id, deferred)
            signing -= id
        }
    }

    private fun cancelPendingOnPage(id: String, deferred: CompletableDeferred<JsonObject?>) {
        if (pending.remove(id, deferred)) {
            mainHandler.post {
                webView?.evaluateJavascript(
                    BridgeProtocol.dispatchScript(BridgeProtocol.encodeRequest(UUID.randomUUID().toString(), "cancel", mapOf("id" to id))),
                    null,
                )
            }
        }
    }

    override suspend fun connect(vendor: WalletVendor): WalletAccount {
        currentVendor = vendor
        val r = call("connect", mapOf("wallet" to vendor.id), CONNECT_TIMEOUT_MS)
        val address = r.get("address")?.takeIf { it.isJsonPrimitive }?.asString
            ?: throw BridgeException(BridgeErrorCode.NOT_CONNECTED, "The wallet returned no account")
        return WalletAccount(address, vendor)
    }

    override suspend fun reconnect(vendor: WalletVendor): WalletAccount? {
        currentVendor = vendor
        val r = call("reconnect", mapOf("wallet" to vendor.id), 15_000L)
        val address = r.get("address")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        return WalletAccount(address, vendor)
    }

    override suspend fun disconnect() {
        try {
            call("disconnect", emptyMap(), 10_000L)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort wallet disconnect.
        } finally {
            currentVendor = null
        }
    }

    override suspend fun buildPayment(sender: String, receiver: String, amountMicro: Long, noteUtf8: String?): String =
        call("buildPayment", mapOf("sender" to sender, "receiver" to receiver, "amountMicro" to amountMicro, "noteUtf8" to noteUtf8), 30_000L).txn()

    override suspend fun buildAssetTransfer(sender: String, receiver: String, assetId: Long, amountMicro: Long, noteUtf8: String?): String =
        call("buildAssetTransfer", mapOf("sender" to sender, "receiver" to receiver, "assetId" to assetId, "amountMicro" to amountMicro, "noteUtf8" to noteUtf8), 30_000L).txn()

    override suspend fun buildOptIn(sender: String, assetId: Long): String =
        call("buildOptIn", mapOf("sender" to sender, "assetId" to assetId), 30_000L).txn()

    override suspend fun signTxns(groups: List<List<TxnToSign>>): List<List<String?>> {
        val params = mapOf("groups" to groups.map { g -> g.map { mapOf("txnB64" to it.txnB64, "sign" to it.sign) } })
        val r = call("signTxns", params, SIGN_TIMEOUT_MS)
        val arr = r.get("signedB64")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: throw BridgeException(BridgeErrorCode.UNKNOWN, "Bridge returned no signatures")
        return arr.map { g ->
            val group = g.takeIf { it.isJsonArray }?.asJsonArray
                ?: throw BridgeException(BridgeErrorCode.UNKNOWN, "Bridge returned malformed signature group")
            group.map { e ->
                when {
                    e.isJsonNull -> null
                    e.isJsonPrimitive -> e.asString
                    else -> throw BridgeException(BridgeErrorCode.UNKNOWN, "Bridge returned malformed signature entry")
                }
            }
        }
    }

    override suspend fun submit(signedB64: List<String>, waitRounds: Int): List<String> {
        val r = call("submit", mapOf("signedB64" to signedB64, "waitRounds" to waitRounds), 90_000L)
        val arr = r.get("txIds")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        return arr.mapNotNull { it.takeIf { e -> e.isJsonPrimitive }?.asString }
    }

    override suspend fun decodeTxn(txnB64: String): TxnSummary {
        val r = call("decodeTxn", mapOf("txnB64" to txnB64), 15_000L)
        fun s(k: String) = r.get(k)?.takeIf { it.isJsonPrimitive }?.asString
        fun l(k: String) = r.get(k)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asLong }.getOrNull() }
        return TxnSummary(s("type") ?: "unknown", s("sender"), s("receiver"), l("amount"), l("assetId"), s("note"), s("txId"))
    }

    /** Liveness probe used by tests and the account screen. */
    suspend fun ping(): Boolean = call("ping", emptyMap(), 10_000L).get("ok")?.takeIf { it.isJsonPrimitive }?.asBoolean == true

    private fun JsonObject.txn(): String =
        get("txnB64")?.takeIf { it.isJsonPrimitive }?.asString ?: throw BridgeException(BridgeErrorCode.UNKNOWN, "Bridge returned no transaction")

    companion object {
        private const val TAG = "FryBridge"
        const val BRIDGE_HOST = "appassets.androidplatform.net"
        /** `/assets/` maps to the APK assets root, so this serves `assets/bridge/bridge.html`. */
        const val BRIDGE_URL = "https://$BRIDGE_HOST/assets/bridge/bridge.html"
        private const val READY_TIMEOUT_MS = 20_000L
        private const val CONNECT_TIMEOUT_MS = 120_000L
        private const val SIGN_TIMEOUT_MS = 180_000L
        private const val CRASH_WINDOW_MS = 60_000L
        private const val FREE_CRASHES = 3
        private const val REATTACH_BACKOFF_MS = 1_000L
        private const val REATTACH_BACKOFF_MAX_MS = 30_000L

        private val SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")
        private val PASS_THROUGH_SCHEMES = setOf("http", "https", "wc")

        /**
         * The connected WalletConnect v1 session's peer as `{name, url}` (both SDKs keep the session
         * under `walletconnect`), or null. Nothing else of the session (key, bridge, handshake)
         * ever leaves the page.
         */
        internal const val PEER_QUERY =
            "(function(){try{var s=JSON.parse(localStorage.getItem('walletconnect'));var p=s&&s.connected===true&&s.peerMeta;" +
                "return p?{name:String(p.name||''),url:String(p.url||'')}:null}catch(e){return null}})()"

        /** Strips query and fragment on non-debug builds so WalletConnect topics/params never reach logcat. */
        internal fun sanitizeUrlForLog(rawUrl: String?, debug: Boolean): String {
            if (rawUrl.isNullOrEmpty()) return ""
            if (debug) return rawUrl
            val parsed = runCatching { URI(rawUrl) }.getOrNull()
            if (parsed != null && !parsed.isOpaque) {
                return URI(parsed.scheme, parsed.rawAuthority, parsed.rawPath, null, null).toString()
            }
            return rawUrl.substringBefore('?').substringBefore('#')
        }

        /** The wallet a session peer is: by its url's host, else by its name. */
        internal fun sessionVendor(peerJson: String?): WalletVendor? {
            val peer = runCatching { JsonParser.parseString(peerJson.orEmpty()).asJsonObject }.getOrNull() ?: return null
            val name = peer.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val host = runCatching { URI(peer.get("url")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()).host?.lowercase() }.getOrNull().orEmpty()
            fun hostIs(domain: String) = host == domain || host.endsWith(".$domain")
            return when {
                hostIs("perawallet.app") || name.startsWith("Pera", ignoreCase = true) -> WalletVendor.PERA
                hostIs("defly.app") || name.startsWith("Defly", ignoreCase = true) -> WalletVendor.DEFLY
                else -> null
            }
        }

        private fun WalletVendor.signSchemes(): Set<String> = when (this) {
            WalletVendor.PERA -> setOf("perawallet-wc", "perawallet")
            // On Android the Defly Connect SDK redirects a sign to `algorand://?browser=…` (AP3-F).
            WalletVendor.DEFLY -> setOf("defly-wc", "defly", "algorand")
        }
    }
}
