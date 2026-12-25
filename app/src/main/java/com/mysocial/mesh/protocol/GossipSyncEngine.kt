package com.mysocial.mesh.protocol

import android.content.Context
import android.util.Base64
import android.util.Log
import com.mysocial.mesh.crypto.CryptoManager
import com.mysocial.mesh.crypto.ProofOfWorkEngine
import com.mysocial.mesh.data.BlobChunkEntity
import com.mysocial.mesh.data.MediaProcessor
import com.mysocial.mesh.data.MeshDatabase
import com.mysocial.mesh.model.ContentType
import com.mysocial.mesh.model.LogEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Events emitted by the GossipSyncEngine during peer synchronization.
 */
sealed interface SyncEvent {
    data class Started(val peerId: String, val transport: TransportType) : SyncEvent
    data class HandshakeCompleted(val peerId: String, val neededByUs: Int, val requestedByPeer: Int) : SyncEvent
    data class Progress(val peerId: String, val authorId: String, val sequence: Long, val totalReceived: Int) : SyncEvent
    data class BlobProgress(val peerId: String, val blobHash: String, val receivedChunks: Int, val totalChunks: Int) : SyncEvent
    data class BlobCompleted(val peerId: String, val blobHash: String) : SyncEvent
    data class Completed(val peerId: String, val entriesReceived: Int, val entriesSent: Int, val durationMs: Long) : SyncEvent
    data class Failed(val peerId: String, val error: String) : SyncEvent
}

/**
 * Transport-agnostic Gossip Synchronization Engine with Priority Multiplexing.
 *
 * Priority 0 (Highest):
 * 1. Exchange Vector Clocks (HELLO_VECTOR)
 * 2. Compute Deltas & Exchange Requests (DELTA_REQUEST)
 * 3. Stream, Verify & Project Batches (LOG_BATCH -> Room with LogValidator & LogProjector)
 * All text posts, comments, likes, and microPreviewBase64 thumbnails sync here first.
 *
 * Priority 1 (Background):
 * Content-Addressed Resumable Chunked Blob Transfer (BLOB_HAVE, BLOB_REQ, BLOB_CHUNK).
 * Streams 16 KB chunks between text sync operations and verifies SHA-256 upon assembly.
 */
class GossipSyncEngine(
    private val db: MeshDatabase,
    private val cryptoManager: CryptoManager,
    var myDisplayName: String = "User",
    val openMeshMode: Boolean = true,
    private val batchSize: Int = 50,
    private val handshakeTimeoutMs: Long = 10_000L,
    private val context: Context? = null,
    val appSettings: com.mysocial.mesh.data.AppSettings? = null,
    var peerApkUpdateManager: com.mysocial.mesh.update.PeerApkUpdateManager? = null
) {
    private val tag = "GossipSyncEngine"
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val peerIdentifiedListeners = java.util.concurrent.CopyOnWriteArrayList<(String, String, String) -> Unit>()

    fun addPeerIdentifiedListener(listener: (connectionPeerId: String, remoteAuthorId: String, remoteDisplayName: String) -> Unit) {
        peerIdentifiedListeners.add(listener)
    }

    fun removePeerIdentifiedListener(listener: (connectionPeerId: String, remoteAuthorId: String, remoteDisplayName: String) -> Unit) {
        peerIdentifiedListeners.remove(listener)
    }

    var onPeerIdentified: ((connectionPeerId: String, remoteAuthorId: String, remoteDisplayName: String) -> Unit)?
        get() = peerIdentifiedListeners.firstOrNull()
        set(value) {
            if (value != null) {
                if (!peerIdentifiedListeners.contains(value)) {
                    peerIdentifiedListeners.add(value)
                }
            }
        }

    fun notifyPeerIdentified(connectionPeerId: String, remoteAuthorId: String, remoteDisplayName: String) {
        for (listener in peerIdentifiedListeners) {
            try {
                listener(connectionPeerId, remoteAuthorId, remoteDisplayName)
            } catch (e: Exception) {
                Log.w(tag, "Error invoking peer identified listener: ${e.message}")
            }
        }
    }

    private val _syncEvents = MutableSharedFlow<SyncEvent>(extraBufferCapacity = 64)
    val syncEvents: SharedFlow<SyncEvent> = _syncEvents.asSharedFlow()

    // Active connections for on-demand prioritized downloads
    private val activeConnections = ConcurrentHashMap<String, PeerConnection>()

    // -----------------------------------------------------------------------------------------
    // ADAPTIVE EPIDEMIC SCOPING & CONGESTION DAMPENING
    // -----------------------------------------------------------------------------------------

    @Volatile
    var activePeerDensity: Int = 1
        private set

    fun updatePeerDensity(density: Int) {
        activePeerDensity = density.coerceAtLeast(1)
    }

    fun getDynamicMaxHops(isSos: Boolean = false): Int {
        if (isSos) return 15 // Emergency broadcasts bypass hop dampening
        return when {
            activePeerDensity > 12 -> 2 // High-density crowd mode: prevent RF broadcast storms
            activePeerDensity in 4..12 -> 4 // Medium density
            else -> 7 // Low density / sparse mesh: wide propagation
        }
    }

    fun getDynamicBatchSize(): Int {
        return when {
            activePeerDensity > 12 -> 15 // Clamped batch size in crowds to avoid radio channel starving
            activePeerDensity in 4..12 -> 30
            else -> batchSize // Default 50
        }
    }

    suspend fun applyCongestionDampening(isSos: Boolean = false) {
        if (isSos) return // Immediate zero-delay dispatch for SOS beacons
        if (activePeerDensity > 12) {
            // High-density crowd: slotted Aloha random jitter (800ms base + 100..600ms random)
            val jitter = 800L + (java.util.concurrent.ThreadLocalRandom.current().nextLong(500L))
            kotlinx.coroutines.delay(jitter)
        } else if (activePeerDensity in 4..12) {
            // Medium density: random jitter (100..300ms)
            val jitter = 100L + (java.util.concurrent.ThreadLocalRandom.current().nextLong(200L))
            kotlinx.coroutines.delay(jitter)
        }
    }

    /**
     * Executes the priority-multiplexed synchronization protocol with a connected peer:
     * - Priority 0: LogEntries (text, replies, reactions, microPreviewBase64 thumbnails)
     * - Priority 1: Large media blobs (16 KB chunked, resumable)
     */
    suspend fun syncWithPeer(connection: PeerConnection): Result<Int> = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        val peerId = connection.peerId
        activeConnections[peerId] = connection
        _syncEvents.emit(SyncEvent.Started(peerId, connection.transportType))

        try {
            // =============================================================
            // PRIORITY 0: LOG ENTRY SYNC (Text, Profiles, Reactions, Thumbs)
            // =============================================================

            // Step 1: Exchange Vector Clocks (HELLO_VECTOR)
            val localClock = getLocalVectorClock()

            val updateMgr = peerApkUpdateManager
            connection.send(
                GossipMessage.HelloVector(
                    peerId = cryptoManager.authorId,
                    peerName = myDisplayName,
                    vectorClock = localClock,
                    openMeshMode = openMeshMode,
                    appVersionCode = updateMgr?.currentVersionCode ?: 0L,
                    appVersionName = updateMgr?.currentVersionName ?: "",
                    apkServerPort = updateMgr?.serverPort ?: 0
                )
            )

            val remoteHelloMsg = withTimeoutOrNull(handshakeTimeoutMs) {
                connection.receiveMessage()
            } ?: throw IllegalStateException("Timeout waiting for HELLO_VECTOR from $peerId")

            if (remoteHelloMsg is GossipMessage.VoiceCallSignal) {
                Log.i(tag, "Received real-time VoiceCallSignal during handshake from $peerId")
                handleDirectVoiceCallSignal(remoteHelloMsg, connection.remoteAddress)
                try {
                    val s = com.mysocial.mesh.model.VoiceCallSignalPayload.fromJson(remoteHelloMsg.payloadJson)
                    connection.send(GossipMessage.VoiceCallSignalAck(s.callId, s.signalType))
                    kotlinx.coroutines.delay(100)
                } catch (_: Exception) {}
                return@withContext Result.success(1)
            }

            if (remoteHelloMsg is GossipMessage.PttBurst) {
                Log.i(tag, "Received real-time PTT burst during handshake from $peerId")
                handleDirectPttBurst(remoteHelloMsg)
                try {
                    connection.send(GossipMessage.PttBurstAck(remoteHelloMsg.burstId))
                    kotlinx.coroutines.delay(200)
                } catch (e: Exception) {
                    Log.w(tag, "Failed to send PTT burst ACK: ${e.message}")
                }
                return@withContext Result.success(1)
            }

            val remoteHello = remoteHelloMsg as? GossipMessage.HelloVector
                ?: throw IllegalStateException("Expected HELLO_VECTOR, received: $remoteHelloMsg")

            if (remoteHello.peerName.isNotBlank() && remoteHello.peerName != "MeshPeer") {
                notifyPeerIdentified(connection.peerId, remoteHello.peerId, remoteHello.peerName)
            }

            // Automatic P2P APK Update Detection: check if peer has a newer build
            if (remoteHello.appVersionCode > 0 && remoteHello.apkServerPort > 0) {
                val remoteHost = connection.remoteAddress
                if (!remoteHost.isNullOrBlank()) {
                    updateMgr?.onPeerVersionDiscovered(
                        peerId = remoteHello.peerId,
                        peerName = remoteHello.peerName.ifBlank { "Nearby Peer" },
                        remoteHost = remoteHost,
                        remotePort = remoteHello.apkServerPort,
                        remoteVersionCode = remoteHello.appVersionCode,
                        remoteVersionName = remoteHello.appVersionName
                    )
                }
            }

            // Step 2: Compute Deltas & Exchange DELTA_REQUEST
            val neededMap = computeNeededDeltas(localClock, remoteHello.vectorClock)
            connection.send(GossipMessage.DeltaRequest(requests = neededMap))

            val remoteDeltaMsg = withTimeoutOrNull(handshakeTimeoutMs) {
                connection.receiveMessage()
            } ?: throw IllegalStateException("Timeout waiting for DELTA_REQUEST from $peerId")

            val remoteDelta = remoteDeltaMsg as? GossipMessage.DeltaRequest
                ?: throw IllegalStateException("Expected DELTA_REQUEST, received: $remoteDeltaMsg")

            _syncEvents.emit(
                SyncEvent.HandshakeCompleted(
                    peerId = peerId,
                    neededByUs = neededMap.size,
                    requestedByPeer = remoteDelta.requests.size
                )
            )

            // Step 3: Stream and Receive Log Batches Concurrently
            var entriesReceived = 0
            var entriesSent = 0

            coroutineScope {
                val senderJob = launch {
                    // Prioritize authors who have active isSos posts at the very front of the sync queue
                    val authorHasSos = mutableMapOf<String, Boolean>()
                    for ((authorId, _) in remoteDelta.requests) {
                        try {
                            val latest = db.logEntryDao().getLatestEntryForAuthor(authorId)
                            authorHasSos[authorId] = if (latest?.contentType == com.mysocial.mesh.model.ContentType.POST) {
                                com.mysocial.mesh.model.PostPayload.fromJson(latest.contentJson).isSos
                            } else false
                        } catch (_: Exception) {
                            authorHasSos[authorId] = false
                        }
                    }
                    val sortedRequests = remoteDelta.requests.entries.sortedByDescending { (authorId, _) ->
                        authorHasSos[authorId] == true
                    }

                    // Apply adaptive congestion dampening jitter (SOS alerts bypass dampening)
                    val hasSos = sortedRequests.any { authorHasSos[it.key] == true }
                    applyCongestionDampening(hasSos)
                    val dynamicBatch = getDynamicBatchSize()

                    for ((authorId, reqSeq) in sortedRequests) {
                        var afterSeq = reqSeq - 1L
                        while (isActive && connection.isConnected) {
                            val entities = db.logEntryDao().getEntriesForAuthorAfter(
                                authorId = authorId,
                                afterSequence = afterSeq,
                                limit = dynamicBatch
                            )
                            if (entities.isEmpty()) break

                            val domainEntries = entities.map { it.toDomain() }
                            val hopCounts = entities.map { it.hopCount }
                            connection.send(
                                GossipMessage.LogBatch(
                                    entries = domainEntries,
                                    hasMore = entities.size == dynamicBatch,
                                    hopCounts = hopCounts
                                )
                            )
                            entriesSent += domainEntries.size
                            afterSeq = domainEntries.last().sequence

                            if (entities.size < dynamicBatch) break
                        }
                    }
                    connection.send(GossipMessage.SyncComplete(entriesSent = entriesSent))
                }

                val receiverJob = launch {
                    while (isActive && connection.isConnected) {
                        val msg = connection.receiveMessage()
                        when (msg) {
                            is GossipMessage.LogBatch -> {
                                val incomingHopCounts = if (msg.hopCounts.isNotEmpty()) {
                                    msg.hopCounts.map { it + 1 }
                                } else {
                                    msg.entries.map { 1 }
                                }
                                val transport = when (connection.transportType) {
                                    TransportType.BLE -> "BLE"
                                    TransportType.MDNS_WIFI -> "WIFI"
                                    TransportType.LORA -> "LORA"
                                    TransportType.WIFI_AWARE -> "NAN"
                                    TransportType.IOS_COMPANION -> "IOS"
                                }
                                val batchResult = db.insertAndProjectBatch(
                                    entries = msg.entries,
                                    hopDistance = 1,
                                    hopCounts = incomingHopCounts,
                                    transportSource = transport
                                )
                                if (batchResult.acceptedCount > 0) {
                                    entriesReceived += batchResult.acceptedCount
                                    val last = msg.entries.last()
                                    _syncEvents.emit(
                                        SyncEvent.Progress(
                                            peerId = peerId,
                                            authorId = last.authorId,
                                            sequence = last.sequence,
                                            totalReceived = entriesReceived
                                        )
                                    )
                                }
                                for (err in batchResult.errors) {
                                    Log.w(tag, "Rejecting invalid incoming log entry from $peerId: $err")
                                }
                            }
                            is GossipMessage.VoiceCallSignal -> {
                                handleDirectVoiceCallSignal(msg, connection.remoteAddress)
                                try {
                                    val s = com.mysocial.mesh.model.VoiceCallSignalPayload.fromJson(msg.payloadJson)
                                    connection.send(GossipMessage.VoiceCallSignalAck(s.callId, s.signalType))
                                } catch (_: Exception) {}
                            }
                            is GossipMessage.PttBurst -> {
                                handleDirectPttBurst(msg)
                                try {
                                    connection.send(GossipMessage.PttBurstAck(msg.burstId))
                                } catch (_: Exception) {}
                            }
                            is GossipMessage.SyncComplete -> {
                                break // Priority 0 inbound sync complete
                            }
                            is GossipMessage.Error -> {
                                throw IllegalStateException("Remote peer error: ${msg.reason}")
                            }
                            // Store any incoming blob messages if interleaved
                            is GossipMessage.BlobChunk -> {
                                handleBlobChunk(peerId, msg)
                            }
                            is GossipMessage.BlobReq -> {
                                handleBlobReq(connection, msg)
                            }
                            is GossipMessage.BlobHave -> {
                                handleBlobHave(connection, msg)
                            }
                            else -> {}
                        }
                    }
                }

                senderJob.join()
                receiverJob.join()
            }

            val duration = System.currentTimeMillis() - startTime
            _syncEvents.emit(
                SyncEvent.Completed(
                    peerId = peerId,
                    entriesReceived = entriesReceived,
                    entriesSent = entriesSent,
                    durationMs = duration
                )
            )

            // =============================================================
            // PRIORITY 1: CHUNKED BLOB ENGINE (16 KB Chunks, Resumable)
            // =============================================================
            if (connection.isConnected) {
                syncBlobsWithPeer(connection)
            }

            Result.success(entriesReceived)
        } catch (e: Exception) {
            val errorMsg = e.message ?: "Unknown sync error"
            Log.e(tag, "Sync failed with peer $peerId: $errorMsg", e)
            _syncEvents.emit(SyncEvent.Failed(peerId, errorMsg))
            Result.failure(e)
        } finally {
            activeConnections.remove(peerId)
        }
    }

    /**
     * Executes Priority 1 Blob Synchronization over the active connection.
     * Streams 16 KB chunks between text sync checks.
     */
    suspend fun syncBlobsWithPeer(connection: PeerConnection) = withContext(Dispatchers.IO) {
        val peerId = connection.peerId
        try {
            // 1. Broadcast completed blobs this node holds (even when empty for fast zero-blob completion)
            val completedHashes = db.blobDao().getCompletedBlobHashes()
            connection.send(GossipMessage.BlobHave(blobHashes = completedHashes))

            // 2. Request missing chunks for any incomplete media posts
            var hadActiveTransfer = requestMissingBlobs(connection)
            var remoteHaveReceived = false
            var remoteHasBlobs = false

            // 3. Process incoming blob streaming packets
            while (connection.isConnected) {
                if (remoteHaveReceived && completedHashes.isEmpty() && !remoteHasBlobs && !hadActiveTransfer) {
                    break
                }
                val timeoutMs = when {
                    hadActiveTransfer || remoteHasBlobs -> 4000L
                    completedHashes.isNotEmpty() -> 2000L
                    else -> 1200L
                }
                val msg = withTimeoutOrNull(timeoutMs) {
                    connection.receiveMessage()
                } ?: break // Idle timeout for blob exchange

                when (msg) {
                    is GossipMessage.BlobHave -> {
                        remoteHaveReceived = true
                        remoteHasBlobs = msg.blobHashes.isNotEmpty()
                        if (handleBlobHave(connection, msg)) {
                            hadActiveTransfer = true
                        }
                        if (completedHashes.isEmpty() && !remoteHasBlobs && !hadActiveTransfer) {
                            break
                        }
                    }
                    is GossipMessage.BlobReq -> {
                        hadActiveTransfer = true
                        handleBlobReq(connection, msg)
                    }
                    is GossipMessage.BlobChunk -> {
                        hadActiveTransfer = true
                        handleBlobChunk(peerId, msg)
                    }
                    else -> {}
                }
                yield()
            }
        } catch (e: Exception) {
            Log.d(tag, "Blob sync finished or timed out with $peerId: ${e.message}")
        }
    }

    /**
     * Filters incomplete manifests to skip muted hashtags and prioritizes
     * manifests with pinned hashtags and followed peers.
     */
    private suspend fun filterAndPrioritizeIncompleteManifests(
        manifests: List<com.mysocial.mesh.data.BlobManifestEntity>
    ): List<com.mysocial.mesh.data.BlobManifestEntity> {
        if (manifests.isEmpty()) return emptyList()

        val mutedTags = appSettings?.mutedHashtags?.value ?: emptySet()
        val pinnedTags = appSettings?.pinnedHashtags?.value ?: emptySet()
        val followedIds = try {
            db.followDao().getFollowedAuthorIds(cryptoManager.authorId).toSet() + cryptoManager.authorId
        } catch (_: Exception) {
            setOf(cryptoManager.authorId)
        }

        val candidates = mutableListOf<Pair<com.mysocial.mesh.data.BlobManifestEntity, Int>>()

        for (manifest in manifests) {
            // 1. Direct message media has absolute highest priority (score 100) and is never skipped by hashtags
            val isDirectMessage = try {
                db.directMessageDao().isDirectMessageBlob(manifest.blobHash) > 0
            } catch (_: Exception) {
                false
            }

            if (isDirectMessage) {
                candidates.add(manifest to 100)
                continue
            }

            val post = db.postViewDao().getPostByBlobHash(manifest.blobHash)
            val tags = post?.tagsJson?.let {
                try {
                    com.mysocial.mesh.model.CanonicalJson.decodeFromString<List<String>>(it).map { t -> t.lowercase().removePrefix("#") }
                } catch (_: Exception) {
                    emptyList()
                }
            } ?: emptyList()

            // Skip automatic background download for muted hashtags
            if (tags.any { mutedTags.contains(it) }) {
                continue
            }

            val isPinned = tags.any { pinnedTags.contains(it) }
            val isFollowed = post != null && followedIds.contains(post.authorId)

            val score = when {
                isPinned && isFollowed -> 3
                isPinned -> 2
                isFollowed -> 1
                else -> 0
            }
            candidates.add(manifest to score)
        }

        return candidates.sortedByDescending { it.second }.map { it.first }
    }

    /**
     * Inspects incomplete manifests in Room and requests missing 16 KB chunks from peer,
     * prioritizing pinned hashtags / followed authors and skipping muted hashtags.
     */
    private suspend fun requestMissingBlobs(connection: PeerConnection): Boolean {
        var sentAny = false
        val incomplete = filterAndPrioritizeIncompleteManifests(db.blobDao().getIncompleteManifests())
        for (manifest in incomplete) {
            if (!connection.isConnected) break
            val received = db.blobDao().getReceivedChunkIndices(manifest.blobHash).toSet()
            val missing = (0 until manifest.chunkCount).filter { !received.contains(it) }
            if (missing.isNotEmpty()) {
                val bitfield = BlobBitfieldHelper.encodeMissingIndices(missing, manifest.chunkCount)
                connection.send(
                    GossipMessage.BlobReq(
                        blobHash = manifest.blobHash,
                        missingChunksBitfield = bitfield
                    )
                )
                sentAny = true
            }
        }
        return sentAny
    }

    /**
     * Handles peer's BLOB_HAVE: requests missing chunks for matching incomplete manifests,
     * respecting hashtag priorities and mute preferences.
     */
    private suspend fun handleBlobHave(connection: PeerConnection, have: GossipMessage.BlobHave): Boolean {
        if (have.blobHashes.isEmpty()) return false
        var sentAny = false
        val matching = db.blobDao().getIncompleteManifests().filter { have.blobHashes.contains(it.blobHash) }
        val prioritized = filterAndPrioritizeIncompleteManifests(matching)
        for (manifest in prioritized) {
            val received = db.blobDao().getReceivedChunkIndices(manifest.blobHash).toSet()
            val missing = (0 until manifest.chunkCount).filter { !received.contains(it) }
            if (missing.isNotEmpty()) {
                val bitfield = BlobBitfieldHelper.encodeMissingIndices(missing, manifest.chunkCount)
                connection.send(
                    GossipMessage.BlobReq(
                        blobHash = manifest.blobHash,
                        missingChunksBitfield = bitfield
                    )
                )
                sentAny = true
            }
        }
        return sentAny
    }

    /**
     * Handles peer's BLOB_REQ: streams requested 16 KB chunks sequentially.
     */
    private suspend fun handleBlobReq(connection: PeerConnection, req: GossipMessage.BlobReq) {
        if (!MediaProcessor.isValidBlobHash(req.blobHash)) {
            Log.w(tag, "Rejecting BlobReq with invalid/malformed blobHash from ${connection.peerId}: ${req.blobHash}")
            return
        }
        val manifest = db.blobDao().getManifest(req.blobHash) ?: return
        val totalChunks = manifest.chunkCount

        // Locate blob file
        val file = if (manifest.localFilePath != null) {
            File(manifest.localFilePath)
        } else if (context != null) {
            MediaProcessor.getBlobFile(context, req.blobHash)
        } else {
            File(File(System.getProperty("java.io.tmpdir"), "blobs"), "${req.blobHash}.blob")
        }

        if (!file.exists() || !file.canRead()) return

        val missingIndices = req.getMissingIndices(totalChunks)
        for (chunkIdx in missingIndices) {
            if (!connection.isConnected) break
            val chunkBytes = MediaProcessor.readChunkFromFile(file, chunkIdx) ?: continue
            val b64 = Base64.encodeToString(chunkBytes, Base64.NO_WRAP)
            connection.send(
                GossipMessage.BlobChunk(
                    blobHash = req.blobHash,
                    chunkIndex = chunkIdx,
                    totalChunks = totalChunks,
                    bytesBase64 = b64
                )
            )
            yield()
        }
    }

    /**
     * Handles incoming BLOB_CHUNK: stores chunk in Room, verifies SHA-256 upon completion.
     */
    private suspend fun handleBlobChunk(peerId: String, chunk: GossipMessage.BlobChunk) {
        if (!MediaProcessor.isValidBlobHash(chunk.blobHash)) {
            Log.w(tag, "Rejecting BlobChunk with invalid/malformed blobHash from $peerId: ${chunk.blobHash}")
            return
        }
        val manifest = db.blobDao().getManifest(chunk.blobHash)
        if (manifest == null || manifest.isComplete) {
            Log.d(tag, "Ignoring unsolicited or already-complete BlobChunk for ${chunk.blobHash} from $peerId")
            return
        }
        if (chunk.chunkIndex < 0 || chunk.totalChunks <= 0 || chunk.totalChunks != manifest.chunkCount || chunk.chunkIndex >= chunk.totalChunks || chunk.totalChunks > 10_000) {
            Log.w(tag, "Rejecting BlobChunk with out-of-bounds/mismatched index (${chunk.chunkIndex}/${chunk.totalChunks}, expected=${manifest.chunkCount}) from $peerId")
            return
        }
        val bytes = try {
            Base64.decode(chunk.bytesBase64, Base64.DEFAULT)
        } catch (e: Exception) {
            Log.w(tag, "Failed to decode base64 for BlobChunk from $peerId: ${e.message}")
            return
        }
        if (bytes.size > MediaProcessor.CHUNK_SIZE * 2) {
            Log.w(tag, "Rejecting oversized BlobChunk payload (${bytes.size} bytes) from $peerId")
            return
        }
        db.blobDao().upsertChunk(
            BlobChunkEntity(
                blobHash = chunk.blobHash,
                chunkIndex = chunk.chunkIndex,
                data = bytes
            )
        )

        val totalReceived = db.blobDao().getReceivedChunksCount(chunk.blobHash)
        _syncEvents.emit(
            SyncEvent.BlobProgress(
                peerId = peerId,
                blobHash = chunk.blobHash,
                receivedChunks = totalReceived,
                totalChunks = chunk.totalChunks
            )
        )

        if (totalReceived >= chunk.totalChunks) {
            assembleAndVerifyBlob(peerId, chunk.blobHash, chunk.totalChunks)
        }
    }

    /**
     * Assembles 16 KB chunks in order, verifies computed SHA-256 matches blobHash,
     * writes to files/blobs/<blobHash>.blob, and marks manifest isComplete = true.
     */
    private suspend fun assembleAndVerifyBlob(peerId: String, blobHash: String, totalChunks: Int) {
        if (!MediaProcessor.isValidBlobHash(blobHash)) {
            Log.e(tag, "Refusing to assemble blob with invalid/malformed hash: $blobHash")
            return
        }
        val lock = blobAssemblyLocks.getOrPut(blobHash) { Mutex() }
        lock.withLock {
            val manifest = db.blobDao().getManifest(blobHash)
            if (manifest?.isComplete == true) return@withLock

            val allChunks = db.blobDao().getAllChunksForBlob(blobHash)
            if (allChunks.size != totalChunks || !allChunks.withIndex().all { (idx, c) -> c.chunkIndex == idx }) return@withLock

            val blobsDir = if (context != null) {
                MediaProcessor.getBlobsDirectory(context)
            } else {
                val dir = File(System.getProperty("java.io.tmpdir"), "blobs")
                if (!dir.exists()) dir.mkdirs()
                dir
            }
            val tempFile = File(blobsDir, "$blobHash.tmp")
            val blobFile = File(blobsDir, "$blobHash.blob")

            val digest = java.security.MessageDigest.getInstance("SHA-256")
            var writeSuccess = false
            try {
                java.io.FileOutputStream(tempFile).use { fos ->
                    for (chunk in allChunks) {
                        digest.update(chunk.data)
                        fos.write(chunk.data)
                    }
                    fos.flush()
                }
                writeSuccess = true
            } catch (e: Exception) {
                Log.e(tag, "Failed to stream chunks for blob $blobHash: ${e.message}")
                tempFile.delete()
                return@withLock
            }

            if (writeSuccess) {
                val hashBytes = digest.digest()
                val hexChars = CharArray(hashBytes.size * 2)
                val hexArray = "0123456789abcdef".toCharArray()
                for (i in hashBytes.indices) {
                    val v = hashBytes[i].toInt() and 0xFF
                    hexChars[i * 2] = hexArray[v ushr 4]
                    hexChars[i * 2 + 1] = hexArray[v and 0x0F]
                }
                val computedHash = String(hexChars)

                if (computedHash.equals(blobHash, ignoreCase = true)) {
                    if (blobFile.exists()) blobFile.delete()
                    val renamed = tempFile.renameTo(blobFile) || try {
                        tempFile.copyTo(blobFile, overwrite = true)
                        tempFile.delete()
                        true
                    } catch (_: Exception) {
                        false
                    }

                    if (renamed) {
                        // Clean up chunk rows from database to save storage
                        db.blobDao().deleteChunksForBlob(blobHash)
                        db.blobDao().markComplete(blobHash, blobFile.absolutePath)

                        Log.i(tag, "Successfully verified and assembled blob $blobHash (${blobFile.length()} bytes)")
                        _syncEvents.emit(SyncEvent.BlobCompleted(peerId, blobHash))

                        // Mule Storage Ring-Buffer auto-eviction check for strangers' media
                        pruneStrangerMediaIfOverCapacity()
                    } else {
                        tempFile.delete()
                        Log.e(tag, "Failed to move temporary blob file to $blobFile")
                    }
                } else {
                    tempFile.delete()
                    // Clear corrupt chunks so subsequent syncs can re-download cleanly instead of wedging forever
                    db.blobDao().deleteChunksForBlob(blobHash)
                    Log.e(tag, "SHA-256 verification failed for blob $blobHash: computed $computedHash (cleared corrupt chunks for retry)")
                }
            }
        }
    }

    /**
     * Mule Storage Ring-Buffer:
     * If total blob directory size exceeds user's configured cap (e.g. 50MB, 100MB, 250MB),
     * auto-evicts the oldest .blob files belonging to unfollowed strangers (mules)
     * and marks isComplete = false, reverting them to their 200-byte microPreviewBase64 thumbnail,
     * while NEVER deleting blobs authored by the user or their friends-only follow graph.
     */
    suspend fun pruneStrangerMediaIfOverCapacity() = withContext(Dispatchers.IO) {
        val blobsDir = if (context != null) {
            MediaProcessor.getBlobsDirectory(context)
        } else {
            File(System.getProperty("java.io.tmpdir"), "blobs")
        }
        if (!blobsDir.exists()) return@withContext

        val maxMb = appSettings?.maxStrangerMediaCacheMb?.value ?: com.mysocial.mesh.data.AppSettings.DEFAULT_MAX_STRANGER_MEDIA_CACHE_MB
        val maxBytes = maxMb.toLong() * 1024L * 1024L

        val allBlobFiles = blobsDir.listFiles { f -> f.extension == "blob" } ?: return@withContext
        var totalBytes = allBlobFiles.sumOf { it.length() }
        if (totalBytes <= maxBytes) return@withContext

        val followedIds = try {
            db.followDao().getFollowedAuthorIds(cryptoManager.authorId).toSet() + cryptoManager.authorId
        } catch (_: Exception) {
            setOf(cryptoManager.authorId)
        }

        // Stranger blobs: blobs not authored by self or followed peers, and NOT in use by direct messages, active stories, groups, or profile avatars
        val evictableCandidates = allBlobFiles.mapNotNull { file ->
            val hash = file.nameWithoutExtension
            // Never evict blobs in use by direct messages, active stories, group messages, or profile avatars
            if (db.directMessageDao().isDirectMessageBlob(hash) > 0) return@mapNotNull null
            if (db.storyDao().isStoryBlob(hash) > 0) return@mapNotNull null
            if (db.groupDao().isGroupBlob(hash) > 0) return@mapNotNull null
            if (db.profileDao().isAvatarBlob(hash) > 0) return@mapNotNull null

            val post = db.postViewDao().getPostByBlobHash(hash)
            if (post != null && !followedIds.contains(post.authorId)) {
                Triple(file, hash, file.lastModified())
            } else if (post == null) {
                // Orphaned blob file
                Triple(file, hash, file.lastModified())
            } else {
                null
            }
        }.sortedBy { it.third } // Oldest first

        for ((file, hash, _) in evictableCandidates) {
            if (totalBytes <= maxBytes) break
            val size = file.length()
            if (file.delete()) {
                totalBytes -= size
                db.blobDao().markIncomplete(hash)
                Log.i(tag, "Pruned stranger media blob $hash ($size bytes) to satisfy mule storage ring buffer limit ($maxMb MB)")
            }
        }
    }

    /**
     * Ephemeral TTL Post and Media cleanup:
     * Removes expired posts from posts_view and deletes their associated media .blob files,
     * while retaining sequence continuity in log_entries.
     */
    suspend fun pruneExpiredPostsAndBlobs() = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val expiredPostBlobs = db.postViewDao().getExpiredBlobHashes(now)
        val expiredStoryBlobs = db.storyDao().getExpiredStoryBlobHashes(now)
        val candidateBlobHashes = (expiredPostBlobs + expiredStoryBlobs).distinct()

        val blobsDir = if (context != null) {
            MediaProcessor.getBlobsDirectory(context)
        } else {
            File(System.getProperty("java.io.tmpdir"), "blobs")
        }
        for (blobHash in candidateBlobHashes) {
            // Verify blob is not still in use by an active post, active story, direct message, group message, or profile avatar
            val inActivePost = db.postViewDao().isPostBlobActive(blobHash, now) > 0
            val inActiveStory = db.storyDao().isStoryBlob(blobHash, now) > 0
            val inDirectMessage = db.directMessageDao().isDirectMessageBlob(blobHash) > 0
            val inGroupMessage = db.groupDao().isGroupBlob(blobHash) > 0
            val inProfileAvatar = db.profileDao().isAvatarBlob(blobHash) > 0

            if (inActivePost || inActiveStory || inDirectMessage || inGroupMessage || inProfileAvatar) {
                continue
            }

            val file = File(blobsDir, "$blobHash.blob")
            try {
                if (!file.canonicalPath.startsWith(blobsDir.canonicalPath + File.separator)) continue
            } catch (_: Exception) {
                continue
            }
            if (file.exists()) {
                file.delete()
            }
            db.blobDao().deleteManifest(blobHash)
            db.blobDao().deleteChunksForBlob(blobHash)
        }
        val deletedCount = db.postViewDao().deleteExpiredPosts(now)
        val deletedStories = db.storyDao().deleteExpiredStories(now)
        if (deletedCount > 0 || deletedStories > 0) {
            Log.i(tag, "Pruned $deletedCount expired posts and $deletedStories expired stories")
        }
    }

    /**
     * Prioritizes downloading a specific blob across all currently active peer connections.
     * Triggered when the user taps "Tap to prioritize download".
     */
    suspend fun prioritizeBlob(blobHash: String) = withContext(Dispatchers.IO) {
        if (!MediaProcessor.isValidBlobHash(blobHash)) return@withContext
        val manifest = db.blobDao().getManifest(blobHash) ?: return@withContext
        if (manifest.isComplete) return@withContext

        val received = db.blobDao().getReceivedChunkIndices(blobHash).toSet()
        val missing = (0 until manifest.chunkCount).filter { !received.contains(it) }
        if (missing.isEmpty()) return@withContext

        val bitfield = BlobBitfieldHelper.encodeMissingIndices(missing, manifest.chunkCount)
        val req = GossipMessage.BlobReq(blobHash = blobHash, missingChunksBitfield = bitfield)

        for ((_, conn) in activeConnections) {
            if (conn.isConnected) {
                try {
                    conn.send(req)
                } catch (_: Exception) {}
            }
        }
    }

    /**
     * Builds the current Vector Clock map from the local database.
     */
    suspend fun getLocalVectorClock(): Map<String, Long> {
        val ledgerTuples = db.logEntryDao().getAllKnownAuthorsWithMaxSeq()
        val ledgerClock = ledgerTuples.associate { it.authorId to it.highestSequence }

        val syncTuples = db.peerSyncStateDao().getVectorClockTuples()
        val clock = mutableMapOf<String, Long>()

        // Ground clock in ledger reality: never claim to have a sequence higher than what log_entries contains
        for (tuple in syncTuples) {
            val actualMax = ledgerClock[tuple.authorId] ?: 0L
            clock[tuple.authorId] = minOf(tuple.highestSequence, actualMax)
        }
        for ((authorId, maxSeq) in ledgerClock) {
            if (!clock.containsKey(authorId)) {
                clock[authorId] = maxSeq
            }
        }

        if (!clock.containsKey(cryptoManager.authorId)) {
            val latest = db.logEntryDao().getLatestEntryForAuthor(cryptoManager.authorId)
            if (latest != null) {
                clock[cryptoManager.authorId] = latest.sequence
            }
        }
        return clock
    }

    /**
     * Computes the delta between local and remote vector clocks.
     */
    suspend fun computeNeededDeltas(
        localClock: Map<String, Long>,
        remoteClock: Map<String, Long>
    ): Map<String, Long> {
        val allowedAuthors = if (!openMeshMode) {
            val direct = db.followDao().getFollowedAuthorIds(cryptoManager.authorId)
            val twoHop = db.followDao().getTwoHopFollowedAuthorIds(cryptoManager.authorId)
            (direct + twoHop + cryptoManager.authorId).toSet()
        } else {
            null
        }

        val blockedAuthorIds = try {
            db.blockedAuthorDao().getAllBlockedAuthorIds().toSet()
        } catch (_: Exception) {
            emptySet()
        }

        val needed = mutableMapOf<String, Long>()
        for ((authorId, remoteSeq) in remoteClock) {
            // Drop delta requests for blocked or Sybil-evicted authors at the transport layer
            if (blockedAuthorIds.contains(authorId)) continue

            if (allowedAuthors == null || allowedAuthors.contains(authorId)) {
                val localSeq = localClock[authorId] ?: 0L
                if (remoteSeq > localSeq) {
                    needed[authorId] = localSeq + 1L
                }
            }
        }
        return needed
    }

    /**
     * Appends a new local LogEntry for the local user, signs it, and projects it into Room.
     */
    suspend fun createAndPublishLocalEntry(
        contentType: com.mysocial.mesh.model.ContentType,
        contentJson: String
    ): Result<LogEntry> = withContext(Dispatchers.IO) {
        val authorId = cryptoManager.authorId
        val publishLock = authorPublishLocks.getOrPut(authorId) { Mutex() }
        publishLock.withLock {
            try {
                val latest = db.logEntryDao().getLatestEntryForAuthor(authorId)
                val nextSequence = (latest?.sequence ?: 0L) + 1L
                val previousHash = latest?.entryHash
                val timestamp = System.currentTimeMillis()

                val signature = cryptoManager.signEntry(
                    sequence = nextSequence,
                    previousHash = previousHash,
                    timestamp = timestamp,
                    contentType = contentType.name,
                    contentJson = contentJson
                )

                val entryHash = CryptoManager.computeEntryHash(
                    authorId = authorId,
                    sequence = nextSequence,
                    previousHash = previousHash,
                    timestamp = timestamp,
                    contentType = contentType.name,
                    contentJson = contentJson,
                    signature = signature
                )

                val isSos = contentType == ContentType.POST && contentJson.contains("\"isSos\":true")
                val powNonce = ProofOfWorkEngine.mineNonce(
                    authorId = authorId,
                    sequence = nextSequence,
                    previousHash = previousHash,
                    timestamp = timestamp,
                    contentType = contentType.name,
                    contentJson = contentJson,
                    signature = signature,
                    isSos = isSos
                )

                val entry = LogEntry(
                    authorId = authorId,
                    sequence = nextSequence,
                    previousHash = previousHash,
                    timestamp = timestamp,
                    contentType = contentType,
                    contentJson = contentJson,
                    signature = signature,
                    entryHash = entryHash,
                    powNonce = powNonce
                )

                val insertResult = db.insertAndProject(entry, hopDistance = 0)
                if (insertResult.isSuccess) {
                    Result.success(entry)
                } else {
                    Result.failure(insertResult.exceptionOrNull() ?: IllegalStateException("Failed to insert local entry"))
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    /**
     * Handles an incoming real-time Voice Call Signal (INVITE, ACCEPT, REJECT, HANGUP) received directly over mesh connection.
     */
    fun handleDirectVoiceCallSignal(signalMsg: GossipMessage.VoiceCallSignal, remoteAddress: String? = null) {
        try {
            var signal = com.mysocial.mesh.model.VoiceCallSignalPayload.fromJson(signalMsg.payloadJson)
            if ((signal.hostAddress.isBlank() || signal.hostAddress == "127.0.0.1" || signal.hostAddress.startsWith("10.0.2.")) && !remoteAddress.isNullOrBlank()) {
                signal = signal.copy(hostAddress = remoteAddress)
            }
            val myAuthorId = cryptoManager.authorId
            if (signal.recipientAuthorId == myAuthorId || signal.callerAuthorId == myAuthorId) {
                Log.i(tag, "Dispatched incoming real-time VoiceCallSignal: ${signal.signalType} (callId: ${signal.callId}, remoteHost: ${signal.hostAddress})")
                db.onVoiceCallSignalReceived?.invoke(signal)
            }
        } catch (e: Exception) {
            Log.w(tag, "Failed to handle direct VoiceCallSignal: ${e.message}")
        }
    }

    /**
     * Handles an incoming real-time Push-to-Talk voice burst received over the active mesh connection.
     */
    fun handleDirectPttBurst(burst: GossipMessage.PttBurst) {
        if (burst.senderAuthorId == cryptoManager.authorId) return
        val payload = com.mysocial.mesh.model.PttVoiceBurstPayload(
            burstId = burst.burstId,
            senderAuthorId = burst.senderAuthorId,
            senderDisplayName = burst.senderDisplayName,
            channel = burst.channel,
            durationMs = burst.durationMs,
            audioBase64 = burst.audioBase64,
            timestamp = burst.timestamp
        )

        // 1. Play audio + notifications immediately
        db.onPttVoiceBurstReceived?.invoke(payload)

        // 2. Persist to ledger so it appears in recent voice history and can be replayed
        engineScope.launch {
            try {
                val entryHash = com.mysocial.mesh.crypto.CryptoManager.sha256Hex(payload.burstId + payload.timestamp)
                val entity = com.mysocial.mesh.model.LogEntryEntity(
                    entryHash = entryHash,
                    authorId = payload.senderAuthorId,
                    sequence = -payload.timestamp,
                    previousHash = null,
                    timestamp = payload.timestamp,
                    contentType = com.mysocial.mesh.model.ContentType.PTT_VOICE_BURST,
                    contentJson = payload.toJson(),
                    signature = "DIRECT_PTT",
                    hopDistance = 1,
                    hopCount = 1,
                    transportSource = "WIFI"
                )
                db.logEntryDao().insert(entity)
            } catch (e: Exception) {
                Log.w(tag, "Failed to persist direct PTT burst: ${e.message}")
            }
        }
    }

    fun release() {
        engineScope.cancel()
        activeConnections.clear()
    }

    companion object {
        // Process-wide per-author lock to prevent concurrent sequence/hash chain races across repositories/coros
        private val authorPublishLocks = ConcurrentHashMap<String, Mutex>()
        // Per-blob lock to prevent concurrent assembly races on the same .tmp/.blob files
        private val blobAssemblyLocks = ConcurrentHashMap<String, Mutex>()
    }
}
