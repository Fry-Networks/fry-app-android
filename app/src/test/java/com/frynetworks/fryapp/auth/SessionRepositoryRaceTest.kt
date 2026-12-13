package com.frynetworks.fryapp.auth

import com.frynetworks.fryapp.network.dashboard.cookies.CookieStore
import com.frynetworks.fryapp.network.dashboard.cookies.PersistentCookieJar
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reproduces SessionRepository.restore() races and malformed JSON handling:
 * 1. clear() (sign-out) while restore() is in flight must NOT be resurrected when api.session() returns.
 * 2. setStep(SigningIn) while restore() is in flight returning {} must NOT wipe the active sign-in.
 * 3. {"user": null} from NextAuth must NOT crash restore() with ClassCastException.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionRepositoryRaceTest {

    private class MemCookieStore : CookieStore {
        var lines: List<String> = emptyList()
        override fun load(): List<String> = lines
        override fun save(serialized: List<String>) { lines = serialized }
    }

    private class MemSessionStore : SessionStore {
        var profile: SessionProfile? = null
        override fun load(): SessionProfile? = profile
        override fun save(profile: SessionProfile?) { this.profile = profile }
    }

    private fun seedJar(): PersistentCookieJar {
        val jar = PersistentCookieJar(MemCookieStore())
        val url = "https://dashboard.frynetworks.com/".toHttpUrl()
        val cookie = Cookie.parse(url, "__Secure-next-auth.session-token=abc; Path=/; Secure; HttpOnly; Max-Age=3600")!!
        jar.saveFromResponse(url, listOf(cookie))
        return jar
    }

    private fun fakeApi(onSession: suspend () -> com.google.gson.JsonObject): NextAuthApi = object : NextAuthApi {
        override suspend fun csrf() = CsrfResponse("csrf")
        override suspend fun checkUser(body: RequestBody) = CheckUserResponse(false)
        override suspend fun walletCallback(
            csrfToken: String, callbackUrl: String, json: String, address: String, signedTxn: String,
            nonce: String, email: String?, firstName: String?, lastName: String?,
        ) = CallbackResponse(null)
        override suspend fun captureFingerprint(body: RequestBody) = CaptureFingerprintResponse(true, "fp")
        override suspend fun updateSession(body: RequestBody) = com.google.gson.JsonObject()
        override suspend fun session() = onSession()
        override suspend fun signOut(csrfToken: String, json: String) =
            retrofit2.Response.success(okhttp3.ResponseBody.create(null, "{}"))
    }

    @Test
    fun `clear during in-flight restore is not resurrected by stale session response`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val jar = seedJar()
        val store = MemSessionStore().apply { profile = SessionProfile("ADDR_A") }
        val repo = SessionRepository(
            api = fakeApi {
                gate.await()
                JsonParser.parseString("""{"user":{"address":"ADDR_A"},"deviceFingerprint":"fp1"}""").asJsonObject
            },
            jar = jar,
            store = store,
        )

        val restoring = async { repo.restore() }
        runCurrent()
        // User signs out while api.session() is in flight
        repo.clear()
        gate.complete(Unit)
        restoring.await()

        assertEquals(SessionState.SignedOut, repo.state.value)
        assertEquals(null, store.profile)
        assertTrue(!jar.hasSessionCookie())
    }

    @Test
    fun `sign-in started during in-flight restore returning empty session is not wiped`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val jar = seedJar()
        val store = MemSessionStore()
        val repo = SessionRepository(
            api = fakeApi {
                gate.await()
                JsonParser.parseString("""{}""").asJsonObject
            },
            jar = jar,
            store = store,
        )

        val restoring = async { repo.restore() }
        runCurrent()
        // User starts signing in while restore() is awaiting an expired cookie check
        repo.setStep(SignInStep.ConnectingWallet)
        gate.complete(Unit)
        restoring.await()

        assertEquals(SessionState.SigningIn(SignInStep.ConnectingWallet), repo.state.value)
    }

    @Test
    fun `restore handles explicit null user JSON without ClassCastException`() = runTest {
        val jar = seedJar()
        val store = MemSessionStore().apply { profile = SessionProfile("ADDR_A") }
        val repo = SessionRepository(
            api = fakeApi { JsonParser.parseString("""{"user":null}""").asJsonObject },
            jar = jar,
            store = store,
        )

        val state = repo.restore()

        assertEquals(SessionState.SignedOut, state)
    }

    @Test
    fun `clear racing with markSignedIn never leaves split-brain SignedIn state with cleared store`() = runTest {
        val enteredSave = java.util.concurrent.CountDownLatch(1)
        val jar = seedJar()
        val store = object : SessionStore {
            @Volatile var profile: SessionProfile? = SessionProfile("ADDR_A")
            override fun load(): SessionProfile? = profile
            override fun save(profile: SessionProfile?) {
                if (profile != null) {
                    enteredSave.countDown()
                    // Hold inside save briefly so concurrent clear() races between store.save and _state.value update.
                    Thread.sleep(80)
                }
                this.profile = profile
            }
        }
        val repo = SessionRepository(
            api = fakeApi { JsonParser.parseString("""{"user":{"address":"ADDR_A"},"deviceFingerprint":"fp1"}""").asJsonObject },
            jar = jar,
            store = store,
        )

        var clearThread: Thread? = null
        val restoreThread = Thread {
            kotlinx.coroutines.runBlocking { repo.restore() }
        }
        clearThread = Thread {
            assertTrue("restore never reached store.save", enteredSave.await(2, java.util.concurrent.TimeUnit.SECONDS))
            repo.clear()
        }
        restoreThread.start()
        clearThread.start()
        restoreThread.join(5_000)
        clearThread.join(5_000)

        // Because clear() ran after restore() began saving, the lock must serialize them so
        // clear() wins cleanly rather than restore() overwriting _state back to SignedIn.
        assertEquals("split-brain state: jar/store cleared while state reverted to SignedIn", SessionState.SignedOut, repo.state.value)
        assertEquals(null, store.profile)
        assertTrue(!jar.hasSessionCookie())
    }
}
