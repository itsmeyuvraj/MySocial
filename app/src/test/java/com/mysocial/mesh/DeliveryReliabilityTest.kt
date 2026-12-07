package com.mysocial.mesh

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mysocial.mesh.call.BleVoiceCallManager
import com.mysocial.mesh.crypto.CryptoManager
import com.mysocial.mesh.data.LogValidator
import com.mysocial.mesh.data.MeshDatabase
import com.mysocial.mesh.data.MeshRepository
import com.mysocial.mesh.data.ValidationResult
import com.mysocial.mesh.emergency.PttWalkieTalkieManager
import com.mysocial.mesh.model.ContentType
import com.mysocial.mesh.model.LogEntry
import com.mysocial.mesh.model.PostPayload
import com.mysocial.mesh.protocol.GossipSyncEngine
import com.mysocial.mesh.protocol.MemoryPeerConnection
import com.mysocial.mesh.transport.MdnsWifiTransport
import com.mysocial.mesh.utils.OfflineApkServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeliveryReliabilityTest {

    private lateinit var dbA: MeshDatabase
    private lateinit var dbB: MeshDatabase

    private lateinit var cryptoA: CryptoManager
    private lateinit var cryptoB: CryptoManager

    private lateinit var engineA: GossipSyncEngine
    private lateinit var engineB: GossipSyncEngine

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        dbA = MeshDatabase.buildInMemory(context)
        dbB = MeshDatabase.buildInMemory(context)

        cryptoA = CryptoManager.createInMemory(seed = ByteArray(32) { 11 })
        cryptoB = CryptoManager.createInMemory(seed = ByteArray(32) { 22 })

        dbA.cryptoManager = cryptoA
        dbB.cryptoManager = cryptoB

        engineA = GossipSyncEngine(
            db = dbA,
            cryptoManager = cryptoA,
            myDisplayName = "Alice",
            openMeshMode = true,
            context = context
        )

        engineB = GossipSyncEngine(
            db = dbB,
            cryptoManager = cryptoB,
            myDisplayName = "Bob",
            openMeshMode = true,
            context = context
        )
    }

    @After
    fun tearDown() {
        dbA.close()
        dbB.close()
    }

    @Test
    fun testConcurrentPublishesSerializeCleanlyAndDeliver100Percent() = runBlocking {
        val repoA = MeshRepository(dbA, cryptoA, engineA)
        val totalOperations = 10

        // Fire 10 concurrent creates (5 DMs + 5 Posts) across IO threads simultaneously
        val publishJobs = (1..totalOperations).map { i ->
            async(Dispatchers.IO) {
                if (i % 2 == 0) {
                    repoA.createPost(text = "Concurrent Post #$i", isPublic = true).isSuccess
                } else {
                    repoA.sendDirectMessage(cryptoB.authorId, "Concurrent DM #$i").isSuccess
                }
            }
        }
        val results = publishJobs.awaitAll()
        assertTrue("All 10 concurrent publishes must succeed", results.all { it })

        // Verify ledger has 10 gapless entries (sequences 1..10) with zero silent drops
        assertEquals(totalOperations, dbA.logEntryDao().getTotalEntriesCount())
        for (seq in 1L..totalOperations.toLong()) {
            val entry = dbA.logEntryDao().getEntryBySequence(cryptoA.authorId, seq)
            assertTrue("Sequence $seq must exist in log_entries", entry != null)
        }

        // Sync to Peer B
        val (connToB, connToA) = MemoryPeerConnection.createPaired(
            peerAId = cryptoA.authorId,
            peerAName = "Alice",
            peerBId = cryptoB.authorId,
            peerBName = "Bob"
        )

        val syncStartMs = System.currentTimeMillis()
        val resA = async { engineA.syncWithPeer(connToB) }
        val resB = async { engineB.syncWithPeer(connToA) }
        val syncResultA = resA.await()
        val syncResultB = resB.await()
        val syncElapsedMs = System.currentTimeMillis() - syncStartMs

        assertTrue(syncResultA.isSuccess)
        assertTrue(syncResultB.isSuccess)
        assertEquals("Bob must receive all 10 entries without loss", totalOperations, syncResultB.getOrNull())
        assertEquals(5, dbB.postViewDao().getTotalPostsCount())

        val deliveredDms = dbB.directMessageDao().observeMessagesForPeer(cryptoA.authorId).first()
        assertEquals("Bob must decrypt all 5 DMs", 5, deliveredDms.size)

        // Verify empty-blob sync exits fast (well below old 4000ms timeout)
        assertTrue("Zero-blob text/DM sync should finish fast (< 2500ms), took ${syncElapsedMs}ms", syncElapsedMs < 2500L)
    }

    @Test
    fun testLogValidatorRejectsConflictingEntryAtExistingSequenceAboveOne() = runBlocking {
        // Sequence 1
        val payload1 = PostPayload("Post 1").toJson()
        val entry1 = engineA.createAndPublishLocalEntry(ContentType.POST, payload1).getOrThrow()

        // Sequence 2
        val payload2 = PostPayload("Post 2").toJson()
        engineA.createAndPublishLocalEntry(ContentType.POST, payload2).getOrThrow()

        // Forge conflicting Sequence 2 referencing Sequence 1
        val payload2Conflict = PostPayload("Conflicting Post 2").toJson()
        val now = System.currentTimeMillis() + 50
        val sig = cryptoA.signEntry(2L, entry1.entryHash, now, ContentType.POST.name, payload2Conflict)
        val hash = CryptoManager.computeEntryHash(
            cryptoA.authorId, 2L, entry1.entryHash, now, ContentType.POST.name, payload2Conflict, sig
        )
        val conflictingEntry = LogEntry(
            authorId = cryptoA.authorId,
            sequence = 2L,
            previousHash = entry1.entryHash,
            timestamp = now,
            contentType = ContentType.POST,
            contentJson = payload2Conflict,
            signature = sig,
            entryHash = hash
        )

        val validation = LogValidator.validate(conflictingEntry, dbA)
        assertTrue("LogValidator must reject conflicting entry at sequence 2", validation is ValidationResult.Invalid)
    }

    @Test
    fun testSelectPreferredHostAddressPrefersIpv4OverLinkLocalIpv6() {
        val rawLinkLocalV6 = byteArrayOf(
            0xFE.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0,
            0x1A, 0x2B, 0x3C, 0x4D, 0x5E, 0x6F, 0x70, 0x80.toByte()
        )
        val linkLocalV6 = java.net.Inet6Address.getByAddress("fe80::1a2b:3c4d:5e6f:7080", rawLinkLocalV6, 0)
        val ipv4Lan = java.net.InetAddress.getByName("192.168.43.1")
        val selected = MdnsWifiTransport.selectPreferredHostAddress(
            addresses = listOf(linkLocalV6, ipv4Lan),
            fallbackHost = linkLocalV6
        )
        assertEquals("192.168.43.1", selected)
        assertEquals("192.168.43.1", MdnsWifiTransport.dhcpIntToIpv4(0x012BA8C0))
        assertEquals(null, MdnsWifiTransport.dhcpIntToIpv4(0))
    }

    @Test
    fun testOfflineApkServerExcludesCellularAndSelectsHotspotOrWifiIpv4() {
        val onlyCellular = listOf("rmnet_data0" to "10.88.14.2", "tun0" to "10.0.0.1")
        assertEquals(null, OfflineApkServer.selectBestLocalIpv4(onlyCellular))

        val mixedInterfaces = listOf(
            "rmnet_data0" to "10.88.14.2",
            "eth0" to "192.168.1.50",
            "ap0" to "192.168.43.1"
        )
        assertEquals("192.168.43.1", OfflineApkServer.selectBestLocalIpv4(mixedInterfaces))
    }

    @Test
    fun testVoiceCallResolvesUnpairedDiscoveredBleAddressesFirst() {
        val candidates = BleVoiceCallManager.resolveCandidateBleAddresses(
            resolvedPeerMac = "AA:BB:CC:DD:EE:FF",
            bondedAddresses = listOf("11:22:33:44:55:66", "AA:BB:CC:DD:EE:FF", "invalid")
        )
        assertEquals(listOf("AA:BB:CC:DD:EE:FF", "11:22:33:44:55:66"), candidates)
    }

    @Test
    fun testPttAbortsCleanlyWithoutSyntheticBeepWhenSimulatedFallbackDisabled() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val ptt = PttWalkieTalkieManager(
            context = context,
            cryptoManager = cryptoA,
            syncEngine = engineA
        )
        ptt.startRecording(allowSimulatedFallback = false)
        assertEquals(false, ptt.isRecording.value)
        assertTrue(!ptt.recordingError.value.isNullOrBlank())

        val result = ptt.stopAndBroadcast(displayName = "Alice")
        assertTrue("PTT stopAndBroadcast must fail cleanly instead of sending fake tones", result.isFailure)
    }
}
