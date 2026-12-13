package com.frynetworks.fryapp.auth

import com.frynetworks.fryapp.network.dashboard.cookies.PersistentCookieJar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class SignInStep {
    ConnectingWallet, CheckingUser, BuildingProof, AwaitingSignature, Authenticating, BindingDevice, Verifying,
}

sealed interface SessionState {
    data object SignedOut : SessionState
    data class SigningIn(val step: SignInStep) : SessionState
    data class SignedIn(val profile: SessionProfile, val fingerprintBound: Boolean) : SessionState
}

/**
 * Single source of truth for "are we signed in to the dashboard". The session cookie lives in the
 * [PersistentCookieJar]; the profile is remembered in [SessionStore]; this class only tracks the
 * state machine and restores it at start-up by asking the dashboard.
 */
class SessionRepository(
    private val api: NextAuthApi,
    private val jar: PersistentCookieJar,
    private val store: SessionStore,
) {
    private val stateLock = Any()
    private val _state = MutableStateFlow<SessionState>(initialState())
    val state: StateFlow<SessionState> = _state.asStateFlow()

    /** Monotonic state epoch (guarded by [stateLock]) so an in-flight [restore] never overwrites a concurrent sign-in or sign-out. */
    private var generation = 0L

    private fun initialState(): SessionState {
        val profile = store.load()
        return if (profile != null && jar.hasSessionCookie()) SessionState.SignedIn(profile, profile.fingerprint != null) else SessionState.SignedOut
    }

    val signedInAddress: String?
        get() = (_state.value as? SessionState.SignedIn)?.profile?.address

    fun setStep(step: SignInStep) = synchronized(stateLock) {
        generation++
        _state.value = SessionState.SigningIn(step)
    }

    fun markSignedIn(profile: SessionProfile, fingerprintBound: Boolean) = synchronized(stateLock) {
        generation++
        store.save(profile)
        _state.value = SessionState.SignedIn(profile, fingerprintBound)
    }

    fun markSignedOut() = synchronized(stateLock) {
        generation++
        _state.value = SessionState.SignedOut
    }

    /** Forget everything local: cookies, profile, state. Does not call the server. */
    fun clear() = synchronized(stateLock) {
        clearLocked()
    }

    private fun clearLocked() {
        generation++
        jar.clear()
        store.save(null)
        _state.value = SessionState.SignedOut
    }

    /** Re-validates a remembered session against the dashboard; purges it when the server says `{}`. */
    suspend fun restore(): SessionState {
        val epoch = synchronized(stateLock) {
            if (!jar.hasSessionCookie()) {
                if (_state.value !is SessionState.SigningIn) clearLocked()
                return _state.value
            }
            generation
        }
        val session = try {
            api.session()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return _state.value
        }
        val user = session.get("user")?.takeIf { it.isJsonObject }?.asJsonObject
        val address = user?.get("address")?.takeIf { it.isJsonPrimitive }?.asString
        val fingerprint = session.get("deviceFingerprint")?.takeIf { it.isJsonPrimitive }?.asString
        return synchronized(stateLock) {
            // A concurrent sign-in, sign-out or clear happened while api.session() was in flight: drop the stale reply.
            if (generation != epoch) return@synchronized _state.value
            if (address.isNullOrBlank()) {
                if (_state.value !is SessionState.SigningIn) clearLocked()
                return@synchronized _state.value
            }
            val remembered = store.load()
            val profile = (remembered ?: SessionProfile(address)).copy(address = address, fingerprint = fingerprint ?: remembered?.fingerprint)
            generation++
            store.save(profile)
            _state.value = SessionState.SignedIn(profile, fingerprint != null)
            _state.value
        }
    }
}
