package com.wadjinny.adbwarden

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

data class TcpState(
    val enabled: Boolean,
    val paired: Boolean,
    /** Waiting for the user to type a pairing code. */
    val pairing: Boolean = false,
    /** adbd listens on the port whenever debugging is on, until the phone restarts. */
    val armed: Boolean = false,
    val working: Boolean = false,
    val error: String? = null,
) {
    val requiresLock get() = enabled || armed || working
}

/**
 * Keeps adb over TCP (port 5555) set up without a computer, so approved sessions also work away from Wi-Fi.
 *
 * Android forgets the port when the phone restarts and an app may not set it, so ADB Warden pairs with the phone's own
 * wireless debugging once ([LocalAdb]) and then sends "tcpip:5555" itself the next time the phone is on Wi-Fi.
 *
 * It only works together with the ADB lock, which then covers USB debugging too: adbd is stopped outside sessions, so
 * the port is closed until the user taps Allow.
 */
class TcpPort(private val ctx: Context, private val core: Core) {
    private val prefs = core.prefs
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private val mutex = Mutex()
    private var pairWindow: Job? = null
    private val _state = MutableStateFlow(TcpState(prefs.tcpPort, prefs.tcpPaired, armed = armed()))
    val state: StateFlow<TcpState> = _state.asStateFlow()

    val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    /** The TCP setting survives until the phone restarts, and so does the boot count. */
    fun armed() = prefs.tcpArmedBoot != 0 && prefs.tcpArmedBoot == bootCount()

    private fun bootCount() = Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, 0)

    private fun update(f: (TcpState) -> TcpState) {
        synchronized(this) { _state.value = f(_state.value).copy(enabled = prefs.tcpPort, paired = prefs.tcpPaired, armed = armed()) }
    }

    fun start() {
        if (!supported) return
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = ensure()
        })
        core.scope.launch {
            while (true) { delay(CHECK_EVERY_MS); ensure() }
        }
        ensure()
    }

    private fun onWifi(): Boolean = @Suppress("DEPRECATION") cm.allNetworks.any {
        cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    // ---------------------------------------------------------------- on/off

    /** Turn the feature on; without a pairing yet, start one. */
    fun enable() {
        if (!supported || core.session.value != null) return
        if (!prefs.tcpPaired || !core.adbLock.hasPermission()) return startPairing()
        prefs.tcpPort = true
        core.log("info", "Port ${LocalAdb.TCP_PORT} for sessions away from Wi-Fi turned on")
        val p = core.policy.value
        if (!p.adbLock) core.setPolicy(p.copy(adbLock = true))
        update { it.copy(error = null) }
        core.adbLock.closeIfIdle()
        ensure()
    }

    fun disable() {
        cancelPairing()
        if (prefs.tcpPort) core.log("info", "Port ${LocalAdb.TCP_PORT} for sessions away from Wi-Fi turned off")
        prefs.tcpPort = false
        update { it.copy(error = null) }
        ensure()
    }

    /** The port must never be left open without the lock. */
    fun onPolicyChanged(p: Policy) { if (prefs.tcpPort && !p.adbLock) disable() }

    // --------------------------------------------------------------- pairing

    @Synchronized fun startPairing() {
        if (!supported || core.session.value != null || pairWindow?.isActive == true) return
        update { it.copy(pairing = true, error = null) }
        core.log("info", "Pairing ADB Warden with this phone's wireless debugging")
        core.notifier.showSelfPairing(null)
        pairWindow = core.scope.launch {
            // The ADB lock must not turn wireless debugging off while the user is on its settings screen.
            core.adbLock.hold { delay(PAIRING_WINDOW_MS) }
            update { it.copy(pairing = false, error = "Pairing timed out") }
            core.notifier.cancelSelfPairing()
        }
    }

    @Synchronized fun cancelPairing() {
        if (!_state.value.pairing) return
        pairWindow?.cancel()
        update { it.copy(pairing = false) }
        core.notifier.cancelSelfPairing()
    }

    @Synchronized fun submitCode(code: String, port: Int?) {
        val window = pairWindow ?: return
        if (!supported || !_state.value.pairing) return
        core.scope.launch {
            mutex.withLock {
                if (!window.isActive) return@withLock
                try {
                    if (port != null) LocalAdb.pair(port, code)
                    else onService(PAIRING_SERVICE, "Pairing window not found. Keep \"Pair device with pairing code\" open, with Wi-Fi on") { LocalAdb.pair(it, code) }
                    if (!window.isActive) return@withLock
                    prefs.tcpPaired = true
                    prefs.tcpLastLogin = 0
                    core.log("info", "ADB Warden paired with this phone's wireless debugging")
                    if (!core.adbLock.hasPermission()) {
                        send(LocalAdb.Command.GRANT_LOCK)
                        if (!core.adbLock.hasPermission()) error("Android did not grant the ADB lock permission")
                        core.log("info", "ADB lock permission granted")
                    }
                } catch (e: Exception) {
                    if (!window.isActive) return@withLock
                    val why = e.message ?: e.javaClass.simpleName
                    core.log("error", "Pairing with this phone failed: $why")
                    core.notifier.showSelfPairing(why)
                    update { it.copy(error = why) }
                    return@withLock
                }
                synchronized(this@TcpPort) {
                    if (!window.isActive || !_state.value.pairing) return@withLock
                    window.cancel()
                    update { it.copy(pairing = false, error = null) }
                    core.notifier.showSelfPaired()
                    enable()
                }
            }
        }
    }

    // ----------------------------------------------------------- port on/off

    /** Bring the phone in line with the setting, if something is left to do and the phone is on Wi-Fi. */
    fun ensure() {
        if (!supported) return
        core.scope.launch {
            mutex.withLock {
                val want = prefs.tcpPort
                if (want && !core.adbLock.active()) return@withLock
                val command = when {
                    want && !armed() -> LocalAdb.Command.OPEN_TCP
                    !want && armed() -> LocalAdb.Command.CLOSE_TCP
                    // Android drops paired computers it has not seen for 7 days.
                    want && System.currentTimeMillis() - prefs.tcpLastLogin > LOGIN_EVERY_MS -> null
                    else -> return@withLock
                }
                if (!prefs.tcpPaired || !core.adbLock.hasPermission() || idle().not() || !onWifi()) return@withLock update { it }
                update { it.copy(working = true, error = null) }
                val error = runCatching { apply(command) }.exceptionOrNull()
                if (error is LocalAdb.NotPaired) {
                    prefs.tcpPaired = false
                    core.notifier.showSelfPairingLost()
                }
                if (error != null) core.log("warn", "Port ${LocalAdb.TCP_PORT}: ${error.message ?: error.javaClass.simpleName}")
                update { it.copy(working = false, error = error?.let { e -> e.message ?: e.javaClass.simpleName }) }
            }
        }
    }

    private fun idle() = core.session.value == null && core.pairing.value == null && !_state.value.pairing

    @RequiresApi(Build.VERSION_CODES.S)
    private suspend fun apply(command: LocalAdb.Command?) = core.adbLock.hold {
        val wasOn = core.adbLock.state.value.wifi
        try { change(command) } finally {
            if (!wasOn && idle()) core.adbLock.setWireless(false)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private suspend fun change(command: LocalAdb.Command?) {
        send(command)
        prefs.tcpLastLogin = System.currentTimeMillis()
        when (command) {
            LocalAdb.Command.OPEN_TCP -> {
                // Armed first: from here on the lock has to cover USB debugging as well.
                prefs.tcpArmedBoot = bootCount()
                if (!waitForPort(open = true)) { prefs.tcpArmedBoot = 0; error("adbd did not open the port") }
                core.log("info", "Port ${LocalAdb.TCP_PORT} is set up until the phone restarts; it only opens during sessions")
            }
            LocalAdb.Command.CLOSE_TCP -> {
                if (!waitForPort(open = false)) error("The port is still open; restart the phone to close it")
                prefs.tcpArmedBoot = 0
                core.log("info", "Port ${LocalAdb.TCP_PORT} closed")
            }
            else -> {}
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private suspend fun send(command: LocalAdb.Command?) =
        onService(CONNECT_SERVICE, "Wireless debugging did not start. Allow it for this Wi-Fi network in Developer options") {
            // The command restarts adbd, which would cut a session approved in the meantime.
            if (core.session.value != null || core.pairing.value != null) error("Postponed: a session started")
            LocalAdb.run(it, command)
        }

    /**
     * Run [block] with the port of one of this phone's adbd services. Every restart of wireless debugging changes the
     * port and Android keeps answering with the old one for a while, so a port that refuses is skipped from then on.
     */
    private suspend fun onService(type: String, missing: String, block: (Int) -> Unit) {
        val stale = mutableSetOf<Int>()
        repeat(4) {
            if (type == CONNECT_SERVICE) core.adbLock.setWireless(true)
            val port = findPort(type, stale) ?: error(missing)
            try { return block(port) } catch (e: ConnectException) { stale += port } catch (e: IOException) {
                // Dropped halfway: adbd was restarting. The commands can be sent twice, a pairing code can not.
                if (type != CONNECT_SERVICE || (e !is EOFException && e !is SocketException)) throw e
                delay(1000)
            }
        }
        error(missing)
    }

    private suspend fun waitForPort(open: Boolean): Boolean {
        repeat(20) {
            delay(500)
            val now = runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", LocalAdb.TCP_PORT), 500) } }.isSuccess
            if (now == open) return true
        }
        return false
    }

    /** Port of this phone's own adbd service; other phones on the network advertise the same types. */
    private suspend fun findPort(type: String, stale: Set<Int>): Int? {
        val nsd = ctx.getSystemService(NsdManager::class.java) ?: return null
        val found = CompletableDeferred<Int>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) = resolve(nsd, info, found, stale)
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, code: Int) {}
            override fun onStopDiscoveryFailed(t: String, code: Int) {}
        }
        nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
        return try { withTimeoutOrNull(FIND_MS) { found.await() } } finally { found.cancel(); runCatching { nsd.stopServiceDiscovery(listener) } }
    }

    @Suppress("DEPRECATION")
    private fun resolve(nsd: NsdManager, info: NsdServiceInfo, found: CompletableDeferred<Int>, stale: Set<Int>) {
        fun again() { core.scope.launch { delay(700); if (!found.isCompleted) resolve(nsd, info, found, stale) } }
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onServiceResolved(si: NsdServiceInfo) {
                val own = si.host != null && runCatching { NetworkInterface.getByInetAddress(si.host) }.getOrNull() != null
                if (own && si.port in stale) again() else if (own) found.complete(si.port)
            }
            // Older Android versions resolve one service at a time; the service may also be gone, until the search ends.
            override fun onResolveFailed(si: NsdServiceInfo, code: Int) = again()
        })
    }

    companion object {
        private const val CONNECT_SERVICE = "_adb-tls-connect._tcp"
        private const val PAIRING_SERVICE = "_adb-tls-pairing._tcp"
        /** Long enough to find Developer options for the first time. */
        const val PAIRING_WINDOW_MS = 10 * 60_000L
        private const val FIND_MS = 20_000L
        private const val CHECK_EVERY_MS = 6 * 3600_000L
        private const val LOGIN_EVERY_MS = 2 * 24 * 3600_000L
    }
}
