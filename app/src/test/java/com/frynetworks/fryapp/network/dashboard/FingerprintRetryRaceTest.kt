package com.frynetworks.fryapp.network.dashboard

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reproduces the concurrent FingerprintRetryInterceptor race:
 * Two parallel dashboard requests both receive 403 DEVICE_MISMATCH after a server fingerprint
 * refresh. Without serialization, either both threads call rebind() concurrently OR the second
 * thread hits the rate-limit window and immediately emits SessionEvent.DeviceMismatch (logging
 * the user out) even though the first thread's rebind succeeded!
 */
class FingerprintRetryRaceTest {

    private val server = MockWebServer()

    @Before fun start() = server.start()
    @After fun stop() = server.shutdown()

    @Test
    fun `two concurrent 403 DEVICE_MISMATCH responses rebind once and both succeed without spurious logout`() {
        val rebound = AtomicBoolean(false)
        val firstWaveArrived = CountDownLatch(2)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!rebound.get()) {
                    firstWaveArrived.countDown()
                    // Hold both first-wave responses until both requests are in flight together
                    firstWaveArrived.await(2, TimeUnit.SECONDS)
                    return MockResponse().setResponseCode(403).setBody("""{"success":false,"code":"DEVICE_MISMATCH"}""")
                }
                return MockResponse().setResponseCode(200).setBody("""{"success":true}""")
            }
        }

        val rebindCalls = AtomicInteger(0)
        val events = Collections.synchronizedList(mutableListOf<SessionEvent>())
        val interceptor = FingerprintRetryInterceptor(
            rebind = {
                rebindCalls.incrementAndGet()
                // Simulate real network latency while the second thread arrives
                Thread.sleep(100)
                rebound.set(true)
                true
            },
            onSessionEvent = { events += it },
            minRebindIntervalMillis = 5_000L,
        )
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val pool = Executors.newFixedThreadPool(2)
        try {
            val f1 = pool.submit<Int> {
                client.newCall(
                    Request.Builder().url(server.url("/api/devices/list")).post("{}".toRequestBody("application/json".toMediaType())).build()
                ).execute().use { it.code }
            }
            val f2 = pool.submit<Int> {
                client.newCall(
                    Request.Builder().url(server.url("/api/rewards/get-asset-totals")).post("{}".toRequestBody("application/json".toMediaType())).build()
                ).execute().use { it.code }
            }
            assertEquals(200, f1.get(5, TimeUnit.SECONDS))
            assertEquals(200, f2.get(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        assertEquals("concurrent mismatches must coalesce into a single rebind", 1, rebindCalls.get())
        assertEquals("no spurious DeviceMismatch logout when rebind succeeds", emptyList<SessionEvent>(), events.toList())
    }
}
