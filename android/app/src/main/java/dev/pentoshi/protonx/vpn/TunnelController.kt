package dev.pentoshi.protonx.vpn

import android.content.Context
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import dev.pentoshi.protonx.core.Entry
import dev.pentoshi.protonx.core.Identity
import dev.pentoshi.protonx.core.KeyConflict
import dev.pentoshi.protonx.core.Logical
import dev.pentoshi.protonx.core.Logicals
import dev.pentoshi.protonx.core.Phase
import dev.pentoshi.protonx.core.ProtonApi
import dev.pentoshi.protonx.core.SavedServer
import dev.pentoshi.protonx.core.Selection
import dev.pentoshi.protonx.core.Session
import dev.pentoshi.protonx.core.SessionExpired
import dev.pentoshi.protonx.core.SignInOutcome
import dev.pentoshi.protonx.core.Snapshot
import dev.pentoshi.protonx.core.Target
import dev.pentoshi.protonx.core.Traffic
import dev.pentoshi.protonx.core.WgConfig
import dev.pentoshi.protonx.data.CatalogStore
import dev.pentoshi.protonx.data.StateStore
import dev.pentoshi.protonx.net.FlowProbe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class TunnelFailure(message: String) : Exception(message)

class TunnelController(context: Context) {
    private val app = context.applicationContext
    val store = StateStore(app)
    private val catalog = CatalogStore(app)
    private val api = ProtonApi(sessionProvider = { store.session() }, sessionSaver = { store.saveSession(it) })
    private val backend: GoBackend by lazy { GoBackend(app) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var watchdog: Job? = null

    private val tunnel = object : Tunnel {
        override fun getName(): String = TUNNEL_NAME

        override fun onStateChange(newState: Tunnel.State) {
            // Revoking the VPN from system settings lands here; reflect it honestly.
            if (newState == Tunnel.State.DOWN && store.phase == Phase.CONNECTED) {
                store.phase = Phase.IDLE
                store.setCurrentServer(null)
                Notifications.cancel(app)
                StateBroadcast.send(app)
            }
        }
    }

    suspend fun connect(target: Target): Snapshot = mutex.withLock {
        if (store.session() == null) throw SessionExpired("Sign in to Proton first.")
        val wasConnected = store.phase == Phase.CONNECTED && isTunnelUp()
        val previousServer = store.currentServer()
        store.phase = Phase.CONNECTING
        store.lastError = null
        StateBroadcast.send(app)
        try {
            val logical = resolve(target)
            currentCoroutineContext().ensureActive()
            // Repeating the shortcut you are already on must not drop a healthy tunnel.
            if (wasConnected && previousServer?.server == logical.displayName()) {
                store.phase = Phase.CONNECTED
                StateBroadcast.send(app)
                return@withLock store.snapshot()
            }
            val entry = logical.wireguardEntries.firstOrNull()
                ?: throw TunnelFailure("${logical.displayName()} has no WireGuard entry.")
            val identity = acceptedIdentity()
            currentCoroutineContext().ensureActive()
            // Switching servers on top of a live tunnel is what made quick taps fail.
            ensureTunnelDown()
            currentCoroutineContext().ensureActive()
            // A slow handshake is not a rejected key: give the same key a second
            // window, then rotate once, which is the only case Proton needs.
            if (!bringUp(entry, identity) && !bringUp(entry, identity) &&
                !bringUp(entry, rotateIdentity())
            ) {
                throw TunnelFailure(FLOW_ERROR)
            }
            val server = SavedServer.of(logical)
            store.setCurrentServer(server)
            store.rememberServer(server)
            store.connectedAt = System.currentTimeMillis()
            store.phase = Phase.CONNECTED
            startWatchdog()
            Notifications.update(app, Phase.CONNECTED, server.label, null)
            StateBroadcast.send(app)
            store.snapshot()
        } catch (cancel: CancellationException) {
            // The user cancelled: leave a clean, idle state instead of an error.
            withContext(NonCancellable) {
                stopTunnel()
                Notifications.cancel(app)
                StateBroadcast.send(app)
            }
            throw cancel
        } catch (error: Exception) {
            // A blocking HTTP call only returns at its timeout; if the user cancelled
            // meanwhile, report cancellation rather than a fake network error.
            currentCoroutineContext().ensureActive()
            stopTunnel()
            Notifications.cancel(app)
            store.phase = Phase.ERROR
            store.lastError = describe(error)
            StateBroadcast.send(app)
            throw TunnelFailure(store.lastError ?: "could not connect")
        }
    }

    suspend fun disconnect(): Snapshot = mutex.withLock {
        store.phase = Phase.DISCONNECTING
        StateBroadcast.send(app)
        stopTunnel()
        Notifications.cancel(app)
        StateBroadcast.send(app)
        store.snapshot()
    }

    /**
     * Immediate feedback for a cancelled connect. The worker still owns the mutex
     * and finishes its own cleanup; this only stops the UI from looking stuck
     * while a blocking network call runs out its timeout.
     */
    fun markCancelled() {
        if (store.phase != Phase.CONNECTING) return
        store.phase = Phase.IDLE
        StateBroadcast.send(app)
    }

    /**
     * Trust the backend over the saved phase. A process killed mid-connect used to
     * leave CONNECTING behind forever, which disabled every connect surface.
     */
    suspend fun reconcile() = mutex.withLock {
        val phase = store.phase
        if (phase == Phase.IDLE || phase == Phase.ERROR) return@withLock
        val up = withContext(Dispatchers.IO) {
            runCatching { backend.getState(tunnel) == Tunnel.State.UP }.getOrDefault(false)
        }
        if (phase == Phase.CONNECTED && up) return@withLock
        if (phase != Phase.CONNECTED && up) {
            // No coroutine owns this tunnel any more; drop it instead of stacking a second one.
            withContext(NonCancellable) { stopTunnel() }
        } else {
            store.phase = Phase.IDLE
            store.setCurrentServer(null)
        }
        Notifications.cancel(app)
        StateBroadcast.send(app)
    }

    /** Safe from any dispatcher: the HTTP work happens off the main thread. */
    suspend fun loadServers(force: Boolean): List<Logical> = withContext(Dispatchers.IO) {
        val cached = catalog.load()
        if (!force && cached != null && !CatalogStore.isStale(cached.fetchedAt)) {
            return@withContext cached.servers
        }
        try {
            val payload = api.logicals()
            val servers = Logicals.parse(payload)
            if (servers.isEmpty()) throw TunnelFailure("Proton returned no servers.")
            val now = System.currentTimeMillis()
            catalog.save(payload, now)
            store.catalogFetchedAt = now
            servers
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            // A stale list still connects; only an explicit refresh reports the failure.
            if (!force && cached != null) cached.servers else throw error
        }
    }

    fun cachedServers(): List<Logical> = catalog.load()?.servers ?: emptyList()

    fun traffic(): Traffic = runCatching {
        val statistics = backend.getStatistics(tunnel)
        Traffic(statistics.totalRx(), statistics.totalTx())
    }.getOrDefault(Traffic(0, 0))

    suspend fun signIn(username: String, password: String): SignInOutcome = api.signIn(username, password)

    suspend fun finishTwoFactor(session: Session, code: String): Session = api.finishTwoFactor(session, code)

    fun signOut() {
        store.clearSession()
        StateBroadcast.send(app)
    }

    private suspend fun resolve(target: Target): Logical {
        val includePaid = store.showPaid
        val last = store.lastServer()
        val cached = loadServers(force = false)
        Selection.target(cached, target, includePaid, last)?.let { return it }
        // The cached list may predate a retired or brand-new server; refresh once.
        val refreshed = runCatching { loadServers(force = true) }.getOrElse { cached }
        return Selection.target(refreshed, target, includePaid, last)
            ?: throw TunnelFailure(
                when (target) {
                    is Target.Server -> "${target.country} has no available server."
                    else -> "No free server is available right now."
                },
            )
    }

    private fun acceptedIdentity(): Identity {
        val identity = store.identity()
        return try {
            api.registerKey(identity.ed25519PublicKey)
            identity
        } catch (conflict: KeyConflict) {
            rotateIdentity()
        }
    }

    private fun rotateIdentity(): Identity {
        val replacement = Identity.create()
        // Persist only after Proton accepts the replacement, so a failure keeps the old key.
        api.registerKey(replacement.ed25519PublicKey)
        store.saveIdentity(replacement)
        return replacement
    }

    private fun isTunnelUp(): Boolean =
        runCatching { backend.getState(tunnel) == Tunnel.State.UP }.getOrDefault(false)

    /** A stale UP tunnel makes the next setState fail, so replace instead of stack. */
    private fun ensureTunnelDown() {
        runCatching {
            if (backend.getState(tunnel) != Tunnel.State.DOWN) {
                backend.setState(tunnel, Tunnel.State.DOWN, null)
            }
        }
    }

    private suspend fun bringUp(entry: Entry, identity: Identity): Boolean {
        val config = WgConfig.render(identity.x25519PrivateKey, entry.x25519, entry.endpointHost, entry.port)
        backend.setState(tunnel, Tunnel.State.UP, Config.parse(config.reader().buffered()))
        if (awaitTraffic()) return true
        backend.setState(tunnel, Tunnel.State.DOWN, null)
        return false
    }

    /**
     * Pumps both proof channels until one answers. A DNS packet to the in-tunnel
     * resolver is cheapest; HTTPS is the fallback when that resolver stays quiet.
     */
    private suspend fun awaitTraffic(timeoutMs: Long = CONNECT_PROOF_MS): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var round = 0
        while (System.currentTimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            if (FlowProbe.reachesInternet(timeoutMs = 1_200)) return true
            if (round % 2 == 1 && FlowProbe.httpsReachable(timeoutMs = 3_500)) return true
            round++
            delay(500)
        }
        return FlowProbe.httpsReachable(timeoutMs = 4_000)
    }

    private suspend fun stopTunnel() {
        watchdog?.cancel()
        watchdog = null
        runCatching { backend.setState(tunnel, Tunnel.State.DOWN, null) }
        store.setCurrentServer(null)
        store.phase = Phase.IDLE
    }

    private fun startWatchdog() {
        watchdog?.cancel()
        watchdog = scope.launch {
            var elapsed = 0L
            for (checkpoint in WATCHDOG_MS) {
                delay(checkpoint - elapsed)
                elapsed = checkpoint
                if (store.phase != Phase.CONNECTED) return@launch
                if (!awaitTraffic(WATCHDOG_PROOF_MS)) {
                    dropDeadTunnel()
                    return@launch
                }
            }
        }
    }

    private suspend fun dropDeadTunnel() = mutex.withLock {
        if (store.phase != Phase.CONNECTED) return@withLock
        stopTunnel()
        store.phase = Phase.ERROR
        store.lastError = DROPPED_ERROR
        Notifications.update(app, Phase.ERROR, null, DROPPED_ERROR)
        StateBroadcast.send(app)
    }

    private fun describe(error: Exception): String = when {
        error is BackendException && error.reason == BackendException.Reason.VPN_NOT_AUTHORIZED ->
            "Android blocked the VPN. Open ProtonX and allow the VPN request."
        else -> error.message ?: error.javaClass.simpleName
    }

    companion object {
        const val TUNNEL_NAME = "protonx"
        const val FLOW_ERROR = "The tunnel came up but no traffic passed through it. Try connecting again."
        const val DROPPED_ERROR = "The tunnel stopped carrying traffic. Reconnect to continue."
        private const val CONNECT_PROOF_MS = 15_000L
        private const val WATCHDOG_PROOF_MS = 8_000L
        private val WATCHDOG_MS = longArrayOf(5_000, 15_000, 30_000)
    }
}
