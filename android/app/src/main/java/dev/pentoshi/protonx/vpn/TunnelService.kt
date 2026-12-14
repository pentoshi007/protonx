package dev.pentoshi.protonx.vpn

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.content.ContextCompat
import dev.pentoshi.protonx.ProtonXApp
import dev.pentoshi.protonx.core.Phase
import dev.pentoshi.protonx.core.Target
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The only component that mutates the tunnel. It stays in the foreground while
 * connected so Android keeps the WireGuard backend (same process) alive, and
 * stops itself as soon as nothing is up, which keeps idle cost at zero.
 */
class TunnelService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var tunnel: TunnelController

    @Volatile
    private var work: Job? = null

    override fun onCreate() {
        super.onCreate()
        tunnel = ProtonXApp.of(this).tunnel
        Notifications.createChannel(this)
        startForeground(
            Notifications.ID,
            Notifications.build(
                this,
                tunnel.store.phase,
                tunnel.store.currentServer()?.label,
                tunnel.store.lastError,
            ),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == null) {
            // A restarted service may inherit a stale CONNECTING phase; settle it first.
            launchWork(replace = true) { tunnel.reconcile() }
            return START_NOT_STICKY
        }
        val country = intent.getStringExtra(EXTRA_COUNTRY)
        val server = intent.getStringExtra(EXTRA_SERVER)
        when (action) {
            ACTION_CONNECT_FASTEST -> connect(Target.Fastest)
            ACTION_CONNECT_LAST -> connect(Target.Last)
            ACTION_CONNECT_SERVER -> connect(
                if (country != null && server != null) Target.Server(country, server) else Target.Last,
            )
            ACTION_TOGGLE_FASTEST -> toggle(Target.Fastest)
            ACTION_TOGGLE_LAST, ACTION_TOGGLE -> toggle(Target.Last)
            ACTION_CANCEL -> cancelConnect()
            ACTION_DISCONNECT -> disconnect()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /**
     * One worker at a time. Repeated connects are ignored instead of queued (a
     * queued second connect used to tear down the tunnel the first one built),
     * while disconnect and cancel pre-empt the worker.
     */
    private fun launchWork(replace: Boolean, block: suspend () -> Unit) {
        val previous = work
        if (previous?.isActive == true && !replace) return
        val job = scope.launch {
            previous?.join()
            runCatching { block() }
        }
        work = job
        // A superseded worker must not stop the service while its replacement starts.
        job.invokeOnCompletion { if (work === job) finishIfIdle() }
        previous?.cancel()
    }

    private fun connect(target: Target) {
        launchWork(replace = false) { tunnel.connect(target) }
    }

    /** Tiles mean "toggle": connect when idle, disconnect when connected, cancel while connecting. */
    private fun toggle(target: Target) {
        if (work?.isActive == true && tunnel.store.phase == Phase.CONNECTING) {
            cancelConnect()
            return
        }
        launchWork(replace = true) {
            tunnel.reconcile()
            if (tunnel.store.phase == Phase.CONNECTED) tunnel.disconnect() else tunnel.connect(target)
        }
    }

    private fun cancelConnect() {
        val running = work
        if (running?.isActive == true) {
            running.cancel()
            tunnel.markCancelled()
            Notifications.update(this, Phase.IDLE, null, null)
            return
        }
        // A killed process can leave CONNECTING behind with no worker to cancel.
        launchWork(replace = true) {
            tunnel.reconcile()
            if (tunnel.store.phase == Phase.CONNECTED) tunnel.disconnect()
        }
    }

    private fun disconnect() {
        val connectInFlight = work?.isActive == true && tunnel.store.phase == Phase.CONNECTING
        launchWork(replace = connectInFlight) { tunnel.disconnect() }
    }

    private fun finishIfIdle() {
        if (work?.isActive == true) return
        val phase = tunnel.store.phase
        if (phase == Phase.CONNECTED || phase == Phase.CONNECTING || phase == Phase.DISCONNECTING) return
        // An error notification should survive the service so the user sees why.
        stopForeground(if (phase == Phase.ERROR) STOP_FOREGROUND_DETACH else STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        const val ACTION_CONNECT_FASTEST = "dev.pentoshi.protonx.CONNECT_FASTEST"
        const val ACTION_CONNECT_LAST = "dev.pentoshi.protonx.CONNECT_LAST"
        const val ACTION_CONNECT_SERVER = "dev.pentoshi.protonx.CONNECT_SERVER"
        const val ACTION_TOGGLE_FASTEST = "dev.pentoshi.protonx.TOGGLE_FASTEST"
        const val ACTION_TOGGLE_LAST = "dev.pentoshi.protonx.TOGGLE_LAST"
        const val ACTION_DISCONNECT = "dev.pentoshi.protonx.DISCONNECT"
        const val ACTION_TOGGLE = "dev.pentoshi.protonx.TOGGLE"
        const val ACTION_CANCEL = "dev.pentoshi.protonx.CANCEL"
        const val EXTRA_COUNTRY = "country"
        const val EXTRA_SERVER = "server"

        fun start(context: Context, action: String, country: String? = null, server: String? = null) {
            val intent = Intent(context, TunnelService::class.java).setAction(action)
            if (country != null) intent.putExtra(EXTRA_COUNTRY, country)
            if (server != null) intent.putExtra(EXTRA_SERVER, server)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
