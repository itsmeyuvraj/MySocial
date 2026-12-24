package com.mysocial.mesh.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.mysocial.mesh.crypto.CryptoManager
import com.mysocial.mesh.data.MeshDatabase
import com.mysocial.mesh.protocol.GossipSyncEngine
import com.mysocial.mesh.transport.BleMeshTransport
import com.mysocial.mesh.transport.DiscoveredPeer
import com.mysocial.mesh.transport.MdnsWifiTransport
import com.mysocial.mesh.ui.MainActivity
import com.mysocial.mesh.utils.PeerNotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Android Foreground Service for P2P Epidemic Gossip Mesh Synchronization.
 * Runs continuously with `foregroundServiceType="connectedDevice"` to maintain
 * background BLE beacons, Wi-Fi mDNS discovery, and store-carry-forward gossip syncing.
 */
class MeshSyncService : Service() {

    private val tag = "MeshSyncService"
    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var db: MeshDatabase
    private lateinit var cryptoManager: CryptoManager
    private lateinit var syncEngine: GossipSyncEngine

    private var wifiTransport: MdnsWifiTransport? = null
    private var bleTransport: BleMeshTransport? = null
    private var wifiAwareTransport: com.mysocial.mesh.transport.WifiAwareTransport? = null
    private var iosBridge: com.mysocial.mesh.ios.IosCompanionBridge? = null
    private var gatewayUplinkManager: com.mysocial.mesh.gateway.InternetGatewayUplinkManager? = null
    private var periodicSyncJob: Job? = null

    private val _isMeshActive = MutableStateFlow(false)
    val isMeshActive: StateFlow<Boolean> = _isMeshActive.asStateFlow()

    private val _allDiscoveredPeers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val allDiscoveredPeers: StateFlow<List<DiscoveredPeer>> = _allDiscoveredPeers.asStateFlow()

    inner class LocalBinder : Binder() {
        fun getService(): MeshSyncService = this@MeshSyncService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private lateinit var appSettings: com.mysocial.mesh.data.AppSettings

    override fun onCreate() {
        super.onCreate()
        Log.i(tag, "MeshSyncService onCreate")
        createNotificationChannel()

        appSettings = com.mysocial.mesh.data.AppSettings.getInstance(this)
        db = MeshDatabase.getInstance(this)
        if (db.appContext == null) db.appContext = applicationContext
        cryptoManager = CryptoManager.getInstance(this)
        db.cryptoManager = cryptoManager
        val initialName = android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "User"
        val peerApkUpdateManager = com.mysocial.mesh.update.PeerApkUpdateManager.getInstance(this)
        peerApkUpdateManager.startServer()
        syncEngine = GossipSyncEngine(
            db = db,
            cryptoManager = cryptoManager,
            myDisplayName = initialName,
            openMeshMode = true,
            context = this,
            appSettings = appSettings,
            peerApkUpdateManager = peerApkUpdateManager
        )
        if (db.onBlobDiscovered == null) {
            db.onBlobDiscovered = { blobHash ->
                serviceScope.launch(Dispatchers.IO) {
                    syncEngine.prioritizeBlob(blobHash)
                }
            }
        }
        if (db.onDirectMessageReceived == null) {
            db.onDirectMessageReceived = { messageId, senderId ->
                serviceScope.launch(Dispatchers.IO) {
                    try {
                        val payload = com.mysocial.mesh.model.DirectMessageReceiptPayload(
                            messageId = messageId,
                            originalSenderId = senderId,
                            recipientId = cryptoManager.authorId,
                            status = 2,
                            timestamp = System.currentTimeMillis()
                        )
                        val res = syncEngine.createAndPublishLocalEntry(
                            com.mysocial.mesh.model.ContentType.DIRECT_MESSAGE_RECEIPT,
                            payload.toJson()
                        )
                        if (res.isSuccess) {
                            forceSyncAll()
                        }
                    } catch (_: Exception) {}
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        when (action) {
            ACTION_STOP -> stopMesh()
            ACTION_START -> startMesh()
        }
        return START_STICKY
    }

    private fun startMesh() {
        if (_isMeshActive.value) return
        Log.i(tag, "Starting Mesh Engine and Transports")
        _isMeshActive.value = true

        val initialNotification = buildNotification("Looking for nearby friends & posts...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasMicPermission = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMicPermission) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            startForeground(
                NOTIFICATION_ID,
                initialNotification,
                fgsType
            )
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        val initialName = syncEngine.myDisplayName

        // Initialize transports
        wifiTransport = MdnsWifiTransport(
            context = this,
            localAuthorId = cryptoManager.authorId,
            localDisplayName = initialName,
            syncEngine = syncEngine,
            scope = serviceScope,
            appSettings = appSettings
        ).also { it.start() }

        bleTransport = BleMeshTransport(
            context = this,
            localAuthorId = cryptoManager.authorId,
            localDisplayName = initialName,
            syncEngine = syncEngine,
            scope = serviceScope
        ).also { it.start() }

        // Wi-Fi Aware (NAN) Transport (discovery hint triggers immediate BLE/Wi-Fi sync; does not spoof active data sockets)
        wifiAwareTransport = com.mysocial.mesh.transport.WifiAwareTransport(
            context = this,
            myAuthorId = cryptoManager.authorId,
            myDisplayName = initialName,
            scope = serviceScope
        ).also { nan ->
            nan.onPeerDiscovered = {
                forceSyncAll()
            }
            nan.start()
        }

        // Cross-platform iOS Companion Bridge
        iosBridge = com.mysocial.mesh.ios.IosCompanionBridge(serviceScope).also { it.start() }

        // Opportunistic Internet Gateway Uplink (Mule-to-Cloud Bridge)
        gatewayUplinkManager = com.mysocial.mesh.gateway.InternetGatewayUplinkManager(
            context = this,
            db = db,
            cryptoManager = cryptoManager,
            syncEngine = syncEngine,
            scope = serviceScope
        ).also { it.startMonitoring() }

        // LoRa & ESP32 Hardware Companion Bridge (IoT Repeater Seed integration)
        val loraBridge = com.mysocial.mesh.lora.LoraCompanionBridge.getInstance(this)
        loraBridge.onPacketReceived = { packet ->
            serviceScope.launch(Dispatchers.IO) {
                try {
                    val jsonStr = String(packet.payload, Charsets.UTF_8)
                    val json = org.json.JSONObject(jsonStr)
                    val authorId = json.optString("author")
                    val text = json.optString("text")
                    val hash = json.optString("hash")
                    val type = json.optString("type")
                    val isSos = type == "SOS" || packet.packetType == com.mysocial.mesh.lora.LoraPacket.TYPE_SOS_ALERT

                    if (db.blockedAuthorDao().isAuthorBlocked(authorId) > 0) {
                        Log.w(tag, "Dropped LoRa packet from blocked author $authorId")
                        return@launch
                    }

                    val existing = db.postViewDao().getPost(hash)
                    if (existing == null && authorId.isNotBlank() && hash.isNotBlank()) {
                        val locName = json.optString("loc").takeIf { it.isNotBlank() }
                        val lat = if (json.has("lat") && !json.isNull("lat")) json.optDouble("lat").takeIf { it.isFinite() } else null
                        val lon = if (json.has("lon") && !json.isNull("lon")) json.optDouble("lon").takeIf { it.isFinite() } else null

                        val postEntity = com.mysocial.mesh.model.PostViewEntity(
                            entryHash = hash,
                            authorId = authorId,
                            text = text,
                            mediaBlobHash = null,
                            isPublic = true,
                            isSos = isSos,
                            replyToHash = null,
                            rootHash = null,
                            hopDistance = packet.hopCount + 1,
                            hopCount = packet.hopCount + 1,
                            transportSource = "LORA",
                            timestamp = json.optLong("time", System.currentTimeMillis()),
                            locationName = locName,
                            latitude = lat,
                            longitude = lon
                        )
                        db.postViewDao().upsert(postEntity)
                        Log.i(tag, "Ingested LoRa post into feed: $hash (SOS=$isSos, hop=${packet.hopCount}, loc=$locName)")
                        if (isSos) {
                            val authorLabel = if (locName != null) "LoRa Emergency Beacon ($locName)" else "LoRa Radio Beacon"
                            com.mysocial.mesh.utils.PeerNotificationHelper.notifySosEmergency(
                                context = this@MeshSyncService,
                                authorName = authorLabel,
                                text = text
                            )
                        }
                    }
                } catch (e: Exception) {
                    Log.w(tag, "Failed to ingest LoRa packet: ${e.message}")
                }
            }
        }

        // Update peer list immediately when real profile name is received during handshake
        syncEngine.addPeerIdentifiedListener { connectionPeerId, remoteAuthorId, remoteDisplayName ->
            if (remoteAuthorId == cryptoManager.authorId) {
                // Ignore and remove self loopback connection
                wifiTransport?.removePeer(connectionPeerId)
                _allDiscoveredPeers.value = _allDiscoveredPeers.value.filter {
                    it.peerId != connectionPeerId && it.peerId != remoteAuthorId
                }
            } else {
                wifiTransport?.onPeerIdentified(connectionPeerId, remoteAuthorId, remoteDisplayName)
                bleTransport?.onPeerIdentified(connectionPeerId, remoteAuthorId, remoteDisplayName)
                _allDiscoveredPeers.value = _allDiscoveredPeers.value
                    .filter { it.peerId != cryptoManager.authorId }
                    .map { peer ->
                        if (peer.peerId == connectionPeerId || peer.peerId == remoteAuthorId) {
                            peer.copy(peerId = remoteAuthorId, peerName = remoteDisplayName)
                        } else {
                            peer
                        }
                    }
            }
        }

        // Observe profile updates so transports and engine stay in sync with user's profile
        serviceScope.launch(Dispatchers.IO) {
            val current = db.profileDao().getProfile(cryptoManager.authorId)
            val name = current?.displayName ?: initialName
            syncEngine.myDisplayName = name
            wifiTransport?.updateDisplayName(name)
            bleTransport?.updateDisplayName(name)

            // Initial log sequence (tracks both self entries and relayed network entries)
            val latestEntry = db.logEntryDao().getLatestEntryForAuthor(cryptoManager.authorId)
            val initialTotal = db.logEntryDao().getTotalEntriesCount()
            val initialCombined = (latestEntry?.sequence ?: 0L) + initialTotal.toLong()
            if (initialCombined > 0) {
                bleTransport?.updateLatestSequence(initialCombined)
            }

            // Reactively observe log activity so new posts, DMs, or multi-hop relays immediately update BLE 5.0 advertisement
            serviceScope.launch(Dispatchers.IO) {
                combine(
                    db.logEntryDao().observeLatestSequenceForAuthor(cryptoManager.authorId),
                    db.logEntryDao().observeTotalEntriesCount()
                ) { maxSeq, totalEntries ->
                    (maxSeq ?: 0L) + totalEntries.toLong()
                }.collect { combinedSeq ->
                    if (combinedSeq > 0) {
                        bleTransport?.updateLatestSequence(combinedSeq)
                    }
                }
            }

            db.profileDao().observeProfile(cryptoManager.authorId).collect { profile ->
                if (profile != null && profile.displayName.isNotBlank()) {
                    syncEngine.myDisplayName = profile.displayName
                    wifiTransport?.updateDisplayName(profile.displayName)
                    bleTransport?.updateDisplayName(profile.displayName)
                }
            }
        }

        // Observe combined peers and update foreground notification
        // Note: Wi-Fi Aware NAN discovery is discovery-only (no data plane) so we exclude non-routable NAN peers
        // to avoid false "Active now / Connected" status on phones without a real Wi-Fi/BLE link.
        serviceScope.launch {
            val wifiPeers = wifiTransport?.discoveredPeers ?: MutableStateFlow(emptyList())
            val blePeers = bleTransport?.discoveredPeers ?: MutableStateFlow(emptyList())
            val iosPeers = iosBridge?.connectedIosPeers ?: MutableStateFlow(emptyList())
            val ticker = kotlinx.coroutines.flow.flow {
                while (isActive) {
                    emit(System.currentTimeMillis())
                    delay(3000)
                }
            }

            var lastStatusText: String? = null
            var cachedPostCount = -1
            var lastPostCountQueryTime = 0L
            var wasPeersEmpty = true

            combine(wifiPeers, blePeers, iosPeers, ticker) { w, b, i, now ->
                val base = (w + b + i)
                    .filter { now - it.lastSeenTimestamp <= 45_000L }
                    .distinctBy { it.peerId }
                val loraBridge = com.mysocial.mesh.lora.LoraCompanionBridge.getInstance(this@MeshSyncService)
                val loraState = loraBridge.connectionState.value
                val loraPeerList = if (loraState == com.mysocial.mesh.lora.LoraConnectionState.CONNECTED || loraState == com.mysocial.mesh.lora.LoraConnectionState.SIMULATED) {
                    val info = loraBridge.bridgeInfo.value
                    listOf(
                        DiscoveredPeer(
                            peerId = "lora_${info.deviceAddress ?: "node"}",
                            peerName = "LoRa Seed (${info.deviceModel.take(18)})",
                            transportType = com.mysocial.mesh.protocol.TransportType.LORA,
                            rssi = info.rssi
                        )
                    )
                } else emptyList()
                (base + loraPeerList).sortedByDescending { it.lastSeenTimestamp }
            }.collect { combined ->
                _allDiscoveredPeers.value = combined
                syncEngine.updatePeerDensity(combined.size)
                // Identify genuine external peers (distinct from self, authenticated author identity, not bridges/simulations)
                val genuinePeers = combined.filter { peer ->
                    peer.peerId != cryptoManager.authorId &&
                    peer.peerId.startsWith("@") &&
                    !peer.peerId.startsWith("direct_") &&
                    !peer.peerId.startsWith("lora_") &&
                    !peer.peerId.startsWith("WIFI_AWARE_") &&
                    !peer.peerName.contains("Bridge", ignoreCase = true) &&
                    !peer.peerName.contains("ADB", ignoreCase = true)
                }

                for (peer in genuinePeers) {
                    PeerNotificationHelper.notifyPeerNearby(
                        context = this@MeshSyncService,
                        peerId = peer.peerId,
                        peerName = peer.peerName
                    )
                }
                wasPeersEmpty = genuinePeers.isEmpty()
                val now = System.currentTimeMillis()
                if (cachedPostCount == -1 || now - lastPostCountQueryTime > 30_000L) {
                    cachedPostCount = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        try { db.postViewDao().getTotalPostsCount() } catch (_: Exception) { 0 }
                    }
                    lastPostCountQueryTime = now
                }
                val statusText = if (combined.isNotEmpty()) {
                    "Connected • ${combined.size} ${if (combined.size == 1) "person" else "people"} nearby • $cachedPostCount posts saved"
                } else {
                    "Searching for nearby people..."
                }
                if (statusText != lastStatusText) {
                    lastStatusText = statusText
                    updateNotification(statusText)
                }
            }
        }

        // Start automatic periodic background sync pulse with user-configured interval
        startPeriodicSync()

        // Periodic cleanup worker for Ephemeral TTL posts and Mule Storage Ring-Buffer
        serviceScope.launch(Dispatchers.IO) {
            while (isActive && _isMeshActive.value) {
                delay(30_000L)
                try {
                    syncEngine.pruneExpiredPostsAndBlobs()
                    syncEngine.pruneStrangerMediaIfOverCapacity()
                } catch (e: Exception) {
                    Log.w(tag, "Error during periodic storage and TTL pruning: ${e.message}")
                }
            }
        }

        // Dynamically adjust sync frequency when setting changes
        serviceScope.launch {
            appSettings.syncIntervalSeconds.collect { seconds ->
                Log.i(tag, "Configured sync interval updated to $seconds seconds")
                if (_isMeshActive.value) {
                    startPeriodicSync()
                }
            }
        }
    }

    private fun startPeriodicSync() {
        periodicSyncJob?.cancel()
        periodicSyncJob = serviceScope.launch {
            while (isActive && _isMeshActive.value) {
                val intervalMs = (appSettings.syncIntervalSeconds.value.toLong() * 1000L).coerceAtLeast(3000L)
                delay(intervalMs)
                forceSyncAll()
            }
        }
    }

    private fun stopMesh() {
        Log.i(tag, "Stopping Mesh Engine")
        _isMeshActive.value = false
        periodicSyncJob?.cancel()
        periodicSyncJob = null
        try {
            com.mysocial.mesh.lora.LoraCompanionBridge.getInstance(this).onPacketReceived = null
        } catch (_: Exception) {}
        wifiTransport?.stop()
        wifiTransport = null
        bleTransport?.stop()
        bleTransport = null
        wifiAwareTransport?.stop()
        wifiAwareTransport = null
        iosBridge?.stop()
        iosBridge = null
        gatewayUplinkManager?.stopMonitoring()
        gatewayUplinkManager = null
        syncEngine.release()
        com.mysocial.mesh.update.PeerApkUpdateManager.getInstance(this).stopServer()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    fun broadcastPttBurst(burst: com.mysocial.mesh.model.PttVoiceBurstPayload) {
        wifiTransport?.broadcastPttBurst(burst)
        forceSyncAll()
    }

    fun broadcastVoiceCallSignal(signal: com.mysocial.mesh.model.VoiceCallSignalPayload) {
        wifiTransport?.broadcastVoiceCallSignal(signal)
        val targetPeerId = if (signal.recipientAuthorId == cryptoManager.authorId) {
            signal.callerAuthorId
        } else {
            signal.recipientAuthorId
        }
        bleTransport?.forceSync(targetPeerId)
    }

    fun forceSyncPeer(peerId: String) {
        wifiTransport?.forceSync(peerId)
        bleTransport?.forceSync(peerId)
    }

    fun refreshTransportsAndPermissions() {
        if (!_isMeshActive.value) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val hasMicPermission = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (hasMicPermission) {
                try {
                    val fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    startForeground(NOTIFICATION_ID, buildNotification("Connected to MySocial Mesh"), fgsType)
                } catch (e: Exception) {
                    Log.w(tag, "Could not upgrade foreground service type with microphone: ${e.message}")
                }
            }
        }
        bleTransport?.retryStartIfNeeded()
        wifiTransport?.refreshDiscoveryIfNeeded()
    }

    fun forceSyncAll() {
        wifiTransport?.discoveredPeers?.value?.forEach { peer ->
            wifiTransport?.forceSync(peer.peerId)
        }
        bleTransport?.discoveredPeers?.value?.forEach { peer ->
            bleTransport?.forceSync(peer.peerId)
        }
        if (wifiTransport?.isEmulator == true) {
            wifiTransport?.syncWithDirectIp("10.0.2.2", com.mysocial.mesh.transport.MdnsWifiTransport.ADB_EMULATOR_TO_PHONE_PORT, "Phone ADB Bridge")
        }
    }

    fun syncWithDirectIp(targetHost: String, targetPort: Int = 42530) {
        wifiTransport?.syncWithDirectIp(targetHost, targetPort)
    }

    fun prioritizeBlob(blobHash: String) {
        serviceScope.launch(Dispatchers.IO) {
            syncEngine.prioritizeBlob(blobHash)
        }
    }

    fun getSyncEngine(): GossipSyncEngine = syncEngine

    private fun buildNotification(contentText: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MySocial Nearby Sharing")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(contentText: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        manager?.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "MySocial Nearby Sharing",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Connects with nearby phones to share posts without internet"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.i(tag, "App task removed by user, cleanly stopping mesh service")
        stopMesh()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopMesh()
        serviceScope.cancel()
    }

    companion object {
        const val ACTION_START = "com.mysocial.mesh.action.START"
        const val ACTION_STOP = "com.mysocial.mesh.action.STOP"
        private const val CHANNEL_ID = "mysocial_mesh_channel"
        private const val NOTIFICATION_ID = 4040

        fun start(context: Context) {
            val intent = Intent(context, MeshSyncService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, MeshSyncService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
