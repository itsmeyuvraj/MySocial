package com.mysocial.mesh.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import com.mysocial.mesh.data.AppSettings
import com.mysocial.mesh.protocol.GossipSyncEngine
import com.mysocial.mesh.protocol.StreamPeerConnection
import com.mysocial.mesh.protocol.TransportType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * High-speed local Wi-Fi and offline Hotspot transport using NsdManager (mDNS/DNS-SD)
 * and raw TCP ServerSockets for peer discovery and bulk epidemic gossip synchronization.
 */
class MdnsWifiTransport(
    private val context: Context,
    private val localAuthorId: String,
    private var localDisplayName: String,
    private val syncEngine: GossipSyncEngine,
    private val scope: CoroutineScope,
    private val appSettings: AppSettings? = null
) {
    private val tag = "MdnsWifiTransport"

    fun removePeer(peerId: String) {
        _peersMap.remove(peerId)
        val toRemove = _peersMap.entries.filter { it.value.peerId == peerId }.map { it.key }
        toRemove.forEach { _peersMap.remove(it) }
        updatePeersState()
    }

    fun updateDisplayName(newDisplayName: String) {
        if (newDisplayName.isNotBlank() && newDisplayName != localDisplayName) {
            Log.i(tag, "Updating mDNS display name from '$localDisplayName' to '$newDisplayName'")
            localDisplayName = newDisplayName
            if (isRunning.get()) {
                safeUnregisterService()
                registerNsdService()
            }
        }
    }
    private val serviceType = "_mysocial._tcp."
    private val safeLocalId = localAuthorId.replace("@", "").replace(".", "_").take(16)
    private val serviceName = "MySocial_$safeLocalId"

    private val nsdManager: NsdManager? by lazy {
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }

    private var serverSocket: ServerSocket? = null
    private var serverPort: Int = 0
    private var serverJob: Job? = null

    private val isRunning = AtomicBoolean(false)
    private val activeSyncPeers = ConcurrentHashMap.newKeySet<String>()
    private val pendingOutboundPeers = ConcurrentHashMap<String, Triple<String, Int, String>>()
    private val consecutiveFailures = ConcurrentHashMap<String, Int>()
    private val resolveAttempts = ConcurrentHashMap<String, Int>()
    private val activeInboundCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val inboundIpCounts = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    private val inboundIpThrottle = ConcurrentHashMap<String, Long>()

    private val _peersMap = ConcurrentHashMap<String, DiscoveredPeer>()
    private val serviceNameToPeerId = ConcurrentHashMap<String, String>()
    private var prunerJob: Job? = null
    private val _discoveredPeers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val discoveredPeers: StateFlow<List<DiscoveredPeer>> = _discoveredPeers.asStateFlow()

    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val isServiceRegistered = AtomicBoolean(false)
    private val isDiscoveryActive = AtomicBoolean(false)

    private fun safeUnregisterService() {
        val listener = registrationListener ?: return
        registrationListener = null
        if (isServiceRegistered.compareAndSet(true, false)) {
            try {
                nsdManager?.unregisterService(listener)
            } catch (e: Exception) {
                Log.w(tag, "Safe unregisterService ignored error: ${e.message}")
            }
        }
    }

    private fun safeStopDiscovery() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        if (isDiscoveryActive.compareAndSet(true, false)) {
            try {
                nsdManager?.stopServiceDiscovery(listener)
            } catch (e: Exception) {
                Log.w(tag, "Safe stopServiceDiscovery ignored error: ${e.message}")
            }
        }
    }

    companion object {
        const val DEFAULT_PORT = 42530
        const val ADB_REVERSE_PORT = 42535
        const val ADB_EMULATOR_TO_PHONE_PORT = 42540
        const val ADB_EMULATOR_TO_PHONE_AUDIO_PORT = 42541
        private const val MAX_CONCURRENT_WIFI_SYNC = 4
        private const val MAX_INBOUND_PER_IP = 3
        private const val MAX_RESOLVE_RETRIES = 3

        /**
         * Picks the most reachable remote IP address from NSD results on real dual-stack hardware.
         * Strongly prefers non-link-local IPv4 over IPv6 link-local (fe80::...%wlan0) which often
         * fails or routes ambiguously across Android Wi-Fi/Hotspot interfaces.
         */
        internal fun selectPreferredHostAddress(
            addresses: List<InetAddress>,
            fallbackHost: InetAddress? = null
        ): String? {
            val combined = buildList {
                addAll(addresses)
                if (fallbackHost != null) add(fallbackHost)
            }.filter { !it.isLoopbackAddress && !it.isAnyLocalAddress }

            if (combined.isEmpty()) return null

            val chosen = combined.firstOrNull { it is Inet4Address && !it.isLinkLocalAddress }
                ?: combined.firstOrNull { !it.isLinkLocalAddress && it is Inet4Address }
                ?: combined.firstOrNull { !it.isLinkLocalAddress }
                ?: combined.firstOrNull { it is Inet4Address }
                ?: combined.firstOrNull()

            val raw = chosen?.hostAddress ?: return null
            return if (chosen is Inet4Address) raw.substringBefore('%') else raw
        }

        internal fun dhcpIntToIpv4(ipInt: Int): String? {
            if (ipInt == 0) return null
            val b1 = ipInt and 0xFF
            val b2 = (ipInt shr 8) and 0xFF
            val b3 = (ipInt shr 16) and 0xFF
            val b4 = (ipInt shr 24) and 0xFF
            val host = "$b1.$b2.$b3.$b4"
            return if (host == "0.0.0.0" || host == "127.0.0.1") null else host
        }
    }

    val isEmulator: Boolean by lazy {
        Build.FINGERPRINT.startsWith("generic") ||
        Build.FINGERPRINT.startsWith("unknown") ||
        Build.MODEL.contains("google_sdk") ||
        Build.MODEL.contains("Emulator") ||
        Build.MODEL.contains("Android SDK built for x86") ||
        Build.MANUFACTURER.contains("Genymotion") ||
        Build.HARDWARE.contains("goldfish") ||
        Build.HARDWARE.contains("ranchu") ||
        Build.PRODUCT.contains("sdk_google") ||
        Build.PRODUCT.contains("google_sdk") ||
        Build.PRODUCT.contains("sdk") ||
        Build.PRODUCT.contains("emulator") ||
        Build.PRODUCT.contains("simulator")
    }

    private val resolveQueue = java.util.concurrent.ConcurrentLinkedQueue<NsdServiceInfo>()
    private val isResolving = AtomicBoolean(false)
    private var emulatorBridgeJob: Job? = null
    private var hotspotProbeJob: Job? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null

    /**
     * Start the local ServerSocket, acquire Wi-Fi MulticastLock, and register mDNS service.
     */
    fun start() {
        if (!isRunning.compareAndSet(false, true)) return
        Log.i(tag, "Starting MdnsWifiTransport for $localDisplayName ($localAuthorId) [isEmulator=$isEmulator]")

        try {
            // 0. Acquire MulticastLock so real Wi-Fi radios do not sleep/drop mDNS packets
            acquireMulticastLock()

            // 1. Bind local server socket (try DEFAULT_PORT first, fallback to ephemeral port)
            serverSocket = try {
                ServerSocket(DEFAULT_PORT).also {
                    serverPort = DEFAULT_PORT
                    Log.i(tag, "Bound ServerSocket on fixed port $DEFAULT_PORT")
                }
            } catch (e: Exception) {
                ServerSocket(0).also {
                    serverPort = it.localPort
                    Log.i(tag, "Fixed port $DEFAULT_PORT busy, bound fallback port $serverPort")
                }
            }

            // 2. Start TCP server listener loop
            startServerAcceptLoop()

            // 3. Register mDNS service
            registerNsdService()

            // 4. Start discovering nearby mDNS services
            discoverServices()

            // 5. Watch Wi-Fi/Hotspot transitions to refresh NSD and trigger SoftAP gateway probing
            registerWifiNetworkCallback()

            // 6. Start background stale peer pruner loop
            startStalePeerPruner()

            // 7. On emulator use host bridge; on real hardware probe SoftAP gateway when mDNS multicast is isolated
            if (isEmulator) {
                startEmulatorBridgeLoop()
            } else {
                startHotspotGatewayProbeLoop()
            }
        } catch (e: Exception) {
            Log.e(tag, "Failed to start MdnsWifiTransport: ${e.message}", e)
        }
    }

    private fun acquireMulticastLock() {
        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            if (multicastLock == null) {
                multicastLock = wifiManager.createMulticastLock("MySocialMdnsLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
                Log.i(tag, "Acquired Wi-Fi MulticastLock for mDNS discovery")
            }
        } catch (e: Exception) {
            Log.w(tag, "Unable to acquire MulticastLock: ${e.message}")
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
                Log.i(tag, "Released Wi-Fi MulticastLock")
            }
        } catch (e: Exception) {
            Log.w(tag, "Error releasing MulticastLock: ${e.message}")
        } finally {
            multicastLock = null
        }
    }

    private fun registerWifiNetworkCallback() {
        if (wifiNetworkCallback != null) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!isRunning.get()) return
                Log.i(tag, "Wi-Fi network available; refreshing mDNS & probing hotspot gateway")
                acquireMulticastLock()
                scope.launch(Dispatchers.IO) {
                    delay(500L)
                    if (!isRunning.get()) return@launch
                    if (!isServiceRegistered.get()) {
                        registerNsdService()
                    }
                    if (!isDiscoveryActive.get()) {
                        discoverServices()
                    }
                    if (!isEmulator) {
                        probeHotspotGatewayOnce()
                    }
                }
            }
        }
        try {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(request, callback)
            wifiNetworkCallback = callback
        } catch (e: Exception) {
            Log.w(tag, "Could not register Wi-Fi NetworkCallback: ${e.message}")
        }
    }

    private fun unregisterWifiNetworkCallback() {
        val callback = wifiNetworkCallback ?: return
        wifiNetworkCallback = null
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(callback)
        } catch (_: Exception) {}
    }

    private fun findWifiGatewayIp(): String? {
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                val activeNet = cm.activeNetwork
                if (activeNet != null) {
                    val caps = cm.getNetworkCapabilities(activeNet)
                    if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                        val routes = cm.getLinkProperties(activeNet)?.routes.orEmpty()
                        val gw = routes.firstOrNull { route ->
                            route.isDefaultRoute && route.gateway is Inet4Address && route.gateway?.isLoopbackAddress == false
                        }?.gateway?.hostAddress
                        if (!gw.isNullOrBlank()) return gw
                    }
                }
            }
        } catch (_: Exception) {}

        return try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val gwInt = wifiManager?.dhcpInfo?.gateway ?: 0
            dhcpIntToIpv4(gwInt)
        } catch (_: Exception) {
            null
        }
    }

    private fun startHotspotGatewayProbeLoop() {
        hotspotProbeJob?.cancel()
        hotspotProbeJob = scope.launch(Dispatchers.IO) {
            delay(1200L)
            while (isActive && isRunning.get()) {
                probeHotspotGatewayOnce()
                val intervalSec = appSettings?.syncIntervalSeconds?.value ?: 10
                val intervalMs = (intervalSec.toLong() * 1000L).coerceAtLeast(6000L)
                delay(intervalMs)
            }
        }
    }

    private fun probeHotspotGatewayOnce() {
        if (!isRunning.get() || isEmulator) return
        val gatewayIp = findWifiGatewayIp() ?: return
        if (isLocalIpAddress(gatewayIp)) return
        val alreadyKnown = _peersMap.values.any { it.hostAddress == gatewayIp && !it.isSyncing }
        val peerKey = "$gatewayIp:$DEFAULT_PORT"
        if (alreadyKnown) {
            // Re-sync existing known gateway peer smoothly via normal path
            val peer = _peersMap.values.firstOrNull { it.hostAddress == gatewayIp } ?: return
            triggerOutboundSync(gatewayIp, peer.port ?: DEFAULT_PORT, peer.peerId, peer.peerName)
            return
        }
        if (!activeSyncPeers.add(peerKey)) return
        scope.launch(Dispatchers.IO) {
            var rawSocket: Socket? = null
            var connection: StreamPeerConnection? = null
            try {
                val socket = Socket()
                rawSocket = socket
                socket.tcpNoDelay = true
                // Short probe timeout so router gateways that aren't MySocial fail fast without blocking
                socket.connect(java.net.InetSocketAddress(gatewayIp, DEFAULT_PORT), 900)
                Log.i(tag, "Hotspot/LAN gateway probe reached MySocial host at $gatewayIp:$DEFAULT_PORT")
                val tempId = "direct_${gatewayIp.replace(".", "_")}"
                connection = StreamPeerConnection(
                    peerId = tempId,
                    peerName = "Nearby Hotspot Host ($gatewayIp)",
                    transportType = TransportType.MDNS_WIFI,
                    socket = socket
                )
                syncEngine.syncWithPeer(connection)
            } catch (_: Exception) {
                // Normal when connected to a regular router gateway instead of a MySocial hotspot host
            } finally {
                try { connection?.close() } catch (_: Exception) {}
                if (connection == null) {
                    try { rawSocket?.close() } catch (_: Exception) {}
                }
                activeSyncPeers.remove(peerKey)
            }
        }
    }

    private fun startStalePeerPruner() {
        prunerJob?.cancel()
        prunerJob = scope.launch(Dispatchers.IO) {
            while (isActive && isRunning.get()) {
                delay(3000)
                val now = System.currentTimeMillis()
                val staleThresholdMs = 45_000L
                val staleKeys = _peersMap.entries
                    .filter { now - it.value.lastSeenTimestamp > staleThresholdMs }
                    .map { it.key }
                if (staleKeys.isNotEmpty()) {
                    staleKeys.forEach { key ->
                        _peersMap.remove(key)
                        Log.i(tag, "Pruned offline peer: $key")
                    }
                    updatePeersState()
                }
            }
        }
    }

    private fun startEmulatorBridgeLoop() {
        emulatorBridgeJob = scope.launch(Dispatchers.IO) {
            Log.i(tag, "Emulator detected: Starting Host ADB bridge probing loop")
            delay(1500)
            try {
                syncWithDirectIp("10.0.2.2", DEFAULT_PORT, peerName = "Host ADB Bridge")
            } catch (_: Exception) {}

            while (isActive && isRunning.get()) {
                val intervalSec = appSettings?.syncIntervalSeconds?.value ?: 10
                val intervalMs = (intervalSec.toLong() * 1000L).coerceAtLeast(3000L)
                delay(intervalMs)
                try {
                    syncWithDirectIp("10.0.2.2", DEFAULT_PORT, peerName = "Host ADB Bridge")
                } catch (_: Exception) {}
            }
        }
    }

    /**
     * Stop mDNS advertising, discovery, and close the server socket.
     */
    fun stop() {
        if (!isRunning.compareAndSet(true, false)) return
        Log.i(tag, "Stopping MdnsWifiTransport")

        prunerJob?.cancel()
        prunerJob = null

        emulatorBridgeJob?.cancel()
        emulatorBridgeJob = null

        hotspotProbeJob?.cancel()
        hotspotProbeJob = null

        unregisterWifiNetworkCallback()
        safeStopDiscovery()
        safeUnregisterService()
        releaseMulticastLock()

        resolveQueue.clear()
        isResolving.set(false)

        serverJob?.cancel()
        serverJob = null

        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null

        serviceNameToPeerId.clear()
        pendingOutboundPeers.clear()
        consecutiveFailures.clear()
        resolveAttempts.clear()
        inboundIpThrottle.clear()
        inboundIpCounts.clear()
        activeInboundCount.set(0)
        _peersMap.clear()
        _discoveredPeers.value = emptyList()
    }

    fun refreshDiscoveryIfNeeded() {
        if (!isRunning.get()) return
        acquireMulticastLock()
        if (!isServiceRegistered.get()) {
            registerNsdService()
        }
        if (!isDiscoveryActive.get()) {
            discoverServices()
        }
        if (!isEmulator) {
            probeHotspotGatewayOnce()
        }
    }

    /**
     * Manual trigger to force immediate sync with a discovered peer.
     */
    fun forceSync(peerId: String) {
        val peer = _peersMap[peerId] ?: _peersMap.values.find { it.peerId == peerId } ?: return
        if (peer.hostAddress == null || peer.port == null) return
        triggerOutboundSync(peer.hostAddress, peer.port, peer.peerId, peer.peerName)
    }

    fun onPeerIdentified(tempKey: String, realAuthorId: String, realDisplayName: String) {
        Log.i(tag, "MdnsWifiTransport peer identified: tempKey=$tempKey, realAuthorId=$realAuthorId, realDisplayName=$realDisplayName")
        if (realAuthorId == localAuthorId) {
            _peersMap.remove(tempKey)
            _peersMap.remove(realAuthorId)
            updatePeersState()
            return
        }
        val cleanName = if (realDisplayName.isNotBlank() && realDisplayName != "MeshPeer" && realDisplayName != "User") {
            realDisplayName
        } else {
            "Nearby Device"
        }

        val existingByReal = _peersMap.remove(realAuthorId)
        val existingByTemp = if (tempKey != realAuthorId) _peersMap.remove(tempKey) else null
        val existingByLookup = if (existingByReal == null && existingByTemp == null) {
            _peersMap.values.find { it.hostAddress == tempKey || it.peerId == tempKey }
        } else null
        val existing = existingByReal ?: existingByTemp ?: existingByLookup

        val tempHost = if (tempKey.startsWith("direct_")) {
            tempKey.removePrefix("direct_").replace("_", ".")
        } else if (tempKey.contains(".")) {
            tempKey
        } else {
            null
        }
        val host = existingByReal?.hostAddress ?: existingByTemp?.hostAddress ?: existing?.hostAddress ?: tempHost
        val p = existingByReal?.port ?: existingByTemp?.port ?: existing?.port ?: if (host == "127.0.0.1") ADB_REVERSE_PORT else DEFAULT_PORT

        val updatedPeer = DiscoveredPeer(
            peerId = realAuthorId,
            peerName = cleanName,
            transportType = TransportType.MDNS_WIFI,
            hostAddress = host,
            port = p,
            lastSeenTimestamp = System.currentTimeMillis()
        )

        _peersMap[realAuthorId] = updatedPeer
        updatePeersState()
    }

    /**
     * Connect directly to an IP address (e.g. 192.168.1.5 or 10.0.2.2) to sync gossip posts.
     */
    fun syncWithDirectIp(targetHost: String, targetPort: Int = DEFAULT_PORT, peerName: String = "Nearby Friend") {
        val peerKey = "$targetHost:$targetPort"
        if (!activeSyncPeers.add(peerKey)) return

        scope.launch(Dispatchers.IO) {
            var rawSocket: Socket? = null
            var connection: StreamPeerConnection? = null
            val safeIpKey = targetHost.replace(".", "_")
            val peerId = "direct_$safeIpKey"
            try {
                Log.i(tag, "Direct IP sync attempting connection to $targetHost:$targetPort")
                val socket = Socket()
                rawSocket = socket
                socket.tcpNoDelay = true
                socket.connect(java.net.InetSocketAddress(targetHost, targetPort), 3500)
                Log.i(tag, "Connected via Direct IP to $targetHost:$targetPort")

                val displayName = "$peerName ($targetHost)"
                val peer = DiscoveredPeer(
                    peerId = peerId,
                    peerName = displayName,
                    transportType = TransportType.MDNS_WIFI,
                    hostAddress = targetHost,
                    port = targetPort,
                    lastSeenTimestamp = System.currentTimeMillis(),
                    isSyncing = true
                )
                // Only put if not already identified with real profile
                if (!_peersMap.values.any { it.hostAddress == targetHost && !it.peerId.startsWith("direct_") }) {
                    _peersMap[peerId] = peer
                    updatePeersState()
                }

                connection = StreamPeerConnection(
                    peerId = peerId,
                    peerName = displayName,
                    transportType = TransportType.MDNS_WIFI,
                    socket = socket
                )
                syncEngine.syncWithPeer(connection)
            } catch (e: Exception) {
                Log.w(tag, "Direct IP sync with $targetHost:$targetPort failed: ${e.message}")
                removePeer(peerId)
            } finally {
                connection?.close()
                if (connection == null) {
                    try { rawSocket?.close() } catch (_: Exception) {}
                }
                activeSyncPeers.remove(peerKey)
                val current = _peersMap[peerId] ?: _peersMap.values.find { it.hostAddress == targetHost }
                if (current != null) {
                    _peersMap[current.peerId] = current.copy(isSyncing = false)
                    updatePeersState()
                }
            }
        }
    }

    /**
     * Broadcasts an urgent real-time PTT voice burst immediately to all known peers over TCP.
     */
    fun broadcastPttBurst(burst: com.mysocial.mesh.model.PttVoiceBurstPayload) {
        val allHosts = _peersMap.values.mapNotNull { peer ->
            val host = peer.hostAddress
            val port = peer.port
            if (host != null && port != null) Pair(host, port) else null
        }.toMutableSet()

        if (isEmulator) {
            allHosts.add(Pair("10.0.2.2", ADB_EMULATOR_TO_PHONE_PORT))
            allHosts.add(Pair("10.0.2.2", DEFAULT_PORT))
        } else {
            allHosts.add(Pair("127.0.0.1", ADB_REVERSE_PORT))
        }

        scope.launch(Dispatchers.IO) {
            val msg = com.mysocial.mesh.protocol.GossipMessage.PttBurst(
                burstId = burst.burstId,
                senderAuthorId = burst.senderAuthorId,
                senderDisplayName = burst.senderDisplayName,
                channel = burst.channel,
                durationMs = burst.durationMs,
                audioBase64 = burst.audioBase64,
                timestamp = burst.timestamp
            )
            for ((host, p) in allHosts) {
                launch {
                    var s: Socket? = null
                    var conn: com.mysocial.mesh.protocol.StreamPeerConnection? = null
                    try {
                        val socket = Socket()
                        s = socket
                        socket.tcpNoDelay = true
                        socket.soTimeout = 4000
                        socket.connect(java.net.InetSocketAddress(host, p), 3000)
                        val connection = com.mysocial.mesh.protocol.StreamPeerConnection(
                            peerId = "ptt_target_$host",
                            peerName = "Peer ($host)",
                            transportType = TransportType.MDNS_WIFI,
                            socket = socket
                        )
                        conn = connection
                        connection.send(msg)
                        // Read reply/ACK so we don't abort before receiver reads the payload
                        try {
                            kotlinx.coroutines.withTimeoutOrNull(3000) {
                                while (connection.isConnected) {
                                    val reply = connection.receiveMessage()
                                    if (reply is com.mysocial.mesh.protocol.GossipMessage.PttBurstAck && reply.burstId == burst.burstId) {
                                        Log.i(tag, "PTT burst acknowledged by $host:$p")
                                        break
                                    }
                                }
                            }
                        } catch (_: Exception) {}
                        Log.i(tag, "Successfully transmitted real-time PTT burst to $host:$p")
                    } catch (e: Exception) {
                        Log.d(tag, "Target $host:$p not reachable for direct PTT: ${e.message}")
                    } finally {
                        try { conn?.close() } catch (_: Exception) {}
                        try { s?.close() } catch (_: Exception) {}
                    }
                }
            }
        }
    }

    /**
     * Broadcasts an urgent real-time Voice Call signal (INVITE, ACCEPT, REJECT, HANGUP) immediately to all reachable peers over TCP.
     */
    fun broadcastVoiceCallSignal(signal: com.mysocial.mesh.model.VoiceCallSignalPayload) {
        val allHosts = _peersMap.values.mapNotNull { peer ->
            val host = peer.hostAddress
            val port = peer.port
            if (host != null && port != null) Pair(host, port) else null
        }.toMutableSet()

        if (isEmulator) {
            allHosts.add(Pair("10.0.2.2", ADB_EMULATOR_TO_PHONE_PORT))
            allHosts.add(Pair("10.0.2.2", DEFAULT_PORT))
        } else {
            allHosts.add(Pair("127.0.0.1", ADB_REVERSE_PORT))
        }

        if (signal.hostAddress.isNotBlank()) {
            allHosts.add(Pair(signal.hostAddress, DEFAULT_PORT))
        }

        scope.launch(Dispatchers.IO) {
            val msg = com.mysocial.mesh.protocol.GossipMessage.VoiceCallSignal(
                payloadJson = signal.toJson()
            )
            for ((host, p) in allHosts) {
                launch {
                    var s: Socket? = null
                    var conn: com.mysocial.mesh.protocol.StreamPeerConnection? = null
                    try {
                        val socket = Socket()
                        s = socket
                        socket.tcpNoDelay = true
                        socket.soTimeout = 4000
                        socket.connect(java.net.InetSocketAddress(host, p), 3000)
                        val connection = com.mysocial.mesh.protocol.StreamPeerConnection(
                            peerId = "call_signal_${host}_$p",
                            peerName = "Peer ($host)",
                            transportType = TransportType.MDNS_WIFI,
                            socket = socket
                        )
                        conn = connection
                        connection.send(msg)
                        // Read reply/ACK so we don't abort before receiver reads the payload
                        try {
                            kotlinx.coroutines.withTimeoutOrNull(3000) {
                                while (connection.isConnected) {
                                    val reply = connection.receiveMessage()
                                    if (reply is com.mysocial.mesh.protocol.GossipMessage.VoiceCallSignalAck && reply.callId == signal.callId) {
                                        Log.i(tag, "VoiceCallSignal ${signal.signalType} acknowledged by $host:$p")
                                        break
                                    }
                                }
                            }
                        } catch (_: Exception) {}
                        Log.i(tag, "Successfully transmitted real-time VoiceCallSignal ${signal.signalType} to $host:$p")
                    } catch (e: Exception) {
                        Log.d(tag, "Target $host:$p not reachable for direct VoiceCallSignal: ${e.message}")
                    } finally {
                        try { conn?.close() } catch (_: Exception) {}
                        try { s?.close() } catch (_: Exception) {}
                    }
                }
            }
        }
    }

    private fun startServerAcceptLoop() {
        serverJob = scope.launch(Dispatchers.IO) {
            val server = serverSocket ?: return@launch
            while (isActive && !server.isClosed) {
                try {
                    val socket = server.accept()
                    launch { handleInboundConnection(socket) }
                } catch (e: Exception) {
                    if (isActive && !server.isClosed) {
                        Log.e(tag, "ServerSocket accept error: ${e.message}")
                    }
                }
            }
        }
    }

    private suspend fun handleInboundConnection(socket: Socket) {
        val remoteIp = socket.inetAddress?.hostAddress ?: "unknown"
        val now = System.currentTimeMillis()
        val lastConn = inboundIpThrottle[remoteIp] ?: 0L
        if (now - lastConn < 40L) {
            Log.d(tag, "Throttling tight socket burst from $remoteIp")
            try { socket.close() } catch (_: Exception) {}
            return
        }
        inboundIpThrottle[remoteIp] = now

        val perIpCount = inboundIpCounts.getOrPut(remoteIp) { java.util.concurrent.atomic.AtomicInteger(0) }
        if (activeInboundCount.get() >= MAX_CONCURRENT_WIFI_SYNC * 2 || perIpCount.get() >= MAX_INBOUND_PER_IP) {
            Log.w(tag, "Dropping inbound connection from $remoteIp: concurrency limit reached (total=${activeInboundCount.get()}, perIp=${perIpCount.get()})")
            try { socket.close() } catch (_: Exception) {}
            return
        }

        activeInboundCount.incrementAndGet()
        perIpCount.incrementAndGet()
        Log.i(tag, "Accepted inbound TCP connection from $remoteIp:${socket.port}")
        val safeIpKey = remoteIp.replace(".", "_")
        val peerId = "direct_$safeIpKey"

        val returnHost = if (isEmulator && remoteIp == "127.0.0.1") "10.0.2.2" else remoteIp
        val returnPort = when {
            isEmulator && remoteIp == "127.0.0.1" -> ADB_EMULATOR_TO_PHONE_PORT
            remoteIp == "127.0.0.1" -> ADB_REVERSE_PORT
            else -> DEFAULT_PORT
        }
        if (remoteIp != "unknown" && !isLocalIpAddress(remoteIp)) {
            val peer = DiscoveredPeer(
                peerId = peerId,
                peerName = "Nearby Device ($remoteIp)",
                transportType = TransportType.MDNS_WIFI,
                hostAddress = returnHost,
                port = returnPort,
                lastSeenTimestamp = System.currentTimeMillis(),
                isSyncing = true
            )
            _peersMap[peerId] = peer
            updatePeersState()
        }
        var connection: StreamPeerConnection? = null
        try {
            val conn = StreamPeerConnection(
                peerId = peerId,
                peerName = "Nearby Device ($remoteIp)",
                transportType = TransportType.MDNS_WIFI,
                socket = socket
            )
            connection = conn
            syncEngine.syncWithPeer(conn)
        } catch (e: Exception) {
            Log.e(tag, "Inbound sync failed with $remoteIp: ${e.message}")
        } finally {
            connection?.close()
            if (connection == null) {
                try { socket.close() } catch (_: Exception) {}
            }
            val remainingForIp = perIpCount.decrementAndGet().coerceAtLeast(0)
            activeInboundCount.decrementAndGet()
            if (remainingForIp == 0 && peerId.startsWith("direct_")) {
                _peersMap.remove(peerId)
                updatePeersState()
            }
        }
    }

    private fun registerNsdService() {
        val manager = nsdManager ?: return
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = this@MdnsWifiTransport.serviceName
            serviceType = this@MdnsWifiTransport.serviceType
            port = serverPort
            setAttribute("authorId", localAuthorId)
            // RFC 6763 recommends DNS-SD TXT record keys <= 9 chars to prevent Android framework warnings
            setAttribute("name", localDisplayName)
        }

        registrationListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(NsdServiceInfo: NsdServiceInfo) {
                isServiceRegistered.set(true)
                Log.i(tag, "NSD Service successfully registered: ${NsdServiceInfo.serviceName} on port $serverPort")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                isServiceRegistered.set(false)
                Log.e(tag, "NSD Service registration failed with errorCode: $errorCode")
                if (isRunning.get()) {
                    scope.launch {
                        delay(2000L)
                        if (isRunning.get() && !isServiceRegistered.get()) {
                            registerNsdService()
                        }
                    }
                }
            }

            override fun onServiceUnregistered(arg0: NsdServiceInfo) {
                isServiceRegistered.set(false)
                Log.i(tag, "NSD Service unregistered")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                isServiceRegistered.set(false)
                Log.e(tag, "NSD Service unregistration failed with errorCode: $errorCode")
            }
        }

        try {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, registrationListener)
        } catch (e: Exception) {
            Log.e(tag, "Error calling registerService: ${e.message}")
        }
    }

    private fun discoverServices() {
        val manager = nsdManager ?: return

        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                isDiscoveryActive.set(true)
                Log.i(tag, "NSD Service discovery started for $regType")
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                Log.i(tag, "NSD Service found: ${service.serviceName} (type: ${service.serviceType})")
                if (service.serviceName == serviceName || service.serviceName.contains(safeLocalId)) {
                    // Ignore our own advertisement
                    return
                }
                if (service.serviceName.startsWith("MySocial") || service.serviceType.contains("mysocial", ignoreCase = true)) {
                    resolveService(service)
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                Log.i(tag, "NSD Service lost: ${service.serviceName}")
                if (service.serviceName == serviceName || service.serviceName.contains(safeLocalId)) {
                    // Ignore our own advertisement loss
                    return
                }
                val mappedPeerId = serviceNameToPeerId.remove(service.serviceName)
                if (mappedPeerId != null) {
                    removePeer(mappedPeerId)
                } else {
                    val safeId = service.serviceName.removePrefix("MySocial_")
                    val matching = _peersMap.entries.firstOrNull {
                        it.key == service.serviceName ||
                        it.key.contains(safeId) ||
                        it.value.peerId.contains(safeId)
                    }?.key
                    if (matching != null) {
                        removePeer(matching)
                    } else {
                        _peersMap.remove(service.serviceName)
                        updatePeersState()
                    }
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                isDiscoveryActive.set(false)
                Log.i(tag, "NSD Discovery stopped")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                isDiscoveryActive.set(false)
                Log.e(tag, "NSD Start discovery failed with error: $errorCode")
                if (isRunning.get()) {
                    scope.launch {
                        delay(2000L)
                        if (isRunning.get() && !isDiscoveryActive.get()) {
                            discoverServices()
                        }
                    }
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                isDiscoveryActive.set(false)
                Log.e(tag, "NSD Stop discovery failed with error: $errorCode")
            }
        }

        try {
            manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            Log.e(tag, "Error calling discoverServices: ${e.message}")
        }
    }

    private fun resolveService(serviceInfo: NsdServiceInfo) {
        resolveQueue.offer(serviceInfo)
        processNextResolve()
    }

    @Suppress("DEPRECATION")
    private fun processNextResolve() {
        val manager = nsdManager ?: return
        if (!isResolving.compareAndSet(false, true)) return
        val next = resolveQueue.poll()
        if (next == null) {
            isResolving.set(false)
            return
        }

        try {
            manager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    val attempt = (resolveAttempts[serviceInfo.serviceName] ?: 0) + 1
                    Log.w(tag, "Resolve failed for ${serviceInfo.serviceName}: errorCode=$errorCode (attempt $attempt)")
                    isResolving.set(false)
                    if (attempt <= MAX_RESOLVE_RETRIES && isRunning.get()) {
                        resolveAttempts[serviceInfo.serviceName] = attempt
                        scope.launch {
                            delay(400L * attempt)
                            if (isRunning.get()) {
                                resolveQueue.offer(serviceInfo)
                                processNextResolve()
                            }
                        }
                    } else {
                        resolveAttempts.remove(serviceInfo.serviceName)
                        processNextResolve()
                    }
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    try {
                        resolveAttempts.remove(resolved.serviceName)
                        handleResolvedPeer(resolved)
                    } finally {
                        isResolving.set(false)
                        processNextResolve()
                    }
                }
            })
        } catch (e: Exception) {
            Log.w(tag, "Error during resolveService: ${e.message}")
            isResolving.set(false)
            processNextResolve()
        }
    }

    @Suppress("DEPRECATION")
    private fun handleResolvedPeer(resolved: NsdServiceInfo) {
        val candidateAddresses: List<InetAddress> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            resolved.hostAddresses
        } else {
            emptyList()
        }
        val hostAddress = selectPreferredHostAddress(candidateAddresses, resolved.host) ?: return
        val port = resolved.port

        if (isLocalIpAddress(hostAddress)) {
            Log.d(tag, "Ignoring self mDNS resolution for local host: $hostAddress:$port")
            return
        }

        val rawAuthorId = resolved.attributes["authorId"]?.let { String(it, Charsets.UTF_8) }
        val peerId = rawAuthorId ?: resolved.serviceName
        val rawDisplayName = (resolved.attributes["name"] ?: resolved.attributes["displayName"])?.let { String(it, Charsets.UTF_8) }
        val peerName = if (!rawDisplayName.isNullOrBlank() && rawDisplayName != "MeshPeer" && rawDisplayName != "User") {
            rawDisplayName
        } else {
            "Nearby Device"
        }

        if (peerId == localAuthorId || rawAuthorId == localAuthorId || resolved.serviceName.contains(safeLocalId)) return

        serviceNameToPeerId[resolved.serviceName] = peerId

        Log.i(tag, "Resolved peer $peerName ($peerId) at $hostAddress:$port")

        val peer = DiscoveredPeer(
            peerId = peerId,
            peerName = peerName,
            transportType = TransportType.MDNS_WIFI,
            hostAddress = hostAddress,
            port = port,
            lastSeenTimestamp = System.currentTimeMillis()
        )
        _peersMap[peerId] = peer
        updatePeersState()

        // Trigger immediate outbound sync upon peer resolution so historical posts sync as soon as peer is around
        // activeSyncPeers deduplicates concurrent sync attempts
        triggerOutboundSync(hostAddress, port, peerId, peerName)
    }

    private fun triggerOutboundSync(hostAddress: String, port: Int, peerId: String, peerName: String) {
        if (!isRunning.get()) return

        // Queue sync instead of dropping it when slot is busy or crowd limit is reached
        if (activeSyncPeers.size >= MAX_CONCURRENT_WIFI_SYNC || !activeSyncPeers.add(peerId)) {
            Log.d(tag, "Queueing pending Wi-Fi sync with $peerId ($hostAddress:$port) while active")
            pendingOutboundPeers[peerId] = Triple(hostAddress, port, peerName)
            return
        }

        scope.launch(Dispatchers.IO) {
            updatePeerSyncStatus(peerId, true)
            var succeeded = false
            try {
                for (attempt in 1..2) {
                    var connection: StreamPeerConnection? = null
                    try {
                        val candidateHosts = linkedSetOf<Pair<String, Int>>()
                        if (hostAddress.startsWith("10.0.2.")) {
                            candidateHosts.add("127.0.0.1" to ADB_REVERSE_PORT)
                            if (port != serverPort) candidateHosts.add("127.0.0.1" to port)
                            if (DEFAULT_PORT != serverPort) candidateHosts.add("127.0.0.1" to DEFAULT_PORT)
                        }
                        candidateHosts.add(hostAddress to port)
                        if (port != DEFAULT_PORT) {
                            candidateHosts.add(hostAddress to DEFAULT_PORT)
                        }

                        var socket: Socket? = null
                        for ((h, p) in candidateHosts) {
                            var attemptSocket: Socket? = null
                            try {
                                Log.i(tag, "Attempting connection to $peerName at $h:$p (attempt $attempt)")
                                val s = Socket()
                                attemptSocket = s
                                s.tcpNoDelay = true
                                s.connect(java.net.InetSocketAddress(h, p), 3500)
                                socket = s
                                attemptSocket = null
                                Log.i(tag, "Connected to $peerName at $h:$p")
                                break
                            } catch (e: Exception) {
                                try { attemptSocket?.close() } catch (_: Exception) {}
                                Log.w(tag, "Failed to connect to $h:$p: ${e.message}")
                            }
                        }

                        if (socket == null) {
                            throw java.io.IOException("Unable to connect to $peerName on any candidate address")
                        }

                        connection = StreamPeerConnection(
                            peerId = peerId,
                            peerName = peerName,
                            transportType = TransportType.MDNS_WIFI,
                            socket = socket
                        )
                        val syncRes = syncEngine.syncWithPeer(connection)
                        if (syncRes.isSuccess) {
                            succeeded = true
                            consecutiveFailures.remove(peerId)
                            break
                        } else {
                            Log.w(tag, "Sync handshake/exchange failed with $peerId (attempt $attempt): ${syncRes.exceptionOrNull()?.message}")
                        }
                    } catch (e: Exception) {
                        Log.w(tag, "Outbound sync with $peerId failed (attempt $attempt): ${e.message}")
                    } finally {
                        connection?.close()
                    }

                    if (attempt < 2 && isRunning.get()) {
                        delay(450L)
                    }
                }

                if (!succeeded) {
                    val failCount = (consecutiveFailures[peerId] ?: 0) + 1
                    consecutiveFailures[peerId] = failCount
                    if (failCount >= 5) {
                        Log.w(tag, "Removing peer $peerId after $failCount consecutive failed syncs")
                        consecutiveFailures.remove(peerId)
                        removePeer(peerId)
                    }
                }
            } finally {
                activeSyncPeers.remove(peerId)
                updatePeerSyncStatus(peerId, false)

                // Immediately flush queued follow-up sync for this peer or next queued peer
                val samePeerQueued = pendingOutboundPeers.remove(peerId)
                if (samePeerQueued != null && isRunning.get()) {
                    delay(120L)
                    triggerOutboundSync(samePeerQueued.first, samePeerQueued.second, peerId, samePeerQueued.third)
                } else {
                    val nextEntry = pendingOutboundPeers.entries.firstOrNull()
                    if (nextEntry != null && isRunning.get()) {
                        val queued = pendingOutboundPeers.remove(nextEntry.key)
                        if (queued != null) {
                            triggerOutboundSync(queued.first, queued.second, nextEntry.key, queued.third)
                        }
                    }
                }
            }
        }
    }

    private fun updatePeerSyncStatus(peerId: String, isSyncing: Boolean) {
        val peer = _peersMap[peerId] ?: return
        _peersMap[peerId] = peer.copy(isSyncing = isSyncing)
        updatePeersState()
    }

    private fun updatePeersState() {
        _discoveredPeers.value = _peersMap.values.toList().sortedByDescending { it.lastSeenTimestamp }
    }

    private fun isLocalIpAddress(host: String): Boolean {
        if (host == "127.0.0.1" || host == "::1" || host.equals("localhost", ignoreCase = true) || host == "10.0.2.2") {
            return true
        }
        return try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return false
            var isLocal = false
            for (intf in interfaces) {
                val addrs = intf.inetAddresses ?: continue
                for (addr in addrs) {
                    val addrHost = addr.hostAddress ?: continue
                    val cleanHost = addrHost.split("%")[0]
                    if (cleanHost.equals(host, ignoreCase = true)) {
                        isLocal = true
                        break
                    }
                }
                if (isLocal) break
            }
            isLocal
        } catch (_: Exception) {
            false
        }
    }
}
