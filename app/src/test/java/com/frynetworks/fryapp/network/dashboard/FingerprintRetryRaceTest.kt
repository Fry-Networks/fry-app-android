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

    @Test
    fun `thread waiting for in-flight rebind lock aborts promptly when interrupted`() {
        val inRebind = CountDownLatch(1)
        val releaseRebind = CountDownLatch(1)
        val firstWaveArrived = CountDownLatch(2)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (firstWaveArrived.count > 0) {
                    firstWaveArrived.countDown()
                    firstWaveArrived.await(2, TimeUnit.SECONDS)
                    return MockResponse().setResponseCode(403).setBody("""{"success":false,"code":"DEVICE_MISMATCH"}""")
                }
                return MockResponse().setResponseCode(200).setBody("""{"success":true}""")
            }
        }

        val interceptor = FingerprintRetryInterceptor(
            rebind = {
                inRebind.countDown()
                releaseRebind.await(5, TimeUnit.SECONDS)
                true
            },
            onSessionEvent = {},
            minRebindIntervalMillis = 5_000L,
        )
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val waiterError = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val waiterDone = CountDownLatch(1)
        val t1 = Thread {
            runCatching {
                client.newCall(
                    Request.Builder().url(server.url("/api/t1")).post("{}".toRequestBody("application/json".toMediaType())).build(),
                ).execute().close()
            }
        }
        val t2 = Thread {
            try {
                client.newCall(
                    Request.Builder().url(server.url("/api/t2")).post("{}".toRequestBody("application/json".toMediaType())).build(),
                ).execute().close()
            } catch (t: Throwable) {
                waiterError.set(t)
            } finally {
                waiterDone.countDown()
            }
        }

        t1.start()
        t2.start()
        try {
            org.junit.Assert.assertTrue("t1 never entered rebind()", inRebind.await(3, TimeUnit.SECONDS))
            // Give t2 a moment to park on the rebind lock.
            Thread.sleep(100)
            // Interrupt whichever thread is parked on the lock (t2, or t1 if t2 entered rebind first).
            val parked = if (t2.state == Thread.State.BLOCKED || t2.state == Thread.State.WAITING) t2 else t1
            if (parked === t2) {
                t2.interrupt()
                val abortedPromptly = waiterDone.await(500, TimeUnit.MILLISECONDS)
                org.junit.Assert.assertTrue("interrupted waiter stayed blocked on non-interruptible lock", abortedPromptly)
                org.junit.Assert.assertTrue(
                    "expected InterruptedIOException, got ${waiterError.get()}",
                    waiterError.get() is java.io.InterruptedIOException,
                )
            } else {
                // t2 won rebind() and t1 is the waiter; interrupt t1 and verify it exits promptly.
                t1.interrupt()
                t1.join(500)
                org.junit.Assert.assertFalse("interrupted waiter t1 stayed blocked on non-interruptible lock", t1.isAlive)
            }
        } finally {
            releaseRebind.countDown()
            t1.join(3_000)
            t2.join(3_000)
        }
    }
}
